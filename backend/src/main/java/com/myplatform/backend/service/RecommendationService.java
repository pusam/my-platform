package com.myplatform.backend.service;

import com.myplatform.backend.aspect.ScheduledJobRun;
import com.myplatform.backend.dto.*;
import com.myplatform.backend.entity.RecommendationSnapshot;
import com.myplatform.backend.entity.StockFinancialData;
import com.myplatform.backend.entity.StockPriceHistory;
import com.myplatform.backend.entity.User;
import com.myplatform.backend.repository.RecommendationSnapshotRepository;
import com.myplatform.backend.repository.StockFinancialDataRepository;
import com.myplatform.backend.repository.StockPriceHistoryRepository;
import com.myplatform.backend.repository.UserRepository;
import lombok.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 종합 추천 TOP 10 — v7
 *
 * v7 핵심 수정:
 * - AI전략 카테고리를 totalScore 산식에서 제외 (5카테고리: 실적·수급·기술·섹터·가치)
 *   * AI전략은 후보 발굴/태그 용도로만 유지하여 추천 다양성은 보존
 * - TOP 5 → TOP 10 — 사용자 선택지 확대
 * - normalizeScore cap 테이블을 5카테고리 기준으로 재조정
 *
 * v6 (이전):
 * - 섹터 점수를 AI 스냅샷에서 분리 (수급 종목에게도 시장분위기 점수 부여)
 * - validCount=2 cap 80점으로 상향 (실적+기술만으로도 유의미)
 * - 디버그 로그 info→debug 레벨 조정
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class RecommendationService {

    private final AiStrategySnapshotService aiStrategyService;
    private final InvestorTradeService investorTradeService;
    private final PreemptiveRadarService radarService;
    private final EarningSurpriseService earningSurpriseService;
    private final QuantScreenerService quantScreenerService;
    private final TechnicalIndicatorService technicalIndicatorService;
    private final SectorTradingService sectorTradingService;
    private final StockAnalysisService stockAnalysisService;
    private final StockPriceService stockPriceService;
    private final RedisCacheService redisCacheService;
    private final StockPriceHistoryRepository priceHistoryRepository;
    private final RecommendationSnapshotRepository snapshotRepository;
    private final StockFinancialDataRepository financialDataRepository;
    private final RiskManagementService riskManagementService;
    private final StockStatusService stockStatusService;
    // 표시용 종목명 보강 — stock_financial_data.stock_name 의 70%(2026-09-21 실측 1,869/2,660)가
    // 이름 대신 코드다. 마스터에는 전 종목 정상 이름이 있어 읽는 쪽에서 메운다.
    private final com.myplatform.backend.repository.StockMasterRepository stockMasterRepository;
    private final TelegramNotificationService telegramService;
    private final NotificationService notificationService;
    private final UserRepository userRepository;
    private final MarketCalendarService marketCalendar;
    // 거래대금 하한 재판정(2026-11-11) — DB 에서 되살린 목록에도 하한을 다시 건다.
    private final LiquidityFloorService liquidityFloorService;
    // 저평가 목록 종목의 하루 평균 거래대금(2026-12-28) — 카드 표시와 '거래되는 종목만' 보기 전용. 점수·종합추천은 읽지 않는다.
    private final ValueTradedValueService valueTradedValueService;
    private final StoredPriceMoveService storedPriceMoveService;
    // 시그널 적중률 추적 — phase 12 통합. ObjectProvider 로 안전 주입 (순환/누락 방어).
    private final org.springframework.beans.factory.ObjectProvider<SignalOutcomeService> signalOutcomeProvider;
    // 크론 dead-man switch — 08:00 발굴 리셋 성공 심박 기록(best-effort). null-safe(단위테스트 미주입 보존).
    private final org.springframework.beans.factory.ObjectProvider<BatchHeartbeatService> heartbeatProvider;

    private static final int STRONG_BUY_THRESHOLD = 75;
    // phase 34 — STRONG_BUY 종목 중 가치 점수 ≥ STRONG_VALUE_THRESHOLD 이면 정규화 점수 +
    // STRONG_VALUE_BONUS. v7 분리 철학은 유지(가치를 산식에 일반 포함 X) 하면서 "강한 모멘텀
    // + 강한 가치" 의 희소한 교집합만 추가 가산해 우대.
    private static final int STRONG_VALUE_THRESHOLD = 12;
    private static final int STRONG_VALUE_BONUS = 2;

    // ── A안(P1-6, 2026-07-06) — 수급(supplyDemand) 카테고리 역상관 방어 ──────────────
    // prod signal_outcome(n=88) 실측: 수급 점수 단조 역상관(0-4=67% → 15+=35%, 평균수익 7.61→0.38).
    // 가중치 전면 재설계는 표본 작아 보류(P1-6/§4b) → 최소·가역 방어: composite 총점 산식에서만 수급을 캡.
    //   · 표시값(dto.supplyDemand)·validCount·정규화 분모·임계(75/55) 불변 — raw 합산 기여 상한만. 분모는 2026-11-10 부터 실제 만점
    //     RAW_SCORE_MAX(20 + 10 + 20 + 섹터 최대 8 = 58, 사용자 결정 '만점 58로 환산')로 고정 — 이 flag 를 꺼도 분모는 그대로다.
    //     예전 고정 분모 80 은 이 캡과 10/6 테마 가산 제거로 최고 72점(강력 매수 불가)을 만들었다.
    //   · composite 경로 한정: getNormalizedTotal/toDto/필터만 적용. 5트랙 발굴(수급 등)은 getNormalizedTotal
    //     미사용이라 무영향(의도적 수급 랭킹 보존). 종합판단 보드 수급 표시(≥10 경고)도 category 값 사용이라 무영향.
    //   · 가역 flag: recommendation.supply-demand-cap (기본 10). 20 이상 또는 -1 = 비활성(무캡).
    // SUPPLY_DEMAND_CAP 는 정적 미러 — StockScore(정적 내부클래스)에서 접근. @PostConstruct 로 config 반영.
    @org.springframework.beans.factory.annotation.Value("${recommendation.supply-demand-cap:10}")
    private int supplyDemandCapConfig;
    static volatile int SUPPLY_DEMAND_CAP = 10;

    @jakarta.annotation.PostConstruct
    void initSupplyDemandCap() {
        SUPPLY_DEMAND_CAP = supplyDemandCapConfig;
        boolean active = !(supplyDemandCapConfig < 0 || supplyDemandCapConfig >= 20);
        log.info("[종합추천] 수급 캡(A안, P1-6) = {} → {}", supplyDemandCapConfig,
                active ? "활성(min 적용)" : "비활성(무캡)");
    }

    // ── 거래대금 하한(2026-11-11) — 20거래일 평균 거래대금이 이 값(억 원) 미만이면 매수 후보가 아니다. 0 이하 = 끔.
    // 판정은 LiquidityFloor 단일 출처(대조군 ControlGroupService 와 같이 쓴다). 순위를 자르기 전에 빼고, 판정 불가는 통과시킨다.
    @org.springframework.beans.factory.annotation.Value("${recommendation.min-avg-traded-value-eok:5}")
    double minAvgTradedValueEok = 5;

    /** 마지막 계산의 하한 적용 결과 — floorEok 은 꺼져 있으면 null. */
    public record LiquidityStats(Double floorEok, int candidates, int below, int unknown) {}
    private volatile LiquidityStats lastLiquidityStats = null;
    // cachedTop5 와 짝 — 그 목록을 만든 계산의 결과. DB 스냅샷 복원 목록이면 null(모른다).
    private volatile LiquidityStats cachedLiquidityStats = null;

    private volatile java.time.LocalDate lastAlertDate = null;

    // 가격 도달 알림 — 임계점 (오를 때 / 내릴 때)
    private static final double[] PRICE_UP_THRESHOLDS = {5.0, 10.0};
    private static final double[] PRICE_DOWN_THRESHOLDS = {-3.0, -5.0};
    // 종목별로 오늘 어떤 임계점을 발송했는지 (재발송 방지) — 메모리는 그날의 사본이고, 재시작을 넘기는 기억은 Redis 다(아래).
    private final java.util.concurrent.ConcurrentMap<String, java.util.Set<Double>> priceAlertedToday
            = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile java.time.LocalDate priceAlertedDate = null;
    /**
     * 가격 도달 알림의 '오늘 보낸 임계'를 재시작 너머로 남기는 Redis 캐시(2026-12-22) — 키는 '날짜:종목코드', 값은 보낸 임계 목록.
     * 메모리에만 두었더니 배포로 서버가 다시 뜬 날엔 그날 이미 보낸 알림이 다음 회차에 전부 다시 나갔다(운영 12/21 17:18 재시작 뒤
     * 17:20 다섯 통). 날짜가 키에 들어 있어 다음 날엔 읽히지 않는다.
     */
    static final String PRICE_ALERT_CACHE = "recommendationPriceAlerted";
    private static final java.time.Duration PRICE_ALERT_TTL = java.time.Duration.ofHours(24);

    private volatile List<RecommendationDto> cachedTop5 = null;
    private volatile LocalDateTime cacheTime = null;
    // 종합 판단 보드 union(P2-14 Phase2) — 최근 calculate() scoreMap(seed=AI/실적/수급 종목의 4카테고리)
    // 을 보존해 발굴 union 종목의 4-cat lookup 에 재사용(재점수 없이). calculate() 미실행(장외 DB 경로)이면 stale/null.
    private volatile Map<String, StockScore> cachedScoreMap = null;
    // 마지막 계산의 기술 채점에서 봉 노후로 건너뛴 후보 수 — 빈 결과를 '관망'으로 발행할지·09:00 알림을 낼지 판단에 쓴다(2026-10-19)
    private volatile int lastTechnicalStale = 0;
    // 비동기 일봉 수집에 예약된 종목 — 수집이 끝나기 전 다음 계산이 같은 종목을 또 예약하지 않게(2026-10-19).
    // StockAnalysisService 의 중복 방지는 '지금 받는 중인 한 종목'만 막아, 수집 스레드 둘이 같은 목록을 돌면 대부분을 두 번 받았다.
    private final java.util.Set<String> priceHistoryCollecting = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** 수집 뒤에도 최신 봉이 안 생긴 종목 목록(날짜 포함) — 같은 날 같은 목록이면 경고를 다시 내지 않는다(2026-11-03). */
    private final java.util.concurrent.atomic.AtomicReference<String> lastStaleCollectKey =
            new java.util.concurrent.atomic.AtomicReference<>("");
    private static final long CACHE_MINUTES = 30;
    private static final int NA = -1;

    // 저평가 TOP 10 별도 캐시 — 가치 점수는 분기 단위로 거의 안 변하므로 30분 캐시 충분.
    private volatile List<RecommendationDto> cachedValueTop10 = null;
    private volatile LocalDateTime valueCacheTime = null;
    /** 저평가 목록의 시가총액 하한 선택지(억 원) — 0 = 전체(종전 목록). 화면 보기 전용(2026-11-19). */
    public static final List<Integer> VALUE_MIN_CAP_CHOICES_EOK = List.of(0, 3000, 10000);
    /** 대상을 줄인 저평가 목록의 캐시 — 보기(하한 · 거래되는 종목만)별로 따로. 전체(0, 거래 무관)는 위 cachedValueTop10 그대로. */
    private final Map<ValueView, ValueSizedCache> valueSizedCache = new java.util.concurrent.ConcurrentHashMap<>();

    private record ValueView(int minCapEok, boolean tradableOnly) {}
    /** @param tradedBasis 거래되는 종목만 고른 목록이면 그때 쓴 거래대금의 기준일 — 새로 재면 캐시를 버린다 */
    private record ValueSizedCache(List<RecommendationDto> items, LocalDateTime at, java.time.LocalDate tradedBasis) {}
    private volatile List<RecommendationDto> cachedGrowthTop10 = null;
    private volatile LocalDateTime growthCacheTime = null;
    private volatile List<RecommendationDto> cachedOversoldTop10 = null;
    private volatile LocalDateTime oversoldCacheTime = null;
    private volatile List<RecommendationDto> cachedEarningsTop10 = null;
    private volatile LocalDateTime earningsCacheTime = null;
    private volatile List<RecommendationDto> cachedSmartMoneyTop10 = null;
    private volatile LocalDateTime smartMoneyCacheTime = null;

    // 계산 단일 비행 — 백그라운드(getTop5 stale)와 09:00 크론(detectAndAlertNewStrongBuys)이 같은 실행을
    // 공유한다. 이전 AtomicBoolean 가드는 백그라운드끼리만 막아 크론이 우회했고, 09:00 에 둘이 나란히 돌아
    // 가격히스토리 수집기가 두 번 예약됐다(2026-09-03 실측: 652종목 KIS 2회, 1,310건/8분).
    private final com.myplatform.backend.util.SingleFlight<List<RecommendationDto>> calcFlight
            = new com.myplatform.backend.util.SingleFlight<>();

    /** 크론이 진행 중 계산을 기다리는 상한 — calculate() 자체는 보통 수 초(수집기는 비동기라 미포함). */
    static final java.time.Duration CALC_JOIN_TIMEOUT = java.time.Duration.ofMinutes(5);

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("MM/dd HH:mm");

    // phase 34 — 시장 국면 enum. scoreSectorMomentum 의 전체 섹터 평균 등락률로 판정.
    // 가중치 multiplier 표는 applyMarketRegimeWeighting 참고.
    // UNKNOWN(2026-07-28): 섹터 로테이션 조회 실패/빈 캐시 시 "횡보장으로 측정됨"(SIDEWAYS, 섹터 ×0.90)
    // 으로 위장되던 것을 분리 — UNKNOWN 은 가중 미적용(전부 ×1.0), 신규진입 임계는 보수(15%) 유지(§4c).
    enum MarketRegime { BULL, BEAR, SIDEWAYS, UNKNOWN } // package-private: P1-5 regime 가중 테스트

    // phase 35 — hysteresis. 직전 calculate() 사이클의 regime 기억.
    // dead band 0.5 적용으로 임계 근처 흔들림(예: avg=-1.1 한 번 찍었다고 BULL→BEAR 즉시 전환)
    // 방지. 강한 시장 반전(avg±1.0 통과 + dead band 도 통과)은 한 번에 전환 가능.
    // 2026-12-23(사용자 결정, §4.16): 이 기억은 '같은 날' 안에서만 쓴다 — 판정 입력이 그날의 등락률(전일 종가 대비)이라
    // 어제의 판정을 오늘의 흔들림 방지에 쓰면 다른 날의 값을 견주게 된다(12/21 +1.72% 강세 → 12/22 종일 ±0.3% 인데 강세로 채점).
    // 날이 바뀌면 기억 없이 새로 판정하고, 같은 날 재시작은 Redis 에 남긴 그날 판정을 되읽어 잇는다(regimeMemoryOf).
    // 날을 넘겨 잇게(예: 날짜 없는 키로 저장) 되돌리지 말 것.
    private volatile MarketRegime lastRegime = MarketRegime.SIDEWAYS;
    /** lastRegime 이 속한 날 — 오늘이 아니면 그 기억은 쓰지 않는다(null = 이 프로세스가 아직 판정하지 않았다). */
    private volatile java.time.LocalDate lastRegimeDay = null;
    /** 국면 기억의 Redis 캐시 이름 — 키는 날짜('2026-12-23'), 값은 그날 마지막 판정. 재시작을 넘기는 용도뿐이다. */
    static final String REGIME_CACHE = "recommendationRegime";
    private static final java.time.Duration REGIME_TTL = java.time.Duration.ofHours(24);

    // ==================== Public API ====================

    public Top5Response getTop5() {
        LocalDateTime now = LocalDateTime.now();
        boolean trading = isTradingHours(now);

        // 1) in-memory 캐시 hit → 즉시
        if (cachedTop5 != null && cacheTime != null
                && cacheTime.isAfter(now.minusMinutes(CACHE_MINUTES))) {
            return buildResponse(cachedTop5, cacheTime.format(TIME_FMT) + " 기준", trading, cachedLiquidityStats);
        }

        // 2) 캐시 콜드 — DB 스냅샷 즉시 반환 (장중·장외 모두).
        //    장중이면 백그라운드에서 fresh calculate 트리거 → 다음 호출은 새 캐시 hit.
        //    [기존 로직 문제] 장중 + 캐시 콜드 시 calculate() 동기 실행이 30초+ 걸려
        //    프론트 axios(timeout=30s) 가 끊고 cachedTop5 저장 전이라 매 호출이 다시 calculate
        //    → 영원히 빈 응답 루프. 그래서 axios 가 항상 timeout(nginx 499).
        List<RecommendationDto> fromDb = loadFromDb();
        if (!fromDb.isEmpty()) {
            if (trading) triggerBackgroundCalculate();
            return buildResponse(fromDb, getSnapshotTimeLabel(), false, null);
        }

        // 3) DB 도 비어있으면(콜드 스타트) 동기 calculate — 어쩔 수 없이 대기
        if (trading) {
            try {
                List<RecommendationDto> result = calculate();
                if (!result.isEmpty() || shouldPublishEmptyResult(
                        cachedScoreMap != null ? cachedScoreMap.size() : 0, lastTechnicalStale)) {
                    cachedTop5 = result;
                    cacheTime = now;
                    cachedLiquidityStats = lastLiquidityStats;
                    return buildResponse(result, now.format(TIME_FMT) + " 기준", true, lastLiquidityStats);
                }
            } catch (Exception e) {
                log.error("[종합추천] 실시간 계산 실패: {}", e.getMessage());
                ScheduledJobRun.markFailed("종합추천 계산", e);
            }
        }

        return Top5Response.unavailable();
    }

    /**
     * 종합 판단 보드 union(P2-14) — 최근 calculate() scoreMap 의 4카테고리 스냅샷(코드→StockScore).
     * seed=AI/실적/수급 종목이라 순수 저평가/성장주는 대부분 미포함(보드에서 "—"로 정직 표시).
     * calculate() 미실행 시 빈 맵. <b>4-cat lookup 전용(산식 무변경, 재점수 없음).</b>
     */
    public Map<String, StockScore> categoryScoreSnapshot() {
        Map<String, StockScore> m = this.cachedScoreMap;
        return m != null ? m : Collections.emptyMap();
    }

    /**
     * 점수표가 있는가 — 서버 재시작 뒤 calculate() 가 한 번도 안 돌았으면 false(2026-10-07).
     * 그때 union 보드의 "—" 는 '순수 발굴주'가 아니라 '아직 모른다'다. 계산했지만 후보가 0 인 빈 표와 구분한다.
     */
    public boolean hasCategoryScoreSnapshot() {
        return this.cachedScoreMap != null;
    }

    /**
     * 마지막 계산이 정상으로 채점됐는가(2026-11-04). 컷 통과 0건이면 스냅샷을 저장하지 않아 날짜가 밀리므로, 스냅샷이
     * 오래됐다는 것만으로는 '입력 노후'와 '관망'을 가를 수 없다 — 관제실이 이 값으로 가른다.
     */
    public boolean lastCalculationScoredNormally() {
        Map<String, StockScore> m = this.cachedScoreMap;
        return m != null && scoredNormally(m.size(), lastTechnicalStale);
    }

    /** 후보가 있고 봉 노후로 기술 미채점인 종목이 절반 미만이다 — 순수 함수. */
    static boolean scoredNormally(int scoredStockCount, int staleTechnicalCount) {
        return scoredStockCount > 0 && !technicalMostlyStale(scoredStockCount, staleTechnicalCount);
    }

    /**
     * 백그라운드에서 fresh 계산 후 cachedTop5 갱신.
     * - AtomicBoolean 으로 중복 호출 차단(N개 동시 요청 들어와도 한 번만 계산)
     * - 결과는 다음 getTop5() 호출에서 캐시 hit
     */
    private void triggerBackgroundCalculate() {
        startOrJoinCalculation();
    }

    /**
     * 계산을 시작하거나 진행 중인 계산에 합류한다. 캐시 발행은 계산 스레드가 한 번만 한다 —
     * 누가 시작했든(백그라운드/크론) 결과와 부수효과가 같다. 결과가 필요한 호출자는 Future 를 기다린다.
     * 크론이 시작한 계산이면 그 안의 실패가 크론의 배치 기록에 남는다({@code carry}).
     */
    java.util.concurrent.CompletableFuture<List<RecommendationDto>> startOrJoinCalculation() {
        return calcFlight.startOrJoin(this::calculateAndPublish, task -> new Thread(ScheduledJobRun.carry(task), "rec-calc").start());
    }

    /** {@code calculate()} + 캐시 발행. 실패는 로그 후 전파 — 합류자가 실패를 '빈 결과'로 읽지 않게(§4c). */
    private List<RecommendationDto> calculateAndPublish() {
        try {
            List<RecommendationDto> result = calculate();
            if (!result.isEmpty()) {
                cachedTop5 = result;
                cacheTime = LocalDateTime.now();
                cachedLiquidityStats = lastLiquidityStats;
                log.info("[종합추천] 백그라운드 계산 완료 - {}건", result.size());
            } else if (shouldPublishEmptyResult(cachedScoreMap != null ? cachedScoreMap.size() : 0, lastTechnicalStale)) {
                // 정상 계산인데 55컷 통과 0건 = 유효한 '관망' 결론(급락일 등) — 어제 스냅샷을
                // 계속 노출하는 대신 빈 결과를 발행해 UI 가 "관망" 을 말하게 한다(§4c, 2026-07-28).
                // scoreMap 이 빈약하면(입력 데이터 몰락 의심) 발행하지 않고 기존 스냅샷 유지(안전).
                cachedTop5 = Collections.emptyList();
                cacheTime = LocalDateTime.now();
                cachedLiquidityStats = lastLiquidityStats;
                log.info("[종합추천] 백그라운드 계산 완료 - {} → 빈 결과 발행(scoreMap {}종목)",
                        emptyResultNote(lastLiquidityStats), cachedScoreMap.size());
            } else if (cachedScoreMap != null && cachedScoreMap.size() >= 10) {
                // 후보 대부분이 봉 노후로 기술 미채점 — 기술 없이는 최대 47점이라 컷을 못 넘는 게 당연하다. '관망'이 아니라
                // '아직 모름'이므로 발행하지 않는다(2026-10-19). 예약한 수집이 끝난 뒤 다음 계산이 정상 결과를 낸다.
                log.warn("[종합추천] 계산 결과 0건 — 후보 {}종목 중 {}종목이 봉 노후로 기술 미채점, '관망'으로 발행하지 않고 기존 결과 유지(봉 수집 뒤 다음 계산)",
                        cachedScoreMap.size(), lastTechnicalStale);
            } else {
                log.warn("[종합추천] 계산 결과 0건 + scoreMap 빈약 — 입력 데이터 이상 의심, 기존 스냅샷 유지");
            }
            return result;
        } catch (Exception e) {
            log.error("[종합추천] 백그라운드 계산 실패: {}", e.getMessage(), e);
            throw new IllegalStateException("[종합추천] 계산 실패: " + e.getMessage(), e);
        }
    }

    /**
     * 빈 계산 결과를 캐시에 발행할지 — scoreMap 이 실질 규모(≥10종목 점수화)면 "정상 계산·컷 통과
     * 0건(관망)"으로 보고 발행, 그 미만이면 데이터 소스 몰락 의심이라 기존 스냅샷 유지. 테스트 대상.
     */
    static boolean shouldPublishEmptyResult(int scoredStockCount) {
        return shouldPublishEmptyResult(scoredStockCount, 0);
    }

    /**
     * 빈 결과 발행 — 위 규칙 + 후보 대부분(절반 이상)이 봉 노후로 기술 미채점이면 미발행(2026-10-19). 기술 없이는 원점수가
     * 최대 38점(100점 환산 47)이라 55점 컷을 아무도 못 넘는다 — 그 빈 결과는 '관망'이 아니라 '아직 모름'이다(§4c).
     */
    static boolean shouldPublishEmptyResult(int scoredStockCount, int staleTechnicalCount) {
        return scoredStockCount >= 10 && !technicalMostlyStale(scoredStockCount, staleTechnicalCount);
    }

    /** 후보의 절반 이상이 봉 노후로 기술 미채점인가 — 순수 함수. */
    static boolean technicalMostlyStale(int scoredStockCount, int staleTechnicalCount) {
        return scoredStockCount > 0 && staleTechnicalCount * 2 >= scoredStockCount;
    }

    /**
     * 수집 대상 중 최신 봉(기준일 이상)이 안 생긴 종목 — 정렬, 순수 함수. 기준일을 모르면(달력 실패) 봉이 없는 종목만.
     * 나머지가 최신 봉이 생긴 종목이다(수집기는 실패를 삼키므로 결과는 저장된 봉으로 센다, 2026-10-19).
     */
    static List<String> notFreshAfterCollect(java.util.Collection<String> codes, Map<String, java.time.LocalDate> latestByCode,
                                             java.time.LocalDate cutoff) {
        List<String> out = new ArrayList<>();
        for (String code : codes) {
            java.time.LocalDate d = latestByCode.get(code);
            if (d == null || (cutoff != null && d.isBefore(cutoff))) out.add(code);
        }
        java.util.Collections.sort(out);
        return out;
    }

    /** 종목 코드 앞 max 개 — 나머지는 '외 N'. */
    static String codesPreview(List<String> codes, int max) {
        return codes.size() <= max ? String.join(", ", codes)
                : String.join(", ", codes.subList(0, max)) + " 외 " + (codes.size() - max);
    }

    /**
     * 스냅샷 저장을 건너뛸지 — 순수 함수(2026-08-05 감사).
     *
     * <p><b>고치는 문제</b>: {@code saveSnapshotInternal} 이 컷 통과 0건일 때 {@code cachedTop5}
     * (어제 목록)로 폴백해 <b>오늘 타임스탬프로 저장 + signal_outcome 에 오늘자 STRONG_BUY/BUY 기록</b>
     * 을 했다. 존재하지 않은 시그널이 적중률 측정 테이블에 들어가고, 컷 0건은 보통 하락일이라
     * <b>가짜 시그널이 나쁜 날에 집중되는 계통 편향</b>이 된다. 무작위 대조군까지 그 짝을 만든다.
     *
     * <p>조회는 입력 부족 시 과거 목록을 보여줄 수 있지만, 기록은 이를 새 시그널로 발행하면 안 된다.
     * 정상 관망과 입력 부족 모두 새 기록을 생략하고 기존 DB 행의 시각을 보존한다.
     *
     * @param resultEmpty      calculate() 결과가 비었는가
     * @param scoredStockCount 채점된 종목 수(빈약하면 계산 실패 의심 → 기존 스냅샷 유지가 안전)
     */
    static boolean shouldSkipSnapshotOnEmpty(boolean resultEmpty, int scoredStockCount) {
        return resultEmpty;
    }

    /**
     * TOP5 종목의 changeRate/currentPrice를 캐시된 시세로 갱신.
     * <p>buildResponse 가 매 호출마다 부르는 hot path 라 KIS 직접 호출은 위험 — 메모리(5분)/DB(15분)
     * 캐시만 사용해 응답 시간 영향 0. 신선도는 stockPriceService 의 cleanup·캐시 정책에 위임.
     */
    private void refreshPrices(List<RecommendationDto> items) {
        try {
            List<String> codes = items.stream().map(RecommendationDto::getStockCode).toList();
            applyQuotes(items, stockPriceService.getStockPricesFromCacheOnly(codes));
        } catch (Exception e) {
            log.debug("[종합추천] 실시간 시세 갱신 실패: {}", e.getMessage());
        }
    }

    /**
     * 받아 둔 시세가 없는 후보에 마지막 확정 봉의 종가·등락률·날짜를 한 벌로 싣는다(2026-12-30). 표시 전용.
     *
     * <p>장이 끝난 저녁·주말·연휴엔 시세 캐시(15분)가 비어 '오늘' 카드에 가격이 없었고, 재시작 뒤 DB 에서 되살린 목록은 등락률까지
     * 없었다 — 나흘 쉬는 동안 후보 이름과 점수만 보인다. 셋을 같은 봉에서 가져온다: 계산할 때의 등락률(전날 봉)에 그 뒤에 저장된
     * 봉의 종가를 붙이면 서로 다른 날의 값이 한 줄에 선다. 현재가가 아니므로 {@code currentPrice} 에 넣지 않는다.
     * 봉이 없거나 조회가 실패하면 그대로 둔다(가격 없음). 점수·순서·시그널 기록은 이 값을 읽지 않는다.
     */
    private void attachLastClose(List<RecommendationDto> items) {
        List<String> codes = items.stream().filter(d -> d.getCurrentPrice() == null).map(RecommendationDto::getStockCode).toList();
        if (codes.isEmpty()) return;
        try {
            Map<String, StockPriceHistory> latest = new HashMap<>();
            for (StockPriceHistory b : priceHistoryRepository.findByStockCodesSince(codes, java.time.LocalDate.now().minusDays(14))) {
                if (b == null || b.getTradeDate() == null || b.getClosePrice() == null || b.getClosePrice().signum() <= 0) continue;
                latest.merge(b.getStockCode(), b, (a, c) -> c.getTradeDate().isAfter(a.getTradeDate()) ? c : a);
            }
            for (RecommendationDto dto : items) {
                StockPriceHistory b = dto.getCurrentPrice() == null ? latest.get(dto.getStockCode()) : null;
                if (b == null) continue;
                dto.setClosePrice(b.getClosePrice());
                dto.setChangeRate(b.getChangeRate());
                dto.setChangeRateBasisDate(b.getTradeDate());
            }
        } catch (Exception e) {
            log.warn("[종합추천] 후보의 마지막 종가 조회 실패 — 가격 없이 보인다: {}", e.getMessage());
        }
    }

    /**
     * 기준일 봉이 종가로 굳었는지 적는다(2026-12-30) — KIS 일봉의 그날 값은 저녁 내내 바뀌고 다음 거래일 아침에야 KRX 종가다(§4c.32).
     * 그 전엔 화면이 '종가'가 아니라 '저녁 시세'라 적는다: 연휴 앞(12/30) 저녁부터 1/4 아침까지 저녁 값이 '12/30 종가'로 보일 참이었다.
     */
    private void markCloseFinal(List<RecommendationDto> items, LocalDateTime now) {
        for (RecommendationDto dto : items) {
            java.time.LocalDate day = dto.getChangeRateBasisDate();
            dto.setCloseFinal(day == null ? null : !now.isBefore(SignalD3EvaluationService.barFinalAt(day, marketCalendar)));
        }
    }

    /** 받은 시세를 후보에 얹는다 — 시세가 없는 후보는 그대로 둔다(모르는 값을 채우지 않는다). */
    private static void applyQuotes(List<RecommendationDto> items,
                                    Map<String, com.myplatform.backend.dto.StockPriceDto> prices) {
        if (prices == null || prices.isEmpty()) return;
        for (RecommendationDto dto : items) {
            com.myplatform.backend.dto.StockPriceDto p = prices.get(dto.getStockCode());
            if (p != null) {
                if (p.getChangeRate() != null) {
                    dto.setChangeRate(p.getChangeRate());
                    dto.setChangeRateBasisDate(null);   // 실시간 시세 — 확정 봉 기준일을 지운다(2026-10-19)
                }
                if (p.getCurrentPrice() != null) dto.setCurrentPrice(p.getCurrentPrice());
            }
        }
    }

    /**
     * 시그널을 기록하는 스냅샷(11:30·14:00·17:00)은 컷(55) 통과 후보의 시세를 그 자리에서 받는다(2026-11-10).
     *
     * <p>예전엔 5분 캐시({@link #refreshPrices})만 보고, 없으면 그 후보를 기록하지 않았다. 그런데 후보 시세를 5분마다 받는
     * 가격 알림 크론({@link #checkRecommendationPriceTargets})과 스냅샷 크론이 같은 초(:00)에 시작한다 — 계산이 끝나는
     * 약 4초 뒤엔 5분 전 시세는 막 만료됐고 새 시세는 받는 중이다. 11/10 17:00 운영: 후보 10건 중 그때까지 받아진 5건만
     * 기록되고 5건이 '시세 캐시 미스'로 빠졌다(받는 순서가 늦은 후보부터 — 표본이 한쪽으로 치우친다). 후보가 0~2건이던
     * 동안엔 드러나지 않았고, 100점 환산 분모 58 로 후보가 10건 안팎이 되면서 매 회차 절반이 빠지게 됐다.
     *
     * <p>일괄 시세 경로({@code getStockPrices} — 메모리·DB 1분, 없으면 KIS, 시세 단일 경로 §1)를 한 번 부른다. 그래서 기록가는
     * 후보마다 1분 안에 받은 값이다. 끝내 못 받은 후보는 기록하지 않는다(아래 WARN 이 센다 — 모르는 가격으로 기록하지 않는다 §4c).
     * 조회가 실패하면 캐시에 있던 값만 쓴다. 20:05 마감 스냅샷은 기록하지 않는 회차라 부르지 않는다. 점수·순위는 그대로다.
     */
    private void fetchQuotesForRecording(List<RecommendationDto> items) {
        List<String> codes = items.stream()
                .filter(dto -> dto.getTotalScore() >= 55)
                .map(RecommendationDto::getStockCode).toList();
        if (codes.isEmpty()) return;
        try {
            applyQuotes(items, stockPriceService.getStockPrices(codes));
        } catch (Exception e) {
            log.warn("[종합추천] 기록용 시세 조회 실패 — 캐시에 있던 시세만 쓴다: {}", e.getMessage());
        }
    }

    private Top5Response buildResponse(List<RecommendationDto> items, String dataTime, boolean realtime,
                                       LiquidityStats liquidity) {
        items = activeRecommendations(items);
        // 실시간 시세로 changeRate/currentPrice 갱신
        refreshPrices(items);
        attachLastClose(items);
        markCloseFinal(items, LocalDateTime.now());

        Map<String, Integer> deltaMap = new HashMap<>();
        try {
            LocalDateTime cutoff = cacheTime != null ? cacheTime.minusHours(20) : LocalDateTime.now().minusDays(1);
            List<RecommendationSnapshot> prev = snapshotRepository.findPreviousSnapshot(cutoff);
            if (!prev.isEmpty()) {
                Map<String, Integer> prevScores = new HashMap<>();
                for (RecommendationSnapshot s : prev) prevScores.put(s.getStockCode(), s.getTotalScore());
                for (RecommendationDto dto : items) {
                    Integer ps = prevScores.get(dto.getStockCode());
                    if (ps != null) deltaMap.put(dto.getStockCode(), dto.getTotalScore() - ps);
                }
            }
        } catch (Exception e) {
            log.debug("[종합추천] delta 실패: {}", e.getMessage());
        }
        Top5Response response = new Top5Response(items, dataTime, realtime, deltaMap);
        response.applyLiquidity(liquidityFloorOrNull(), liquidity);
        return response;
    }

    /**
     * 마지막 계산에서 컷(55)은 넘었지만 전부 거래대금 하한 미달로 빠져 후보가 0건이었다면 그 수, 아니면 0(2026-11-11).
     * '컷을 넘은 종목이 없다'와 '넘었지만 하한으로 빠졌다'를 가른다 — 관제실 후보 0건 사유가 쓴다.
     */
    public int lastCalculationAllBelowLiquidityFloor() {
        return allBelowFloorCount(lastLiquidityStats);
    }

    static int allBelowFloorCount(LiquidityStats st) {
        return st != null && st.candidates() == 0 && st.below() > 0 ? st.below() : 0;
    }

    /** 테스트용 공개 창구(다른 패키지 테스트) — {@link #emptyResultNote}. */
    public static String emptyResultNoteForTest(LiquidityStats st) { return emptyResultNote(st); }

    /** 빈 결과 로그 문구 — 하한으로 전부 빠졌으면 그렇게 말한다. */
    static String emptyResultNote(LiquidityStats st) {
        int n = allBelowFloorCount(st);
        return n > 0 ? "컷 통과 " + n + "종목 모두 거래대금 하한 미달 → 후보 0건(관망)" : "컷 통과 0건(관망)";
    }

    /** 종합판단 보드 표시용 — 하한 미달이면 true, 그 밖(통과·판정 불가·끔)은 null(표시 안 함)(2026-11-11). */
    public Boolean belowLiquidityFloorOrNull(StockScore s) {
        return s != null && !notBelowLiquidityFloor(s) ? Boolean.TRUE : null;
    }

    /** 거래대금 하한 미달이 아닌가 — 통과·판정 불가·하한 꺼짐이면 true. 후보 선정 단계(리스크·실시간 검증 대상)가 같이 쓴다. */
    boolean notBelowLiquidityFloor(StockScore s) {
        return LiquidityFloor.judge(s.avgTradedValueEok, minAvgTradedValueEok) != LiquidityFloor.Verdict.BELOW;
    }

    /** 응답에 싣는 하한(억 원) — 꺼져 있으면 null. */
    Double liquidityFloorOrNull() {
        return LiquidityFloor.isOff(minAvgTradedValueEok) ? null : minAvgTradedValueEok;
    }

    /**
     * 장중 스냅샷 (11:30, 14:00, 17:00) — 장중 흐름 변화 히스토리.
     *
     * <p>계산 전체를 한 트랜잭션으로 묶지 않는다(2026-11-04, 마감 스냅샷도 같다) — 묶으면 636종목 × 재무 10행이 한 세션에 쌓여 조회마다 Hibernate 가 그 전부를
     * 변경 검사한다(11/4 '가치' 단계 33초, 이 트랜잭션이 없는 회차는 2초). DB 연결도 DART·KIS 호출 동안 잡혔다. 저장·시그널 기록은 각자 트랜잭션이 있다.
     */
    @Scheduled(scheduler = "batchScheduler", cron = "0 30 11 * * MON-FRI", zone = "Asia/Seoul")
    @Scheduled(scheduler = "batchScheduler", cron = "0 0 14 * * MON-FRI", zone = "Asia/Seoul")
    @Scheduled(scheduler = "batchScheduler", cron = "0 0 17 * * MON-FRI", zone = "Asia/Seoul")
    public void saveIntradaySnapshot() {
        // 휴장일 가드(2026-08-21, cron 시각 불변) — 없으면 평일 공휴일에 스냅샷+signal_outcome 유령
        // 기록이 쌓인다(8/17 광복절 대체휴일에 실발생, 시세는 멎어 있는데 시그널·대조군 행이 생겼다).
        if (marketCalendar.isMarketClosed()) { log.debug("[종합추천] 휴장일 — 스냅샷 스킵"); return; }
        log.info("[종합추천] 장중 스냅샷 저장");
        saveSnapshotInternal(true);
    }

    /**
     * 마감 스냅샷 (20:05 — 애프터마켓 종료 후). 저장만 하고 시그널은 기록하지 않는다(2026-11-03, 사용자 결정).
     *
     * <p>이 계산과 다음 거래일 장중 계산은 같은 일봉(그날 확정 봉)을 쓴다 — 장중엔 확정 전 봉을 저장하지 않는다.
     * 그래서 이 목록은 다음 거래일 장중 스냅샷에서 다시 채점되고(그때도 55점을 넘으면 기록), 여기서도 기록하면 같은
     * 신호가 이틀 치 표본으로 잡힌다. 20:05 의 가격(20:00 마감가)은 이 목록을 보고 살 수 있는 가격도 아니고, 장이 닫혀 대조군도
     * 거의 뽑히지 않는다. 예전엔 시세 캐시가 비어 있어 기록되지 않았을 뿐이라, 20:00~20:05 에 누가 종목 화면을
     * 열어 두면 그 종목만 기록됐다.
     */
    @Scheduled(scheduler = "batchScheduler", cron = "0 5 20 * * MON-FRI", zone = "Asia/Seoul")
    public void saveClosingSnapshot() {
        if (marketCalendar.isMarketClosed()) { log.debug("[종합추천] 휴장일 — 마감 스냅샷 스킵"); return; }
        log.info("[종합추천] 마감 스냅샷 저장 시작");
        try {
            saveSnapshotInternal(false);
        } finally {
            snapshotRepository.deleteOlderThan(LocalDateTime.now().minusDays(7));   // 저장이 실패한 날에도 정리는 한다
        }
    }

    /**
     * 매일 08:00 장전 캐시 무효화
     * - 어제 장후 30분 캐시(메모리) 또는 stale DB 스냅샷이 8시 이후에도
     *   sectorMomentum=0(장외 시간 보너스 0)으로 굳어 N/A 무더기로 노출되던 문제 해결.
     * - 다음 getTop5() 호출에서 fresh calculate (장중) 또는 최신 DB 스냅샷 (장전) 사용.
     */
    @Scheduled(scheduler = "batchScheduler", cron = "0 0 8 * * MON-FRI", zone = "Asia/Seoul")
    public void invalidateMorningCache() {
        log.info("[종합추천] 08:00 장전 캐시 무효화 — 다음 호출에서 fresh 계산");
        cachedTop5 = null;
        cacheTime = null;
        // 크론 dead-man switch 심박(best-effort) — 08:00 발굴 리셋이 돌았다는 증거.
        try {
            if (heartbeatProvider != null) {
                BatchHeartbeatService heartbeat = heartbeatProvider.getIfAvailable();
                if (heartbeat != null) heartbeat.recordSuccess(BatchHeartbeatService.JOB_DISCOVERY_RESET);
            }
        } catch (Exception e) {
            log.debug("[종합추천] 심박 기록 실패: {}", e.getMessage());
        }
    }

    /**
     * 컨테이너 시작 시점이 08:00 이후라 그날 invalidateMorningCache 가 영구 미스되는
     * 케이스 catch-up. 평일 + 08:00~12:00 사이 시작이면 한 번 호출.
     * (메모리 캐시는 컨테이너 새 시작이라 자동으로 비어있지만, 명시적 호출로 의도 일치 + 향후
     *  L2 캐시 추가 시 자동으로 catch-up 범위에 포함되게.)
     */
    @EventListener(ApplicationReadyEvent.class)
    public void catchUpMorningTaskOnStartup() {
        if (marketCalendar.shouldCatchUpMorningTask()) {
            log.info("[종합추천] 시작 시 08:00 catch-up — 컨테이너가 아침 cron 이후 시작됨");
            invalidateMorningCache();
        }
    }

    /**
     * 매수 후보(TOP5)의 가격 도달 알림 (장중 5분 간격)
     * - 추천 종목이 전일 대비 +5%/+10% 도달 시 → 익절/모멘텀 신호(산 값 대비가 아니다)
     * - 추천 종목이 전일 대비 -3%/-5% 도달 시 → 손절/진입 재검토 신호
     * - 종목별로 임계점별 일 1회만 발송 (재발송 방지) — 서버가 재시작해도({@link #PRICE_ALERT_CACHE}, 2026-12-22)
     * - 한 번에 +10% 에 닿았으면 '+10%' 한 통뿐이다 — 더 약한 임계(+5%)도 보낸 것으로 적는다({@link #markReached}, 2026-12-22)
     */
    @Scheduled(scheduler = "batchScheduler", cron = "0 0/5 9-19 * * MON-FRI", zone = "Asia/Seoul")
    public void checkRecommendationPriceTargets() {
        // 휴장일엔 시세가 직전 거래일 값이다 — 그 등락률로 '도달' 알림이 다시 나가고(오늘 보낸 임계 기록은 날마다 초기화된다)
        // getTop5 가 백그라운드 계산까지 돌렸다(2026-10-07). cron 요일 필드는 공휴일을 모른다.
        if (marketCalendar.isMarketClosed()) { log.debug("[가격알림] 휴장일 — 스킵"); return; }
        java.time.LocalDate today = priceAlertDay();
        if (!today.equals(priceAlertedDate)) {
            priceAlertedToday.clear();
            priceAlertedDate = today;
        }
        int[] restored = {0};   // 이번 회차에 Redis 에서 되읽은 종목 수 — 재시작 뒤 그 종목을 처음 본 회차에만 는다

        try {
            List<RecommendationDto> top5;
            try {
                top5 = getTop5().getItems();
            } catch (Exception e) {
                log.debug("[가격알림] TOP5 조회 실패: {}", e.getMessage());
                ScheduledJobRun.markFailed("매수 후보 가격 알림 — 후보 조회", e);
                return;
            }
            if (top5 == null || top5.isEmpty()) return;

            // 실시간 시세 — 추천 캐시는 stale할 수 있으니 별도 조회
            List<String> codes = top5.stream().map(RecommendationDto::getStockCode).collect(Collectors.toList());
            Map<String, StockPriceDto> priceMap;
            try {
                priceMap = stockPriceService.getStockPrices(codes);
            } catch (Exception e) {
                log.debug("[가격알림] 실시간 시세 조회 실패: {}", e.getMessage());
                ScheduledJobRun.markFailed("매수 후보 가격 알림 — 시세 조회", e);
                return;
            }

            for (RecommendationDto rec : top5) {
                StockPriceDto live = priceMap.get(rec.getStockCode());
                if (live == null || live.getChangeRate() == null) continue;
                double rate = live.getChangeRate().doubleValue();

                java.util.Set<Double> alerted = priceAlertedToday
                        .computeIfAbsent(rec.getStockCode(), code -> restorePriceAlerted(today, code, restored));

                // 상승 임계점 — 가장 높은 도달 임계점만 1회 (5%, 10% 두번 발송 방지)
                Double highestUp = null;
                for (double th : PRICE_UP_THRESHOLDS) {
                    if (rate >= th && !alerted.contains(th)) highestUp = th;
                }
                if (highestUp != null) {
                    markReached(alerted, PRICE_UP_THRESHOLDS, highestUp);
                    rememberPriceAlerted(today, rec.getStockCode(), alerted);
                    sendPriceAlert(rec, live, highestUp, true);
                }

                // 하락 임계점 — 가장 낮은 도달 임계점만 1회
                Double lowestDown = null;
                for (double th : PRICE_DOWN_THRESHOLDS) {
                    if (rate <= th && !alerted.contains(th)) lowestDown = th;
                }
                if (lowestDown != null) {
                    markReached(alerted, PRICE_DOWN_THRESHOLDS, lowestDown);
                    rememberPriceAlerted(today, rec.getStockCode(), alerted);
                    sendPriceAlert(rec, live, lowestDown, false);
                }
            }
            if (restored[0] > 0) {
                log.info("[가격알림] 재시작 전에 오늘 이미 보낸 임계를 되읽었다 — {}종목(같은 알림을 다시 보내지 않는다)", restored[0]);
            }
        } catch (Exception e) {
            log.error("[가격알림] 처리 실패: {}", e.getMessage(), e);
            ScheduledJobRun.markFailed("매수 후보 가격 알림", e);
        }
    }

    /**
     * 보낸 임계와, 같은 방향의 더 약한 임계를 모두 '보냄'으로 적는다(2026-12-22). 순수.
     *
     * <p>보낸 임계만 적었더니 '가장 높은 임계만 한 번'이 지켜지지 않았다 — 한 번에 +10% 에 닿은 종목은 '+10% 도달' 다음 회차(5분 뒤)에
     * 아직 안 적힌 '+5% 도달'을 또 받았다(운영 12/21 09:05 와이즈넛 +10% → 09:10 +5%, 15:15 케이씨에스 +10% → 15:20 +5%).
     * {@code thresholds} 는 한 방향(전부 양수 또는 전부 음수)이다.
     */
    static void markReached(java.util.Set<Double> alerted, double[] thresholds, double sent) {
        for (double th : thresholds) {
            if (Math.abs(th) <= Math.abs(sent)) alerted.add(th);
        }
    }

    /** 가격 도달 알림의 '오늘' — 테스트가 날짜를 정할 수 있게 뺐다. */
    java.time.LocalDate priceAlertDay() {
        return java.time.LocalDate.now();
    }

    /**
     * 이 종목에 오늘 이미 보낸 임계 — 메모리에 없을 때(재시작 뒤 첫 회차·오늘 처음 본 후보) Redis 에서 되읽는다(2026-12-22).
     * Redis 가 꺼져 있거나 못 읽으면 '보낸 적 없음'이다 — 기억이 없다고 알림을 막지 않는다(종전 동작).
     */
    private java.util.Set<Double> restorePriceAlerted(java.time.LocalDate day, String stockCode, int[] restored) {
        java.util.Set<Double> alerted = java.util.concurrent.ConcurrentHashMap.newKeySet();
        double[] stored = redisCacheService.get(PRICE_ALERT_CACHE, day + ":" + stockCode, double[].class);
        if (stored != null && stored.length > 0) {
            for (double th : stored) alerted.add(th);
            restored[0]++;
        }
        return alerted;
    }

    /** 보낸 임계를 Redis 에 남긴다 — 보내기 전에(보낸 뒤 꺼지면 다음 프로세스가 같은 알림을 또 보낸다). 실패는 조용히 지나간다. */
    private void rememberPriceAlerted(java.time.LocalDate day, String stockCode, java.util.Set<Double> alerted) {
        redisCacheService.put(PRICE_ALERT_CACHE, day + ":" + stockCode,
                alerted.stream().sorted().collect(Collectors.toList()), PRICE_ALERT_TTL);
    }

    /**
     * 알림에 싣는 꼬리표 — ⚠ 는 앞에 놓고 하나도 자르지 않는다(화면 {@code utils/stockFormat.cardTags} 와 같은 규칙, 2026-12-24).
     * 앞에서 셋만 실었더니 맨 뒤에 붙는 '⚠리스크공시'가 빠졌다. 순수.
     */
    static String messageTags(List<String> tags, int max) {
        if (tags == null) return "";
        List<String> warn = tags.stream().filter(t -> t.startsWith("⚠")).toList();
        return java.util.stream.Stream.concat(warn.stream(),
                        tags.stream().filter(t -> !t.startsWith("⚠")).limit(Math.max(0, max - warn.size())))
                .collect(Collectors.joining("/"));
    }

    private void sendPriceAlert(RecommendationDto rec, StockPriceDto live, double threshold, boolean isUp) {
        String emoji = isUp ? (threshold >= 10 ? "🚀" : "📈") : (threshold <= -5 ? "🔻" : "⚠️");
        // 등락률은 전일 종가 대비다 — '수익/손실 도달'이라 적으면 추천받아 산 값에서 그만큼 번 것처럼 읽힌다(2026-12-24)
        String thLabel = (threshold > 0 ? "+" : "") + (int) threshold + "%";
        String currentRate = live.getChangeRate() != null
                ? (live.getChangeRate().doubleValue() >= 0 ? "+" : "") + String.format("%.2f%%", live.getChangeRate().doubleValue())
                : "-";
        String currentPrice = live.getCurrentPrice() != null
                ? String.format("%,d원", live.getCurrentPrice().intValue()) : "-";

        String tgMsg = String.format(
                "%s <b>매수후보 전일 대비 %s 도달</b>\n\n• %s (%s)\n• 현재가: %s · 전일 대비: %s\n• 추천점수: %d점",
                emoji, thLabel,
                rec.getStockName(), rec.getStockCode(),
                currentPrice, currentRate, rec.getTotalScore()
        );
        try { telegramService.sendSignal(tgMsg); } catch (Exception e) { ScheduledJobRun.markFailed("매수 후보 가격 알림 — 텔레그램", e); }

        // 앱 알림 — N명 관리자 → 1회 배치 INSERT (saveAll)
        try {
            List<User> admins = userRepository.findByRole("ADMIN");
            String title = String.format("%s %s 전일 대비 %s 도달", emoji, rec.getStockName(), thLabel);
            String body = String.format("현재가 %s (%s) · 추천 %d점",
                    currentPrice, currentRate, rec.getTotalScore());
            String link = "/stock/" + rec.getStockCode();
            String notifType = isUp ? "SUCCESS" : "WARNING";
            List<Long> adminIds = admins.stream().map(User::getId).collect(Collectors.toList());
            notificationService.createNotificationsForUsers(adminIds, notifType, title, body, link);
        } catch (Exception e) {
            log.debug("[가격알림] 앱 알림 실패: {}", e.getMessage());
            ScheduledJobRun.markFailed("매수 후보 가격 알림 — 앱 알림", e);
        }
        log.info("[가격알림] {} {} {}% 도달 (점수 {})",
                rec.getStockName(), rec.getStockCode(), threshold, rec.getTotalScore());
    }

    /**
     * 상승 가속 종목 알림 (평일 09:00 — 장 시작 직후)
     * <p>phase31 P1: "어제 75+ 없던 신규 75+ 진입" 기존 로직은 본질적으로 꼭지에서 알림 보내는
     * 구조였음 — 어제 늦게 점수 오른 종목 = 이미 한참 오른 후 마지막 신호.
     * <p>변경: <b>delta(오늘 − 어제) ≥ +10 이고 오늘 totalScore ≥ 65</b> 종목만 알림.
     * 상승 가속 중 + 아직 STRONG_BUY(75) 도달 전 = 진짜 진입 기회.
     * <p>안전장치: prev 스냅샷 비어있으면(콜드스타트/DB 클린업 직후) 알림 스킵 (모든 종목이
     * delta = todayScore 로 보여 스팸 방지).
     * <p>일 1회만 (lastAlertDate 체크).
     */
    @Scheduled(scheduler = "batchScheduler", cron = "0 0 9 * * MON-FRI", zone = "Asia/Seoul")
    @Transactional
    public void detectAndAlertNewStrongBuys() {
        // 휴장일엔 전 종목 계산(KIS 일봉 수집 포함)을 돌릴 이유가 없다 — 비교할 '오늘' 이 없다(2026-10-07).
        if (marketCalendar.isMarketClosed()) { log.debug("[상승가속알림] 휴장일 — 스킵"); return; }
        java.time.LocalDate today = java.time.LocalDate.now();
        if (today.equals(lastAlertDate)) {
            log.debug("[상승가속알림] 오늘({}) 이미 발송됨", today);
            return;
        }

        try {
            // 오늘 신규 계산 — 백그라운드와 같은 단일 비행. 같은 초에 getTop5 가 stale 캐시로 이미 계산을
            // 시작했으면 그 결과를 기다려 쓴다(각자 돌면 수집기가 두 번 예약돼 KIS 2회, 2026-09-03).
            // 실패(ExecutionException)는 바깥 catch 로 — '데이터 없음'과 구분(§4c).
            List<RecommendationDto> todayList;
            try {
                todayList = startOrJoinCalculation()
                        .get(CALC_JOIN_TIMEOUT.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.TimeoutException e) {
                log.warn("[상승가속알림] 계산이 {}분 안에 안 끝남 — 오늘 알림 스킵(다음 거래일 재시도)",
                        CALC_JOIN_TIMEOUT.toMinutes());
                ScheduledJobRun.markFailed("상승 가속 알림 — 종합추천 계산이 " + CALC_JOIN_TIMEOUT.toMinutes() + "분 안에 안 끝났다");
                return;
            }
            int scoredToday = cachedScoreMap != null ? cachedScoreMap.size() : 0;
            if (technicalMostlyStale(scoredToday, lastTechnicalStale)) {
                // 기술 점수 없이 매긴 점수로 '가속'을 판정하지 않는다(2026-10-19) — 어제 스냅샷보다 낮게 나와 알림이 안 나가거나,
                // 우연히 봉이 받아져 있던 종목만으로 판정된다.
                log.info("[상승가속알림] 후보 {}종목 중 {}종목이 봉 노후로 기술 미채점 — 오늘 알림 스킵", scoredToday, lastTechnicalStale);
                ScheduledJobRun.markFailed("상승 가속 알림 — 후보 " + scoredToday + "종목 중 " + lastTechnicalStale + "종목의 일봉이 오래됐다");
                return;
            }
            if (todayList.isEmpty()) {
                log.info("[상승가속알림] 오늘 추천 데이터 없음 — 스킵");
                return;
            }

            // 어제 마감 스냅샷 (오늘 0시 이전) — code → totalScore 매핑.
            LocalDateTime todayStart = today.atStartOfDay();
            List<RecommendationSnapshot> yesterday = snapshotRepository.findPreviousSnapshot(todayStart);
            if (yesterday.isEmpty()) {
                log.info("[상승가속알림] 어제 스냅샷 비어있음 — 알림 스킵 (delta 계산 불가)");
                lastAlertDate = today;
                return;
            }
            Map<String, Integer> prevScores = yesterday.stream()
                    .collect(Collectors.toMap(
                            RecommendationSnapshot::getStockCode,
                            RecommendationSnapshot::getTotalScore,
                            (a, b) -> a));

            // 상승 가속 조건: delta ≥ +10, 오늘 ≥ 65, 어제 스냅샷 존재(신규 종목은 제외 — delta 의미 없음)
            final int DELTA_THRESHOLD = 10;
            final int TODAY_THRESHOLD = 65;
            List<RecommendationDto> newStrongBuys = todayList.stream()
                    .filter(d -> d.getValidCount() >= 3)
                    .filter(d -> prevScores.containsKey(d.getStockCode()))
                    .filter(d -> d.getTotalScore() >= TODAY_THRESHOLD)
                    .filter(d -> d.getTotalScore() - prevScores.get(d.getStockCode()) >= DELTA_THRESHOLD)
                    .sorted(Comparator.comparingInt((RecommendationDto d) ->
                            d.getTotalScore() - prevScores.get(d.getStockCode())).reversed())
                    .collect(Collectors.toList());

            if (newStrongBuys.isEmpty()) {
                log.info("[상승가속알림] 가속 종목 없음 (어제 스냅샷 {}건, 컷: Δ≥+{} & 오늘≥{})",
                        yesterday.size(), DELTA_THRESHOLD, TODAY_THRESHOLD);
                lastAlertDate = today;
                return;
            }

            // 메시지 빌드 — 점수 + delta 같이 노출
            StringBuilder msg = new StringBuilder("🚀 <b>오늘 상승 가속 종목</b>\n\n");
            for (RecommendationDto d : newStrongBuys) {
                int delta = d.getTotalScore() - prevScores.get(d.getStockCode());
                msg.append(String.format("• %s (%s) — %d점 (Δ+%d)",
                        d.getStockName(), d.getStockCode(), d.getTotalScore(), delta));
                String tags = messageTags(d.getTags(), 3);
                if (!tags.isEmpty()) msg.append(" · ").append(tags);
                msg.append("\n");
            }
            msg.append(String.format("\n📊 조건: Δ≥+%d & 오늘≥%d — %d종목 매칭",
                    DELTA_THRESHOLD, TODAY_THRESHOLD, newStrongBuys.size()));

            // 텔레그램 시그널 채널
            try {
                telegramService.sendSignal(msg.toString());
            } catch (Exception e) {
                log.warn("[상승가속알림] 텔레그램 발송 실패: {}", e.getMessage());
                ScheduledJobRun.markFailed("상승 가속 텔레그램 알림", e);
            }

            // 앱 알림 (관리자 사용자에게) — delta 같이 노출.
            try {
                List<User> admins = userRepository.findByRole("ADMIN");
                String title = String.format("상승 가속 %d종목 포착", newStrongBuys.size());
                String body = newStrongBuys.stream()
                        .limit(3)
                        .map(d -> {
                            int delta = d.getTotalScore() - prevScores.get(d.getStockCode());
                            return String.format("%s(%d, Δ+%d)", d.getStockName(), d.getTotalScore(), delta);
                        })
                        .collect(Collectors.joining(", "));
                // sub=board — 발굴 첫 화면이 목록이 된 뒤(2026-11-19)에도 종전대로 종합판단을 연다(화면 키가 없으면 저평가 목록이 열린다).
                // 프론트 StockTradingDashboardV2.valueList.test.js 가 이 주소를 허브의 판정 함수로 대조한다.
                String link = "/stock-dashboard?tab=discover&sub=board";
                for (User u : admins) {
                    notificationService.createNotificationForUser(u.getId(), "SUCCESS", title, body, link);
                }
                log.info("[상승가속알림] 발송 완료 — {}종목 / 관리자 {}명",
                        newStrongBuys.size(), admins.size());
            } catch (Exception e) {
                log.warn("[상승가속알림] 앱 알림 실패: {}", e.getMessage());
                ScheduledJobRun.markFailed("상승 가속 앱 알림", e);
            }

            lastAlertDate = today;
        } catch (Exception e) {
            log.error("[상승가속알림] 처리 실패: {}", e.getMessage(), e);
            ScheduledJobRun.markFailed("상승 가속 알림", e);
        }
    }

    /** @param recordSignals 컷 통과 종목을 signal_outcome 에 기록하는가 — 장중 스냅샷만(마감 스냅샷은 false). */
    private void saveSnapshotInternal(boolean recordSignals) {
        try {
            List<RecommendationDto> result = calculate();
            // 입력 부족도 과거 추천을 오늘 시그널로 재발행할 근거가 아니다.
            int scoredCount = cachedScoreMap != null ? cachedScoreMap.size() : 0;
            if (shouldSkipSnapshotOnEmpty(result.isEmpty(), scoredCount)) {
                if (shouldPublishEmptyResult(scoredCount)) {
                    log.info("[종합추천] 스냅샷 — {}, 저장·record 생략(scoreMap {}종목)", emptyResultNote(lastLiquidityStats), scoredCount);
                } else {
                    log.warn("[종합추천] 스냅샷 — 입력 부족, 저장·record 생략. 과거 추천 재발행 금지(scoreMap {}종목)", scoredCount);
                    ScheduledJobRun.markFailed("종합추천 스냅샷 — 입력이 부족해 저장하지 않았다(채점 " + scoredCount + "종목)");
                }
                return;
            }

            // phase 38 fix — 가격 채우기. saveSnapshotInternal 경로는 buildResponse 안 거치므로
            // dto.currentPrice 가 null 인 상태. line 506 의 record() 진입 조건이 항상 fail 해
            // STRONG_BUY/BUY 시그널이 signal_outcome 에 0 건 record 되던 잠재 버그(phase 12부터).
            // refreshPrices 가 메모리/DB 캐시만 사용해 응답 시간 영향 0.
            refreshPrices(result);
            // 기록하는 회차는 컷 통과 후보의 시세를 그 자리에서 받는다(2026-11-10) — 5분 캐시만 보면 가격 알림 크론과
            // 같은 초에 시작하는 탓에 후보의 절반이 '시세 없음'으로 기록에서 빠졌다(fetchQuotesForRecording).
            if (recordSignals) fetchQuotesForRecording(result);

            LocalDateTime snapTime = LocalDateTime.now();
            List<RecommendationSnapshot> entities = new ArrayList<>(result.size());
            for (int i = 0; i < result.size(); i++) {
                RecommendationDto dto = result.get(i);
                RecommendationSnapshot entity = new RecommendationSnapshot();
                entity.setStockCode(dto.getStockCode());
                entity.setStockName(dto.getStockName());
                entity.setTotalScore(dto.getTotalScore());
                entity.setAiStrategy(dto.getAiStrategy());
                entity.setEarnings(dto.getEarnings());
                entity.setSupplyDemand(dto.getSupplyDemand());
                entity.setTechnical(dto.getTechnical());
                entity.setSectorMomentum(dto.getSectorMomentum());
                // P3-3: DTO 는 -1=NA sentinel(API 표시 계약 유지), 엔티티/DB 는 NULL=NA — 저장 경계 변환.
                entity.setValueStability(dto.getValueStability() >= 0 ? dto.getValueStability() : null);
                entity.setGrowth(dto.getGrowth() >= 0 ? dto.getGrowth() : null);
                entity.setTags(dto.getTags() != null ? String.join(",", dto.getTags()) : "");
                entity.setChangeRate(dto.getChangeRate());
                entity.setRankOrder(i + 1);
                entity.setSnapshotAt(snapTime);
                entities.add(entity);
            }
            snapshotRepository.saveAll(entities);
            cachedTop5 = result;
            cacheTime = snapTime;
            cachedLiquidityStats = lastLiquidityStats;

            // 시그널 적중률 추적 — STRONG_BUY (75+) / BUY (55~74) 종목 발생 기록.
            // 3일 후 batch 가 평가. record() 실패해도 스냅샷 저장은 영향 없음 (try/catch 격리).
            SignalOutcomeService outcomeService = recordSignals ? signalOutcomeProvider.getIfAvailable() : null;
            if (outcomeService != null) {
                int priceSkipped = 0;   // 컷 통과 종목이 시세 캐시 콜드로 record 안 된 수 — 아래 warn 로 가시화
                for (RecommendationDto dto : result) {
                    if (dto.getCurrentPrice() == null || dto.getCurrentPrice().signum() <= 0) {
                        if (dto.getTotalScore() >= 55) priceSkipped++;
                        continue;
                    }
                    String signalType;
                    if (dto.getTotalScore() >= STRONG_BUY_THRESHOLD) {
                        signalType = "STRONG_BUY";
                    } else if (dto.getTotalScore() >= 55) {
                        signalType = "BUY";
                    } else {
                        continue;
                    }
                    try {
                        // V30 — 카테고리 점수 스냅샷 동봉: 카테고리 조건부 적중률 집계용.
                        outcomeService.record(signalType, dto.getStockCode(), dto.getStockName(),
                                dto.getTotalScore(), dto.getCurrentPrice(),
                                dto.getEarnings(), dto.getSupplyDemand(),
                                dto.getTechnical(), dto.getSectorMomentum());
                    } catch (Exception e) {
                        // 적중률 추적은 best-effort — 스냅샷은 그대로 두되, 표본에서 빠졌다는 건 남긴다
                        ScheduledJobRun.markFailed("시그널 기록", e);
                    }
                }
                // 시세를 못 받은 후보가 조용히 미기록되면 표본이 "시세가 받아졌던 종목"으로 편향된다 — 침묵 대신
                // warn 으로 관측 가능하게(§4c. countAbandonedPending 이 생존편향을 가시화한 것과 같은 원칙).
                // 2026-11-10 부터 기록 회차는 시세를 그 자리에서 받으므로, 이 줄은 조회까지 실패했다는 뜻이다.
                if (priceSkipped > 0) {
                    log.warn("[종합추천] 시그널 record 스킵 {}건 — 컷(55) 통과했으나 시세를 받지 못함"
                            + "(캐시에도 없고 조회도 실패). 이 크론의 signal_outcome 표본이 불완전합니다", priceSkipped);
                    ScheduledJobRun.markFailedIfMost("시그널 기록 — 후보 시세 조회", priceSkipped,
                            (int) result.stream().filter(d -> d.getTotalScore() >= 55).count());
                }
            }

            log.info("[종합추천] 스냅샷 {}건 저장 ({}){}", result.size(), snapTime.format(TIME_FMT),
                    recordSignals ? "" : " — 마감 스냅샷이라 시그널 기록 안 함(다음 거래일 장중 스냅샷이 같은 일봉으로 다시 채점·기록)");
        } catch (Exception e) {
            log.error("[종합추천] 스냅샷 실패: {}", e.getMessage());
            throw e;   // 삼키면 배치 모니터가 실패한 회차를 '성공'으로 적는다(2026-12-16). 크론은 스케줄러가 받아 다음 회차가 그대로 돈다
        }
    }

    // ==================== 캐시 진단 (phase 36b) ====================

    /**
     * 메모리 캐시(cachedTop5) 의 현재 상태 — phase 36b.
     *
     * <p>cron 사이 (14:00 / 17:00 등) 기다리지 않고 phase 변경의 즉시 효과를 확인하기 위한 진단.
     * 점수 분포, STRONG_BUY/BUY 카운트, regime 태그, top3 종목 반환.
     *
     * <p>스냅샷 DB 와 다른 점: cron 마다만 INSERT 되는 DB 와 달리 메모리 캐시는 calculate() 호출
     * 후 즉시 갱신됨. {@link #warmCache} 로 강제 트리거 가능.
     *
     * <p><b>regime 두 개의 차이</b>(2026-08-26 추가) — {@code regime} 은 후보 DTO 태그에서 유도한
     * 값이라 <b>후보가 0건이면 구조적으로 null</b> 이다. 그걸 "국면 미수집"으로 읽으면 오진한다.
     * 실제 판정 국면은 {@code lastJudgedRegime} 이며 후보 유무와 무관하게 항상 실린다.
     */
    public Map<String, Object> getCacheDiagnostics() {
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        List<RecommendationDto> cache = this.cachedTop5;
        LocalDateTime cTime = this.cacheTime;
        result.put("cacheTime", cTime);
        result.put("cacheSize", cache == null ? 0 : cache.size());

        // 판정된 국면은 후보 유무와 무관하게 항상 싣는다. regime 은 후보 DTO 태그에서 유도하므로
        // 후보 0건이면 구조적으로 null 이 되는데, 그걸 "regime 미수집"으로 오독하기 쉽다(§4c).
        // 2026-08-26 실제로 그 오독으로 섹터 결손을 세 번 의심했다 — 실제로는 SIDEWAYS 정상 판정.
        result.put("lastJudgedRegime", this.lastRegime);

        if (cache == null || cache.isEmpty()) {
            result.put("scoreDistribution", null);
            result.put("strongBuyCount", 0);
            result.put("buyPlusCount", 0);
            result.put("regime", null);
            result.put("regimeNote", "후보 0건이라 태그를 실을 DTO 가 없음 — regime 미수집이 아니다. "
                    + "판정된 국면은 lastJudgedRegime 참조");
            result.put("top3", java.util.Collections.emptyList());
            return result;
        }

        int min = 100, max = 0, sum = 0;
        int strongBuyCount = 0, buyPlusCount = 0;
        String regimeTag = null;
        for (RecommendationDto dto : cache) {
            int score = dto.getTotalScore();
            if (score < min) min = score;
            if (score > max) max = score;
            sum += score;
            if (score >= STRONG_BUY_THRESHOLD) strongBuyCount++;
            if (score >= 55) buyPlusCount++;
            if (regimeTag == null && dto.getTags() != null) {
                for (String tag : dto.getTags()) {
                    if (tag != null && tag.startsWith("regime:")) {
                        regimeTag = tag.substring("regime:".length());
                        break;
                    }
                }
            }
        }

        Map<String, Object> dist = new java.util.LinkedHashMap<>();
        dist.put("min", min);
        dist.put("max", max);
        dist.put("avg", Math.round(sum * 100.0 / cache.size()) / 100.0);
        result.put("scoreDistribution", dist);
        result.put("strongBuyCount", strongBuyCount);
        result.put("buyPlusCount", buyPlusCount);
        // 후보 DTO 의 "regime:" 태그에서 유도한 값. SIDEWAYS 는 태그를 안 달아서 구분이 안 되므로
        // 실제 판정 국면은 위의 lastJudgedRegime 을 볼 것.
        result.put("regime", regimeTag != null ? regimeTag : "SIDEWAYS_OR_UNKNOWN");
        result.put("regimeNote", "후보 태그 유도값 — 정확한 판정 국면은 lastJudgedRegime");

        List<Map<String, Object>> top3 = new ArrayList<>();
        for (int i = 0; i < Math.min(3, cache.size()); i++) {
            RecommendationDto dto = cache.get(i);
            Map<String, Object> item = new java.util.LinkedHashMap<>();
            item.put("rank", i + 1);
            item.put("stockCode", dto.getStockCode());
            item.put("stockName", dto.getStockName());
            item.put("totalScore", dto.getTotalScore());
            item.put("earnings", dto.getEarnings());
            item.put("supplyDemand", dto.getSupplyDemand());
            item.put("technical", dto.getTechnical());
            item.put("sectorMomentum", dto.getSectorMomentum());
            item.put("valueStability", dto.getValueStability());
            item.put("tags", dto.getTags());
            top3.add(item);
        }
        result.put("top3", top3);
        return result;
    }

    /**
     * 캐시 강제 트리거 — phase 36b. 진단 API 의 refresh=true 가 호출.
     * <p>{@link #getTop5} 와 동일 로직: 캐시 hit 이면 그대로, miss 면 백그라운드 calculate.
     * 즉시 fresh 캐시를 만들고 싶으면 cachedTop5 를 명시적으로 null 로 set 후 호출. 다만
     * 진단 용도라 단순 트리거만 — 1~2분 후 다시 /data 호출하면 fresh 캐시 확인 가능.
     */
    public void warmCache() {
        // cachedTop5 비우면 다음 호출에서 DB 폴백 + 백그라운드 calculate 트리거
        this.cachedTop5 = null;
        this.cacheTime = null;
        getTop5();
    }

    // ==================== STRONG+VALUE 빈도 조회 (phase 35) ====================

    /**
     * STRONG_BUY (≥75) AND value (≥12) 동시 충족 종목 빈도 — phase 35.
     * <p>phase 34 의 STRONG+VALUE +2 보너스가 실제로 작동하는지 운영 데이터 확인용.
     * 외부 평가에서 "이 조건 만족 종목이 거의 없으면 dead code, 많으면 v7 분리 철학을 슬쩍 깬 것"
     * 이라는 우려가 있어 빠르게 검증할 API 제공.
     * <p>리턴 구조:
     * <pre>
     * {
     *   daysWindow: 30, scoreThreshold: 75, valueThreshold: 12,
     *   totalOccurrences: int (중복 포함 모든 스냅샷),
     *   uniqueStocks: int (distinct 종목 수),
     *   dailyCounts: [ {date, count, stocks: [name1, name2, ...]} ]
     * }
     * </pre>
     */
    public Map<String, Object> getStrongValueFrequency(int days) {
        int d = days < 1 ? 30 : days;
        LocalDateTime since = LocalDateTime.now().minusDays(d);
        List<RecommendationSnapshot> rows = snapshotRepository.findStrongValueSince(
                since, STRONG_BUY_THRESHOLD, STRONG_VALUE_THRESHOLD);

        // 일자별 집계 — 같은 종목이 같은 날 여러 스냅샷에 나와도 1로 카운트
        Map<java.time.LocalDate, Map<String, String>> perDay = new java.util.TreeMap<>(
                Comparator.reverseOrder());
        java.util.Set<String> distinctStocks = new java.util.HashSet<>();
        for (RecommendationSnapshot s : rows) {
            java.time.LocalDate date = s.getSnapshotAt().toLocalDate();
            perDay.computeIfAbsent(date, k -> new java.util.LinkedHashMap<>())
                    .putIfAbsent(s.getStockCode(), s.getStockName());
            distinctStocks.add(s.getStockCode());
        }

        List<Map<String, Object>> daily = new ArrayList<>();
        for (var entry : perDay.entrySet()) {
            Map<String, String> stockMap = entry.getValue();
            Map<String, Object> dayInfo = new java.util.LinkedHashMap<>();
            dayInfo.put("date", entry.getKey().toString());
            dayInfo.put("count", stockMap.size());
            dayInfo.put("stocks", new ArrayList<>(stockMap.values()));
            daily.add(dayInfo);
        }

        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("daysWindow", d);
        result.put("scoreThreshold", STRONG_BUY_THRESHOLD);
        result.put("valueThreshold", STRONG_VALUE_THRESHOLD);
        result.put("totalOccurrences", rows.size());
        result.put("uniqueStocks", distinctStocks.size());
        result.put("dailyCounts", daily);
        return result;
    }

    // ==================== 저평가 TOP 10 (별도 트랙) ====================

    /**
     * 저평가 TOP 10 — PBR·ROE·부채비율·흑자 기반 가치주 점수 만으로 산정.
     * 종합 추천(매수 신호) 과 별도 트랙 — 모멘텀/실적/수급/기술 무시.
     *
     * 캐시 30분 (가치 데이터는 분기 단위로 거의 안 변함).
     */
    /**
     * 표시용 종목명 — 순수 함수(회귀 {@code RecommendationDisplayNameTest}).
     *
     * <p>{@code stock_financial_data.stock_name} 은 상당수 행이 <b>이름 대신 종목코드</b>다
     * (2026-09-21 실측 2,660행 중 1,869행). 그 경우에만 마스터 이름으로 채운다 —
     * 진짜 이름이 있으면 마스터로 <b>덮어쓰지 않는다</b>(이 함수는 결측 보강이지 정규화가 아니다).
     *
     * <p>마스터에도 없으면 <b>코드를 그대로 남긴다</b>: 빈칸으로 지우면 어떤 종목인지조차 잃는다(§4c).
     * 마스터 조회 실패(map=null)도 기존 값 유지 — 이름 때문에 발굴이 죽으면 안 된다(fail-open).
     */
    static String resolveDisplayName(String stockCode, String rawName, java.util.Map<String, String> masterNames) {
        boolean missing = rawName == null || rawName.isBlank()
                || (stockCode != null && rawName.trim().equals(stockCode));
        if (!missing || stockCode == null || masterNames == null) {
            return rawName;
        }
        String fromMaster = masterNames.get(stockCode);
        return (fromMaster != null && !fromMaster.isBlank()) ? fromMaster : stockCode;
    }

    /** 코드→마스터 이름. 조회 실패는 빈 맵(§4c: 이름 때문에 발굴 전체가 죽지 않게). */
    private java.util.Map<String, String> masterNameMap() {
        try {
            java.util.Map<String, String> m = new java.util.HashMap<>();
            for (com.myplatform.backend.entity.StockMaster sm : stockMasterRepository.findAll()) {
                if (sm.getStockCode() != null && sm.getStockName() != null) {
                    m.put(sm.getStockCode(), sm.getStockName());
                }
            }
            return m;
        } catch (Exception e) {
            log.warn("[발굴] 종목마스터 이름 조회 실패 — 재무 행 이름을 그대로 쓴다: {}", e.getMessage());
            return java.util.Map.of();
        }
    }

    public Top5Response getValueTop10() {
        LocalDateTime now = LocalDateTime.now();
        boolean trading = isTradingHours(now);
        if (cachedValueTop10 != null && valueCacheTime != null
                && valueCacheTime.isAfter(now.minusMinutes(CACHE_MINUTES))) {
            return buildValueListResponse(0, cachedValueTop10, calculatedAt(valueCacheTime), trading);
        }
        List<RecommendationDto> result;
        try {
            result = calculateValueTop10();
            if (!result.isEmpty()) {
                cachedValueTop10 = result;
                valueCacheTime = now;
            }
        } catch (Exception e) {
            log.error("[저평가TOP10] 계산 실패: {}", e.getMessage(), e);
            // 폴백은 캐시 시각으로 라벨 — 옛 데이터에 현재 시각을 붙이지 않는다(§4c)
            if (cachedValueTop10 != null && valueCacheTime != null) {
                return buildValueListResponse(0, cachedValueTop10, calculatedAt(valueCacheTime), trading);
            }
            return Top5Response.unavailable();
        }
        return buildValueListResponse(0, result, calculatedAt(now), trading);
    }

    /**
     * 저평가 TOP 10 — 시가총액 하한을 고른 보기(2026-11-19, 사용자 "저평가 종목·국내 주도주를 원한다").
     *
     * <p>전체 목록은 만점(20) 동점이 160여 종목이고 그 90% 가 시가총액 3천억 원 미만이라 상위 10 이 거의 작은 회사다(11/18 운영 자료).
     * 큰 회사 가운데 싼 종목을 따로 볼 수 있게 하한을 건 목록을 준다 — <b>점수 산식·순서·필터는 전체 목록과 같고</b> 대상만 줄인다.
     * 하한 0 은 {@link #getValueTop10()} 그대로다(종합판단 보드·재료 워밍이 쓰는 목록은 바뀌지 않는다). 시가총액을 모르는 종목은
     * 하한을 건 목록에 넣지 않는다(얼마인지 모르는 것을 '이상'이라 하지 않는다 §4c). 선택지는 {@link #VALUE_MIN_CAP_CHOICES_EOK} 뿐.
     */
    public Top5Response getValueTop10BySize(int minCapEok) {
        return getValueTop10View(minCapEok, false);
    }

    /**
     * 저평가 TOP 10 — 보기를 고른 목록. 시가총액 하한에 더해 <b>거래되는 종목만</b>(2026-12-28)을 고를 수 있다: 하루 평균 거래대금이
     * 하한(매수 후보와 같은 5억 원) 이상으로 <b>확인된</b> 종목만 남긴다. 점수·순서·필터는 전체 목록과 같고 대상만 줄인다.
     *
     * <p>12/24 순위 상위 150종목 중 하루 5억 원 이상 거래되는 종목은 19개, 첫 종목이 16위였다 — 전체 목록 상위 10 은 전부 화면 가격으로 사고팔기
     * 어려운 종목이다. 재지 않은 종목은 넣지 않는다(모르는 것을 '거래된다'고 하지 않는다 §4c). 거래대금을 아직 재지 못했으면 응답의
     * {@code tradedBasisDate} 가 null 이다 — '조건에 맞는 종목 없음'과 구분한다.
     */
    public Top5Response getValueTop10View(int minCapEok, boolean tradableOnly) {
        if (minCapEok <= 0 && !tradableOnly) return getValueTop10();
        if (!VALUE_MIN_CAP_CHOICES_EOK.contains(minCapEok)) {
            throw new IllegalArgumentException("minCapEok 는 " + VALUE_MIN_CAP_CHOICES_EOK + " 중 하나여야 한다: " + minCapEok);
        }
        LocalDateTime now = LocalDateTime.now();
        boolean trading = isTradingHours(now);
        ValueView view = new ValueView(minCapEok, tradableOnly);
        ValueTradedValueService.Coverage coverage = tradableOnly && valueTradedValueService != null
                ? valueTradedValueService.coverage(minCapEok) : null;
        java.time.LocalDate tradedBasis = coverage == null ? null : coverage.basisDate();
        ValueSizedCache cached = valueSizedCache.get(view);
        if (cached != null && cached.at().isAfter(now.minusMinutes(CACHE_MINUTES))
                && java.util.Objects.equals(cached.tradedBasis(), tradedBasis)) {
            return buildValueListResponse(minCapEok, cached.items(), calculatedAt(cached.at()), trading);
        }
        List<RecommendationDto> result;
        try {
            result = calculateValueTop10For(minCapEok <= 0 ? null : BigDecimal.valueOf(minCapEok), tradableOnly);
            if (!result.isEmpty()) valueSizedCache.put(view, new ValueSizedCache(result, now, tradedBasis));
        } catch (Exception e) {
            log.error("[저평가TOP10] 계산 실패(시가총액 {}억 이상{}): {}", minCapEok, tradableOnly ? " · 거래되는 종목만" : "", e.getMessage(), e);
            // 폴백은 캐시 시각으로 라벨 — 옛 데이터에 현재 시각을 붙이지 않는다(§4c)
            if (cached != null) return buildValueListResponse(minCapEok, cached.items(), calculatedAt(cached.at()), trading);
            return Top5Response.unavailable();
        }
        return buildValueListResponse(minCapEok, result, calculatedAt(now), trading);
    }

    /** 저평가 목록 머리의 시각 — 값의 기준일이 아니라 목록을 계산한 때다. 값의 날짜는 카드의 가격 줄이 말한다(2026-12-30). */
    private static String calculatedAt(LocalDateTime at) {
        return at.format(TIME_FMT) + " 계산";
    }

    /** 저평가 목록 응답 — 카드에 하루 평균 거래대금을 붙이고, 하한과 거래대금을 언제·어디까지 쟀는지를 같이 말한다. */
    private Top5Response buildValueListResponse(int minCapEok, List<RecommendationDto> items, String dataTime, boolean realtime) {
        Top5Response response = buildValueResponse(items, dataTime, realtime);
        if (valueTradedValueService == null) return response;
        for (RecommendationDto d : response.getItems()) d.setAvgTradedValueEok(valueTradedValueService.avgEok(d.getStockCode()));
        attachStoredPrices(response.getItems());
        attachMoves(response.getItems());
        response.applyLiquidity(liquidityFloorService == null ? null : liquidityFloorService.floorOrNull(), null);
        response.applyTradedCoverage(valueTradedValueService.coverage(minCapEok));
        return response;
    }

    /** 저장된 주가를 며칠 전 행까지 찾을지 — 가장 긴 연휴를 넘긴다. 그보다 묵은 값은 싣지 않는다. */
    private static final int STORED_PRICE_DAYS = 10;

    /**
     * 받아 둔 시세가 없는 카드에 재무 수집 때의 주가를 싣는다(2026-12-30) — 이 목록의 종목은 대개 아무도 시세를 부르지 않는 회사라(운영:
     * 한국앤컴퍼니의 마지막 시세가 8/28) 카드에 가격이 없었다. PER·PBR 을 나눈 바로 그 주가다. 현재가 칸({@code currentPrice})에 넣지 않고
     * 언제 것인지와 함께 따로 싣는다 — 저장된 값을 현재가라 하지 않는다. KIS 를 부르지 않는다(시세 단일 경로 §1). 표시 전용.
     */
    private void attachStoredPrices(List<RecommendationDto> items) {
        List<String> codes = items.stream().filter(d -> d.getCurrentPrice() == null).map(RecommendationDto::getStockCode).toList();
        if (codes.isEmpty()) return;
        Map<String, StockFinancialData> newest = new HashMap<>();
        try {
            // 종목마다 새 날짜부터 온다 — 주가가 있는 첫 행만 남긴다
            for (StockFinancialData f : financialDataRepository.findDailyRowsOf(codes, java.time.LocalDate.now().minusDays(STORED_PRICE_DAYS))) {
                if (f.getCurrentPrice() != null && f.getCurrentPrice().signum() > 0) newest.putIfAbsent(f.getStockCode(), f);
            }
        } catch (Exception e) {
            log.warn("[저평가TOP10] 저장된 주가 조회 실패 — 가격 없이 보인다: {}", e.getMessage());
            return;
        }
        for (RecommendationDto d : items) {
            StockFinancialData f = newest.get(d.getStockCode());
            if (d.getCurrentPrice() != null || f == null) continue;
            d.setValuePrice(f.getCurrentPrice());
            d.setValuePriceBasis(storedPriceBasis(f.getReportDate(), f.getUpdatedAt(), marketCalendar.marketCloseOf(f.getReportDate())));
        }
    }

    /**
     * 저장된 주가가 언제 것인지 — 재무 수집은 아침(08:30)과 장 마감 뒤(15:38) 두 번 돈다. 마감 뒤에 적혔으면 '오후', 아니면 '아침'.
     * 마감 10분 전부터 마감 뒤로 본다({@link com.myplatform.backend.listperformance.DailyCloseLoader} 와 같은 기준). 적힌 시각을 모르면 날짜만.
     */
    static String storedPriceBasis(java.time.LocalDate day, LocalDateTime writtenAt, java.time.LocalTime marketClose) {
        String date = day.getMonthValue() + "/" + day.getDayOfMonth();
        if (writtenAt == null) return date;
        return date + (isMorningPrice(day, writtenAt, marketClose) ? " 아침" : " 오후");
    }

    /** 그날 장 마감 전에 적힌 주가인가 — 그러면 전 거래일 종가다. 적힌 시각을 모르면 아니라고 본다. */
    static boolean isMorningPrice(java.time.LocalDate day, LocalDateTime writtenAt, java.time.LocalTime marketClose) {
        return writtenAt != null && writtenAt.isBefore(day.atTime(marketClose).minusMinutes(10));
    }

    /** 20·60거래일 등락(2026-12-30) — 싸다는 말만으로는 이미 크게 오른 종목과 제자리인 종목이 구분되지 않는다. 모르면 싣지 않는다. 표시 전용. */
    private void attachMoves(List<RecommendationDto> items) {
        if (storedPriceMoveService == null) return;
        Map<String, StoredPriceMoveService.Move> moves =
                storedPriceMoveService.movesOf(items.stream().map(RecommendationDto::getStockCode).toList());
        for (RecommendationDto d : items) {
            StoredPriceMoveService.Move m = moves.get(d.getStockCode());
            d.setReturn20d(m == null ? null : m.return20d());
            d.setReturn60d(m == null ? null : m.return60d());
        }
    }

    private Top5Response buildValueResponse(List<RecommendationDto> items, String dataTime, boolean realtime) {
        items = activeRecommendations(items);
        refreshPrices(items);  // 가격은 실시간 — 가치 점수는 캐시
        return new Top5Response(items, dataTime, realtime, Collections.emptyMap());
    }

    /**
     * DB 에서 되살린 목록에 거래대금 하한을 다시 건다(2026-11-11) — 하한 도입 전 스냅샷이나 그 뒤 거래가 줄어든 종목이 재시작·캐시 만료 때마다
     * '오늘' 탭·가격 알림에 다시 나오지 않게. 미달은 빼고, 판정 불가는 남기며, 평균을 채운다. 봉 조회 실패면 그대로(막지 않는다).
     */
    List<RecommendationDto> applyLiquidityFloorToRestored(List<RecommendationDto> items) {
        if (liquidityFloorService == null || items == null || items.isEmpty()) return items;
        Map<String, LiquidityFloorService.Assessment> judged =
                liquidityFloorService.assess(items.stream().map(RecommendationDto::getStockCode).toList());
        if (judged == null) return items;
        List<RecommendationDto> kept = new ArrayList<>(items.size());
        int below = 0;
        for (RecommendationDto d : items) {
            LiquidityFloorService.Assessment a = judged.get(d.getStockCode());
            if (a != null && a.below()) { below++; continue; }
            if (a != null) d.setAvgTradedValueEok(LiquidityFloor.displayEok(a.avgEok()));
            kept.add(d);
        }
        if (below > 0) log.info("[종합추천] DB복원 목록 — 거래대금 하한 미달 {}종목 제외", below);
        return kept;
    }

    /** 캐시·DB 복원 뒤에도 현재 거래정지/상폐 게이트를 적용한다. 공유 캐시 자체는 변경하지 않는다. */
    private List<RecommendationDto> activeRecommendations(List<RecommendationDto> items) {
        return items.stream().filter(item -> stockStatusService.isActive(item.getStockCode())).toList();
    }

    /**
     * 트랙용 재무 스냅샷 — 종목별 최근 행을 <b>필드별로 합성</b>해 돌려준다 (AUDIT 2026-08-21 R4).
     *
     * <p>기존엔 {@code findLatestPerStock()}(종목당 1행)을 그대로 채점해, 그 행이 0 placeholder
     * 투성이면 종목이 통째로 저평가·성장 트랙에서 사라졌다. composite 는 2026-07 에 같은 문제를
     * {@code firstPositive} 합성으로 이미 우회했고, 트랙만 남아 있었다.
     *
     * <p>합성 규칙과 행 수(10)는 composite 와 <b>같게</b> 맞췄다 — 같은 종목을 두 화면이 다르게
     * 채점하는 것이 이 저장소의 반복 결함이다.
     */
    private List<StockFinancialData> loadSynthesizedFinancials(String logTag) {
        List<StockFinancialData> rows =
                financialDataRepository.findRecentPerStock(FinancialRowSynthesizer.SYNTHESIS_ROWS);
        if (rows == null || rows.isEmpty()) {
            log.warn("[{}] 재무 행 0건 — 수집 배치 확인 필요(§4c: '조건 미달 0건'과 다름)", logTag);
            return List.of();
        }
        // 미래 날짜(추정치 잔여) 행 제외 — 쿼리(findRecentPerStock)도 거르지만 같은 규칙을 두 겹으로(2026-09-02).
        rows = FinancialRowSynthesizer.excludeFutureDated(rows, java.time.LocalDate.now());
        List<StockFinancialData> synthesized = rows.stream()
                .filter(r -> r != null && r.getStockCode() != null)
                .collect(Collectors.groupingBy(StockFinancialData::getStockCode))
                .values().stream()
                .map(FinancialRowSynthesizer::synthesize)
                .filter(java.util.Objects::nonNull)
                .collect(Collectors.toList());
        log.info("[{}] 재무 {}행 → {}종목 합성", logTag, rows.size(), synthesized.size());
        return synthesized;
    }

    private List<RecommendationDto> calculateValueTop10() {
        return calculateValueTop10For(null);
    }

    private List<RecommendationDto> calculateValueTop10For(BigDecimal minCapEok) {
        return calculateValueTop10For(minCapEok, false);
    }

    /** 보기(시가총액 하한)마다의 순위 — 종목코드, 위험 공시 검사 전. 거래대금을 어느 종목부터 잴지 정하는 데 쓴다({@link ValueTradedValueService}). */
    Map<Integer, List<String>> valueRankings() {
        List<StockFinancialData> all = loadSynthesizedFinancials("저평가 순위");
        Map<Integer, List<String>> out = new java.util.LinkedHashMap<>();
        for (int minCap : VALUE_MIN_CAP_CHOICES_EOK) {
            out.put(minCap, rankValueStocks(all, minCap <= 0 ? null : BigDecimal.valueOf(minCap), Map.of(), stockStatusService::isActive)
                    .ranked().stream().map(v -> v.stockCode).toList());
        }
        return out;
    }

    /**
     * 주어진 재무 행에 지금 규칙을 적용한 저평가 순위 — 종목코드(2026-12-28). 지난 목록의 성적을 잴 때만 쓴다({@link ValueListPerformanceService}).
     *
     * @param active 그날 거래된 종목인가 — 거래정지 게이트({@link StockStatusService#isActive})는 오늘 상태라 지난 날에는 쓰지 못한다
     */
    List<String> valueRankingOf(List<StockFinancialData> rows, BigDecimal minCapEok, java.util.function.Predicate<String> active) {
        return rankValueStocks(rows, minCapEok, Map.of(), active).ranked().stream().map(v -> v.stockCode).toList();
    }

    /** 저평가 순위 — 점수·순서·필터를 적용한 전부(위험 공시 검사 전)와 이익의 질·이익 급증으로 뺀 수. */
    private record ValueRanking(List<ValueScoredStock> ranked, int distorted, int spiked) {}

    /** 저평가 점수·필터·순서의 단일 출처. @param minCapEok 시가총액 하한(억 원). null 이면 전체. 하한이 있으면 시가총액을 모르는 종목도 뺀다. */
    private ValueRanking rankValueStocks(List<StockFinancialData> all, BigDecimal minCapEok, java.util.Map<String, String> masterNames,
                                         java.util.function.Predicate<String> active) {
        // 점수 산정 + 0점 초과만 필터
        List<ValueScoredStock> scored = new ArrayList<>();
        int distorted = 0;
        int spiked = 0;
        for (StockFinancialData fin : all) {
            if (fin.getStockCode() == null || fin.getStockName() == null) continue;
            if (!active.test(fin.getStockCode())) continue;  // 거래정지/상폐 제외
            // 시가총액 하한(2026-11-19, 화면 보기 선택) — 점수·순서는 그대로 두고 대상만 줄인다. 시가총액을 모르면 넣지 않는다.
            if (minCapEok != null && (fin.getMarketCap() == null || fin.getMarketCap().compareTo(minCapEok) < 0)) continue;
            // 이익의 질(2026-10-07) — 마법의 공식·PEG 와 같은 규칙으로 순위를 매기기 전에 뺀다. 순이익이 본업으로 설명되지 않으면
            // PBR 대비 ROE(=이익수익률)와 PER 이 한 번의 이익을 잰다(SG&G 순이익 954억 vs 영업이익 52억 → PER 0.6). 판정 불가는 통과.
            // 순이익은 PER 이 실제로 쓴 값(시가총액 ÷ PER)으로 본다 — 지배주주 기준 PER 은 DART 순이익이라 행의 net_income(KIS 연결)과
            // 다를 수 있다(세이브존I&C 10/7: KIS 연결 99억이면 정상이지만 PER 2.7 은 약 359억, 영업이익 146억의 2.5배).
            if (EarningsQuality.judge(fin.getRevenue(), fin.getOperatingProfit(), perImpliedNetIncome(fin)).distorted()) {
                distorted++;
                continue;
            }
            // 이익 급증(2026-10-07) — 순이익이 전년보다 2배 넘게 늘어 PER 이 내려간 종목은 '기업에 비해 싸다'의 근거가 약하다(일회성·정점
            // 이익. 10/7 상위 후보 액토즈소프트 +540%·제이엠티 +329%·영화테크 +169%). 증가율을 모르면(null) 판정하지 않는다(§4c).
            if (EarningsQuality.isEarningsSpike(fin.getProfitGrowth())) {
                spiked++;
                continue;
            }
            int[] parts = computeValueScoreParts(fin);
            int score = Math.min(20, parts[0] + parts[1] + parts[2] + parts[3]);
            if (score <= 0) continue;
            ValueScoredStock vs = new ValueScoredStock();
            vs.stockCode = fin.getStockCode();
            vs.stockName = resolveDisplayName(fin.getStockCode(), fin.getStockName(), masterNames);
            vs.score = score;
            vs.pbrScore = parts[0];
            vs.roeCombinedScore = parts[1];
            vs.debtScore = parts[2];
            vs.profitEquityScore = parts[3];
            vs.per = fin.getPer() != null && fin.getPer().signum() > 0 ? fin.getPer() : null;
            vs.pbr = fin.getPbr() != null && fin.getPbr().signum() > 0 ? fin.getPbr() : null;
            vs.marketCapEok = fin.getMarketCap() != null && fin.getMarketCap().signum() > 0
                    ? fin.getMarketCap().setScale(0, java.math.RoundingMode.HALF_UP) : null;
            vs.tags = computeValueTags(fin);
            scored.add(vs);
        }
        scored.sort(VALUE_ORDER);
        return new ValueRanking(scored, distorted, spiked);
    }

    /**
     * @param minCapEok    시가총액 하한(억 원). null 이면 전체(종전 목록)
     * @param tradableOnly 하루 평균 거래대금이 하한 이상으로 확인된 종목만(2026-12-28) — 순위를 자르기 전에 뺀다
     */
    private List<RecommendationDto> calculateValueTop10For(BigDecimal minCapEok, boolean tradableOnly) {
        long t0 = System.currentTimeMillis();
        List<StockFinancialData> all = loadSynthesizedFinancials("저평가TOP10");
        ValueRanking ranking = rankValueStocks(all, minCapEok, masterNameMap(), stockStatusService::isActive);
        List<ValueScoredStock> scored = ranking.ranked();
        if (tradableOnly && valueTradedValueService != null) {
            scored = scored.stream().filter(v -> valueTradedValueService.isTradable(v.stockCode)).toList();
        }

        // 순위 정렬 후 상위 30 만 리스크 검사 (DART 호출 부담 차단)
        List<ValueScoredStock> shortlist = scored.stream().limit(30).collect(Collectors.toList());
        for (ValueScoredStock vs : shortlist) {
            try {
                if (riskManagementService.quickDangerCheck(vs.stockCode, vs.stockName)) {
                    vs.score = Math.max(0, vs.score - 5);
                    vs.tags.add("⚠리스크공시");
                }
            } catch (Exception ignore) { /* 페널티 안 줌 */ }
        }
        // 페널티 후 재정렬 + top 10
        shortlist.sort(VALUE_ORDER);
        List<ValueScoredStock> top = shortlist.stream().limit(10).collect(Collectors.toList());

        log.info("[저평가TOP10] 계산 완료 — {}건 후보(이익의 질 {}건·이익 급증 {}건 제외) → 상위 30 리스크검사 → top10 ({}ms){}",
                scored.size(), ranking.distorted(), ranking.spiked(), System.currentTimeMillis() - t0,
                (minCapEok == null ? "" : " · 시가총액 " + minCapEok.toPlainString() + "억 이상만") + (tradableOnly ? " · 거래되는 종목만" : ""));

        return top.stream().map(vs -> RecommendationDto.builder()
                .stockCode(vs.stockCode)
                .stockName(vs.stockName)
                .totalScore(Math.min(100, vs.score * 5))   // 20점 만점 → 100점 환산
                .aiStrategy(NA)
                .earnings(NA)
                .supplyDemand(NA)
                .technical(NA)
                .sectorMomentum(NA)
                .valueStability(vs.score)
                .validCount(1)
                .tags(new ArrayList<>(vs.tags))
                // 4 항목 분해 점수 — UI 막대 표시용
                .valuePbrScore(vs.pbrScore)
                .valueRoeCombinedScore(vs.roeCombinedScore)
                .valueDebtScore(vs.debtScore)
                .valueProfitEquityScore(vs.profitEquityScore)
                .valuePer(vs.per)
                .valuePbr(vs.pbr)
                .valueMarketCapEok(vs.marketCapEok)
                .build()).toList();
    }

    /** 점수 합만 계산 — 후보 1차 정렬용 (분해 점수 필요 없음). */
    private int computeValueScore(StockFinancialData fin) {
        int[] parts = computeValueScoreParts(fin);
        return Math.min(20, parts[0] + parts[1] + parts[2] + parts[3]);
    }

    /** 점수 분해 — UI 막대 표시용. {pbr, roeCombined, debt, profitEquity}. */
    private int[] computeValueScoreParts(StockFinancialData fin) {
        int pbrScore = 0, roeCombinedScore = 0, debtScore = 0, profitEquityScore = 0;
        BigDecimal pbr = fin.getPbr();
        if (pbr != null && pbr.signum() > 0) {
            double v = pbr.doubleValue();
            if (v <= 0.7) pbrScore = 8;
            else if (v <= 1.0) pbrScore = 6;
            else if (v <= 1.5) pbrScore = 4;
            else if (v <= 2.0) pbrScore = 2;
        }
        BigDecimal roe = fin.getRoe();
        if (roe != null && pbr != null && pbr.signum() > 0) {
            double combined = roe.doubleValue() / pbr.doubleValue();
            if (combined >= 15) roeCombinedScore = 5;
            else if (combined >= 10) roeCombinedScore = 4;
            else if (combined >= 7) roeCombinedScore = 3;
            else if (combined >= 4) roeCombinedScore = 1;
        }
        BigDecimal debtRatio = fin.getDebtRatio();
        if (debtRatio != null && debtRatio.signum() > 0) {
            double v = debtRatio.doubleValue();
            if (v <= 50) debtScore = 4;
            else if (v <= 100) debtScore = 3;
            else if (v <= 200) debtScore = 1;
        }
        if (fin.getOperatingProfit() != null && fin.getOperatingProfit().signum() > 0
                && fin.getTotalEquity() != null && fin.getTotalEquity().signum() > 0) {
            profitEquityScore = 3;
        }
        return new int[]{pbrScore, roeCombinedScore, debtScore, profitEquityScore};
    }

    private List<String> computeValueTags(StockFinancialData fin) {
        List<String> tags = new ArrayList<>();
        BigDecimal pbr = fin.getPbr();
        if (pbr != null && pbr.signum() > 0) {
            double v = pbr.doubleValue();
            if (v <= 0.7) tags.add("PBR저평가");
            else if (v <= 1.0) tags.add("PBR<1");
        }
        BigDecimal roe = fin.getRoe();
        if (roe != null && pbr != null && pbr.signum() > 0) {
            double combined = roe.doubleValue() / pbr.doubleValue();
            if (combined >= 15) tags.add("우량+저평가");
        }
        BigDecimal debtRatio = fin.getDebtRatio();
        if (debtRatio != null && debtRatio.signum() > 0 && debtRatio.doubleValue() <= 50) {
            tags.add("저부채");
        }
        if (fin.getOperatingProfit() != null && fin.getOperatingProfit().signum() > 0
                && fin.getTotalEquity() != null && fin.getTotalEquity().signum() > 0) {
            tags.add("흑자+자본정상");
        }
        return tags;
    }

    /**
     * 저평가 순위(2026-10-07, 사용자 결정 '순위 정비') — 점수는 구간 합(만점 20)이라 동점이 많다(10/7 운영 재계산: 부채비율을
     * 되살리면 만점 133종목). 예전엔 점수만 비교해 동점이 입력 순서(종목코드 해시 순서)로 남아 상위 10 이 사실상 무작위였다.
     * 동점이면 PER 낮은 순(이익 대비 더 싼 쪽) → PBR 낮은 순 → 종목코드 순. PER·PBR 을 모르면 뒤로. 점수 산식은 그대로다.
     */
    /**
     * PER 이 실제로 쓴 순이익(억원) — 시가총액 ÷ PER(같은 행, 둘 다 양수일 때). 지배주주 기준(CTRL) PER 은 DART 순이익이라 행의
     * net_income(KIS 연결)과 다를 수 있어, 이익의 질을 PER 과 같은 순이익으로 판정하려고 쓴다. 못 구하면 행의 net_income.
     * 우선주가 있거나 무상신주 상장을 기다리는 회사는 시가총액(상장된 보통주)과 PER(전체 주식 수)의 분모가 달라 비율을 곱한다.
     */
    private BigDecimal perImpliedNetIncome(StockFinancialData fin) {
        return EarningsQuality.perImpliedNetIncome(fin.getMarketCap(), fin.getPer(), fin.getNetIncome(),
                stockStatusService.shareCountRatioOf(fin));   // 단일 출처
    }

    private static final Comparator<ValueScoredStock> VALUE_ORDER = Comparator
            .comparingInt((ValueScoredStock v) -> v.score).reversed()
            .thenComparing(v -> v.per, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(v -> v.pbr, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(v -> v.stockCode);

    private static class ValueScoredStock {
        String stockCode;
        String stockName;
        int score;
        BigDecimal per;   // 동점 순서용 — 양수만, 모르면 null
        BigDecimal pbr;   // 동점 순서용 — 양수만, 모르면 null
        BigDecimal marketCapEok;   // 표시용 — 시가총액(억 원), 모르면 null
        List<String> tags;
        // 항목별 점수 — UI 막대 그래프 분해 표시용
        int pbrScore;             // 0~8
        int roeCombinedScore;     // 0~5
        int debtScore;            // 0~4
        int profitEquityScore;    // 0~3
    }

    // ==================== 성장주 TOP 10 (별도 트랙) ====================

    /**
     * 성장주 TOP 10 — 매출·이익 성장률 + PEG 기반 성장 점수만으로 산정.
     * 저평가(싸다)와 짝 — "빠르게 크는" 종목. 종합추천(매수 신호)·저평가와 별도 트랙. 캐시 30분(분기 데이터).
     */
    public Top5Response getGrowthTop10() {
        LocalDateTime now = LocalDateTime.now();
        boolean trading = isTradingHours(now);
        if (cachedGrowthTop10 != null && growthCacheTime != null
                && growthCacheTime.isAfter(now.minusMinutes(CACHE_MINUTES))) {
            return buildValueResponse(cachedGrowthTop10, growthCacheTime.format(TIME_FMT) + " 기준", trading);
        }
        List<RecommendationDto> result;
        try {
            result = calculateGrowthTop10();
            if (!result.isEmpty()) {
                cachedGrowthTop10 = result;
                growthCacheTime = now;
            }
        } catch (Exception e) {
            log.error("[성장주TOP10] 계산 실패: {}", e.getMessage(), e);
            if (cachedGrowthTop10 != null && growthCacheTime != null) {
                return buildValueResponse(cachedGrowthTop10, growthCacheTime.format(TIME_FMT) + " 기준", trading);
            }
            return Top5Response.unavailable();
        }
        return buildValueResponse(result, now.format(TIME_FMT) + " 기준", trading);
    }

    private List<RecommendationDto> calculateGrowthTop10() {
        long t0 = System.currentTimeMillis();
        List<StockFinancialData> all = loadSynthesizedFinancials("성장주TOP10");
        java.util.Map<String, String> masterNames = masterNameMap();

        List<GrowthScoredStock> scored = new ArrayList<>();
        for (StockFinancialData fin : all) {
            if (fin.getStockCode() == null || fin.getStockName() == null) continue;
            if (!stockStatusService.isActive(fin.getStockCode())) continue;  // 거래정지/상폐 제외
            // 적자 가드(2026-08-05) — 순이익 우선, 없으면 영업이익으로 흑자 여부 판단
            BigDecimal latestProfit = fin.getNetIncome() != null ? fin.getNetIncome() : fin.getOperatingProfit();
            int[] parts = computeGrowthScoreParts(
                    fin.getRevenueGrowth(), fin.getProfitGrowth(), fin.getPeg(), latestProfit);
            int score = Math.min(20, parts[0] + parts[1] + parts[2]);
            if (score <= 0) continue;
            GrowthScoredStock gs = new GrowthScoredStock();
            gs.stockCode = fin.getStockCode();
            gs.stockName = resolveDisplayName(fin.getStockCode(), fin.getStockName(), masterNames);
            gs.score = score;
            gs.revScore = parts[0];
            gs.profitScore = parts[1];
            gs.pegScore = parts[2];
            gs.tags = growthTags(fin.getRevenueGrowth(), fin.getProfitGrowth(), fin.getPeg());
            scored.add(gs);
        }

        // 점수 desc → 상위 30 만 리스크 검사(DART) → 페널티 후 재정렬 → top10 (저평가와 동일 골격)
        scored.sort((a, b) -> Integer.compare(b.score, a.score));
        List<GrowthScoredStock> shortlist = scored.stream().limit(30).collect(Collectors.toList());
        for (GrowthScoredStock gs : shortlist) {
            try {
                if (riskManagementService.quickDangerCheck(gs.stockCode, gs.stockName)) {
                    gs.score = Math.max(0, gs.score - 5);
                    gs.tags.add("⚠리스크공시");
                }
            } catch (Exception ignore) { /* 페널티 안 줌 */ }
        }
        shortlist.sort((a, b) -> Integer.compare(b.score, a.score));
        List<GrowthScoredStock> top = shortlist.stream().limit(10).collect(Collectors.toList());

        log.info("[성장주TOP10] financial_data {}종목 → {}건 후보 → top10 ({}ms)",
                all.size(), scored.size(), System.currentTimeMillis() - t0);

        return top.stream().map(gs -> RecommendationDto.builder()
                .stockCode(gs.stockCode)
                .stockName(gs.stockName)
                .totalScore(Math.min(100, gs.score * 5))   // 20점 만점 → 100점 환산
                .aiStrategy(NA)
                .earnings(NA)
                .supplyDemand(NA)
                .technical(NA)
                .sectorMomentum(NA)
                .valueStability(NA)
                .growth(gs.score)
                .validCount(1)
                .tags(new ArrayList<>(gs.tags))
                .growthRevScore(gs.revScore)
                .growthProfitScore(gs.profitScore)
                .growthPegScore(gs.pegScore)
                .build()).toList();
    }

    private static class GrowthScoredStock {
        String stockCode;
        String stockName;
        int score;
        List<String> tags;
        int revScore;       // 0~7
        int profitScore;    // 0~8
        int pegScore;       // 0~5
    }

    // ==================== 낙폭과대 반등 TOP 10 (별도 트랙) ====================

    private static final int OVERSOLD_MIN_HISTORY = 25;   // MA20 + RSI 안정성 (QuantTa 와 동일)
    private static final int OVERSOLD_LOAD_DAYS = 130;    // 로드 창 ≈ 영업일 6개월

    /**
     * 낙폭과대 반등 점수 분해 — {RSI과매도(0~8), 낙폭/이격도(0~7), 반등조짐(0~5)}. 순수 함수(테스트 대상).
     * <p>게이트: RSI ≤ 40 <b>AND</b> MA20 대비 −5% 이하(낙폭) 이어야 후보 — 둘 중 하나라도 미달이면 {0,0,0}.
     * 추격(이미 오른 종목)의 정반대 — "많이 빠졌고 과매도인데 돌아설 조짐" 종목을 발굴.
     *
     * @param rsi RSI14, disparityPct (종가−MA20)/MA20×100 (음수=MA20 아래), volRatio 최근/20일평균 거래량, changeRate 당일%
     */
    static int[] computeOversoldScoreParts(Double rsi, Double disparityPct, Double volRatio, Double changeRate) {
        if (rsi == null || rsi > 40.0) return new int[]{0, 0, 0};
        if (disparityPct == null || disparityPct > -5.0) return new int[]{0, 0, 0};
        int rsiScore = rsi <= 25 ? 8 : rsi <= 30 ? 6 : rsi <= 35 ? 4 : 2;
        double d = disparityPct;
        int dropScore = d <= -25 ? 7 : d <= -18 ? 5 : d <= -12 ? 3 : 1;
        int reboundScore = 0;
        if (changeRate != null && changeRate > 0) reboundScore += 3;   // 당일 양봉 = 반등 시작
        if (volRatio != null && volRatio >= 1.5) reboundScore += 2;    // 거래량 동반
        return new int[]{rsiScore, dropScore, reboundScore};
    }

    static List<String> oversoldTags(Double rsi, Double disparityPct, Double volRatio, Double changeRate) {
        List<String> tags = new ArrayList<>();
        if (rsi != null && rsi <= 30) tags.add("RSI" + (int) Math.round(rsi) + "과매도");
        if (disparityPct != null && disparityPct <= -12) tags.add("이격도" + (int) Math.round(disparityPct) + "%");
        if (changeRate != null && changeRate > 0) tags.add("반등시작");
        if (volRatio != null && volRatio >= 1.5) tags.add("거래량급증");
        return tags;
    }

    /** 최근 거래량 / 직전 window 일 평균 (rowsDesc: tradeDate DESC, 0=최신). */
    private static Double computeVolRatio(List<StockPriceHistory> rowsDesc, int window) {
        if (rowsDesc.size() < window + 1) return null;
        BigDecimal latest = rowsDesc.get(0).getVolume();
        if (latest == null || latest.signum() <= 0) return null;
        BigDecimal sum = BigDecimal.ZERO;
        int n = 0;
        for (int i = 1; i <= window && i < rowsDesc.size(); i++) {
            BigDecimal v = rowsDesc.get(i).getVolume();
            if (v != null && v.signum() > 0) { sum = sum.add(v); n++; }
        }
        if (n == 0) return null;
        BigDecimal avg = sum.divide(BigDecimal.valueOf(n), 4, java.math.RoundingMode.HALF_UP);
        if (avg.signum() <= 0) return null;
        return latest.doubleValue() / avg.doubleValue();
    }

    /**
     * 낙폭과대 반등 TOP 10 — 가격 히스토리로 RSI 과매도 + MA20 낙폭 + 반등 조짐 스캔.
     * 저평가·성장과 별도 트랙, 추격의 정반대(많이 빠진 종목). 캐시 30분.
     */
    public Top5Response getOversoldTop10() {
        LocalDateTime now = LocalDateTime.now();
        boolean trading = isTradingHours(now);
        if (cachedOversoldTop10 != null && oversoldCacheTime != null
                && oversoldCacheTime.isAfter(now.minusMinutes(CACHE_MINUTES))) {
            return buildValueResponse(cachedOversoldTop10, oversoldCacheTime.format(TIME_FMT) + " 기준", trading);
        }
        List<RecommendationDto> result;
        try {
            result = calculateOversoldTop10();
            if (!result.isEmpty()) {
                cachedOversoldTop10 = result;
                oversoldCacheTime = now;
            }
        } catch (Exception e) {
            log.error("[낙폭과대TOP10] 계산 실패: {}", e.getMessage(), e);
            if (cachedOversoldTop10 != null && oversoldCacheTime != null) {
                return buildValueResponse(cachedOversoldTop10, oversoldCacheTime.format(TIME_FMT) + " 기준", trading);
            }
            return Top5Response.unavailable();
        }
        return buildValueResponse(result, now.format(TIME_FMT) + " 기준", trading);
    }

    private List<RecommendationDto> calculateOversoldTop10() {
        long t0 = System.currentTimeMillis();
        List<String> universe = priceHistoryRepository.findStockCodesWithMinHistory(OVERSOLD_MIN_HISTORY);
        if (universe.isEmpty()) return Collections.emptyList();
        List<StockPriceHistory> all = priceHistoryRepository.findByStockCodesSince(
                universe, java.time.LocalDate.now().minusDays(OVERSOLD_LOAD_DAYS));
        Map<String, List<StockPriceHistory>> byCode = all.stream()
                .collect(Collectors.groupingBy(StockPriceHistory::getStockCode));

        // 노후 가드 — 종합추천 기술 채점과 같은 규칙(isPriceHistoryFresh: 최신 봉이 직전 거래일보다 오래되면 제외, 달력 조회
        // 실패면 판정 보류·통과). 예전엔 봉 날짜를 보지 않아 수집이 몇 주 전에 끊긴 종목이 그때의 RSI·이격도·'반등'으로
        // 낙폭과대 후보에 올랐다(2026-10-04).
        java.time.LocalDate staleCutoff = null;
        try {
            staleCutoff = marketCalendar.minusTradingDays(java.time.LocalDate.now(), 1);
        } catch (Exception ex) {
            log.warn("[낙폭과대TOP10] 거래일 달력 조회 실패 — 봉 노후 가드 미적용: {}", ex.getMessage());
        }
        int staleSkipped = 0;

        List<OversoldScoredStock> scored = new ArrayList<>();
        for (Map.Entry<String, List<StockPriceHistory>> e : byCode.entrySet()) {
            // 거래정지/상폐 제외 — 정지 종목은 히스토리가 동결돼 "낙폭과대"로 영구 노출되는 사각(§4c)
            if (!stockStatusService.isActive(e.getKey())) continue;
            List<StockPriceHistory> rows = e.getValue();   // tradeDate DESC (findByStockCodesSince 보장)
            if (!isPriceHistoryFresh(rows, staleCutoff)) { staleSkipped++; continue; }
            if (rows.size() < OVERSOLD_MIN_HISTORY) continue;
            List<BigDecimal> prices = rows.stream().map(StockPriceHistory::getClosePrice)
                    .filter(Objects::nonNull).collect(Collectors.toList());
            if (prices.size() < OVERSOLD_MIN_HISTORY) continue;
            StockPriceHistory latest = rows.get(0);
            BigDecimal price = latest.getClosePrice();
            if (price == null || price.signum() <= 0) continue;
            TechnicalIndicatorsDto ind = technicalIndicatorService.calculate(prices);
            if (ind == null || ind.getRsi14() == null || ind.getMa20() == null || ind.getMa20().signum() <= 0) continue;

            double rsi = ind.getRsi14().doubleValue();
            double disparity = price.subtract(ind.getMa20()).doubleValue() / ind.getMa20().doubleValue() * 100.0;
            Double volRatio = computeVolRatio(rows, 20);
            Double changeRate = latest.getChangeRate() != null ? latest.getChangeRate().doubleValue() : null;

            int[] parts = computeOversoldScoreParts(rsi, disparity, volRatio, changeRate);
            int score = Math.min(20, parts[0] + parts[1] + parts[2]);
            if (score <= 0) continue;

            OversoldScoredStock os = new OversoldScoredStock();
            os.stockCode = e.getKey();
            os.stockName = latest.getStockName();
            os.score = score;
            os.rsiScore = parts[0];
            os.dropScore = parts[1];
            os.reboundScore = parts[2];
            os.tags = oversoldTags(rsi, disparity, volRatio, changeRate);
            scored.add(os);
        }

        scored.sort((a, b) -> Integer.compare(b.score, a.score));
        List<OversoldScoredStock> shortlist = scored.stream().limit(30).collect(Collectors.toList());
        for (OversoldScoredStock os : shortlist) {
            try {
                if (riskManagementService.quickDangerCheck(os.stockCode, os.stockName)) {
                    os.score = Math.max(0, os.score - 5);
                    os.tags.add("⚠리스크공시");
                }
            } catch (Exception ignore) { /* 페널티 안 줌 */ }
        }
        shortlist.sort((a, b) -> Integer.compare(b.score, a.score));
        List<OversoldScoredStock> top = shortlist.stream().limit(10).collect(Collectors.toList());

        log.info("[낙폭과대TOP10] universe {}종목 → {}건 후보 → top10 ({}ms, 봉 노후 제외 {}종목)",
                universe.size(), scored.size(), System.currentTimeMillis() - t0, staleSkipped);

        return top.stream().map(os -> RecommendationDto.builder()
                .stockCode(os.stockCode)
                .stockName(os.stockName)
                .totalScore(Math.min(100, os.score * 5))
                .aiStrategy(NA).earnings(NA).supplyDemand(NA).technical(NA).sectorMomentum(NA)
                .valueStability(NA).growth(NA)
                .validCount(1)
                .tags(new ArrayList<>(os.tags))
                .oversoldRsiScore(os.rsiScore)
                .oversoldDropScore(os.dropScore)
                .oversoldReboundScore(os.reboundScore)
                .build()).toList();
    }

    private static class OversoldScoredStock {
        String stockCode;
        String stockName;
        int score;
        List<String> tags;
        int rsiScore;       // 0~8
        int dropScore;      // 0~7
        int reboundScore;   // 0~5
    }

    // ==================== 실적 서프라이즈 / 스마트머니(수급) TOP 10 (별도 트랙) ====================
    // 둘 다 기존 카테고리 산식(scoreEarnings/scoreSupplyDemand)을 빈 map 에 그대로 적용해 랭킹만 —
    // 산식 단일 출처(종합추천과 동일). 데이터 소스가 candidate 제한 없이 broad 라 그대로 전체 스캔이 됨.

    /** 실적 서프라이즈 TOP 10 — 흑자전환/영업이익 급증. 캐시 30분. */
    public Top5Response getEarningsTop10() {
        LocalDateTime now = LocalDateTime.now();
        boolean trading = isTradingHours(now);
        if (cachedEarningsTop10 != null && earningsCacheTime != null
                && earningsCacheTime.isAfter(now.minusMinutes(CACHE_MINUTES))) {
            return buildValueResponse(cachedEarningsTop10, earningsCacheTime.format(TIME_FMT) + " 기준", trading);
        }
        List<RecommendationDto> result;
        try {
            result = calculateCategoryTop10(true);
            if (!result.isEmpty()) { cachedEarningsTop10 = result; earningsCacheTime = now; }
        } catch (Exception e) {
            log.error("[실적TOP10] 계산 실패: {}", e.getMessage(), e);
            if (cachedEarningsTop10 != null && earningsCacheTime != null) {
                return buildValueResponse(cachedEarningsTop10, earningsCacheTime.format(TIME_FMT) + " 기준", trading);
            }
            return Top5Response.unavailable();
        }
        return buildValueResponse(result, now.format(TIME_FMT) + " 기준", trading);
    }

    /** 스마트머니(수급) TOP 10 — 외국인·기관 연속/대량 순매수. 캐시 30분. */
    public Top5Response getSmartMoneyTop10() {
        LocalDateTime now = LocalDateTime.now();
        boolean trading = isTradingHours(now);
        if (cachedSmartMoneyTop10 != null && smartMoneyCacheTime != null
                && smartMoneyCacheTime.isAfter(now.minusMinutes(CACHE_MINUTES))) {
            return buildValueResponse(cachedSmartMoneyTop10, smartMoneyCacheTime.format(TIME_FMT) + " 기준", trading);
        }
        List<RecommendationDto> result;
        try {
            result = calculateCategoryTop10(false);
            if (!result.isEmpty()) { cachedSmartMoneyTop10 = result; smartMoneyCacheTime = now; }
        } catch (Exception e) {
            log.error("[스마트머니TOP10] 계산 실패: {}", e.getMessage(), e);
            if (cachedSmartMoneyTop10 != null && smartMoneyCacheTime != null) {
                return buildValueResponse(cachedSmartMoneyTop10, smartMoneyCacheTime.format(TIME_FMT) + " 기준", trading);
            }
            return Top5Response.unavailable();
        }
        return buildValueResponse(result, now.format(TIME_FMT) + " 기준", trading);
    }

    /**
     * 실적/수급 단일 카테고리 TOP10 공통 — 빈 map 에 기존 산식 적용 후 해당 카테고리 점수로 랭킹.
     * @param earnings true=실적(scoreEarnings), false=수급(scoreSupplyDemand)
     */
    private List<RecommendationDto> calculateCategoryTop10(boolean earnings) {
        Map<String, StockScore> map = new java.util.HashMap<>();
        if (earnings) scoreEarnings(map); else scoreSupplyDemand(map);

        java.util.function.ToIntFunction<StockScore> pick = earnings ? (s -> s.earnings) : (s -> s.supplyDemand);
        List<StockScore> scored = map.values().stream()
                .filter(s -> stockStatusService.isActive(s.stockCode))  // 거래정지/상폐 제외
                .filter(s -> pick.applyAsInt(s) > 0)
                .sorted((a, b) -> Integer.compare(pick.applyAsInt(b), pick.applyAsInt(a)))
                .collect(Collectors.toList());

        List<StockScore> shortlist = scored.stream().limit(30).collect(Collectors.toList());
        for (StockScore s : shortlist) {
            try {
                if (riskManagementService.quickDangerCheck(s.stockCode, s.stockName)) {
                    if (earnings) s.earnings = Math.max(0, s.earnings - 5);
                    else s.supplyDemand = Math.max(0, s.supplyDemand - 5);
                    s.tags.add("⚠리스크공시");
                }
            } catch (Exception ignore) { /* 페널티 안 줌 */ }
        }
        shortlist.sort((a, b) -> Integer.compare(pick.applyAsInt(b), pick.applyAsInt(a)));
        List<StockScore> top = shortlist.stream().limit(10).collect(Collectors.toList());

        log.info("[{}TOP10] {}건 후보 → top10", earnings ? "실적" : "스마트머니", scored.size());

        return top.stream().map(s -> RecommendationDto.builder()
                .stockCode(s.stockCode)
                .stockName(s.stockName)
                .totalScore(Math.min(100, pick.applyAsInt(s) * 5))
                .aiStrategy(NA)
                .earnings(earnings ? s.earnings : NA)
                .supplyDemand(earnings ? NA : s.supplyDemand)
                .technical(NA).sectorMomentum(NA).valueStability(NA).growth(NA)
                .validCount(1)
                .tags(new ArrayList<>(s.tags))
                .build()).toList();
    }

    // ==================== Core Calculation ====================

    // package-private — 스냅샷 기록 경로 테스트가 결과를 고정한다(RecommendationClosingSnapshotRecordTest).
    List<RecommendationDto> calculate() {
        Map<String, StockScore> scoreMap = new HashMap<>();

        // 정렬 tie-break 용 — 어제(또는 20시간 전) 스냅샷 점수. delta = 오늘 - 어제 desc 로
        // "막 올라온 종목"이 "이미 다 올라간 종목" 보다 우선. prevScoreMap 비어있으면 0 으로
        // 폴백 → 최후 tie-break 인 '마지막 확정 봉 등락률 asc'(덜 오른 종목 우선)로 위임.
        final Map<String, Integer> prevScoreMap = new HashMap<>();
        try {
            LocalDateTime cutoff = LocalDateTime.now().minusHours(20);
            List<RecommendationSnapshot> prev = snapshotRepository.findPreviousSnapshot(cutoff);
            for (RecommendationSnapshot s : prev) {
                prevScoreMap.put(s.getStockCode(), s.getTotalScore());
            }
        } catch (Exception e) {
            log.debug("[종합추천] prev 스냅샷 조회 실패 (delta 0 으로 fallback): {}", e.getMessage());
        }

        int aiCount = scoreAllStages(scoreMap, prevScoreMap);

        // 디버그 로그
        for (StockScore s : scoreMap.values()) {
            log.debug("[종합추천] {} — AI:{} 실적:{} 수급:{} 기술:{} 섹터:{} 가치:{} 성장:{} (유효 {}개)",
                    s.stockName, s.aiStrategy, s.earnings, s.supplyDemand, s.technical, s.sectorMomentum,
                    s.valueStability, s.growth, countValidCategories(s));
        }
        log.info("[종합추천] scoreMap {}종목 (AI시드 {}개)", scoreMap.size(), aiCount);

        List<StockScore> cutPassed = scoreMap.values().stream()
                // 거래정지/상폐 종목 제외 — 봇(isActive)과 동일 게이트를 추천에도 적용(2026-07-28).
                // KRX 동기화 전(빈 셋)에는 통과(fail-open) — 기존 semantics 유지.
                .filter(s -> stockStatusService.isActive(s.stockCode))
                .filter(s -> countValidCategories(s) >= 3)  // 4카테고리 중 최소 3개 valid (75% 커버리지)
                .filter(s -> normalizeScore(
                        // AI전략·가치는 totalScore 산식에서 제외 — 후보 발굴/태그 용도.
                        // phase31c 후속: 필터 raw 합산에서도 valueStability 제거 — 기존엔 필터에만
                        // 포함되고 toDto/getNormalizedTotal 에선 빠져서 "55점 컷 통과 후 표시 점수는
                        // 50점" 같은 일관성 깨짐 발생. v7 (5→4 카테고리) 전환 시 누락된 부분.
                        // A안(P1-6): 수급 캡 적용값으로 합산 — toDto/getNormalizedTotal 과 동일 raw(일관성).
                        // 리스크 공시 −5 도 동일 3지점 차감(toDto/getNormalizedTotal 과 일관).
                        Math.max(0, s.earnings + cappedSupply(s.supplyDemand, SUPPLY_DEMAND_CAP)
                                + s.technical + s.sectorMomentum - s.riskPenalty),
                        countValidCategories(s)) >= 55) // 관망 컷 — 60→55 완화 (TOP10 자리 채우기, 데이터 부족시 5건만 노출되던 문제)
                .toList();
        List<RecommendationDto> results = rankCandidates(cutPassed, prevScoreMap);

        this.cachedScoreMap = scoreMap;   // union 보드 4-cat lookup용 보존(재점수 방지)

        for (RecommendationDto r : results) {
            log.info("[종합추천] #{} {} — 총{}점 (AI:{} 실적:{} 수급:{} 기술:{} 섹터:{} 가치:{}) 유효{}개",
                    results.indexOf(r) + 1, r.getStockName(), r.getTotalScore(),
                    r.getAiStrategy(), r.getEarnings(), r.getSupplyDemand(),
                    r.getTechnical(), r.getSectorMomentum(), r.getValueStability(), r.getValidCount());
        }
        log.info("[종합추천] TOP 10 계산 완료 ({}건)", results.size());
        return results;
    }

    /**
     * 채점 단계 전부(AI 시드 → 실적 → 수급 → 섹터·국면 → 기술 → 가치·성장 → 리스크 → 실시간 → 신규 진입 → 국면 가중) — {@link #calculate()}
     * 에서 떼어 낸 것뿐이다(2026-11-11, 코드 이동만 — 거래대금 하한 배선 테스트가 이 단계를 대신 채운다). AI 시드 수를 돌려준다.
     */
    int scoreAllStages(Map<String, StockScore> scoreMap, Map<String, Integer> prevScoreMap) {
        // 단계별 소요 시간 측정 — 백그라운드 calculate 가 30초+ 걸리던 병목 식별용.
        // (calculate 자체가 백그라운드라 사용자 응답엔 영향 없지만 KIS rate limiter 큐 점유로
        //  다른 워머/요청에 영향. 어디가 느린지 보이면 다음 라운드에서 핀포인트 fix 가능.)
        long t0 = System.currentTimeMillis();
        int aiCount = scoreAiStrategy(scoreMap);
        long aiMs = System.currentTimeMillis() - t0; t0 = System.currentTimeMillis();
        scoreEarnings(scoreMap);
        long erMs = System.currentTimeMillis() - t0; t0 = System.currentTimeMillis();
        scoreSupplyDemand(scoreMap);
        long sdMs = System.currentTimeMillis() - t0; t0 = System.currentTimeMillis();
        // 섹터: AI 스냅샷 + 시장분위기 (모든 scoreMap 종목에 부여) + phase 34 regime 판정
        MarketRegime regime = scoreSectorMomentum(scoreMap);
        long scMs = System.currentTimeMillis() - t0; t0 = System.currentTimeMillis();
        // 기술: 마지막 (모든 종목 수집 후)
        scoreTechnical(scoreMap);
        long tcMs = System.currentTimeMillis() - t0; t0 = System.currentTimeMillis();
        // 가치/안정성: PBR·ROE·부채비율 (DB 만 — 빠름)
        scoreValueStability(scoreMap);
        // 성장성: 매출/이익 성장률 + PEG (DB 만 — 빠름). 가치와 분리된 별도 LONG 트랙.
        scoreGrowth(scoreMap);
        long vsMs = System.currentTimeMillis() - t0; t0 = System.currentTimeMillis();
        // 리스크 공시 페널티: DART API 호출 — 종목당 2~3초 소요 → 상위 후보(30개) 만 검사.
        applyRiskPenalty(scoreMap);
        long rkMs = System.currentTimeMillis() - t0; t0 = System.currentTimeMillis();
        // 실시간 교차검증: MA20 하회/수급 괴리 감지 → 점수 보정
        applyRealtimeChecks(scoreMap);
        long rtMs = System.currentTimeMillis() - t0;
        // P2: 신규 진입 + 5일 가속 종목 감점 (어제 스냅샷 밖에서 갑자기 등장 + 이미 많이 오른 패턴)
        // phase 36: BULL 강세장에서는 5일 +15% 가 정상 추세 종목에서도 흔하게 발생 → 무차별
        // 페널티 부작용 차단 위해 regime 인자 추가, BULL 이면 스킵.
        applyNewEntryPenalty(scoreMap, prevScoreMap, regime);
        // phase 34: 시장 국면 적응형 가중치 — BULL/BEAR/SIDEWAYS 별 카테고리 multiplier
        applyMarketRegimeWeighting(scoreMap, regime);
        log.info("[종합추천] 단계별 소요 - AI:{}ms 실적:{}ms 수급:{}ms 섹터:{}ms 기술:{}ms 가치:{}ms 리스크:{}ms 실시간:{}ms (합 {}ms)",
                aiMs, erMs, sdMs, scMs, tcMs, vsMs, rkMs, rtMs,
                aiMs + erMs + sdMs + scMs + tcMs + vsMs + rkMs + rtMs);
        return aiCount;
    }

    /**
     * 컷(55) 통과 종목 → 거래대금 하한 → 순위 → 상위 10(2026-11-11). 하한 미달은 <b>순위를 자르기 전에</b> 뺀다 — 상위 10 을
     * 고른 뒤 빼면 그 자리를 채울 유동성 있는 종목이 밀려난다. 판정 불가(봉 10개 미만·봉 노후)는 통과시키고 센다(결측은 차단 근거가
     * 아니다). 점수·컷·가중은 건드리지 않는다. 결과의 하한 통계는 {@link #lastLiquidityStats} 에 남는다.
     */
    List<RecommendationDto> rankCandidates(List<StockScore> cutPassed, Map<String, Integer> prevScoreMap) {
        double floor = minAvgTradedValueEok;
        List<StockScore> kept = new ArrayList<>(cutPassed.size());
        int below = 0, unknown = 0;
        for (StockScore s : cutPassed) {
            LiquidityFloor.Verdict v = LiquidityFloor.judge(s.avgTradedValueEok, floor);
            if (v == LiquidityFloor.Verdict.BELOW) { below++; continue; }
            if (v == LiquidityFloor.Verdict.UNKNOWN) unknown++;
            kept.add(s);
        }
        Double floorOrNull = liquidityFloorOrNull();
        this.lastLiquidityStats = new LiquidityStats(floorOrNull, kept.size(), below, unknown);
        if (floorOrNull == null) {
            log.info("[종합추천] 거래대금 하한 꺼짐 — 컷 통과 {}종목 그대로", cutPassed.size());
        } else {
            log.info("[종합추천] 거래대금 하한 {}억(20일 평균) — 컷 통과 {}종목 중 미달 제외 {} · 판정 불가 {}(통과) → 후보 {}",
                    floorOrNull, cutPassed.size(), below, unknown, kept.size());
        }
        return kept.stream()
                .sorted(recommendationComparator(prevScoreMap))
                .limit(10)
                .map(this::toDto)
                .toList();
    }

    // ==================== ⑥ 가치/안정성 (/20) ====================
    // PBR·ROE·부채비율·흑자 + 대주주 리스크 페널티
    // 모멘텀 카테고리 비중 다이루션해 저평가 우량주 부각
    //
    // [수정 이력] 같은 종목인데 row 마다 일부 컬럼만 채워지는 데이터 패턴 발견:
    //   예) 005930 (삼성전자) — 미래 일자 12-31 annual row 엔 영업이익만, 5-07 row 엔 PBR/ROE 만,
    //       5-06 row 엔 PBR + (placeholder 0의) ROE/debt_ratio.
    // 단일 row 픽하면 NULL/0 무더기로 0점→NA 노출. 최신 10건에서 first non-null 로 합성하고,
    // 0 placeholder 의심값(특히 debt_ratio) 은 점수 가산에서 배제.
    private void scoreValueStability(Map<String, StockScore> scoreMap) {
        int calc = 0, miss = 0;
        for (StockScore stock : scoreMap.values()) {
            try {
                List<StockFinancialData> recent = FinancialRowSynthesizer.excludeFutureDated(
                        financialDataRepository.findTop10ByStockCodeOrderByReportDateDesc(stock.stockCode),
                        java.time.LocalDate.now());   // 미래 날짜(추정치 잔여) 행 제외 — 트랙 합성과 같은 규칙(2026-09-02)
                if (recent.isEmpty()) { miss++; continue; }

                // 각 필드별 합성 — 단일 row 의 결손 컬럼을 다른 최근 row 로 보완.
                // [버그 fix] 기존 firstNonNull 은 최신 row 의 0.00 placeholder 를 "값 있음"으로
                //   잡고 멈춰서, 뒤쪽 row 의 진짜 값에 도달하지 못했음 (예: 005930 debt_ratio=0.00
                //   placeholder → 부채 4점 + 흑자 3점 누락 → 18점이어야 할 삼성전자가 5점).
                //   → 0/음수가 비현실적인 필드(pbr·debt·equity)는 firstPositive 로 placeholder 를
                //     건너뛰고, 0 이 placeholder 인 필드(roe·영업이익, 단 음수=적자는 의미 보존)는
                //     firstNonZero 로 0 만 건너뛴다.
                BigDecimal pbr = firstPositive(recent, StockFinancialData::getPbr);
                BigDecimal roe = firstNonZero(recent, StockFinancialData::getRoe);
                BigDecimal debtRatio = firstPositive(recent, StockFinancialData::getDebtRatio);
                BigDecimal opProfit = firstNonZero(recent, StockFinancialData::getOperatingProfit);
                BigDecimal equity = firstPositive(recent, StockFinancialData::getTotalEquity);

                int score = 0;
                List<String> tags = new ArrayList<>();

                // 1) PBR (8점) — 저평가 핵심
                if (pbr != null && pbr.signum() > 0) {
                    double v = pbr.doubleValue();
                    if (v <= 0.7) { score += 8; tags.add("PBR저평가"); }
                    else if (v <= 1.0) { score += 6; tags.add("PBR<1"); }
                    else if (v <= 1.5) score += 4;
                    else if (v <= 2.0) score += 2;
                }

                // 2) ROE×(1/PBR) 결합 (5점) — 자본효율+저평가 (마법공식 변형)
                if (roe != null && pbr != null && pbr.signum() > 0) {
                    double combined = roe.doubleValue() / pbr.doubleValue();
                    if (combined >= 15) { score += 5; tags.add("우량+저평가"); }
                    else if (combined >= 10) score += 4;
                    else if (combined >= 7) score += 3;
                    else if (combined >= 4) score += 1;
                }

                // 3) 부채비율 (4점) — 재무 안정성
                // signum()>=0 → >0 변경: 0.00 placeholder 가 "저부채 +4점" 으로 오인되던 버그 차단.
                // 실제 0% 무차입 회사는 드물고, 데이터 신뢰성 우선.
                if (debtRatio != null && debtRatio.signum() > 0) {
                    double v = debtRatio.doubleValue();
                    if (v <= 50) { score += 4; tags.add("저부채"); }
                    else if (v <= 100) score += 3;
                    else if (v <= 200) score += 1;
                }

                // 4) 영업이익+자본총계 양수 (3점) — 흑자 + 자본잠식 없음
                if (opProfit != null && opProfit.signum() > 0
                        && equity != null && equity.signum() > 0) {
                    score += 3;
                }

                // 5) 대주주 리스크 페널티 — applyRiskPenalty() 로 분리.
                //    quickDangerCheck 가 DART API 호출이라 종목당 2~3초 소요 →
                //    261종목 × 2.5초 ≈ 10분 bottleneck 이었음. 상위 후보(~30개) 만 검사.

                // 데이터 row 가 존재하면 valueStability=0 이상으로 확정 (NA(-1) 와 구분).
                // 0 점은 "데이터는 있으나 가치주 기준(저PBR) 미달" 의미 — UI 에서 "0/20" 으로 표기.
                stock.valueStability = Math.min(20, score);
                if (stock.valueStability > 0) {
                    stock.tags.addAll(tags);
                    calc++;
                }
            } catch (Exception e) {
                log.debug("[종합추천] 가치/안정성 계산 실패 {}: {}", stock.stockCode, e.getMessage());
                miss++;
            }
        }
        log.debug("[종합추천] 가치: {}건 계산, {}건 데이터부족", calc, miss);
    }

    // ==================== ⑥ 성장성 (/20) — 별도 LONG 트랙 ====================
    // 가치(valueStability)는 "지금 싼가"만 본다. 시클리컬/성장주(예: 반도체)는 사이클 바닥에서
    // ROE 급락·PBR 상승으로 밸류 점수가 오히려 낮게 찍히는 구조적 한계가 있음.
    // → 매출/이익 성장률 + PEG 로 "성장성"을 별도 축으로 분리해 보완한다.
    //   valueStability 와 동일하게 totalScore 산식엔 미포함 (후보 발굴/표시용 LONG factor).
    // placeholder 0 처리: revenueGrowth/profitGrowth 는 음수(역성장)가 의미 있으므로 firstNonZero,
    //   PEG 는 0 이하가 무의미(EPS 역성장)하므로 firstPositive.
    /**
     * 성장 점수 분해 — {매출(0~7), 이익(0~8), PEG(0~5)}. scoreGrowth(종합추천 성장factor)와
     * 성장주 TOP10 의 <b>단일 산식 출처</b> — 둘 중 한 곳만 바꾸지 말 것. 순수 함수(테스트 대상).
     */
    /**
     * 기존 시그니처 유지 오버로드 — 이익 정보를 모를 때(결측)는 종전 동작.
     * @deprecated 흑자 여부를 넘기는 4-인자 버전을 쓸 것. 결측이 아닌데 이걸 쓰면 적자 축소가 성장으로 잡힌다.
     */
    @Deprecated
    static int[] computeGrowthScoreParts(BigDecimal revGrowth, BigDecimal profitGrowth, BigDecimal peg) {
        return computeGrowthScoreParts(revGrowth, profitGrowth, peg, null);
    }

    /**
     * 성장 점수 3요소 — 순수 함수.
     *
     * <p><b>적자 가드(2026-08-05 감사)</b>: 성장률은 분모가 {@code |직전값|} 이라 <b>적자 축소가 큰 +성장률로
     * 뒤집힌다</b>(−100억 → −10억 = +90%). 흑자 확인 없이 채점하면 적자 기업이 "이익급증 8점"을 받는다.
     * 같은 함정을 실적 트랙은 {@code EarningSurpriseService}(latest&gt;0 필수)에서 이미 막았는데
     * 성장 트랙만 무방비였다.
     *
     * @param latestProfit 최근 이익(억원). <b>null=미수집이면 종전대로 채점</b> — 결측을 '적자로 확정'하면
     *                     정상 종목까지 성장 점수를 잃는다(§4c 는 결측을 유리하게도 <b>불리하게도</b> 위장하지 않는다).
     */
    static int[] computeGrowthScoreParts(BigDecimal revGrowth, BigDecimal profitGrowth, BigDecimal peg,
                                         BigDecimal latestProfit) {
        if (isLossMaking(latestProfit)) profitGrowth = null;   // 적자 지속 → 이익 성장 미채점
        int rev = 0, profit = 0, pegScore = 0;
        if (revGrowth != null) {
            double v = revGrowth.doubleValue();   // 음수(역성장) → 0
            if (v >= 30) rev = 7; else if (v >= 20) rev = 5; else if (v >= 10) rev = 3; else if (v >= 0) rev = 1;
        }
        if (profitGrowth != null) {
            double v = profitGrowth.doubleValue();
            if (v >= 50) profit = 8; else if (v >= 30) profit = 6; else if (v >= 15) profit = 4; else if (v >= 0) profit = 2;
        }
        if (peg != null) {
            double v = peg.doubleValue();         // PEG = PER / EPS성장률, 낮을수록 매력
            if (v <= 0.7) pegScore = 5; else if (v <= 1.0) pegScore = 4; else if (v <= 1.5) pegScore = 2; else if (v <= 2.0) pegScore = 1;
        }
        return new int[]{rev, profit, pegScore};
    }

    /**
     * 실적 재무 최대 허용 나이(일) — 분기 공시 주기(≈90일)의 2배 + 지연 마진.
     * 이보다 오래된 재무는 "오늘의 실적 서프라이즈"로 채점하지 않는다.
     */
    static final int EARNINGS_MAX_AGE_DAYS = 200;

    /**
     * 정배열(MA5&gt;MA20&gt;MA60) 재검증에 필요한 최소 봉 수.
     * 이보다 적으면 MA60 이 산출되지 않아 <b>판정 자체가 불가능</b>하다.
     */
    static final int ARRANGEMENT_MIN_BARS = 60;

    /**
     * 가격 히스토리 신선도 — 순수 함수(2026-08-05 감사).
     *
     * <p>수급 채점에는 노후 가드가 있는데 기술 채점엔 없어서, 수집이 끊긴 종목의 두 달 전 봉으로
     * RSI·MA·5일누적·과열 페널티가 전부 과거 시점 기준으로 계산됐다.
     *
     * @param minAcceptable 허용 최소 거래일(보통 직전 거래일). <b>null 이면 통과</b> —
     *                      거래일 달력 조회 실패로 전 종목이 미채점되는 게 더 위험하다(fail-open).
     */
    static boolean isPriceHistoryFresh(List<StockPriceHistory> rowsLatestFirst,
                                       java.time.LocalDate minAcceptable) {
        if (minAcceptable == null) return true;                        // 판정 불가 — 종전 동작
        if (rowsLatestFirst == null || rowsLatestFirst.isEmpty()) return false;
        java.time.LocalDate latest = rowsLatestFirst.get(0).getTradeDate();
        return latest != null && !latest.isBefore(minAcceptable);
    }

    /**
     * 실적 재무 신선도 — 순수 함수(2026-08-05 감사).
     *
     * <p>{@code findLatestTwoQuartersPerStock} 는 최신 2건을 뽑을 뿐 <b>기준일 하한이 없어</b>,
     * 수집이 멈춘 종목의 수년 전 재무가 매일 "흑자전환 20점"으로 붙었다. 인접분기 120일 가드는
     * 두 행 <b>사이 간격</b>만 보므로 절대 시점은 잡지 못한다.
     *
     * <p>기준일 결측(null)은 통과 — 결측을 '오래됨'으로 단정하면 정상 종목까지 탈락한다.
     */
    static boolean isEarningsReportFresh(java.time.LocalDate reportDate, java.time.LocalDate today) {
        if (reportDate == null || today == null) return true;
        return !reportDate.isBefore(today.minusDays(EARNINGS_MAX_AGE_DAYS));
    }

    /**
     * 정배열 재검증이 가능한 봉 수인지 — 순수 함수(2026-08-05 감사).
     *
     * <p>재검증 블록이 히스토리를 25봉으로 자르는데 정배열은 MA60 이 필요해 <b>항상 null → false</b> 였다.
     * 그래서 "정배열" 태그를 가진 상위 종목이 <b>실제로 정배열이 유지 중이어도 예외 없이</b>
     * 태그가 제거되고 technical −2 를 맞았다(데이터 무관 100% 오발화).
     * 봉이 부족하면 판정을 <b>보류</b>해야지 false 로 단정하면 안 된다(§4c).
     */
    static boolean canVerifyArrangement(List<StockPriceHistory> rows) {
        return rows != null && rows.size() >= ARRANGEMENT_MIN_BARS;
    }

    /**
     * 리스크 공시 페널티가 valueStability(표시값 겸 STRONG+VALUE 보너스 게이트)를 건드리는가 — 회귀 가드.
     * <b>반드시 false</b>: true 로 되돌리면 공시 1건이 raw −5 와 보너스 상실로 이중 계상된다(2026-08-05 감사).
     */
    static boolean riskPenaltyTouchesValueStability() {
        return false;
    }

    /** 이익이 0 이하로 <b>확인된</b> 경우만 true — null(미수집)은 false(판단 보류). */
    static boolean isLossMaking(BigDecimal latestProfit) {
        return latestProfit != null && latestProfit.signum() <= 0;
    }

    /** @deprecated 흑자 여부를 넘기는 4-인자 버전을 쓸 것. */
    @Deprecated
    static List<String> growthTags(BigDecimal revGrowth, BigDecimal profitGrowth, BigDecimal peg) {
        return growthTags(revGrowth, profitGrowth, peg, null);
    }

    /**
     * 성장 태그 — {@link #computeGrowthScoreParts} 와 동일 임계 기반. 단일 출처.
     * 적자 지속이면 "이익급증" 배지를 붙이지 않는다(점수 가드와 같은 이유).
     */
    static List<String> growthTags(BigDecimal revGrowth, BigDecimal profitGrowth, BigDecimal peg,
                                   BigDecimal latestProfit) {
        if (isLossMaking(latestProfit)) profitGrowth = null;
        List<String> tags = new ArrayList<>();
        if (revGrowth != null && revGrowth.doubleValue() >= 30) tags.add("매출고성장");
        if (profitGrowth != null && profitGrowth.doubleValue() >= 50) tags.add("이익급증");
        if (peg != null) {
            double v = peg.doubleValue();
            if (v <= 0.7) tags.add("저평가성장(PEG<1)");
            else if (v <= 1.0) tags.add("PEG<1");
        }
        return tags;
    }

    private void scoreGrowth(Map<String, StockScore> scoreMap) {
        int calc = 0, miss = 0;
        for (StockScore stock : scoreMap.values()) {
            try {
                List<StockFinancialData> recent = FinancialRowSynthesizer.excludeFutureDated(
                        financialDataRepository.findTop10ByStockCodeOrderByReportDateDesc(stock.stockCode),
                        java.time.LocalDate.now());   // 미래 날짜(추정치 잔여) 행 제외 — 트랙 합성과 같은 규칙(2026-09-02)
                if (recent.isEmpty()) { miss++; continue; }

                BigDecimal revGrowth = firstNonZero(recent, StockFinancialData::getRevenueGrowth);
                BigDecimal profitGrowth = firstNonZero(recent, StockFinancialData::getProfitGrowth);
                BigDecimal peg = firstPositive(recent, StockFinancialData::getPeg);

                // 셋 다 데이터 없으면 NA(-1) 로 두고 표시에서 제외 (valueStability 와 동일).
                if (revGrowth == null && profitGrowth == null && peg == null) { miss++; continue; }

                // 적자 가드(2026-08-05) — 이익 성장률과 같은 합성 규약(firstNonZero)으로 최근 이익을 뽑는다.
                BigDecimal latestProfit = firstNonZero(recent, StockFinancialData::getNetIncome);
                if (latestProfit == null) latestProfit = firstNonZero(recent, StockFinancialData::getOperatingProfit);

                // 산식은 computeGrowthScoreParts/growthTags 단일 출처 (성장주 TOP10 과 공용).
                int[] parts = computeGrowthScoreParts(revGrowth, profitGrowth, peg, latestProfit);
                stock.growth = Math.min(20, parts[0] + parts[1] + parts[2]);
                if (stock.growth > 0) {
                    stock.tags.addAll(growthTags(revGrowth, profitGrowth, peg, latestProfit));
                    calc++;
                }
            } catch (Exception e) {
                log.debug("[종합추천] 성장성 계산 실패 {}: {}", stock.stockCode, e.getMessage());
                miss++;
            }
        }
        log.debug("[종합추천] 성장성: {}건 계산, {}건 데이터부족", calc, miss);
    }

    private static BigDecimal firstNonNull(List<StockFinancialData> rows,
                                            java.util.function.Function<StockFinancialData, BigDecimal> getter) {
        for (StockFinancialData r : rows) {
            BigDecimal v = getter.apply(r);
            if (v != null) return v;
        }
        return null;
    }

    /** 첫 번째 "양수" 값 — 0/음수 placeholder 를 건너뛰고 진짜 값을 찾는다.
     *  0 이나 음수가 비현실적인 필드(PBR·부채비율·자본총계)용. */
    private static BigDecimal firstPositive(List<StockFinancialData> rows,
                                            java.util.function.Function<StockFinancialData, BigDecimal> getter) {
        for (StockFinancialData r : rows) {
            BigDecimal v = getter.apply(r);
            if (v != null && v.signum() > 0) return v;
        }
        return null;
    }

    /** 첫 번째 "0이 아닌" 값 — 0.00 placeholder 만 건너뛰고 음수(적자 등)는 보존한다.
     *  ROE·영업이익처럼 음수가 의미를 갖는 필드용. */
    private static BigDecimal firstNonZero(List<StockFinancialData> rows,
                                           java.util.function.Function<StockFinancialData, BigDecimal> getter) {
        for (StockFinancialData r : rows) {
            BigDecimal v = getter.apply(r);
            if (v != null && v.signum() != 0) return v;
        }
        return null;
    }

    // ==================== ⑦ 리스크 공시 페널티 (-5) ====================
    // riskManagementService.quickDangerCheck 가 DART API 호출이라 종목당 2~3초 소요.
    // 261종목 전체 검사 시 ~10분 소요로 calculate 전체 시간을 사실상 결정.
    // → 추천 후보(상위 30개)만 검사: 30 × 2.5s ≈ 75초로 단축 + TOP10 정확도 유지.
    private void applyRiskPenalty(Map<String, StockScore> scoreMap) {
        List<StockScore> top = scoreMap.values().stream()
                .filter(s -> countValidCategories(s) >= 3)
                .filter(this::notBelowLiquidityFloor)   // 후보가 될 수 없는 종목이 상위 30 자리를 먹지 않게(2026-11-11)
                .sorted(Comparator.comparingInt(StockScore::getNormalizedTotal).reversed())
                .limit(30)
                .collect(Collectors.toList());
        int hit = 0;
        for (StockScore stock : top) {
            try {
                // stockCode 우선 매핑 — DartService corpCode 캐시 hit 으로 정확한 공시 조회.
                if (riskManagementService.quickDangerCheck(stock.stockCode, stock.stockName)) {
                    // composite 총점 raw 합산에서 −5 (수급 캡과 동일하게 3개 지점에서만 차감,
                    // 카테고리 표시값 불변). 5트랙은 이미 score−5 로 실감점.
                    //
                    // ⚠ 예전엔 여기서 valueStability 도 −5 를 함께 걸었는데(2026-08-05 감사에서 제거),
                    // valueStability 는 STRONG+VALUE 보너스 게이트(≥12)라 no-op 이 아니었다. 결과적으로
                    // 공시 1건이 raw −5(≈ −6점)와 보너스 상실(−2)로 이중 계상됐고, "카테고리 표시값
                    // 불변" 규약도 어겼다(valueStability 는 화면에 노출되는 값). riskPenalty 단일 경로로 통일.
                    stock.riskPenalty = 5;
                    stock.tags.add("⚠리스크공시");
                    hit++;
                }
            } catch (Exception ignore) { /* 리스크 조회 실패 시 페널티 안 줌 */ }
        }
        log.info("[종합추천] 리스크 공시 검사: {}건 후보 중 {}건 히트", top.size(), hit);
    }

    // ==================== ① AI전략 (/20) — 후보 발굴 트랙 ====================
    //
    // 위상 명시 (phase 32):
    //   * 본 산식 (toDto / getNormalizedTotal / countValidCategories) 에 aiStrategy 는 포함 안 됨.
    //     v7 (5→4 카테고리) 전환의 핵심 결정 — AI 전략 1·2·3위 시드 +8/+5/+3 은 최종 정렬에
    //     0 영향. delta tie-break (phase 31) 도 4 카테고리 정규화 점수만 본다.
    //   * 그렇다면 왜 scoreMap 에 entry 를 만드나? → "후보 풀 확장기" 로만 동작.
    //     AI 가 발굴한 종목이 scoreMap 에 등록되면, 후속 단계 (실적/수급/기술/섹터/가치) 에서
    //     점수를 부여받을 기회가 생긴다. 다른 카테고리 점수가 0 인 채로 끝나는 종목은
    //     countValidCategories(s) >= 3 필터에서 자연 탈락 → 최종 TOP10 에 노출 안 됨.
    //   * 결과: AI 시드 단독으로는 추천에 오를 수 없고, 발굴된 종목 중 펀더멘털/모멘텀이
    //     동시에 받쳐주는 것만 추천 풀에 진입. "AI가 주관하지 않고 발굴만 한다" 가 의도.
    //   * 만약 향후 AI 점수를 산식에 정식 포함하고 싶으면 TOTAL_CATEGORIES (line 근처) 를
    //     5 로 올리고 countValidCategories / toDto raw 합산에 aiStrategy 추가하면 cap 표 자동
    //     재조정.

    private int scoreAiStrategy(Map<String, StockScore> scoreMap) {
        int scored = 0;
        try {
            var response = aiStrategyService.getAllLatestSnapshots();
            if (response != null && response.getStrategies() != null) {
                for (var entry : response.getStrategies().entrySet()) {
                    List<AiStrategySnapshotDto> stocks = entry.getValue();
                    if (stocks == null || stocks.isEmpty()) continue;
                    for (int i = 0; i < Math.min(3, stocks.size()); i++) {
                        AiStrategySnapshotDto snap = stocks.get(i);
                        if (snap.getStockCode() == null) continue;
                        StockScore score = scoreMap.computeIfAbsent(snap.getStockCode(),
                                k -> new StockScore(k, snap.getStockName()));
                        int rankPoints = (i == 0) ? 8 : (i == 1) ? 5 : 3;
                        int aiBonus = (snap.getAiScore() != null && snap.getAiScore() > 0)
                                ? Math.min(8, snap.getAiScore() * 8 / 100) : 0;
                        int multiBonus = (score.aiStrategy > 0) ? 4 : 0;
                        score.aiStrategy = Math.min(20, score.aiStrategy + rankPoints + aiBonus + multiBonus);
                        score.tags.add(new String[]{"AI전략1위","AI전략2위","AI전략3위"}[i]);
                        if (snap.getChangeRate() != null) score.changeRate = snap.getChangeRate();
                        scored++;
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[종합추천] AI전략 실패: {}", e.getMessage());
            ScheduledJobRun.markFailed("종합추천 AI 전략 점수", e);
        }

        // 폴백: AI전략 0개면 DB 스냅샷에서 복원
        if (scored == 0) {
            try {
                List<RecommendationSnapshot> prev = snapshotRepository.findLatestSnapshot();
                for (RecommendationSnapshot snap : prev) {
                    if (snap.getAiStrategy() > 0) {
                        StockScore score = scoreMap.computeIfAbsent(snap.getStockCode(),
                                k -> new StockScore(k, snap.getStockName()));
                        score.aiStrategy = snap.getAiStrategy();
                        score.tags.add("AI전략(이전)");
                        if (snap.getChangeRate() != null) score.changeRate = snap.getChangeRate();
                        scored++;
                    }
                }
                if (scored > 0) log.info("[종합추천] AI전략 DB폴백: {}종목", scored);
            } catch (Exception e) { /* ignore */ }
        }
        return scored;
    }

    // ==================== ② 실적 (/20) ====================

    private void scoreEarnings(Map<String, StockScore> scoreMap) {
        try {
            var surprises = earningSurpriseService.detectEarningSurprises();
            if (surprises == null) return;
            java.time.LocalDate today = java.time.LocalDate.now();
            int stale = 0;
            for (EarningSurpriseDto s : surprises) {
                if (s.getStockCode() == null) continue;
                String type = s.getSurpriseType() != null ? s.getSurpriseType().toString() : "";
                if (!"POSITIVE".equals(type) && !"TURNAROUND".equals(type)) continue;
                // 노후 가드(2026-08-05 감사) — 인접분기 120일 가드는 두 행 '사이 간격'만 본다.
                // 수집이 멈춘 종목의 수년 전 재무가 매일 "오늘의 흑자전환 20점"으로 붙던 문제.
                if (!isEarningsReportFresh(s.getLatestReportDate(), today)) { stale++; continue; }
                StockScore score = scoreMap.computeIfAbsent(s.getStockCode(),
                        k -> new StockScore(k, s.getStockName()));
                if ("TURNAROUND".equals(type)) {
                    score.earnings = 20;
                    score.tags.add("흑자전환");
                } else {
                    // 직전 분기 대비 — 카드의 '1년 전보다 N%'(RecentQuarterResultService)와 섞이지 않게 기준을 적는다(2026-12-29)
                    double cr = safeDouble(s.getOperatingProfitChangeRate());
                    if (cr >= 100) { score.earnings = 20; score.tags.add("실적급증(직전 분기 +" + (int)cr + "%)"); }
                    else if (cr >= 50) { score.earnings = 16; score.tags.add("실적개선(직전 분기 +" + (int)cr + "%)"); }
                    else if (cr >= 30) { score.earnings = 12; score.tags.add("실적개선(직전 분기 +" + (int)cr + "%)"); }
                    else { score.earnings = 8; score.tags.add("실적소폭↑"); }
                }
            }
            if (stale > 0) {
                log.info("[종합추천] 실적: 재무 노후({}일 초과)로 미채점 {}종목", EARNINGS_MAX_AGE_DAYS, stale);
            }
        } catch (Exception e) {
            log.debug("[종합추천] 실적 실패: {}", e.getMessage());
            ScheduledJobRun.markFailed("종합추천 실적 점수", e);
        }
    }

    // ==================== ③ 수급 (/20) ====================

    private void scoreSupplyDemand(Map<String, StockScore> scoreMap) {
        int fc = 0, ic = 0, topBuy = 0;
        try {
            // 0. 노후 가드 — 수급 테이블 최신일이 직전 거래일보다 오래됐으면(수집 N일 실패) 미채점.
            //    기존엔 MAX(tradeDate) 를 무조건 "당일 수급"처럼 채점해 3일 전 순매수가
            //    당일 순매수 상위(+8)로 들어갔다(§4c — 오래된 데이터를 당일로 위장 금지, 2026-07-28).
            //    수집 정상 시(15:50/18:00 + 기동 catch-up) 최신일은 항상 오늘 또는 직전 거래일이라 무영향.
            java.time.LocalDate latestSupplyDate = investorTradeService.getLatestTradeDate();
            java.time.LocalDate minAcceptable = marketCalendar.minusTradingDays(java.time.LocalDate.now(), 1);
            if (latestSupplyDate == null || latestSupplyDate.isBefore(minAcceptable)) {
                log.warn("[종합추천] 수급 데이터 노후(최신 {} < 허용 {}) — 수급 미채점(§4c)",
                        latestSupplyDate, minAcceptable);
                return;
            }

            // 1. 연속매수 (2일+)
            List<ConsecutiveBuyDto> foreign = investorTradeService.getConsecutiveBuyStocks("FOREIGN", 2);
            if (foreign != null) {
                fc = foreign.size();
                for (ConsecutiveBuyDto cb : foreign) {
                    if (cb.getStockCode() == null) continue;
                    StockScore score = scoreMap.computeIfAbsent(cb.getStockCode(),
                            k -> new StockScore(k, cb.getStockName()));
                    int days = cb.getConsecutiveDays() != null ? cb.getConsecutiveDays() : 2;
                    double avg = safeDouble(cb.getAvgDailyAmount());
                    // 수급 곡선 뒤집기 — 2~3일 정점, 5일+ 는 후반(이미 다 산 후) 으로 가점 ↓.
                    // 5일 연속매수는 외국인이 매물 받아갈 카운터파티 만든 후일 가능성이 높음.
                    int dp = (days >= 5) ? 4 : (days >= 4) ? 6 : (days >= 3) ? 10 : 8;
                    int ab = (avg >= 50) ? 4 : (avg >= 20) ? 2 : (avg >= 5) ? 1 : 0;
                    score.supplyDemand = Math.min(20, score.supplyDemand + dp + ab);
                    String amtStr = avg >= 1 ? String.format("(일%.0f억)", avg) : "";
                    String phase = days >= 5 ? "후반" : (days >= 3 ? "초기" : "시작");
                    score.tags.add("외국인" + days + "일연속" + phase + amtStr);
                    if (cb.getChangeRate() != null) score.changeRate = cb.getChangeRate();
                }
            }
            List<ConsecutiveBuyDto> inst = investorTradeService.getConsecutiveBuyStocks("INSTITUTION", 2);
            if (inst != null) {
                ic = inst.size();
                for (ConsecutiveBuyDto cb : inst) {
                    if (cb.getStockCode() == null) continue;
                    StockScore score = scoreMap.computeIfAbsent(cb.getStockCode(),
                            k -> new StockScore(k, cb.getStockName()));
                    int days = cb.getConsecutiveDays() != null ? cb.getConsecutiveDays() : 2;
                    double avg = safeDouble(cb.getAvgDailyAmount());
                    // 외국인과 동일 — 2~3일 정점, 5일+ 후반 가점 축소.
                    int dp = (days >= 5) ? 3 : (days >= 4) ? 5 : (days >= 3) ? 8 : 6;
                    int ab = (avg >= 50) ? 3 : (avg >= 20) ? 1 : 0;
                    score.supplyDemand = Math.min(20, score.supplyDemand + dp + ab);
                    String phase = days >= 5 ? "후반" : (days >= 3 ? "초기" : "시작");
                    score.tags.add("기관" + days + "일연속" + phase);
                }
            }

            // 2. 당일 순매수 상위 (연속 아니어도 대량 매수면 점수 부여)
            List<InvestorTradeDto> foreignTop = investorTradeService.getTopTradesByInvestor("FOREIGN", "BUY", 10);
            if (foreignTop != null) {
                for (InvestorTradeDto t : foreignTop) {
                    if (t.getStockCode() == null) continue;
                    StockScore score = scoreMap.computeIfAbsent(t.getStockCode(),
                            k -> new StockScore(k, t.getStockName()));
                    if (score.supplyDemand > 0) continue; // 연속매수로 이미 점수 있으면 스킵
                    double amt = safeDouble(t.getNetBuyAmount());
                    // 당일 순매수: 100억+ 8점, 50억+ 6점, 20억+ 4점, 10억+ 2점
                    int pts = (amt >= 100) ? 8 : (amt >= 50) ? 6 : (amt >= 20) ? 4 : (amt >= 10) ? 2 : 0;
                    if (pts > 0) {
                        score.supplyDemand = Math.min(20, score.supplyDemand + pts);
                        score.tags.add(String.format("외국인순매수%.0f억", amt));
                        topBuy++;
                    }
                }
            }
            List<InvestorTradeDto> instTop = investorTradeService.getTopTradesByInvestor("INSTITUTION", "BUY", 10);
            if (instTop != null) {
                for (InvestorTradeDto t : instTop) {
                    if (t.getStockCode() == null) continue;
                    StockScore score = scoreMap.computeIfAbsent(t.getStockCode(),
                            k -> new StockScore(k, t.getStockName()));
                    if (score.supplyDemand > 0) continue;
                    double amt = safeDouble(t.getNetBuyAmount());
                    int pts = (amt >= 100) ? 6 : (amt >= 50) ? 4 : (amt >= 20) ? 3 : (amt >= 10) ? 1 : 0;
                    if (pts > 0) {
                        score.supplyDemand = Math.min(20, score.supplyDemand + pts);
                        score.tags.add("기관순매수");
                        topBuy++;
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[종합추천] 수급 실패: {}", e.getMessage());
            ScheduledJobRun.markFailed("종합추천 수급 점수", e);
        }
        log.info("[종합추천] 수급: 연속(외국인{}건,기관{}건) + 당일상위 {}건", fc, ic, topBuy);
    }

    // ==================== ④ 섹터 (/20) ====================
    // v6: AI 스냅샷 의존 분리.
    // phase31 P1: 시장분위기 보너스 일괄 부여 제거 — 모든 종목에 +2~6 동일 offset 깔면 점수가
    // 아니라 상수 가산이라 변별력 깎임("강세장에 추천 다 떠있다 다음날 다 조정"의 구조적 원인).
    // marketMoodBonus 는 운영 로그에만 노출 (시장 메타 정보).

    /** 국면 기억이 속하는 '오늘' — 테스트가 날을 바꿔 볼 수 있게 뺐다. */
    java.time.LocalDate regimeDay() {
        return java.time.LocalDate.now();
    }

    /**
     * 오늘의 직전 판정(흔들림 방지의 기준) — 같은 날 안에서만 잇는다(2026-12-23, §4.16).
     *
     * <p>이 프로세스가 오늘 처음 판정하는 순간(날이 바뀌었거나 방금 재시작했다)에만 Redis 를 본다: 오늘 날짜에 남긴 판정이 있으면
     * 재시작 전의 것이니 이어 가고, 없으면 기억 없이(SIDEWAYS — 흔들림 방지 가지에 걸리지 않아 fresh 판정이 그대로 채택된다)
     * 시작한다. 어제의 판정은 키가 달라 읽히지 않는다. Redis 가 꺼졌거나 못 읽으면 기억 없이 — 재시작 뒤 새로 판정하던 종전 동작.
     */
    private MarketRegime regimeMemoryOf(java.time.LocalDate today) {
        if (!today.equals(lastRegimeDay)) {
            MarketRegime restored = restoreRegime(today);
            lastRegime = restored != null ? restored : MarketRegime.SIDEWAYS;
            lastRegimeDay = today;
            if (restored != null) {
                log.info("[종합추천] 재시작 전에 오늘 판정한 시장 국면을 되읽었다 — {}(같은 날 안에서만 이어 쓴다)", restored);
            }
        }
        return lastRegime;
    }

    /** 오늘 날짜에 남긴 판정 — 없거나 읽을 수 없으면 null(기억 없음). 여기서 난 예외가 판정 전체를 UNKNOWN 으로 떨어뜨리지 않게 삼킨다. */
    private MarketRegime restoreRegime(java.time.LocalDate day) {
        try {
            String stored = redisCacheService.get(REGIME_CACHE, day.toString(), String.class);
            if (stored == null) return null;
            MarketRegime regime = MarketRegime.valueOf(stored);
            return regime == MarketRegime.UNKNOWN ? null : regime;
        } catch (Exception e) {
            log.warn("[종합추천] 국면 기억을 읽지 못했다 — 기억 없이 새로 판정한다: {}", e.getMessage());
            return null;
        }
    }

    /** 그날의 마지막 판정을 남긴다 — 같은 날 재시작한 서버가 이어 가게. 실패해도 판정은 그대로다. */
    private void rememberRegime(java.time.LocalDate day, MarketRegime regime) {
        try {
            redisCacheService.put(REGIME_CACHE, day.toString(), regime.name(), REGIME_TTL);
        } catch (Exception e) {
            log.warn("[종합추천] 국면 기억을 남기지 못했다 — 재시작하면 새로 판정한다: {}", e.getMessage());
        }
    }

    private MarketRegime scoreSectorMomentum(Map<String, StockScore> scoreMap) {
        // 1. 섹터 로테이션 — 시장 분위기 메타 (점수엔 부여 안 함, 로그용) + phase 34 regime 판정.
        int marketMoodBonus = 0;
        // 기본 UNKNOWN — 섹터 데이터 확보 시에만 실측 regime 으로 바뀐다. 실패 시 SIDEWAYS 로
        // 위장하면 섹터 ×0.90 이 "측정된 횡보장"처럼 적용됨(§4c, 2026-07-28).
        MarketRegime regime = MarketRegime.UNKNOWN;
        try {
            List<SectorRotationDto> rotations = sectorTradingService.getSectorRotation();
            if (rotations != null && !rotations.isEmpty()) {
                // phase 34: 전체 섹터 평균 등락률로 시장 국면 판정. 양봉/INFLOW 필터링 없는 raw 평균
                // 이라야 약세장도 음수로 잡힘.
                // 2026-07-28: avgChangeRate 는 실제로 섹터 내 "상위 5개" 평균이라 하락장에서도 양수
                // (BULL 상방편향 → 전 종목 +4 floor·신규진입 임계 25% 완화 연쇄) — 판정 입력을
                // rawAvgChangeRate(전 종목 평균)로 교체. 표시용 avgChangeRate 는 그대로.
                double overallAvg = rotations.stream()
                        .mapToDouble(r -> safeDouble(r.getRawAvgChangeRate()))
                        .average().orElse(0.0);
                MarketRegime fresh;
                if (overallAvg > 1.0) fresh = MarketRegime.BULL;
                else if (overallAvg < -1.0) fresh = MarketRegime.BEAR;
                else fresh = MarketRegime.SIDEWAYS;

                // phase 35: hysteresis dead band 0.5 — 임계 근처 흔들림(예: -1.1% 한 번 찍었다고
                // BULL→BEAR 즉시 전환) 방지. 강한 반전(avg ±1.0 통과 + dead band 위반)은 한 번에 전환.
                //  · 직전 BULL AND avg > -0.5  → BULL 유지
                //  · 직전 BEAR AND avg < +0.5  → BEAR 유지
                //  · 그 외                      → fresh 판정 채택
                //  · 기억은 같은 날 안에서만(2026-12-23, §4.16) — 날이 바뀐 첫 판정은 기억 없이 fresh, 같은 날 재시작은 이어 간다
                java.time.LocalDate today = regimeDay();
                MarketRegime previous = regimeMemoryOf(today);
                if (previous == MarketRegime.BULL && overallAvg > -0.5) regime = MarketRegime.BULL;
                else if (previous == MarketRegime.BEAR && overallAvg < 0.5) regime = MarketRegime.BEAR;
                else regime = fresh;
                lastRegime = regime;
                rememberRegime(today, regime);

                log.info("[종합추천] 시장 국면: {} (전체 섹터 평균 {}%, hysteresis prev={}, fresh={})",
                        regime, String.format("%.2f", overallAvg), previous, fresh);

                // 기존 marketMoodBonus (로그용) — 양봉/INFLOW 만 본 강세 강도
                List<SectorRotationDto> topSectors = rotations.stream()
                        .filter(r -> safeDouble(r.getAvgChangeRate()) > 0 || "INFLOW".equals(r.getFlowDirection()))
                        .sorted(Comparator.comparing(r -> safeDouble(r.getAvgChangeRate()), Comparator.reverseOrder()))
                        .limit(10)
                        .collect(Collectors.toList());
                if (!topSectors.isEmpty()) {
                    double avg = topSectors.stream().mapToDouble(r -> safeDouble(r.getAvgChangeRate())).average().orElse(0);
                    if (avg > 2.0) marketMoodBonus = 6;
                    else if (avg > 1.0) marketMoodBonus = 4;
                    else if (avg > 0.3) marketMoodBonus = 2;
                }
            }
        } catch (Exception e) {
            log.warn("[종합추천] 섹터 로테이션 실패 — regime UNKNOWN(가중 미적용): {}", e.getMessage());
            ScheduledJobRun.markFailed("종합추천 섹터 점수", e);
        }

        // 2. 등락률 — 전 종목 '마감 확정된 마지막 봉'의 등락률(2026-10-07, 사용자 결정 '추천으로'). 예전엔 후보 출처마다 시각이 달랐다:
        //    수급 후보는 투자자 매매 행 값(직전 거래일), AI 후보는 AI 스냅샷이 만들어진 시점 값(오늘 10시 스윙·어제 18시 가치 등, 스냅샷
        //    어디에든 있으면 그 값이 우선), 실적만으로 들어온 후보는 출처가 없어 가점 0. 기술 채점과 같은 봉을 쓰므로 장중엔 전 종목이
        //    직전 거래일 등락률로 같다 — 마감 전 봉은 저장되지 않아 오늘 급등이 과열 감점에서 빠지니 가점에서도 빠져야 추격 편향이 없다.
        // ⚠ Gemini 테마 가산(테마 개수로 최대 +10)은 2026-10-06 점수에서 뺐다(사용자 결정) — Gemini 무료 한도가 하루 20회
        //   (한국 16시 초기화)라 장중 회차엔 테마가 거의 안 붙고, 같은 종목이 한도 상태에 따라 섹터 축 +10(100점 환산 +12.5)을
        //   받거나 못 받았다. 테마는 AI 전략 화면 표시용으로만 남는다. 10/1 "LLM 은 점수·순위를 바꾸지 않는다"와 같은 원칙 —
        //   되살리지 말 것(RecommendationGeminiThemeTest). 이 날이 종합추천 섹터 축의 표본 경계다.
        Map<String, SettledChange> settledChange = settledChangeRates(scoreMap.keySet());

        // 3. 종목별 섹터 점수 — 종목 등락률만 (시장분위기 일괄 가산 제거 P1, Gemini 테마 가산 제거 2026-10-06).
        int scored = 0;
        for (StockScore stock : scoreMap.values()) {
            int ss = 0;
            // 종목 자체 등락률 보너스 — 마지막 확정 봉 기준(모르면 가점 없음, 후보가 실어 온 값으로 메우지 않는다).
            // 같은 값을 후보에 실어 둔다 — 동점 순서('덜 오른 종목 우선')도 이 값 하나로 견준다(2026-10-19).
            SettledChange sc = settledChange.get(stock.stockCode);
            stock.settledChangeRate = sc != null ? sc.rate() : null;
            stock.settledChangeDate = sc != null ? sc.date() : null;
            BigDecimal cr = stock.settledChangeRate;
            if (cr != null) {
                double v = cr.doubleValue();
                if (v > 3.0) ss += 4;
                else if (v > 1.5) ss += 3;
                else if (v > 0.5) ss += 2;
                else if (v > 0) ss += 1;
            }
            // phase 37: BULL regime 일 때 모든 종목에 sector +4 일괄 부여 (phase 31b 부분 복원).
            // BULL 검증된 강세장에서는 시장이 종목 전반에 우호적이라는 시그널 자체가 점수에 들어가야
            // 추천 풀이 형성됨. 변별력 일부 손실 vs 추천 풀 회복 trade-off — 운영 데이터(LG디스플레이
            // sector 4점, 75 미달) 기반 조정. BEAR/SIDEWAYS 에서는 일괄 가산 없음(phase 31b 유지).
            // ⚠ phase 38: 이 +4 floor 위에 applyRegimeWeights 가 ×1.20 까지 곱해 섹터가 이중 가산되던
            //   문제로 BULL 섹터 승수는 1.0 으로 내림. floor(여기) 만 유지. 둘 다 키우지 말 것.
            if (regime == MarketRegime.BULL) {
                ss += 4;
            }
            // 장중이면 최소 2점 (시장 열림 = 기본 모멘텀)
            if (ss == 0 && isTradingHours(LocalDateTime.now())) {
                ss = 2;
            }
            if (ss > 0) {
                stock.sectorMomentum = Math.min(20, ss);
                scored++;
            }
        }
        log.info("[종합추천] 섹터: {}종목 부여, 시장분위기 +{}", scored, marketMoodBonus);
        return regime;
    }

    /**
     * 종목별 '마감 확정된 마지막 봉'의 등락률 — 섹터 점수(등락률 가점) 단일 출처(2026-10-07).
     *
     * <p>기술 채점과 같은 봉을 쓴다: 저장된 최신 봉이고, 직전 거래일보다 오래되면 노후라 모름(null). 마감 전 봉은 저장되지
     * 않으므로({@code StockAnalysisService.isSettledBar}) 장중엔 전 종목이 직전 거래일 등락률이다. 조회 실패는 빈 맵 — 가점 없음(§4c).
     */
    /** 마지막 확정 봉의 등락률과 그 날짜. */
    record SettledChange(BigDecimal rate, java.time.LocalDate date) {}

    private Map<String, SettledChange> settledChangeRates(Collection<String> codes) {
        if (codes == null || codes.isEmpty()) return Map.of();
        java.time.LocalDate today = java.time.LocalDate.now();
        java.time.LocalDate cutoff;
        try {
            cutoff = marketCalendar.minusTradingDays(today, 1);
        } catch (Exception e) {
            log.warn("[종합추천] 거래일 달력 조회 실패 — 섹터 등락률 노후 가드 미적용: {}", e.getMessage());
            cutoff = null;
        }
        Map<String, StockPriceHistory> latest = new HashMap<>();
        try {
            for (StockPriceHistory b : priceHistoryRepository.findByStockCodesSince(new ArrayList<>(codes), today.minusDays(14))) {
                if (b == null || b.getStockCode() == null || b.getTradeDate() == null) continue;
                latest.merge(b.getStockCode(), b, (a, c) -> c.getTradeDate().isAfter(a.getTradeDate()) ? c : a);
            }
        } catch (Exception e) {
            log.warn("[종합추천] 섹터 등락률(확정 봉) 조회 실패 — 가점 없음: {}", e.getMessage());
            ScheduledJobRun.markFailed("종합추천 섹터 등락률", e);
            return Map.of();
        }
        Map<String, SettledChange> out = new HashMap<>();
        for (StockPriceHistory b : latest.values()) {
            if (cutoff != null && b.getTradeDate().isBefore(cutoff)) continue;   // 노후 = 모름
            if (b.getChangeRate() != null) out.put(b.getStockCode(), new SettledChange(b.getChangeRate(), b.getTradeDate()));
        }
        return out;
    }

    // ==================== ⑤ 기술적 (/20) ====================

    private void scoreTechnical(Map<String, StockScore> scoreMap) {
        int calc = 0, fallback = 0, skip = 0, stale = 0;
        // 부족 종목은 모아뒀다가 비동기로 수집 (API 응답 블로킹 방지)
        List<String> needsCollection = new ArrayList<>();

        // N+1 제거: 종목별 fetch → 1쿼리 배치 (100 종목 → 100쿼리에서 1쿼리로)
        // findByStockCodesSince 는 ORDER BY stockCode ASC, tradeDate DESC 보장.
        // 60 거래일 ≈ 약 90 캘린더일이지만 안전 마진으로 120일.
        List<String> allCodes = scoreMap.values().stream()
                .map(s -> s.stockCode)
                .collect(Collectors.toList());
        Map<String, List<StockPriceHistory>> historyMap;
        try {
            List<StockPriceHistory> all = priceHistoryRepository.findByStockCodesSince(
                    allCodes, java.time.LocalDate.now().minusDays(120));
            historyMap = all.stream().collect(Collectors.groupingBy(StockPriceHistory::getStockCode));
        } catch (Exception e) {
            log.warn("[종합추천] priceHistory 일괄 조회 실패: {}", e.getMessage());
            ScheduledJobRun.markFailed("종합추천 기술 점수 — 일봉 조회", e);
            historyMap = java.util.Collections.emptyMap();
        }

        // 허용 최소 거래일 — 직전 거래일보다 오래된 히스토리는 미채점. 달력 조회 실패 시 null(fail-open).
        java.time.LocalDate staleCutoff = null;
        try {
            staleCutoff = marketCalendar.minusTradingDays(java.time.LocalDate.now(), 1);
        } catch (Exception e) {
            log.warn("[종합추천] 거래일 달력 조회 실패 — 기술 노후 가드 미적용: {}", e.getMessage());
        }

        for (StockScore stock : new ArrayList<>(scoreMap.values())) {
            try {
                List<StockPriceHistory> history = historyMap.getOrDefault(stock.stockCode, java.util.Collections.emptyList());
                // 60건 초과는 컷 — 기존 PageRequest.of(0, 60) 동등 의미 (이미 tradeDate DESC 정렬됨)
                if (history.size() > 60) history = history.subList(0, 60);
                // 거래대금 하한용 20일 평균(2026-11-11) — 이미 읽은 봉으로, 추가 조회 없음. 봉 노후면 판정 불가(null).
                stock.avgTradedValueEok = LiquidityFloor.avgTradedValueEok(history, staleCutoff);

                // 노후 가드(2026-08-05 감사) — 수급 채점엔 있던 가드가 기술엔 없어서, 수집이 끊긴
                // 종목의 두 달 전 봉으로 RSI·MA·5일누적·과열 페널티가 전부 과거 시점 기준으로
                // 계산됐다. 오래된 히스토리는 미채점(§4c) + 재수집 예약.
                if (!isPriceHistoryFresh(history, staleCutoff)) {
                    needsCollection.add(stock.stockCode);
                    skip++;
                    stale++;
                    continue;
                }

                if (history == null || history.size() < 5) {
                    needsCollection.add(stock.stockCode);
                    // 즉시 폴백 점수 부여 — 그 종목의 마지막 확정 봉 등락률로(2026-10-19). 예전엔 후보가 실어 온 등락률
                    // (수급 행·AI 스냅샷 시점 등 출처마다 시각이 다르다)을 써서, 저장된 확정 봉이 있는데도 다른 시각 값으로 매겼다.
                    // 노후 가드를 통과했으니 history.get(0) 이 직전 거래일 이후의 확정 봉이다(DESC). 등락률을 모르면 최소 3점(종전).
                    BigDecimal lastSettled = (history == null || history.isEmpty()) ? null : history.get(0).getChangeRate();
                    if (lastSettled != null) {
                        double cr = lastSettled.doubleValue();
                        stock.technical = (cr > 2.0) ? 8 : (cr > 0) ? 5 : (cr > -2.0) ? 3 : 1;
                    } else {
                        stock.technical = 3; // 등락률 없어도 최소 3점 (validCount에 포함)
                    }
                    stock.tags.add("기술(간편)");
                    fallback++;
                    continue;
                }

                // ⚠ TechnicalIndicatorService 는 "index 0이 최신" (tradeDate DESC) 가정.
                // ASC 로 넘기면 MA/RSI/골든크로스 가 가장 오래된 N일치로 계산되는 critical 버그.
                List<BigDecimal> prices = history.stream()
                        .sorted(Comparator.comparing(StockPriceHistory::getTradeDate).reversed())
                        .map(StockPriceHistory::getClosePrice)
                        .filter(Objects::nonNull)
                        .collect(Collectors.toList());
                if (prices.size() < 5) { skip++; continue; }

                TechnicalIndicatorsDto ind = technicalIndicatorService.calculate(prices);
                if (ind == null) { skip++; continue; }

                int ts = 0;
                Integer bss = ind.getBuySignalStrength();
                if (bss != null) ts += Math.min(12, bss * 12 / 100);

                BigDecimal rsi = ind.getRsi14();
                if (rsi != null) {
                    double rv = rsi.doubleValue();
                    if (rv >= 45 && rv <= 55) ts += 3;
                    else if (rv >= 40 && rv <= 60) ts += 2;
                    else if (rv >= 30 && rv < 40) ts += 2;
                    else if (rv < 30) ts += 1;
                }

                boolean gc = Boolean.TRUE.equals(ind.getIsGoldenCross());
                boolean au = Boolean.TRUE.equals(ind.getIsArrangedUp());
                if (gc && au) ts += 5; else if (gc) ts += 3; else if (au) ts += 2;

                // 5일 누적 등락률 — 과열 판정 + P2 신규 진입 감점에서 사용
                Double fiveDayPct = null;
                if (prices.size() >= 6) {
                    BigDecimal fiveAgo = prices.get(5);
                    if (fiveAgo != null && fiveAgo.signum() > 0) {
                        double pct = prices.get(0).subtract(fiveAgo).doubleValue()
                                / fiveAgo.doubleValue() * 100.0;
                        stock.fiveDayReturn = pct;
                        fiveDayPct = pct;
                    }
                }
                boolean breakout = Boolean.TRUE.equals(ind.getIsBreakout());
                Double rsiVal = rsi != null ? rsi.doubleValue() : null;

                // 과열 페널티 — 추격매수 방지. 산식은 overheatPenalty() 단일 출처(테스트 대상).
                // ts 가 음수로 떨어지면 technical=0 → validCount 에서 빠져 추천 탈락(의도).
                ts -= overheatPenalty(rsiVal, breakout, fiveDayPct);
                if (rsiVal != null && rsiVal >= OVERHEAT_RSI_MIN) {
                    stock.tags.add("⚠RSI" + rsi.intValue() + "과열");
                }
                if (breakout) {
                    stock.tags.add("⚠볼린저상단돌파");
                }
                if (fiveDayPct != null && fiveDayPct >= OVERHEAT_5D_MIN) {
                    stock.tags.add("⚠5일+" + fiveDayPct.intValue() + "%과열");
                }

                stock.technical = Math.min(20, Math.max(0, ts));
                if (gc) stock.tags.add("골든크로스");
                else if (au) stock.tags.add("정배열");
                if (rsi != null && rsi.intValue() < 35) stock.tags.add("RSI" + rsi.intValue());
                calc++;
            } catch (Exception e) { skip++; }
        }
        log.debug("[종합추천] 기술: {}건 계산, {}건 폴백, {}건 스킵(봉 노후 {})", calc, fallback, skip, stale);
        this.lastTechnicalStale = stale;

        // 거래정지·상폐 종목은 받아도 결과에서 빠진다 — 상폐 코드는 봉이 영영 안 생겨 계산마다 다시 예약됐다(2026-11-05 실측 6종목, DART 행으로 후보 풀에 들어온다)
        needsCollection.removeIf(code -> !stockStatusService.isActive(code));

        // 부족 종목 비동기 수집 (다음 calculate() 호출 시 사용 가능). 앞 계산이 예약해 아직 받는 중인 종목은 다시 예약하지 않는다.
        if (!needsCollection.isEmpty()) {
            List<String> toCollect = new ArrayList<>();
            for (String code : needsCollection) {
                if (priceHistoryCollecting.add(code)) toCollect.add(code);
            }
            int already = needsCollection.size() - toCollect.size();
            if (toCollect.isEmpty()) {
                log.info("[종합추천] 가격히스토리 부족 {}종목 — 전부 앞 계산이 수집 중", needsCollection.size());
                return;
            }
            log.info("[종합추천] 가격히스토리 부족 {}종목 → 비동기 수집 예약 {}종목{}", needsCollection.size(), toCollect.size(),
                    already > 0 ? " (앞 계산이 수집 중 " + already + ")" : "");
            final java.time.LocalDate summaryCutoff = staleCutoff;
            Runnable job = () -> {
                long started = System.currentTimeMillis();
                try {
                    for (String code : toCollect) {
                        try {
                            stockAnalysisService.collectPriceHistory(code);
                        } catch (Exception e) {
                            log.debug("[종합추천] 가격히스토리 수집 예외 {}: {}", code, e.getMessage());
                        } finally {
                            priceHistoryCollecting.remove(code);
                        }
                    }
                } finally {
                    priceHistoryCollecting.removeAll(toCollect);   // 중간에 빠져나가도 예약을 남기지 않는다
                }
                // 끝났다는 요약 한 줄 — 종목별 저장 로그는 DEBUG(§5, 2026-10-07). 수집기는 실패(예외·빈 응답)를 삼키므로
                // 결과는 저장된 봉으로 센다(2026-10-19) — 예전 '(예외 N)' 은 늘 0 이라 KIS 장애에도 성공처럼 보였다.
                long secs = (System.currentTimeMillis() - started) / 1000;
                List<String> missing;
                try {
                    missing = notFreshAfterCollect(toCollect, latestBarDates(toCollect), summaryCutoff);
                } catch (Exception e) {
                    log.info("[종합추천] 가격히스토리 비동기 수집 끝 — {}종목 · {}초 (결과 확인 실패: {})", toCollect.size(), secs, e.getMessage());
                    return;
                }
                int fresh = toCollect.size() - missing.size();
                // 같은 날 같은 목록이면 경고는 한 번(§5) — 거래정지 등으로 KIS 가 일봉을 주지 않는 종목이 후보에 남으면 계산마다(약 35분)
                // 같은 경고가 나서 'KIS 응답 이상'으로 읽혔다(11/2~11/3 같은 3종목으로 13줄, 2026-11-03). 목록이 바뀌면 다시 알린다.
                String key = java.time.LocalDate.now() + "|" + String.join(",", missing);
                boolean newList = !key.equals(lastStaleCollectKey.getAndSet(key));
                String missingNote = missing.isEmpty() ? ""
                        : newList ? " · 봉 안 생긴 종목: " + codesPreview(missing, 10)
                        : " · 봉 안 생긴 " + missing.size() + "종목(오늘 앞 수집과 같은 목록)";
                if (fresh * 2 < toCollect.size() && newList) {
                    log.warn("[종합추천] 가격히스토리 비동기 수집 끝 — {}종목 중 최신 봉 {}종목뿐 · {}초{} (같은 목록이면 오늘은 다시 경고하지 않는다 — "
                                    + "계속 남는 종목은 거래정지 등으로 KIS 가 일봉을 주지 않는 종목일 수 있고, 목록이 바뀌거나 커지면 KIS 응답부터 확인)",
                            toCollect.size(), fresh, secs, missingNote);
                } else {
                    log.info("[종합추천] 가격히스토리 비동기 수집 끝 — {}종목 중 최신 봉 {}종목 · {}초{}", toCollect.size(), fresh, secs, missingNote);
                }
            };
            try {
                new Thread(job, "price-history-collector").start();
            } catch (Throwable t) {
                priceHistoryCollecting.removeAll(toCollect);
                log.warn("[종합추천] 가격히스토리 수집 스레드 시작 실패 — 다음 계산이 다시 예약: {}", t.getMessage());
            }
        }
    }

    /** 종목별 저장된 최신 봉 날짜(최근 2주) — 수집 결과 요약용. */
    private Map<String, java.time.LocalDate> latestBarDates(List<String> codes) {
        Map<String, java.time.LocalDate> out = new HashMap<>();
        for (StockPriceHistory b : priceHistoryRepository.findByStockCodesSince(codes, java.time.LocalDate.now().minusDays(14))) {
            if (b == null || b.getStockCode() == null || b.getTradeDate() == null) continue;
            out.merge(b.getStockCode(), b.getTradeDate(), (a, c) -> c.isAfter(a) ? c : a);
        }
        return out;
    }

    // ==================== ⑥ 실시간 교차검증 (상세페이지 정합성) ====================

    /**
     * 랭킹 점수와 상세페이지 점수의 괴리 방지
     * - 실시간 시세로 MA20 대비 확인 (priceHistory 비동기 수집 문제 해결)
     * - 기술지표 재검증: 골든크로스 등 오래된 태그 제거
     * - 수급 괴리 (주가↑ + 기관/외인 매도): 수급 페널티 + 경고 태그
     */
    private void applyRealtimeChecks(Map<String, StockScore> scoreMap) {
        int ma20Penalty = 0, divergencePenalty = 0, tagFixed = 0;

        // 상위 후보 — TOP10 노출 + 후보군 11~20위까지 검증해 다음 회차 승격 시 정확도 ↑
        // validCount 게이트는 최종 필터(≥3, coverage 75%)와 동일하게 — ≥4 잔재(구 필터 시절)를 두면
        // vc=3 종목이 교차검증(MA20·낡은 태그 제거·수급 괴리) 없이 TOP10 에 노출된다.
        List<StockScore> topCandidates = scoreMap.values().stream()
                .filter(s -> countValidCategories(s) >= 3)
                .filter(this::notBelowLiquidityFloor)   // 하한 미달은 후보가 아니다 — 상위 20 검증 자리를 먹지 않게(2026-11-11)
                .sorted(Comparator.comparingInt(StockScore::getNormalizedTotal).reversed())
                .limit(20)
                .collect(Collectors.toList());

        if (topCandidates.isEmpty()) return;

        // 상위 10개 시세 — 캐시(메모리+DB)만 사용. MA20(20일 평균) 비교는 5분 캐시로도 충분 정확.
        // KIS 직접 호출하던 기존 방식은 calculate 가 30초+ 걸리는 주범(rate limit 큐잉)이었음.
        List<String> codes = topCandidates.stream().map(s -> s.stockCode).collect(Collectors.toList());
        Map<String, StockPriceDto> priceMap;
        try {
            priceMap = stockPriceService.getStockPricesFromCacheOnly(codes);
        } catch (Exception e) {
            log.warn("[종합추천] 시세 조회 실패 (교차검증 스킵): {}", e.getMessage());
            ScheduledJobRun.markFailed("종합추천 교차검증 — 시세 조회", e);
            return; // 시세 조회 실패 시 교차검증 자체를 스킵 (기존 점수 유지)
        }

        // N+1 제거: 종목별 priceHistory fetch → 1쿼리 배치 (10 종목 → 10쿼리에서 1쿼리로)
        Map<String, List<StockPriceHistory>> historyByCode;
        try {
            List<StockPriceHistory> all = priceHistoryRepository.findByStockCodesSince(
                    codes, java.time.LocalDate.now().minusDays(50));
            historyByCode = all.stream().collect(Collectors.groupingBy(StockPriceHistory::getStockCode));
        } catch (Exception e) {
            log.warn("[종합추천] priceHistory 일괄 조회 실패 (교차검증 스킵): {}", e.getMessage());
            ScheduledJobRun.markFailed("종합추천 교차검증 — 일봉 조회", e);
            return;
        }

        for (StockScore stock : topCandidates) {
            try {
                StockPriceDto livePrice = priceMap.get(stock.stockCode);

                // 1. MA20 하회 체크 — 실시간 현재가 vs priceHistory MA20
                List<StockPriceHistory> history = historyByCode.getOrDefault(stock.stockCode, java.util.Collections.emptyList());
                // 60봉까지 사용(2026-08-05 감사) — 25봉이면 MA60 이 산출되지 않아 정배열 재검증이
                // 구조적으로 100% 실패했다. 상위 쿼리가 이미 120일치를 로드해 뒀으므로 추가 조회는 없다.
                if (history.size() > ARRANGEMENT_MIN_BARS) history = history.subList(0, ARRANGEMENT_MIN_BARS);
                if (history != null && history.size() >= 20) {
                    List<BigDecimal> prices = history.stream()
                            .sorted(Comparator.comparing(StockPriceHistory::getTradeDate))
                            .map(StockPriceHistory::getClosePrice)
                            .filter(Objects::nonNull)
                            .collect(Collectors.toList());

                    if (prices.size() >= 20) {
                        BigDecimal ma20Sum = BigDecimal.ZERO;
                        for (int i = prices.size() - 20; i < prices.size(); i++) {
                            ma20Sum = ma20Sum.add(prices.get(i));
                        }
                        BigDecimal ma20 = ma20Sum.divide(BigDecimal.valueOf(20), 0, java.math.RoundingMode.HALF_UP);

                        // 실시간 현재가 우선, 없으면 최근 종가 사용
                        BigDecimal checkPrice = (livePrice != null && livePrice.getCurrentPrice() != null)
                                ? livePrice.getCurrentPrice()
                                : prices.get(prices.size() - 1);

                        if (checkPrice.compareTo(ma20) < 0) {
                            int penalty = Math.min(stock.technical, 8);
                            stock.technical = Math.max(0, stock.technical - penalty);
                            stock.tags.add("⚠MA20하회");
                            ma20Penalty++;
                            log.debug("[종합추천] MA20 페널티: {} (현재가:{} < MA20:{}, 기술 -{}점)",
                                    stock.stockName, checkPrice, ma20, penalty);
                        }

                        // 2. 기술지표 재검증 — 골든크로스/정배열 태그가 실제와 맞는지 확인
                        // ⚠ TechnicalIndicatorService 는 "index 0이 최신" (DESC) 가정. 위 prices 는 ASC 라
                        //   reverse 새 리스트로 넘겨야 골든크로스/RSI/MA가 가장 최근 N일 기준으로 계산됨.
                        List<BigDecimal> pricesDesc = new ArrayList<>(prices);
                        java.util.Collections.reverse(pricesDesc);
                        TechnicalIndicatorsDto freshIndicators = technicalIndicatorService.calculate(pricesDesc);
                        if (freshIndicators != null) {
                            boolean gcNow = Boolean.TRUE.equals(freshIndicators.getIsGoldenCross());
                            boolean auNow = Boolean.TRUE.equals(freshIndicators.getIsArrangedUp());

                            // 골든크로스 태그 있는데 실제로는 아닌 경우 → 태그 제거 + 페널티
                            if (stock.tags.contains("골든크로스") && !gcNow) {
                                stock.tags.remove("골든크로스");
                                stock.technical = Math.max(0, stock.technical - 3);
                                tagFixed++;
                                log.debug("[종합추천] 골든크로스 태그 제거: {} (실제 GC=false)", stock.stockName);
                            }
                            // 봉이 60개 미만이면 MA60 산출 불가 = 판정 보류(§4c). 예전엔 이 조건 없이
                            // null→false 로 단정해 정배열 종목이 무조건 강등됐다(2026-08-05 감사).
                            if (canVerifyArrangement(history) && stock.tags.contains("정배열") && !auNow) {
                                stock.tags.remove("정배열");
                                stock.technical = Math.max(0, stock.technical - 2);
                                tagFixed++;
                            }
                        }
                    }
                }

                // 3. 수급-가격 괴리: 주가 상승 + 수급 점수 없음 → 개인 주도 의심. 실시간 시세가 있을 때만 판정한다(2026-10-19) —
                //    예전엔 없으면 후보가 실어 온 등락률(AI 스냅샷 시점·수급 행 등 다른 시각)로 −3 을 매겼다. 모르면 판정하지 않는다(§4c).
                BigDecimal cr = livePrice != null ? livePrice.getChangeRate() : null;
                if (cr != null && cr.doubleValue() > 1.0 && stock.supplyDemand <= 0) {
                    stock.technical = Math.max(0, stock.technical - 3);
                    stock.tags.add("⚠수급괴리");
                    divergencePenalty++;
                    log.debug("[종합추천] 수급 괴리: {} (등락률:+{}% but 수급 점수:{})",
                            stock.stockName, cr, stock.supplyDemand);
                }
            } catch (Exception e) {
                log.debug("[종합추천] 실시간 체크 실패: {} - {}", stock.stockName, e.getMessage());
            }
        }

        if (ma20Penalty > 0 || divergencePenalty > 0 || tagFixed > 0) {
            log.info("[종합추천] 실시간 교차검증: MA20페널티 {}건, 수급괴리 {}건, 태그보정 {}건",
                    ma20Penalty, divergencePenalty, tagFixed);
        }
    }

    // ==================== ⑦ 신규 진입 감점 (phase31 P2) ====================

    /**
     * 어제 스냅샷 밖에서 갑자기 등장 + 5일 누적 +15% 이상 → 추격 패턴으로 보고 감점.
     * <p>의도: tie-break delta desc(P0-3)는 "어제 60 → 오늘 78" 같은 <b>추천 풀 안에서</b>의 가속을
     * 우대하는 반면, P2 는 "어제 추천 풀 밖(점수 부족 or 데이터 없음)에서 오늘 갑자기 진입한 종목이
     * 동시에 5일 +15% 이상 올랐다면" 추격 매수 신호로 간주해 감점.
     * <p>페널티는 technical 카테고리에서 -5 (음수 클램프). technical=0 이 되면 validCount 에서
     * 빠져 자연 탈락. P0-1 의 5일 +20%+ 페널티와는 중첩 가능 (의도 — 신규 + 더 가속이면 더 큰 페널티).
     * <p>prevScoreMap 비어있는 콜드스타트는 스킵 (모든 종목이 "신규" 로 잘못 분류되는 거 방지).
     * <p><b>phase 36</b>: BULL 이면 5일 +15% 가 정상 추세에서도 흔해(운영 데이터 2026-05-14: 46건
     * 무차별 페널티 → STRONG_BUY 0건) 완전 비활성했었음.
     * <p><b>phase 38</b>: 완전 비활성 대신 <b>BULL 임계를 +25%(극단 급등)로 상향</b> — 소수의 진짜 추격성
     * 신규만 감점하고 정상 추세 종목 풀은 보존(완전 비활성 시 BULL 에서 추격 무방비였던 점 보완).
     */
    private void applyNewEntryPenalty(Map<String, StockScore> scoreMap,
                                       Map<String, Integer> prevScoreMap,
                                       MarketRegime regime) {
        if (prevScoreMap.isEmpty()) return;
        final double threshold = newEntryPenaltyThreshold(regime);
        int penalized = 0;
        for (StockScore stock : scoreMap.values()) {
            if (prevScoreMap.containsKey(stock.stockCode)) continue;     // 어제 추천 풀 안
            if (stock.fiveDayReturn < threshold) continue;                // 5일 누적 미달
            if (stock.technical <= 0) continue;                            // 이미 0 이면 의미 없음
            stock.technical = Math.max(0, stock.technical - 5);
            stock.tags.add("⚠신규+5일+" + (int) stock.fiveDayReturn + "%");
            penalized++;
        }
        if (penalized > 0) {
            log.info("[종합추천] 신규 진입 감점: {}건 (어제 스냅샷 밖 + 5일 +{}%↑, regime={})",
                    penalized, (int) threshold, regime);
        }
    }

    /** 신규 진입 감점 5일 누적 임계 — BULL 은 25%(극단만), 그 외 15%. P38 테스트 대상. */
    static double newEntryPenaltyThreshold(MarketRegime regime) {
        return regime == MarketRegime.BULL ? 25.0 : 15.0;
    }

    // ==================== ⑧ 시장 국면 적응형 가중치 (phase 34) ====================

    /**
     * 시장 국면에 따라 카테고리 점수 multiplier 적용.
     *
     * <p>의도: 강세장은 모멘텀 (수급/기술/섹터) 비중을 높이고, 약세장은 펀더멘털 (실적/가치) 우선.
     * SIDEWAYS 는 기본이지만 섹터만 0.90 배 — phase 31b 의 "섹터 1분 스냅샷 → 30분 추천" 시간
     * 척도 불일치를 부분 보정 (외부 피드백 반영).
     *
     * <p><b>phase 36</b>: BULL multiplier 폭 ±0.20 → ±0.10 으로 좁힘. 운영 데이터(2026-05-14
     * BULL 강세장)에서 max 71 / STRONG_BUY 0건 부작용 확인 후 — earnings 0.90→0.95 (강한 실적
     * 종목 깎는 거 완화), sector 0.90→1.00 (BULL 은 시장이 이미 강한 거 검증된 상태라 보정 불필요).
     * BEAR/SIDEWAYS 는 데이터 없어 그대로 유지.
     *
     * <p><b>phase 37</b>: phase 36 후에도 max 67/STRONG_BUY 0건. LG디스플레이 sector=4 가 병목.
     * BULL sectorMomentum 1.00 → 1.20 으로 추가 우대했다가, <b>phase 38 에서 1.00 으로 원복</b>
     * (scoreSectorMomentum 의 BULL +4 floor 와 이중가산 — CLAUDE.md §4 "BULL 섹터 가산은 하나만").
     *
     * <p>multiplier 표 (phase 38 현행 — 코드가 진실의 원천):
     * <pre>
     *   regime       earnings   supplyDemand  technical   sectorMomentum
     *   BULL         × 0.95     × 1.10        × 1.05      × 1.00      ← phase 38: 이중가산 제거(×1.20 재도입 금지)
     *   BEAR         × 1.20     × 0.85        × 0.90      × 0.80
     *   SIDEWAYS     × 1.00     × 1.00        × 1.00      × 0.90      ← 섹터만 시간 척도 보정
     * </pre>
     *
     * <p>각 카테고리 점수는 카테고리 만점(20) 안에서 clamp — 정규화 분모(실제 만점 rawScoreMax)는 그대로라 승수가 만점을 넘기지 않는다.
     * 결과적으로 multiplier > 1 효과는 만점 종목엔 작고, 중간 점수(10~15) 종목에 가장 크게 나타남.
     *
     * <p>비활성화: multiplier 를 1.0/1.0/1.0/1.0 으로 모두 바꾸면 즉시 disable.
     */
    private void applyMarketRegimeWeighting(Map<String, StockScore> scoreMap, MarketRegime regime) {
        // SIDEWAYS + 섹터만 0.9 라 SIDEWAYS 도 변화 있음. 그래도 BULL/BEAR 만 명시 태그.
        String tag = switch (regime) {
            case BULL -> "regime:BULL";
            case BEAR -> "regime:BEAR";
            default -> null;
        };
        for (StockScore s : scoreMap.values()) {
            int[] w = applyRegimeWeights(s.earnings, s.supplyDemand, s.technical, s.sectorMomentum, regime);
            s.earnings = w[0];
            s.supplyDemand = w[1];
            s.technical = w[2];
            s.sectorMomentum = w[3];
            if (tag != null) s.tags.add(tag);
        }
        log.info("[종합추천] regime weighting 적용: {}", regime);
    }

    private static int clampCategory(int v) {
        return Math.max(0, Math.min(20, v));
    }

    /**
     * 수급 캡 적용값 — A안(P1-6, 역상관 방어). 순수 함수(경계값 테스트 대상).
     *
     * <p>{@code cap < 0 || cap >= 20} 이면 무캡(원값 반환) = 가역 비활성. 그 외엔 {@code min(supplyDemand, cap)}.
     * validCount 는 캡 <b>이전</b> 값(&gt;0)으로 세므로 캡을 적용해도 validCount 는 불변(풀 게이트 무영향).
     * 표시용 category 값에는 적용하지 않는다 — 오직 composite 총점 raw 합산에서만 호출.
     */
    static int cappedSupply(int supplyDemand, int cap) {
        if (cap < 0 || cap >= 20) return supplyDemand;
        return Math.min(supplyDemand, cap);
    }

    // ==================== N/A & Util ====================

    private int countValidCategories(StockScore s) {
        // 종합 추천은 "현재 매수 신호" 트랙 — 4 카테고리 (실적·수급·기술·섹터).
        // AI전략 / 저평가(가치) 는 별도 트랙으로 분리:
        //   - AI전략: 후보 발굴/태그 용도로만 유지
        //   - 저평가: /api/recommendation/value-top10 별도 endpoint 로 노출
        return validCount(s.earnings, s.supplyDemand, s.technical, s.sectorMomentum);
    }

    /**
     * DB 복원(loadFromDb) 경로 validCount — compute 경로({@link #countValidCategories})와 동일하게
     * 4 core 카테고리(실적·수급·기술·섹터)만 센다. valueStability/growth 는 별도 트랙(가치·성장)
     * 점수라 분모(80=4×20)에 없다 — 여기서 세면 재시작 복원 시 같은 스냅샷의 validCount 표시가
     * 갈라진다(compute 4개 vs 복원 5개). 테스트 대상.
     */
    static int restoredValidCount(RecommendationSnapshot s) {
        return validCount(s.getEarnings(), s.getSupplyDemand(), s.getTechnical(), s.getSectorMomentum());
    }

    /** 유효 카테고리 수(>0인 4개 중 몇 개). P1-5 테스트 대상 — validCount≥3 채택 컷의 분모. */
    static int validCount(int earnings, int supplyDemand, int technical, int sectorMomentum) {
        int c = 0;
        if (earnings > 0) c++;
        if (supplyDemand > 0) c++;
        if (technical > 0) c++;
        if (sectorMomentum > 0) c++;
        return c;
    }

    /**
     * STRONG+VALUE 가산 — total≥75 AND valueStability≥12 이면 +2(상한 100, Math.min). P1-5 테스트 대상.
     * ※ 게이트가 75(이미 STRONG_BUY)라 <b>등급은 절대 안 바뀐다</b> — BUY(55~74)를 STRONG_BUY로 승격시키지 않는다.
     *   목적은 "STRONG_BUY ∩ 강한 가치" 종목을 정렬 상위로 올리고 STRONG+VALUE 태그를 부여하는 것(phase 34).
     */
    static int strongValueBonus(int total, int valueStability) {
        if (total >= STRONG_BUY_THRESHOLD && valueStability >= STRONG_VALUE_THRESHOLD) {
            return Math.min(100, total + STRONG_VALUE_BONUS);
        }
        return total;
    }

    // 과열 페널티 임계 — 태그 표시 임계와 동일(가장 낮은 차감 구간). overheatPenalty() 와 동기.
    static final double OVERHEAT_RSI_MIN = 70.0;
    static final double OVERHEAT_5D_MIN = 15.0;

    /**
     * 과열(추격매수) 페널티 — technical 점수에서 차감할 점수(양수). P1-5 패턴 테스트 대상.
     *
     * <p>RSI·볼린저 상단 돌파·5일 누적 등락률을 단일 출처로 합산. ts 에서 빼며, ts 가 음수면
     * technical=0 → validCount 에서 빠져 추천 탈락(의도). BULL 강세장에서도 적용된다(섹터 가산과 별개).
     *
     * <p><b>phase 38 임계 강화</b>: 기존 RSI≥75 -5 / 5일≥20% -5 단일 임계는 임계 바로 아래
     * (RSI 72·5일 18%) 과열주를 무페널티로 통과시켜 발굴 상위에 노출하는 문제가 있었다.
     * 단계별로 바꿔 임계 바로 아래 구간도 잡고 극과열은 더 크게 차감한다(기존 임계의 차감폭은 유지):
     * RSI 70/75/80 → 3/5/8, 5일 15/20/30% → 3/5/8.
     *
     * @param rsi RSI14 (null 허용)
     * @param isBreakout 볼린저 밴드 상단 돌파 여부
     * @param fiveDayReturn 5거래일 누적 등락률 % (null 허용)
     * @return 차감 점수(0 이상)
     */
    static int overheatPenalty(Double rsi, boolean isBreakout, Double fiveDayReturn) {
        int p = 0;
        if (rsi != null) {
            if (rsi >= 80.0) p += 8;
            else if (rsi >= 75.0) p += 5;
            else if (rsi >= 70.0) p += 3;
        }
        if (isBreakout) p += 3;
        if (fiveDayReturn != null) {
            if (fiveDayReturn >= 30.0) p += 8;
            else if (fiveDayReturn >= 20.0) p += 5;
            else if (fiveDayReturn >= 15.0) p += 3;
        }
        return p;
    }

    /**
     * 발굴 TOP10 정렬 comparator. 테스트 대상.
     *
     * <p>tie-break 우선순위:
     * <ol>
     *   <li>normalized total desc</li>
     *   <li>delta(오늘 - 어제) desc — 추천 풀 안에서 막 가속한 종목 우선</li>
     *   <li>마지막 확정 봉 등락률({@code settledChangeRate}) <b>asc</b> — 점수·delta 동률이면 <b>덜 오른 종목</b> 우선(추격 인상 완화).
     *       기존엔 desc(많이 오른 종목 우선)라 "이미 많이 올랐다"가 상위 노출 요인이었음(phase 38 약화). 2026-10-19 부터 섹터
     *       점수와 같은 확정 봉 값 — 예전엔 후보가 실어 온 등락률이라 종목마다 다른 시각(수급 행·AI 스냅샷 시점)을 견줬다.</li>
     * </ol>
     *
     * <p>⚠ <b>차트 타이밍 승격 시 점검(P2-12, 작업5)</b>: 3차 tie-break(changeRate asc, "덜 오른 종목")는
     * 차트 타이밍 눌림목 신호(정배열 안에서 "이미 빠진 자리" 진입)와 <b>같은 방향</b>이다. 현재는 차트 타이밍이
     * 발굴/매수후보 momentum 랭킹과 <b>완전 분리(unverified 베타)</b>라 무관하지만, P2-12 검증 통과로 타이밍을
     * 매수후보 랭킹에 <b>편입/승격</b>하면 이 comparator 와 <b>이중 작용</b>(덜 오른 종목 과대 가중) 위험이 있다.
     * 승격 PR 에서 반드시 점검할 것 — 여기에 타이밍 점수를 섞지 말 것.
     */
    static Comparator<StockScore> recommendationComparator(Map<String, Integer> prevScoreMap) {
        return Comparator.comparingInt(StockScore::getNormalizedTotal).reversed()
                .thenComparing((StockScore s) -> {
                    // prev 부재(어제 풀 밖 신규 진입) = delta 0 — 기존엔 prev=0 취급이라 신규가
                    // 항상 최대 delta 로 tie 를 이기는 신규 편향(추격 방향)이 있었다(2026-07-28).
                    // delta 는 "추천 풀 안에서의 가속"만 우대한다는 P0-3 의도대로.
                    Integer prev = prevScoreMap.get(s.stockCode);
                    return prev != null ? s.getNormalizedTotal() - prev : 0;
                }, Comparator.reverseOrder())
                // 마지막 확정 봉 등락률 asc — 점수·delta 동률이면 덜 오른 종목 우선(추격 인상 완화, phase 38).
                // 섹터 점수와 같은 값(scoreSectorMomentum 이 채운다, 2026-10-19) — 후보가 실어 온 changeRate 는 출처마다
                // 시각이 달라(수급 행 = 직전 거래일, AI = 스냅샷 시점) 같은 줄에서 다른 날을 견줬다.
                // 결측은 MAX_VALUE 로 두어 <b>맨 뒤</b>로 보낸다(2026-08-05 감사). 예전엔 0.0 으로
                // 대체해 "등락률을 모르는 종목"이 "0% 상승"으로 최상위에 놓였다. 모르는 것을 '덜 올랐다'고 우대하지 않는다(§4c).
                .thenComparing(s -> s.settledChangeRate != null ? s.settledChangeRate.doubleValue() : Double.MAX_VALUE);
    }

    /**
     * 시장 국면별 카테고리 가중 + clamp[0,20]. P1-5 테스트 대상 — BULL/BEAR 승수 반영 확인.
     *
     * <p><b>phase 38</b>: BULL 섹터 승수 1.20 → 1.0. BULL 에서는 scoreSectorMomentum 이 이미
     * 전 종목에 +4 floor 를 더하는데, 그 위에 ×1.20 을 또 곱해 섹터가 <b>이중 가산</b>되던 문제
     * (오른 종목일수록 섹터 점수가 부풀어 발굴 상위 노출)를 해소. floor(+4)는 추천 풀 안정용으로
     * 유지하고, 증폭(×1.20)만 제거 — "둘 중 하나만" 남기는 절충. BEAR/SIDEWAYS 는 불변.
     *
     * @return [earnings, supplyDemand, technical, sectorMomentum] 가중·clamp 결과
     */
    static int[] applyRegimeWeights(int earnings, int supplyDemand, int technical, int sectorMomentum,
                                    MarketRegime regime) {
        double wE, wSD, wTC, wSC;
        switch (regime) {
            case BULL -> { wE = 0.95; wSD = 1.10; wTC = 1.05; wSC = 1.00; }
            case BEAR -> { wE = 1.20; wSD = 0.85; wTC = 0.90; wSC = 0.80; }
            case SIDEWAYS -> { wE = 1.00; wSD = 1.00; wTC = 1.00; wSC = 0.90; }
            // UNKNOWN(측정 실패) — 가중 미적용. SIDEWAYS 의 섹터 0.90 은 "측정된 횡보장" 보정이라
            // 미측정에 적용하면 §4c 위반(결측을 판정값으로 위장).
            default ->   { wE = 1.00; wSD = 1.00; wTC = 1.00; wSC = 1.00; }
        }
        return new int[] {
                clampCategory((int) Math.round(earnings * wE)),
                clampCategory((int) Math.round(supplyDemand * wSD)),
                clampCategory((int) Math.round(technical * wTC)),
                clampCategory((int) Math.round(sectorMomentum * wSC)),
        };
    }

    private List<RecommendationDto> loadFromDb() {
        try {
            List<RecommendationSnapshot> snapshots = snapshotRepository.findLatestSnapshot();
            if (snapshots.isEmpty()) return Collections.emptyList();
            List<RecommendationDto> result = snapshots.stream().map(s -> {
                // validCount = compute 경로(countValidCategories)와 동일하게 4 core 카테고리만.
                // 기존엔 여기서 valueStability(>0)를 추가로 세어, 같은 스냅샷이 장중엔 "유효 4개"
                // → 재시작 복원 후 "유효 5개"로 갈라지는 표시 불일치가 있었다(2026-07-11 감사).
                int vc = restoredValidCount(s);
                return RecommendationDto.builder()
                    .stockCode(s.getStockCode()).stockName(s.getStockName())
                    .totalScore(s.getTotalScore())
                    .aiStrategy(s.getAiStrategy()).earnings(s.getEarnings())
                    .supplyDemand(s.getSupplyDemand()).technical(s.getTechnical())
                    .sectorMomentum(s.getSectorMomentum())
                    // 복원 경계 변환: NULL=NA → DTO sentinel(-1) — UI "—" 표시 계약 불변.
                    .valueStability(s.getValueStability() != null ? s.getValueStability() : NA)
                    // growth 도 동일 변환 — 기존엔 복원 시 growth 를 아예 안 실어 int 기본값 0
                    // ("0/20" 오표시)이 되던 누락을 NA 로 정정(§4c).
                    .growth(s.getGrowth() != null ? s.getGrowth() : NA)
                    .validCount(vc)
                    .tags(s.getTags() != null && !s.getTags().isBlank()
                            ? Arrays.asList(s.getTags().split(",")) : Collections.emptyList())
                    // 저장된 등락률은 어느 날 기준인지 남지 않는다(예전 행은 후보가 실어 온 값) — 싣지 않고, 실시간 시세가 있으면
                    // buildResponse 가 채운다(2026-10-19). 시각을 모르는 값을 '오늘' 등락률처럼 보이지 않게.
                    .changeRate(null).build();
            }).toList();
            result = applyLiquidityFloorToRestored(result);
            cachedTop5 = result;
            cacheTime = snapshots.get(0).getSnapshotAt();
            cachedLiquidityStats = null;   // 저장된 목록 — 그때 하한으로 몇 종목을 뺐는지는 모른다
            log.info("[종합추천] DB복원 {}건 (시점: {})", result.size(), cacheTime);
            return result;
        } catch (Exception e) {
            log.error("[종합추천] DB로드 실패: {}", e.getMessage());
            ScheduledJobRun.markFailed("종합추천 저장분 조회", e);
            return Collections.emptyList();
        }
    }

    private String getSnapshotTimeLabel() {
        return snapshotTimeLabel(cacheTime);
    }

    /**
     * DB 스냅샷 폴백의 기준 시각 라벨(순수). 예전엔 무조건 "기준 (종가)"를 붙여 11:30·14:00 장중 스냅샷도 '종가'로 보였다
     * (2026-10-02 관제실 "10/02 14:00 기준 (종가)"). 스냅샷 시각만 정직하게 적는다.
     */
    static String snapshotTimeLabel(LocalDateTime snapshotAt) {
        if (snapshotAt != null) return snapshotAt.format(TIME_FMT) + " 스냅샷 기준";
        return "이전 데이터";
    }

    private double safeDouble(BigDecimal bd) { return bd != null ? bd.doubleValue() : 0.0; }

    private boolean isTradingHours(LocalDateTime now) {
        DayOfWeek dow = now.getDayOfWeek();
        if (dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY) return false;
        // 평일 공휴일도 장이 아니다(2026-10-07) — 요일만 봐서 대체공휴일 10/5 에 getTop5 가 백그라운드 계산을 돌려 일봉 595종목을
        // KIS 로 받았고 화면엔 '실시간'으로 보였다. 달력은 휴장일 단일 출처(§4c). 달력 없이 조립된 경우(테스트)는 종전 판정.
        if (marketCalendar != null && marketCalendar.isMarketClosed(now.toLocalDate())) return false;
        LocalTime time = now.toLocalTime();
        return time.isAfter(LocalTime.of(8, 0)) && time.isBefore(LocalTime.of(20, 5));
    }

    /**
     * 추천 점수 산출에 사용되는 카테고리 수 — 시그널 추가/삭제 시 이 상수만 조정.
     * 현재: earnings + supplyDemand + technical + sectorMomentum (가치/AI전략 분리).
     */
    private static final int TOTAL_CATEGORIES = 4;

    /**
     * 섹터 점수의 실제 최댓값 — 종목 등락률 가점 최대 4(scoreSectorMomentum) + 강세장(BULL) 일괄 +4.
     * Gemini 테마 가산(최대 +10)은 2026-10-06 에 뺐다. 섹터 규칙을 바꾸면 이 값도 같이(SectorScoreMaxTest 가 대조한다).
     */
    static final int SECTOR_SCORE_MAX = 8;

    /** 수급이 총점에 더하는 최댓값 — 수급 캡(A안) 기본값(recommendation.supply-demand-cap=10)과 같다. */
    static final int SUPPLY_CONTRIBUTION_MAX = 10;

    /**
     * 원점수(raw) 만점 = 실적 20 + 수급 10 + 기술 20 + 섹터 8 = 58(2026-11-10).
     * 수급 캡 flag 를 꺼도 고정이다 — 캡은 raw 기여만 바꾼다(A안 불변식). 캡을 끄면 수급이 20 까지 더해져 100 에서 멈출 수 있다.
     */
    static final int RAW_SCORE_MAX = 20 + SUPPLY_CONTRIBUTION_MAX + 20 + SECTOR_SCORE_MAX;

    /**
     * 유효 카테고리 수별 점수 정규화 — 0~100 스케일링 + 커버리지 페널티.
     *
     * <p><b>스케일링(2026-11-10, 사용자 결정 '만점 58로 환산')</b>: scaled = raw × 100 / {@link #RAW_SCORE_MAX}.
     * 예전엔 4 카테고리 × 20 = 80 으로 나눴는데, 수급 캡(7/6, 기여 최대 10)과 Gemini 테마 가산 제거(10/6, 섹터 최대 8)로
     * 실제 만점이 58 이 되어 <b>최고 72점 — 강력 매수(75)는 원천적으로 나올 수 없었고</b> 매수 컷(55)은 만점의 76% 를 요구했다
     * (11/9 하락장 종합판단 최고 43점, 10/27 이후 장중 스냅샷 후보는 11/4 17:00 의 2종목뿐). 이제 75/55 가 원래 뜻(만점의 75%·55%)이다.
     *
     * <p><b>커버리지 페널티(그대로)</b>: 결측 카테고리가 있으면(vc &lt; 4) 최대 vc × 25 이고, 강력 매수(75)에는 닿지 않는다(최대 74).
     * 예전 분모 80 에서 결측 1개(vc=3)의 실효 최댓값은 75(세 항목 전부 20점일 때만)였는데 섹터 최대가 8 이 된 뒤로는 실제로 닿을 수 없었다.
     * 새 분모에선 결측 1개로도 쉽게 75 를 넘어(11/10 08:03 파세코 — 수급 결측, 실적 19·기술 20·섹터 8 → 81) 막는다:
     * 강력 매수는 네 항목이 다 있을 때만.
     */
    static int normalizeScore(int raw, int validCount) { // P1-4/5: 테스트 가능하도록 package-private
        if (validCount <= 0) return 0;
        int scaled = raw * 100 / RAW_SCORE_MAX;
        if (validCount >= TOTAL_CATEGORIES) return Math.min(100, scaled);
        int coverageCap = Math.min(validCount * 100 / TOTAL_CATEGORIES, STRONG_BUY_THRESHOLD - 1);
        return Math.min(coverageCap, scaled);
    }

    private RecommendationDto toDto(StockScore s) {
        int vc = countValidCategories(s);
        // 4 카테고리 합산 — 가치/AI전략 분리. 수급은 캡 적용값(A안, P1-6). 표시값은 아래 .supplyDemand 에서 원값 유지.
        // 리스크 공시 페널티(-5)도 raw 에서만 차감 — 필터/getNormalizedTotal 과 동일 3지점.
        int raw = Math.max(0, s.earnings + cappedSupply(s.supplyDemand, SUPPLY_DEMAND_CAP)
                + s.technical + s.sectorMomentum - s.riskPenalty);
        int total = normalizeScore(raw, vc);
        // phase 34: STRONG_BUY + 강한 가치 교집합 가산 (정렬용 getNormalizedTotal 과 일관성 유지)
        if (total >= STRONG_BUY_THRESHOLD && s.valueStability >= STRONG_VALUE_THRESHOLD) {
            s.tags.add("STRONG+VALUE");
        }
        total = strongValueBonus(total, s.valueStability);

        return RecommendationDto.builder()
                .stockCode(s.stockCode).stockName(s.stockName)
                .totalScore(total)
                .aiStrategy(s.aiStrategy > 0 ? s.aiStrategy : NA)
                .earnings(s.earnings > 0 ? s.earnings : NA)
                .supplyDemand(s.supplyDemand > 0 ? s.supplyDemand : NA)
                .technical(s.technical > 0 ? s.technical : NA)
                .sectorMomentum(s.sectorMomentum > 0 ? s.sectorMomentum : NA)
                // valueStability 만 -1(데이터 자체 없음) 과 0(데이터 있음·점수 0) 구분.
                // -1 → NA, 0 → "0/20" 표기 (가치주 기준 미달).
                .valueStability(s.valueStability >= 0 ? s.valueStability : NA)
                // growth 도 valueStability 와 동일 NA(-1) 시맨틱.
                .growth(s.growth >= 0 ? s.growth : NA)
                .validCount(vc)
                .tags(new ArrayList<>(s.tags))
                // 표시 등락률 = 마지막 확정 봉 등락률 + 그 날짜(2026-10-19) — 실시간 시세가 있으면 buildResponse 가 덮는다
                .changeRate(s.settledChangeRate)
                .changeRateBasisDate(s.settledChangeRate != null ? s.settledChangeDate : null)
                .avgTradedValueEok(LiquidityFloor.displayEok(s.avgTradedValueEok)).build();
    }

    // ==================== Inner Classes ====================

    static class StockScore {  // package-private: recommendationComparator 테스트 접근
        String stockCode, stockName;
        int aiStrategy = 0, earnings = 0, supplyDemand = 0, technical = 0, sectorMomentum = 0;
        // valueStability — 다른 카테고리와 달리 "데이터 자체 없음" 과 "데이터 있으나 점수 0" 구분.
        // -1 = financial_data row 없음(NA), 0+ = row 있음 (점수 0이면 가치주 기준 미달, UI에 "0/20" 표기).
        int valueStability = -1;
        // growth(성장성) — valueStability 와 동일한 NA(-1) 시맨틱. 매출·이익 성장률 + PEG 기반.
        // 가치(저평가)와 분리된 별도 LONG 트랙: 시클리컬/성장주가 밸류 지표로 저평가되는 한계 보완.
        // valueStability 처럼 totalScore 산식엔 미포함 (별도 표시 factor).
        int growth = -1;
        Set<String> tags = new LinkedHashSet<>();
        // 후보가 실어 온 등락률 — 출처마다 시각이 다르다(수급 행 = 직전 거래일, AI = 스냅샷 시점, 실적만 = 없음).
        // 표시·스냅샷 저장용(buildResponse 가 캐시 시세로 덮는다). 점수·순서에는 쓰지 않는다.
        BigDecimal changeRate;
        // 마지막 확정 봉 등락률 — scoreSectorMomentum 이 settledChangeRates 로 채운다(모르면 null). 섹터 점수·동점 순서 단일 출처.
        BigDecimal settledChangeRate;
        // 그 확정 봉의 날짜 — 후보 카드 등락률의 기준일(2026-10-19). 등락률을 모르면 null.
        java.time.LocalDate settledChangeDate;
        // phase31 P2 — 5거래일 누적 등락률 (%). scoreTechnical 에서 채움. 신규 진입 감점에 사용.
        double fiveDayReturn = 0.0;
        // 리스크 공시 페널티(0 또는 5) — applyRiskPenalty 에서 설정. composite raw 합산
        // 3지점(필터/toDto/getNormalizedTotal)에서만 차감, 카테고리 표시값은 불변(수급 캡 A안과 동일 패턴).
        int riskPenalty = 0;
        // 20거래일 평균 거래대금(억 원) — scoreTechnical 이 채운다. 모르면 null(하한 판정 불가 = 통과)(2026-11-11).
        BigDecimal avgTradedValueEok;
        StockScore(String code, String name) { stockCode = code; stockName = name; }

        int getNormalizedTotal() {
            // 4 카테고리 합산 — AI전략 / 저평가 분리 (별도 트랙).
            int v = 0, sum = 0;
            if (earnings > 0) { v++; sum += earnings; }
            // A안(P1-6): 수급은 캡 적용값으로 합산(역상관 방어). validCount(v)는 캡 전 >0 판정이라 불변.
            if (supplyDemand > 0) { v++; sum += cappedSupply(supplyDemand, SUPPLY_DEMAND_CAP); }
            if (technical > 0) { v++; sum += technical; }
            if (sectorMomentum > 0) { v++; sum += sectorMomentum; }
            // 리스크 공시 페널티 — toDto/필터와 동일 3지점 차감(랭킹·표시 일관)
            int total = normalizeScore(Math.max(0, sum - riskPenalty), v);
            // phase 34: STRONG_BUY + 강한 가치 교집합 가산 (toDto 와 일관성)
            if (total >= STRONG_BUY_THRESHOLD && valueStability >= STRONG_VALUE_THRESHOLD) {
                total = Math.min(100, total + STRONG_VALUE_BONUS);
            }
            return total;
        }
    }

    @Getter @Setter @Builder @NoArgsConstructor @AllArgsConstructor
    public static class RecommendationDto {
        private String stockCode, stockName;
        private int totalScore, aiStrategy, earnings, supplyDemand, technical, sectorMomentum, valueStability, growth, validCount;
        private List<String> tags;
        // 표시 등락률 — 마지막 확정 봉 등락률(기준일 = changeRateBasisDate), 실시간 시세(캐시)가 있으면 그 값(기준일 null)(2026-10-19).
        // 예전엔 후보가 실어 온 값(수급 행 = 직전 거래일, AI = 스냅샷 시점)이라 캐시가 없으면 다른 시각 값이 '오늘' 등락률처럼 보였다.
        private BigDecimal changeRate;
        private java.time.LocalDate changeRateBasisDate;
        private BigDecimal currentPrice;
        // 받아 둔 시세가 없을 때 마지막 확정 봉의 종가 — 날짜는 changeRateBasisDate(등락률과 같은 봉)(2026-12-30). 현재가가 아니다. 표시 전용.
        private BigDecimal closePrice;
        // 그 봉이 KRX 종가로 굳었는가 — false 면 저녁 시세(다음 거래일 아침까지), 기준일이 없으면 null(2026-12-30). 표시 전용.
        private Boolean closeFinal;
        // 20거래일 평균 거래대금(억 원, 소수 둘째 자리) — 종합추천(2026-11-11, DB 스냅샷 복원 목록은 null)과 저평가(2026-12-28). 모르면 null.
        private BigDecimal avgTradedValueEok;
        // 저평가 TOP 10 전용 — 4 항목 점수 분해 (UI 막대 그래프용). 종합 추천은 모두 null.
        private Integer valuePbrScore;             // 0~8
        private Integer valueRoeCombinedScore;     // 0~5
        private Integer valueDebtScore;            // 0~4
        private Integer valueProfitEquityScore;    // 0~3
        // 저평가 TOP 10 전용 — 동점 순서를 정한 PER·PBR(양수만, 모르면 null)(2026-11-10). 상위 10 이 전부 만점(20점)이라
        // 순서는 PER → PBR 로 정해지는데 카드엔 그 값이 없어 왜 1위인지 알 수 없었다. 표시 전용.
        private BigDecimal valuePer;
        private BigDecimal valuePbr;
        // 저평가 TOP 10 전용 — 받아 둔 시세가 없을 때 재무 수집 때의 주가와 그 시점('12/30 아침')(2026-12-30). 현재가가 아니다. 표시 전용.
        private BigDecimal valuePrice;
        private String valuePriceBasis;
        // 저평가 TOP 10 전용 — 저장된 주가로 본 20·60거래일 등락(%, 소수 첫째 자리)(2026-12-30). 모르거나 주식 수가 바뀌었으면 null. 표시 전용.
        private BigDecimal return20d;
        private BigDecimal return60d;
        // 저평가 TOP 10 전용 — 시가총액(억 원, 보통주). 모르면 null(2026-11-19). 작은 회사인지 큰 회사인지 카드에서 보이게. 표시 전용.
        private BigDecimal valueMarketCapEok;
        // 성장주 TOP 10 전용 — 3 항목 점수 분해 (UI 막대 그래프용). 그 외 트랙은 null.
        private Integer growthRevScore;            // 0~7 (매출성장률)
        private Integer growthProfitScore;         // 0~8 (이익성장률)
        private Integer growthPegScore;            // 0~5 (PEG)
        // 낙폭과대 반등 TOP 10 전용 — 3 항목 점수 분해. 그 외 트랙은 null.
        private Integer oversoldRsiScore;          // 0~8 (RSI 과매도)
        private Integer oversoldDropScore;         // 0~7 (MA20 이격도/낙폭)
        private Integer oversoldReboundScore;      // 0~5 (반등 조짐: 양봉+거래량)
    }

    @Getter
    public static class Top5Response {
        private final List<RecommendationDto> items;
        private final String dataTime;
        private final boolean realtime;
        private final Map<String, Integer> delta;
        private final boolean dataAvailable;

        public Top5Response(List<RecommendationDto> items, String dataTime, boolean realtime,
                            Map<String, Integer> delta, boolean dataAvailable) {
            this.items = items;
            this.dataTime = dataTime;
            this.realtime = realtime;
            this.delta = delta;
            this.dataAvailable = dataAvailable;
        }

        public Top5Response(List<RecommendationDto> items, String dataTime, boolean realtime,
                            Map<String, Integer> delta) {
            this(items, dataTime, realtime, delta, true);
        }

        static Top5Response unavailable() {
            return new Top5Response(Collections.emptyList(), "", false, Collections.emptyMap(), false);
        }

        // 거래대금 하한(2026-11-11) — 하한(억 원, 꺼져 있으면 null) · 하한으로 뺀 컷 통과 종목 수 · 하한까지 통과한 후보 수.
        // 뒤의 둘은 이 목록을 만든 계산을 알 때만(DB 스냅샷 복원 목록이면 null — 모른다).
        private Double minAvgTradedValueEok;
        private Integer belowLiquidityFloorCount;
        private Integer candidateCount;

        // 저평가 목록 전용(2026-12-28) — 거래대금을 언제 기준으로 순위 몇 위까지 쟀는가. 아직 재지 못했으면 둘 다 null.
        private java.time.LocalDate tradedBasisDate;
        private Integer tradedDepth;

        void applyTradedCoverage(ValueTradedValueService.Coverage coverage) {
            this.tradedBasisDate = coverage == null ? null : coverage.basisDate();
            this.tradedDepth = coverage == null ? null : coverage.depth();
        }

        public void applyLiquidity(Double floorEok, LiquidityStats stats) {
            this.minAvgTradedValueEok = floorEok;
            this.belowLiquidityFloorCount = stats != null && stats.floorEok() != null ? stats.below() : null;
            this.candidateCount = stats != null ? stats.candidates() : null;
        }
    }
}
