package com.myplatform.backend.service;

import com.myplatform.backend.aspect.ScheduledJobRun;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 💎저평가 카드의 배당수익률(2026-12-28) — 최근 1년 배당 ÷ 직전 거래일 종가(%).
 *
 * <p><b>표시 전용</b>: 저평가 점수·순서, 종합추천·봇·시그널에 넣지 않는다. 종목 상세와 같은 출처({@link NaverConsensusService})라 두 화면의
 * 숫자가 같다 — 두 번째 출처를 만들지 않는다.
 *
 * <p><b>화면 요청은 바깥 사이트를 기다리지 않는다</b>: 평일 아침(08:57:20 — 재무 수집과 거래대금 측정 뒤) 목록에 보일 종목만 한 번 받아 두고
 * ({@link ValueTradedValueService#supplyDisplayCodes()} — 보기마다 위에서 스무 종목, 모두 합쳐 백 종목 안팎) 재시작을 넘기려고 Redis 에 사본을
 * 남긴다. 배당이 없는 종목과 출처가 모르는 종목은 가를 수 없어 둘 다 값을 만들지 않는다(0% 아님, §4c).
 *
 * <p>같은 회차에 앞으로의 배당 일정도 받는다(2026-12-29, {@link DividendScheduleService}) — '2/24까지 산 사람이 1주 1,200원'. 배당액을 먼저 정하고
 * 기준일을 봄으로 옮긴 회사는 미리 알 수 있다. 두 출처는 따로 실패한다: 한쪽을 못 받아도 다른 쪽은 보인다.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ValueDividendService {

    static final String CACHE = "valueDividend";
    static final String CACHE_KEY = "latest";
    /** 배당은 한 해에 한두 번 바뀐다 — 못 받는 날이 이어져도 이 날수까지는 직전 값을 쓴다. */
    static final int KEEP_DAYS = 14;
    /** 연속으로 이만큼 못 받으면 멈춘다(막혔거나 장애) — 우회하지 않고 직전 값을 그대로 둔다. */
    static final int ABORT_AFTER_CONSECUTIVE_FAILURES = 5;
    /** 부팅 뒤 이만큼 지나 한 번 — 거래대금 측정(부팅 6분 뒤)과 성적 측정이 끝난 뒤. 그날 치가 있으면 아무것도 부르지 않는다. */
    static final long BOOT_CATCH_UP_MINUTES = 14;

    private final NaverConsensusService naverConsensusService;
    private final ValueTradedValueService valueTradedValueService;
    private final DividendScheduleService dividendScheduleService;
    private final RedisCacheService redisCacheService;
    private final MarketCalendarService marketCalendar;
    private final Clock clock;

    /** 호출 사이 쉬는 시간(ms). 테스트는 0. */
    long pauseMillis = 300;

    private volatile Snapshot snapshot;
    private final AtomicBoolean restoreTried = new AtomicBoolean(false);
    private final AtomicBoolean running = new AtomicBoolean(false);

    /**
     * 한 번 받아 둔 값 — 두 출처(네이버 배당수익률 · KIS 배당 일정)는 따로 막히니 받은 날도 따로 적는다.
     *
     * @param basisDate  수익률을 나눈 종가의 날(직전 거래일) — 아직 받지 못했으면 null
     * @param yieldPct   종목별 배당수익률(%) — 배당이 없거나 모르는 종목은 없다
     * @param scheduleOn 배당 일정을 받은 거래일 — 아직 받지 못했으면 null
     * @param schedule   종목별 앞으로의 배당 일정
     */
    public record Snapshot(LocalDate basisDate, Map<String, BigDecimal> yieldPct, LocalDate scheduleOn,
                           Map<String, List<DividendSchedule.Event>> schedule) {
        private static final Snapshot EMPTY = new Snapshot(null, Map.of(), null, Map.of());
    }

    /**
     * 카드가 받는 것.
     *
     * @param basisDate 배당수익률을 나눈 종가의 날 — 배당수익률을 모르면 null(일정만 알 때)
     * @param upcoming  오늘 사도 받을 수 있는 배당 — 모르거나 없는 종목은 없다
     */
    public record Cards(LocalDate basisDate, Map<String, BigDecimal> yieldPct, Map<String, DividendSchedule.Upcoming> upcoming) {}

    enum Outcome { MEASURED, ALREADY_DONE, SKIPPED, FAILED }

    /** 이 종목들의 배당수익률과 다음 배당 — 아직 받지 못했으면 null(배당이 없다는 뜻이 아니다). */
    public Cards of(Collection<String> codes) {
        Snapshot s = current();
        if (s == null || codes == null) return null;
        Map<String, BigDecimal> own = new HashMap<>();
        Map<String, DividendSchedule.Upcoming> upcoming = new HashMap<>();
        for (String code : codes) {
            BigDecimal v = s.yieldPct().get(code);
            if (v != null) own.put(code, v);
            DividendSchedule.Upcoming next = dividendScheduleService.next(s.schedule().get(code));
            if (next != null) upcoming.put(code, next);
        }
        return new Cards(s.basisDate(), own, upcoming);
    }

    /** 지금 쓸 수 있는 것 — 두 주 넘게 못 받은 쪽은 비운다(배당수익률과 일정은 따로 묵는다). 둘 다 없으면 null. */
    private Snapshot current() {
        Snapshot s = snapshot;
        if (s == null && restoreTried.compareAndSet(false, true)) {
            s = redisCacheService.get(CACHE, CACHE_KEY, Snapshot.class);
            if (s != null) {
                snapshot = s;
                log.info("[저평가 배당] Redis 에서 되읽음 — 배당수익률 {} 종가 기준 · 배당 일정 {} 에 받음", s.basisDate(), s.scheduleOn());
            }
        }
        if (s == null) return null;
        LocalDate oldest = LocalDate.now(clock).minusDays(KEEP_DAYS);
        boolean yields = s.yieldPct() != null && since(s.basisDate(), oldest);
        boolean schedule = s.schedule() != null && since(s.scheduleOn(), oldest);
        if (!yields && !schedule) return null;
        return new Snapshot(yields ? s.basisDate() : null, yields ? s.yieldPct() : Map.of(),
                schedule ? s.scheduleOn() : null, schedule ? s.schedule() : Map.of());
    }

    private static boolean since(LocalDate received, LocalDate from) {
        return received != null && !received.isBefore(from);
    }

    /** 평일 08:57:20 — 거래대금 측정(08:52:40, 1분 반쯤)이 끝난 뒤. 초 필드는 :00 을 피한다(§4b). */
    @Scheduled(scheduler = "batchScheduler", cron = "20 57 8 * * MON-FRI", zone = "Asia/Seoul")
    public void collectDividendsDaily() {
        if (marketCalendar.isMarketClosed(LocalDate.now(clock))) return;
        collectIfNeeded("CRON");
    }

    @Scheduled(scheduler = "batchScheduler", initialDelay = BOOT_CATCH_UP_MINUTES, timeUnit = TimeUnit.MINUTES)
    public void collectDividendsOnBoot() {
        collectIfNeeded("BOOT");
    }

    /** 그 기준일 치를 아직 받지 못했을 때만 받는다. 예외는 삼키고 배치 기록에 '실패'로 남긴다 — 값이 없으면 카드에 줄이 없을 뿐이다. */
    Outcome collectIfNeeded(String trigger) {
        if (!running.compareAndSet(false, true)) return Outcome.SKIPPED;
        try {
            LocalDate basis = SignalD3EvaluationService.lastFinalTradingDay(LocalDateTime.now(clock), marketCalendar);
            Snapshot before = current();
            return collect(basis, before == null ? Snapshot.EMPTY : before, trigger);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("[저평가 배당] 중단됨 — 직전 값을 그대로 둔다");
            ScheduledJobRun.markFailed("저평가 배당수익률 — 도중에 중단됐다");
            return Outcome.FAILED;
        } catch (Exception e) {
            log.error("[저평가 배당] 수집 실패({}): {}", trigger, e.getMessage(), e);
            ScheduledJobRun.markFailed("저평가 배당수익률", e);
            return Outcome.FAILED;
        } finally {
            running.set(false);
        }
    }

    private Outcome collect(LocalDate basis, Snapshot before, String trigger) throws InterruptedException {
        boolean yieldsDone = since(before.basisDate(), basis);
        boolean scheduleDone = since(before.scheduleOn(), basis);
        if (yieldsDone && scheduleDone) return Outcome.ALREADY_DONE;
        List<String> codes = valueTradedValueService.supplyDisplayCodes();
        if (codes.isEmpty()) {
            log.warn("[저평가 배당] 목록이 비어 받지 않았다({}) — 직전 값을 그대로 둔다", trigger);
            return Outcome.SKIPPED;
        }
        // null = 새로 받은 것이 없다(이미 받았거나 막혔다) — 그쪽은 직전 값을 그대로 두고, 다른 쪽은 받는다
        Map<String, BigDecimal> yields = yieldsDone ? null : collectYields(codes, basis, before, trigger);
        Map<String, List<DividendSchedule.Event>> schedule = scheduleDone ? null : collectSchedule(codes, before, trigger);
        if (yields == null && schedule == null) return Outcome.FAILED;
        Snapshot now = new Snapshot(yields == null ? before.basisDate() : basis, yields == null ? before.yieldPct() : yields,
                schedule == null ? before.scheduleOn() : basis, schedule == null ? before.schedule() : schedule);
        snapshot = now;
        redisCacheService.put(CACHE, CACHE_KEY, now, Duration.ofDays(KEEP_DAYS));
        return Outcome.MEASURED;
    }

    /** 배당수익률 — 연속으로 막히면 null(직전 값을 그대로 둔다). */
    private Map<String, BigDecimal> collectYields(List<String> codes, LocalDate basis, Snapshot before, String trigger) throws InterruptedException {
        Map<String, BigDecimal> yields = new HashMap<>();
        int asked = 0, failed = 0, consecutive = 0;
        for (String code : codes) {
            if (asked++ > 0 && pauseMillis > 0) Thread.sleep(pauseMillis);
            NaverConsensusService.Snapshot got = naverConsensusService.fetch(code);
            if (got == null) {
                failed++;
                // 이번에 못 받은 종목은 직전 값을 잇는다 — 배당은 하루 사이에 바뀌는 값이 아니다
                BigDecimal kept = before.yieldPct().get(code);
                if (kept != null) yields.put(code, kept);
                if (++consecutive >= ABORT_AFTER_CONSECUTIVE_FAILURES) {
                    log.warn("[저평가 배당] 연속 {}건을 받지 못해 멈췄다({}) — 직전 값{}을 그대로 둔다", consecutive, trigger,
                            before.basisDate() == null ? "(없음)" : "(" + before.basisDate() + " 기준)");
                    ScheduledJobRun.markFailed("저평가 배당수익률 — 연속 " + consecutive + "건을 받지 못했다");
                    return null;
                }
                continue;
            }
            consecutive = 0;
            if (got.dividendYield() != null) yields.put(code, got.dividendYield());
        }
        log.info("[저평가 배당] {} 종가 기준 {}종목 중 {}종목의 배당수익률({}) · 못 받음 {}", basis, codes.size(), yields.size(), trigger, failed);
        return yields;
    }

    /** 앞으로의 배당 일정 — 못 받은 종목은 직전 일정을 잇고, 연속으로 막히면 null(직전 일정을 그대로 둔다). */
    private Map<String, List<DividendSchedule.Event>> collectSchedule(List<String> codes, Snapshot before, String trigger) throws InterruptedException {
        LocalDate today = LocalDate.now(clock);
        Map<String, List<DividendSchedule.Event>> ahead = new HashMap<>();
        List<String> samples = new ArrayList<>();
        int asked = 0, paid = 0, failed = 0, consecutive = 0;
        for (String code : codes) {
            if (asked++ > 0 && pauseMillis > 0) Thread.sleep(pauseMillis);
            List<DividendSchedule.Event> events = dividendScheduleService.fetch(code);
            if (events == null) {
                failed++;
                if (++consecutive >= ABORT_AFTER_CONSECUTIVE_FAILURES) {
                    log.warn("[저평가 배당] 배당 일정을 연속 {}건 받지 못해 멈췄다({}) — 직전 일정을 그대로 둔다", consecutive, trigger);
                    ScheduledJobRun.markFailed("배당 일정 — 연속 " + consecutive + "건을 받지 못했다");
                    return null;
                }
                events = before.schedule().getOrDefault(code, List.of());
            } else {
                consecutive = 0;
                if (!events.isEmpty()) {
                    paid++;
                    DividendSchedule.Event last = events.get(events.size() - 1);
                    if (samples.size() < 3) samples.add(code + " " + last.recordDate() + " " + last.cashPerShare().toPlainString() + "원");
                }
            }
            List<DividendSchedule.Event> future = events.stream().filter(e -> !e.recordDate().isBefore(today)).toList();
            if (!future.isEmpty()) ahead.put(code, future);
        }
        // 읽힌 종목 수는 배당수익률 종목 수의 절반쯤이 정상이다(12/30 운영 첫 회차 62종목 중 27) — 작년 12/31 이 기준일이던 회사는
        // 지난 300일 창 밖이다. 0 이면 응답 칸의 뜻이 바뀐 것이다
        log.info("[저평가 배당] 배당 일정 {}종목({}) — 배당이 읽힌 종목 {}{} · 앞으로의 기준일이 정해진 종목 {} · 못 받음 {}",
                asked, trigger, paid, samples.isEmpty() ? "" : "(예: " + String.join(", ", samples) + ")", ahead.size(), failed);
        return ahead;
    }
}
