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
    private final RedisCacheService redisCacheService;
    private final MarketCalendarService marketCalendar;
    private final Clock clock;

    /** 호출 사이 쉬는 시간(ms). 테스트는 0. */
    long pauseMillis = 300;

    private volatile Snapshot snapshot;
    private final AtomicBoolean restoreTried = new AtomicBoolean(false);
    private final AtomicBoolean running = new AtomicBoolean(false);

    /**
     * 한 번 받아 둔 값.
     *
     * @param basisDate 수익률을 나눈 종가의 날(직전 거래일)
     * @param yieldPct  종목별 배당수익률(%) — 배당이 없거나 모르는 종목은 없다
     */
    public record Snapshot(LocalDate basisDate, Map<String, BigDecimal> yieldPct) {}

    enum Outcome { MEASURED, ALREADY_DONE, SKIPPED, FAILED }

    /** 이 종목들의 배당수익률 — 아직 받지 못했으면 null(배당이 없다는 뜻이 아니다). */
    public Snapshot of(Collection<String> codes) {
        Snapshot s = current();
        if (s == null || codes == null) return null;
        Map<String, BigDecimal> own = new HashMap<>();
        for (String code : codes) {
            BigDecimal v = s.yieldPct().get(code);
            if (v != null) own.put(code, v);
        }
        return new Snapshot(s.basisDate(), own);
    }

    private Snapshot current() {
        Snapshot s = snapshot;
        if (s == null && restoreTried.compareAndSet(false, true)) {
            Snapshot stored = redisCacheService.get(CACHE, CACHE_KEY, Snapshot.class);
            if (stored != null && stored.basisDate() != null && stored.yieldPct() != null) {
                snapshot = s = stored;
                log.info("[저평가 배당] Redis 에서 되읽음 — {} 종가 기준 {}종목", s.basisDate(), s.yieldPct().size());
            }
        }
        if (s == null || s.basisDate().isBefore(LocalDate.now(clock).minusDays(KEEP_DAYS))) return null;
        return s;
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
            if (before != null && !before.basisDate().isBefore(basis)) return Outcome.ALREADY_DONE;
            return collect(basis, before, trigger);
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
        List<String> codes = valueTradedValueService.supplyDisplayCodes();
        if (codes.isEmpty()) {
            log.warn("[저평가 배당] 목록이 비어 받지 않았다({}) — 직전 값을 그대로 둔다", trigger);
            return Outcome.SKIPPED;
        }
        Map<String, BigDecimal> yields = new HashMap<>();
        int asked = 0, failed = 0, consecutive = 0;
        for (String code : codes) {
            if (asked++ > 0 && pauseMillis > 0) Thread.sleep(pauseMillis);
            NaverConsensusService.Snapshot got = naverConsensusService.fetch(code);
            if (got == null) {
                failed++;
                // 이번에 못 받은 종목은 직전 값을 잇는다 — 배당은 하루 사이에 바뀌는 값이 아니다
                BigDecimal kept = before == null ? null : before.yieldPct().get(code);
                if (kept != null) yields.put(code, kept);
                if (++consecutive >= ABORT_AFTER_CONSECUTIVE_FAILURES) {
                    log.warn("[저평가 배당] 연속 {}건을 받지 못해 멈췄다({}) — 직전 값{}을 그대로 둔다", consecutive, trigger,
                            before == null ? "(없음)" : "(" + before.basisDate() + " 기준)");
                    ScheduledJobRun.markFailed("저평가 배당수익률 — 연속 " + consecutive + "건을 받지 못했다");
                    return Outcome.FAILED;
                }
                continue;
            }
            consecutive = 0;
            if (got.dividendYield() != null) yields.put(code, got.dividendYield());
        }
        Snapshot now = new Snapshot(basis, yields);
        snapshot = now;
        redisCacheService.put(CACHE, CACHE_KEY, now, Duration.ofDays(KEEP_DAYS));
        log.info("[저평가 배당] {} 종가 기준 {}종목 중 {}종목의 배당수익률({}) · 못 받음 {}", basis, codes.size(), yields.size(), trigger, failed);
        return Outcome.MEASURED;
    }
}
