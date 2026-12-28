package com.myplatform.backend.service;

import com.myplatform.backend.aspect.ScheduledJobRun;
import com.myplatform.backend.entity.StockPriceHistory;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 💎저평가 목록 종목이 하루에 얼마나 거래되는지(2026-12-28) — 최근 20거래일 평균 거래대금(억 원).
 *
 * <p><b>왜</b>: 저평가 순위는 재무만 보고 거래를 보지 않아, 12/24 순위 상위 150종목 가운데 하루 평균 5억 원 이상 거래되는 종목은 19개뿐이고
 * 첫 종목이 16위였다 — 상위 10 이 전부 화면 가격으로 사고팔기 어려운 종목인데(대산F&B 하루 0.33억) 카드는 그 말을 하지 않았다. '오늘' 탭 매수
 * 후보에는 같은 하한이 이미 있다({@link LiquidityFloor}).
 *
 * <p><b>표시·보기 전용</b>: 저평가 점수·순서, 종합추천·봇·시그널에는 들어가지 않는다. 카드에 값을 적고, 화면이 고르면 하한 이상으로 <b>확인된</b>
 * 종목만 남긴다({@link RecommendationService#getValueTop10View}). 정의는 {@link LiquidityFloor#avgTradedValueEok} 하나다.
 *
 * <p><b>어떻게</b>: 저장된 봉({@code stock_price_history})은 추천 후보 풀에만 있어 이 종목들엔 거의 없다. 매일 아침 재무 수집 뒤(08:52:40) 순위 위에서부터
 * KIS 일봉을 받아 재고, 보기(전체·3천억·1조)마다 하한을 넘는 종목 {@value #WANTED_PER_VIEW}개를 찾으면 멈춘다(하루 190번 안팎).
 * <b>받은 봉은 저장하지 않는다</b> — 그 표는 추천 기술 점수·낙폭과대·거래정지 감지의 입력이다(주도주 목록과 같은 규칙). 결과는 메모리에 두고
 * 재시작을 넘기려고 Redis 에 사본을 남긴다. 종목별 평균만 날마다 표에 남겨({@link ValueTradedHistory}) 지난 목록의 성적을 잴 때 쓴다.
 */
@Service
@Slf4j
public class ValueTradedValueService implements SupplyDisplaySource {

    /** KIS 호출 간격(ms) — 주도주 목록·일봉 보정과 같은 예산. */
    static final long RATE_LIMIT_MS = 450L;
    /** 일봉을 받는 달력일 창 — 20거래일에 설·추석 연휴 여유. */
    static final int BAR_WINDOW_CALENDAR_DAYS = 45;
    /** 보기마다 하한을 넘는 종목을 이만큼 찾을 때까지 순위를 내려간다 — 화면은 10줄, 나머지는 하루 사이 순위 변동·위험 공시 감점 여유. */
    static final int WANTED_PER_VIEW = 20;
    /** 그만큼 못 찾아도 멈추는 깊이 — 순위가 이보다 아래면 '싸다'고 하기 어렵다. */
    static final int MAX_DEPTH = 250;
    /** 연속으로 이만큼 못 받으면 멈춘다(KIS 장애) — 직전 값을 그대로 둔다. */
    static final int ABORT_AFTER_CONSECUTIVE_FAILURES = 10;
    /** 20일 평균은 하루하루 거의 달라지지 않는다 — 못 재는 날이 이어져도 이 날수까지는 직전 값을 쓴다. */
    static final int KEEP_DAYS = 14;

    static final String CACHE = "valueTradedValue";
    static final String CACHE_KEY = "latest";
    private static final Duration CACHE_TTL = Duration.ofDays(KEEP_DAYS);
    /** 부팅 뒤 이만큼 지나 한 번 — 거래정지 게이트·종목 마스터가 찬 뒤. 그 기준일을 이미 쟀으면 아무것도 부르지 않는다. */
    static final long BOOT_CATCH_UP_MINUTES = 6;

    private final KoreaInvestmentService koreaInvestmentService;
    private final RedisCacheService redisCacheService;
    private final LiquidityFloorService liquidityFloorService;
    private final MarketCalendarService marketCalendar;
    /** 순환 참조라 필요할 때 꺼낸다 — 추천 서비스가 이 값을 카드에 붙이고, 이 서비스는 그 순위대로 잰다. */
    private final ObjectProvider<RecommendationService> recommendationProvider;
    private final ValueTradedHistory history;
    private final Clock clock;

    /** 호출 사이 쉬는 시간(ms). 테스트는 0. */
    long pauseMillis = RATE_LIMIT_MS;

    private volatile Snapshot snapshot;
    private final AtomicBoolean restoreTried = new AtomicBoolean(false);
    private final AtomicBoolean running = new AtomicBoolean(false);

    /**
     * 한 번 잰 결과.
     *
     * @param basisDate     평균의 마지막 날(값이 굳은 마지막 거래일)
     * @param complete      보기마다 끝까지 쟀는가 — false 면 다음 회차가 다시 잰다
     * @param avgEok        종목별 20거래일 평균 거래대금(억 원). 값이 null 이면 봉이 모자라 모른다
     * @param depthByMinCap 보기(시가총액 하한)마다 순위 몇 위까지 쟀는가
     */
    public record Snapshot(LocalDate basisDate, boolean complete, Map<String, BigDecimal> avgEok, Map<Integer, Integer> depthByMinCap) {}

    /** 화면에 말할 것 — 언제 기준으로, 순위 몇 위까지 쟀는가. */
    public record Coverage(LocalDate basisDate, int depth) {}

    enum Outcome { MEASURED, ALREADY_DONE, SKIPPED, FAILED }

    @Autowired
    public ValueTradedValueService(KoreaInvestmentService koreaInvestmentService, RedisCacheService redisCacheService,
                                   LiquidityFloorService liquidityFloorService, MarketCalendarService marketCalendar,
                                   ObjectProvider<RecommendationService> recommendationProvider, ValueTradedHistory history,
                                   Clock clock) {
        this.koreaInvestmentService = koreaInvestmentService;
        this.redisCacheService = redisCacheService;
        this.liquidityFloorService = liquidityFloorService;
        this.marketCalendar = marketCalendar;
        this.recommendationProvider = recommendationProvider;
        this.history = history;
        this.clock = clock;
    }

    // ==================== 읽기 ====================

    /** 20거래일 평균 거래대금(억 원, 소수 둘째 자리). 재지 않았거나 봉이 모자라면 null(0 아님). */
    public BigDecimal avgEok(String stockCode) {
        Snapshot s = current();
        return s == null || stockCode == null ? null : LiquidityFloor.displayEok(s.avgEok().get(stockCode));
    }

    /** 하한 이상으로 <b>확인된</b> 종목인가 — 모르면 false. 하한이 꺼져 있으면 전부 true. */
    public boolean isTradable(String stockCode) {
        Double floor = liquidityFloorService.floorOrNull();
        if (floor == null) return true;
        Snapshot s = current();
        return s != null && stockCode != null
                && LiquidityFloor.judge(s.avgEok().get(stockCode), floor) == LiquidityFloor.Verdict.PASS;
    }

    /** 그 보기를 언제 기준으로 몇 위까지 쟀는가. 아직 재지 못했으면 null. */
    public Coverage coverage(int minCapEok) {
        Snapshot s = current();
        return s == null ? null : new Coverage(s.basisDate(), s.depthByMinCap().getOrDefault(minCapEok, 0));
    }

    /**
     * 텔레그램이 소개하는 종목에 붙일 거래 한 줄(2026-12-28, §4b.9) — 하한보다 적게 거래되면 그 금액, 하한 이상이거나 하한이 꺼져 있으면 null.
     *
     * <p><b>왜</b>: 12/28 아침 알림의 일곱 종목 가운데 셋(아이스크림미디어 3.1억·동방선기 2.0억·큐브엔터 1.8억)이 하루 5억 원도 거래되지 않는데
     * 문구는 그 말을 하지 않았다 — 저평가 카드와 '오늘' 탭 매수 후보엔 이미 있다. 잰 값이 있으면 그것을, 없으면 KIS 일봉을 한 번 받아
     * 잰다(저장하지 않는다). 재지 못하면 '확인하지 못했습니다' — 말이 없으면 잘 거래되는 종목으로 읽힌다(§4c). 예외를 던지지 않는다.
     */
    public String tradingNote(String stockCode) {
        Double floor = liquidityFloorService.floorOrNull();
        if (floor == null) return null;
        BigDecimal avg = avgEokNow(stockCode);
        return switch (LiquidityFloor.judge(avg, floor)) {
            case PASS -> null;
            case BELOW -> "거래 적음 — 하루 평균 " + amountText(avg) + "(최근 20거래일)";
            case UNKNOWN -> "하루 거래대금을 확인하지 못했습니다";
        };
    }

    private BigDecimal avgEokNow(String stockCode) {
        try {
            Snapshot s = current();
            BigDecimal known = s == null ? null : s.avgEok().get(stockCode);
            if (known != null) return known;
            LocalDate basis = SignalD3EvaluationService.lastDayAfterOvernight(LocalDateTime.now(clock), marketCalendar);
            List<KoreaInvestmentService.OhlcvData> bars = fetchBars(stockCode, basis);
            if (pauseMillis > 0) Thread.sleep(pauseMillis);   // 여러 종목을 잇달아 묻는다 — KIS 초당 건수
            return bars.isEmpty() ? null : average(bars, basis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            log.warn("[저평가 거래대금] {} 하루 거래대금을 확인하지 못했다: {}", stockCode, e.getMessage());
            return null;
        }
    }

    /** '3,300만 원'·'4.96억 원'·'12.3억 원' — 화면({@code marketDataLabels.tradedEokText})과 같은 자릿수. 순수(테스트 대상). */
    static String amountText(BigDecimal eok) {
        if (eok.compareTo(BigDecimal.ONE) < 0) {
            return String.format("%,d만 원", eok.movePointRight(4).setScale(0, RoundingMode.HALF_UP).longValue());
        }
        return eok.setScale(eok.compareTo(BigDecimal.TEN) < 0 ? 2 : 1, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString() + "억 원";
    }

    @Override
    public String supplySourceName() {
        return "저평가";
    }

    /** 보기(시가총액 하한)마다 위에서 {@link #WANTED_PER_VIEW}종목 + '거래되는 종목만' 골랐을 때의 위에서 같은 수(2026-12-28). */
    @Override
    public List<String> supplyDisplayCodes() {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        for (List<String> ranking : recommendationProvider.getObject().valueRankings().values()) {
            ranking.stream().limit(WANTED_PER_VIEW).forEach(out::add);
            ranking.stream().filter(this::isTradable).limit(WANTED_PER_VIEW).forEach(out::add);
        }
        return List.copyOf(out);
    }

    private Snapshot current() {
        Snapshot s = snapshot;
        if (s == null && restoreTried.compareAndSet(false, true)) {
            Snapshot stored = redisCacheService.get(CACHE, CACHE_KEY, Snapshot.class);
            if (stored != null && stored.basisDate() != null && stored.avgEok() != null && stored.depthByMinCap() != null) {
                snapshot = s = stored;
                log.info("[저평가 거래대금] Redis 에서 되읽음 — {} 기준 {}종목", s.basisDate(), s.avgEok().size());
            }
        }
        if (s == null || s.basisDate().isBefore(LocalDate.now(clock).minusDays(KEEP_DAYS))) return null;
        return s;
    }

    // ==================== 재기 ====================

    /** 평일 08:52:40 — 08:30 재무 수집이 끝난 뒤, 09:00 개장 전. 초 필드는 :00 을 피한다(§4b). */
    @Scheduled(scheduler = "batchScheduler", cron = "40 52 8 * * MON-FRI", zone = "Asia/Seoul")
    public void measureTradedValueDaily() {
        if (marketCalendar.isMarketClosed(LocalDate.now(clock))) return;
        measureIfNeeded("CRON");
    }

    @Scheduled(scheduler = "batchScheduler", initialDelay = BOOT_CATCH_UP_MINUTES, timeUnit = TimeUnit.MINUTES)
    public void measureTradedValueOnBoot() {
        measureIfNeeded("BOOT");
    }

    /** 그 기준일을 아직 재지 못했을 때만 잰다. 예외는 삼키고 배치 기록에 '실패'로 남긴다 — 값이 없으면 화면은 '모름'이다. */
    Outcome measureIfNeeded(String trigger) {
        if (!running.compareAndSet(false, true)) return Outcome.SKIPPED;
        try {
            LocalDate basis = SignalD3EvaluationService.lastDayAfterOvernight(LocalDateTime.now(clock), marketCalendar);
            Snapshot before = current();
            if (before != null && before.complete() && !before.basisDate().isBefore(basis)) return Outcome.ALREADY_DONE;
            return measure(basis, before, trigger);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("[저평가 거래대금] 중단됨 — 직전 값을 그대로 둔다");
            ScheduledJobRun.markFailed("저평가 거래대금 — 도중에 중단됐다");
            return Outcome.FAILED;
        } catch (Exception e) {
            log.error("[저평가 거래대금] 측정 실패({}): {}", trigger, e.getMessage(), e);
            ScheduledJobRun.markFailed("저평가 거래대금 측정", e);
            return Outcome.FAILED;
        } finally {
            running.set(false);
        }
    }

    private Outcome measure(LocalDate basis, Snapshot before, String trigger) throws InterruptedException {
        long t0 = System.currentTimeMillis();
        Map<Integer, List<String>> rankings = recommendationProvider.getObject().valueRankings();
        Double floor = liquidityFloorService.floorOrNull();
        Map<String, BigDecimal> measured = new HashMap<>();
        Map<Integer, Integer> depth = new LinkedHashMap<>();
        int calls = 0, failed = 0, consecutiveFailures = 0;
        boolean aborted = false;
        for (Map.Entry<Integer, List<String>> view : rankings.entrySet()) {
            int found = 0, i = 0;
            List<String> codes = view.getValue();
            while (!aborted && i < Math.min(MAX_DEPTH, codes.size()) && found < WANTED_PER_VIEW) {
                String code = codes.get(i++);
                if (!measured.containsKey(code)) {
                    if (calls++ > 0 && pauseMillis > 0) Thread.sleep(pauseMillis);
                    List<KoreaInvestmentService.OhlcvData> bars = fetchBars(code, basis);
                    if (bars.isEmpty()) {
                        failed++;
                        aborted = ++consecutiveFailures >= ABORT_AFTER_CONSECUTIVE_FAILURES;
                        continue;
                    }
                    consecutiveFailures = 0;
                    measured.put(code, average(bars, basis));
                }
                // 하한이 꺼져 있으면 '넘는 종목'이 없다 — 화면에 보일 만큼만 잰다
                if (floor == null || LiquidityFloor.judge(measured.get(code), floor) == LiquidityFloor.Verdict.PASS) found++;
            }
            depth.put(view.getKey(), i);
        }
        if (aborted || measured.isEmpty()) {
            // 직전 값을 지우지 않는다 — 20일 평균이라 하루 이틀 지난 값도 쓸모가 있고, 없으면 화면이 '모름'이라 말한다
            log.warn("[저평가 거래대금] {} 기준 측정을 마치지 못했다({}) — 호출 {} · 실패 {}{}. 직전 값{}을 그대로 둔다",
                    basis, trigger, calls, failed, aborted ? "(연속 " + consecutiveFailures + "건이라 멈춤)" : "",
                    before == null ? "(없음)" : "(" + before.basisDate() + " 기준)");
            ScheduledJobRun.markFailed("저평가 거래대금 — 일봉을 받지 못했다(호출 " + calls + " · 실패 " + failed + ")");
            return Outcome.FAILED;
        }
        Snapshot now = new Snapshot(basis, true, measured, depth);
        snapshot = now;
        redisCacheService.put(CACHE, CACHE_KEY, now, CACHE_TTL);
        recordForPerformance(basis, measured);
        long tradable = floor == null ? 0 : measured.values().stream()
                .filter(v -> LiquidityFloor.judge(v, floor) == LiquidityFloor.Verdict.PASS).count();
        log.info("[저평가 거래대금] {} 기준 {}종목 측정({}) — 하루 평균 {}억 이상 {}종목 · 순위 깊이(시총 하한별) {} · 못 받음 {} ({}초)",
                basis, measured.size(), trigger, floor, tradable, depth, failed, (System.currentTimeMillis() - t0) / 1000);
        return Outcome.MEASURED;
    }

    /** 지난 성적을 잴 때 쓸 그날 값(V82). 남기지 못해도 오늘 화면의 값은 그대로다 — 빠진 칸은 성적을 잴 때 다시 채운다. */
    private void recordForPerformance(LocalDate basis, Map<String, BigDecimal> measured) {
        try {
            history.record(basis, measured);
        } catch (Exception e) {
            log.warn("[저평가 거래대금] {} 기준 값을 기록하지 못했다 — 성적을 잴 때 다시 채운다: {}", basis, e.getMessage());
        }
    }

    /** 일봉 조회 — 실패·빈 응답은 빈 목록. 응답은 저장하지 않는다. */
    private List<KoreaInvestmentService.OhlcvData> fetchBars(String code, LocalDate basis) {
        try {
            List<KoreaInvestmentService.OhlcvData> rows = koreaInvestmentService.getDailyOhlcvRange(
                    code, basis.minusDays(BAR_WINDOW_CALENDAR_DAYS), basis);
            return rows == null ? List.of() : rows;
        } catch (Exception e) {
            log.debug("[저평가 거래대금] {} 일봉 조회 실패: {}", code, e.getMessage());
            return List.of();
        }
    }

    /** 평균은 매수 후보의 하한과 같은 정의로 — 기준일 뒤의 봉(값이 아직 굳지 않은 날)은 쓰지 않는다. */
    static BigDecimal average(List<KoreaInvestmentService.OhlcvData> bars, LocalDate basis) {
        List<StockPriceHistory> rows = new ArrayList<>(bars.size());
        for (KoreaInvestmentService.OhlcvData b : bars) {
            if (b == null || b.getTradeDate() == null || b.getTradeDate().isAfter(basis)) continue;
            StockPriceHistory row = new StockPriceHistory();   // 저장하지 않는다 — 평균 정의를 한 곳에서 쓰려는 그릇
            row.setTradeDate(b.getTradeDate());
            row.setClosePrice(b.getClose());
            row.setVolume(b.getVolume());
            rows.add(row);
        }
        return LiquidityFloor.avgTradedValueEok(rows, basis);
    }
}
