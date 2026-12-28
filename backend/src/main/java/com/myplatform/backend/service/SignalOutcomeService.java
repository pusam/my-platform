package com.myplatform.backend.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.myplatform.backend.aspect.ScheduledJobRun;
import com.myplatform.backend.dto.SignalAccuracyDto;
import com.myplatform.backend.dto.SignalAccuracyDto.SignalStat;
import com.myplatform.backend.dto.SignalCompareDto;
import com.myplatform.backend.dto.SignalTimeseriesDto;
import com.myplatform.backend.dto.StockPriceDto;
import com.myplatform.backend.entity.SignalOutcome;
import com.myplatform.backend.repository.SignalOutcomeRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 시그널 적중률 추적.
 *
 * 1) {@link #record} — 시그널 생성 시 호출 (RecommendationService 등이 통합).
 *    동일 (시그널/종목/날짜) 중복 INSERT 방지 — 같은 날 여러 번 발생해도 첫 시점만 기록.
 * 2) {@link #evaluatePendingSignals} — 매일 batchScheduler 가 호출. 3일 이상 지난 unevaluated
 *    항목의 현재 가격을 조회해 변동률 + hit 채움. hit 기준: +3% 이상.
 * 3) {@link #getAccuracy} — 최근 N일 시그널 타입별 적중률 / 평균 변동률 통계.
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class SignalOutcomeService {

    private final SignalOutcomeRepository repository;
    private final StockPriceService stockPriceService;
    // V31 — 시그널 record 시 당일 재료 캐시 스냅샷 (best-effort, Gemini 호출 없음).
    private final com.myplatform.backend.repository.StockCatalystRepository catalystRepository;
    // V32 — 시장 국면 스냅샷 (python-backend pykrx, 1h 캐시·best-effort). ObjectProvider 로 null-safe.
    private final org.springframework.beans.factory.ObjectProvider<MarketRegimeClient> regimeProvider;
    // V41 — RVOL 스냅샷 (시세 cache-only + 가격히스토리, best-effort). ObjectProvider 로 null-safe.
    private final org.springframework.beans.factory.ObjectProvider<RvolService> rvolProvider;
    // V46 — 변동성 국면 스냅샷 (VKOSPI 백분위, best-effort·게이트 모드와 독립). ObjectProvider 로 null-safe.
    private final org.springframework.beans.factory.ObjectProvider<VolatilityRegimeService> volRegimeProvider;
    // V49 — 추세 채널 스냅샷 (30거래일 회귀 채널, best-effort). ObjectProvider 로 null-safe.
    private final org.springframework.beans.factory.ObjectProvider<com.myplatform.backend.repository.StockPriceHistoryRepository> priceHistoryProvider;
    // V50 — KOSPI 지수(0001) 채널 스냅샷 (6h 캐시·종목무관·best-effort). ObjectProvider 로 null-safe.
    // ⚠ KospiChannelService 는 이 record() 경로 전용 소비자다(KospiChannelService javadoc 소비자 제약).
    private final org.springframework.beans.factory.ObjectProvider<KospiChannelService> kospiChannelProvider;
    // KOSPI 지수 가격 조회용 — phase 20 alpha 계산.
    // ObjectProvider 로 받아 KIS 미설정 환경에서도 null-safe.
    private final org.springframework.beans.factory.ObjectProvider<KoreaInvestmentService> kisProvider;
    // phase 33: STRONG_BUY 평균 alpha 음수 지속 시 risk 채널 헬스 알림. ObjectProvider 로 받아
    // 텔레그램 미설정 환경(예: 로컬 테스트)에서도 null-safe.
    private final org.springframework.beans.factory.ObjectProvider<TelegramNotificationService> telegramProvider;
    // 작업2(V36) — insertOutcomeIsolated(REQUIRES_NEW) 를 프록시 경유로 호출하기 위한 자기참조.
    // 자기호출(this.method())은 트랜잭션 어드바이스를 우회하므로 ObjectProvider(lazy)로 프록시를 받는다.
    private final org.springframework.beans.factory.ObjectProvider<SignalOutcomeService> selfProvider;
    // 크론 dead-man switch — 19:30 평가 성공 심박 기록(best-effort). null-safe(단위테스트 미주입 보존).
    private final org.springframework.beans.factory.ObjectProvider<BatchHeartbeatService> heartbeatProvider;
    // "3거래일 후" 컷오프 계산용 — 달력일 minusDays(3)는 금요일 시그널이 1거래일 만에 평가되는 왜곡.
    private final org.springframework.beans.factory.ObjectProvider<MarketCalendarService> calendarProvider;
    // 무작위 대조군(base rate) — 보드 시그널 기록 시 같은 날 짝을 하나 남긴다(P2-19 ④ 해소).
    private final org.springframework.beans.factory.ObjectProvider<ControlGroupService> controlGroupProvider;
    // 현재 산식 표본 시작일(단일 출처, 2026-10-01) — 미주입(단위테스트)이면 미정.
    private final org.springframework.beans.factory.ObjectProvider<SignalSampleBoundary> sampleBoundaryProvider;
    private volatile LocalDate lastAlphaAlertDate = null;
    /** 위 날짜를 재시작 뒤에도 이어 준다(2026-12-28) — 없거나 장애면 메모리만 쓰던 종전 동작. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RedisCacheService redisCacheService;

    /** 현재 산식 표본 경계 — 빈 미가용이면 미정(UNSET). 화면·관제실이 같은 값을 쓴다. */
    public SignalSampleBoundary.Boundary sampleBoundary() {
        SignalSampleBoundary b = sampleBoundaryProvider == null ? null : sampleBoundaryProvider.getIfAvailable();
        return b == null ? SignalSampleBoundary.Boundary.UNSET : b.current();
    }

    private static final int EVALUATION_DELAY_DAYS = 3;
    /** 1회 배치 평가 상한 — 종목당 KIS 2콜이 트랜잭션 안에서 돌아 백로그가 크면 커넥션 장기 점유. */
    private static final int MAX_EVAL_PER_RUN = 300;
    /**
     * 평가 give-up 창(달력일) — signalDate 가 이보다 오래된 미평가 행은 큐에서 제외(2026-07-28).
     * 상폐·거래정지로 시세를 영영 못 얻는 행이 ASC 정렬 머리에서 상한(300)을 다 먹으면 신규 시그널이
     * 평가되지 않는 고사(starvation) 방지. 3거래일 평가 예정 + ~8회 재시도 여유. 포기 행은
     * evaluatedAt=NULL 로 남아 집계에서 원래대로 빠지고(§4c), 잔량은 배치 로그로 가시화.
     */
    private static final int EVAL_GIVE_UP_DAYS = 15;
    /** V49 채널 스냅샷 봉 수 — 종목상세 차트 기본 표시(30봉)·보드(JudgmentBoardService.CHANNEL_BARS)와 동기. */
    static final int CHANNEL_SNAPSHOT_BARS = 30;
    /** hit 기준 — phase 20 변경: 시장 대비 alpha 양수 + 절대 수익률 양수. */
    private static final BigDecimal HIT_ALPHA_THRESHOLD = BigDecimal.ZERO;
    /** BM(KOSPI) 데이터 없을 때 hit 폴백 임계 — 절대 수익률 +3%. */
    private static final BigDecimal FALLBACK_PCT_THRESHOLD = new BigDecimal("3.00");
    private static final String KOSPI_INDEX_CODE = "0001";

    /**
     * 시그널 hit 판정 (phase 20) — 순수 함수로 분리(P1-4 테스트 대상).
     *
     * <p>BM(KOSPI) 대비 alpha 가 있으면 <b>alpha ≥ 0 AND 절대 수익률 &gt; 0</b> 둘 다여야 hit.
     * alpha 가 없으면(BM 데이터 부재) 절대 수익률 ≥ +3% 폴백. 동작은 기존 인라인 로직과 동일.
     */
    static boolean isHit(BigDecimal alpha, BigDecimal pct) {
        if (pct == null) return false;
        if (alpha != null) {
            return alpha.compareTo(HIT_ALPHA_THRESHOLD) >= 0 && pct.signum() > 0;
        }
        return pct.compareTo(FALLBACK_PCT_THRESHOLD) >= 0;
    }

    /**
     * 시그널 발생 기록. 같은 (type/stockCode/날짜) 중복은 무시 — 첫 발생 시점만 보존.
     */
    @Transactional
    public void record(String signalType, String stockCode, String stockName,
                       Integer signalScore, BigDecimal priceAtSignal) {
        record(signalType, stockCode, stockName, signalScore, priceAtSignal,
                null, null, null, null);
    }

    /**
     * 카테고리 점수 스냅샷 포함 기록 — V30. 카테고리 조건부 적중률("수급 주도 vs 기술 주도
     * 추천 중 뭐가 먹혔나") 집계를 위해 시그널 시점의 4 카테고리 점수를 함께 저장.
     */
    @Transactional
    public void record(String signalType, String stockCode, String stockName,
                       Integer signalScore, BigDecimal priceAtSignal,
                       Integer earnings, Integer supplyDemand,
                       Integer technical, Integer sectorMomentum) {
        if (signalType == null || stockCode == null || priceAtSignal == null
                || priceAtSignal.signum() <= 0) {
            return;
        }
        // 장이 닫힌 날엔 기록하지 않는다(2026-10-19) — 휴장일 게이트가 크론 입구에만 있어, 휴장일에 종목 화면을 열면 요청 경로
        // (AI 분석 재계산·복합 신호)가 직전 거래일 데이터로 휴장일 날짜 행을 남겼다. 9/28 에 지운 가짜 행과 같은 부류라 여기 한 곳에서 막는다.
        if (marketClosedToday()) {
            log.debug("[SignalOutcome] 휴장일 — 기록 안 함 ({}/{})", signalType, stockCode);
            return;
        }
        LocalDate today = LocalDate.now();
        // 1차 방어: 앱레벨 dedup(findExisting). 2차 방어: DB UNIQUE(uq_so_type_code_date, V36).
        // 멀티 인스턴스/경합으로 findExisting 를 동시 통과해도 아래 INSERT(REQUIRES_NEW)가 UNIQUE 위반 → benign 처리.
        if (!repository.findExisting(signalType, stockCode, today).isEmpty()) {
            return;
        }
        try {
            // KOSPI 지수 가격을 한 번 조회 — alpha 계산용 (phase 20).
            // 실패 시 null 로 저장 (기존 evaluate 로직과 호환).
            BigDecimal bmPrice = fetchKospiPriceQuiet();

            // V31 — 당일 재료 캐시가 있으면 스냅샷 (없으면 NULL=미수집, Gemini 호출은 안 함).
            String catalystType = null, catalystDirection = null;
            try {
                var catalyst = catalystRepository.findByStockCodeAndCatalystDate(stockCode, today);
                if (catalyst.isPresent()) {
                    catalystType = catalyst.get().getCatalystType().name();
                    catalystDirection = catalyst.get().getDirection().name();
                }
            } catch (Exception ignore) { /* 재료 스냅샷은 best-effort */ }

            // V32 — 시장 국면 스냅샷 (클라이언트 1h 캐시 — record 루프에서 HTTP 부담 없음).
            String regime = null;
            try {
                MarketRegimeClient regimeClient = regimeProvider.getIfAvailable();
                if (regimeClient != null) {
                    regime = regimeClient.getCurrentRegimeQuiet();
                }
            } catch (Exception ignore) { /* 국면 스냅샷은 best-effort */ }

            // V41 — RVOL 스냅샷 (시세 cache-only + 히스토리 20거래일 — 미산출이면 NULL=미수집, §4c).
            BigDecimal rvol = null;
            try {
                RvolService rvolService = rvolProvider.getIfAvailable();
                if (rvolService != null) {
                    rvol = rvolService.getRvolQuiet(stockCode);
                }
            } catch (Exception ignore) { /* RVOL 스냅샷은 best-effort */ }

            // V46 — 변동성 국면 스냅샷 (VKOSPI 백분위, 게이트 모드와 독립·6h 캐시). UNKNOWN=미수집→NULL(§4c).
            String volRegime = null;
            try {
                VolatilityRegimeService vrs = volRegimeProvider.getIfAvailable();
                if (vrs != null) {
                    VolatilityRegimeService.VolRegime r = vrs.currentVolRegime();
                    if (r != VolatilityRegimeService.VolRegime.UNKNOWN) {
                        volRegime = r.name();   // NORMAL / HIGH_VOL 만 저장 — UNKNOWN 은 null(가짜값 금지)
                    }
                }
            } catch (Exception ignore) { /* 변동성 국면 스냅샷은 best-effort */ }

            // V49 — 추세 채널 스냅샷 (30거래일 회귀 채널 — 표시 전용 채널의 예측력 사후검증용).
            // 히스토리 <10거래일/가격 결측이면 NULL=미수집(§4c). 산식 미편입 — 데이터 축적만.
            String channelDirection = null;
            Integer channelPosition = null;
            try {
                var historyRepo = priceHistoryProvider.getIfAvailable();
                if (historyRepo != null) {
                    var ch = computeChannelFromHistory(historyRepo.findByStockCodeOrderByTradeDateDesc(
                            stockCode, org.springframework.data.domain.PageRequest.of(0, CHANNEL_SNAPSHOT_BARS)));
                    if (ch != null) {
                        channelDirection = ch.direction();
                        channelPosition = (int) Math.round(ch.position() * 100);
                    }
                }
            } catch (Exception ignore) { /* 채널 스냅샷은 best-effort */ }

            // V50 — KOSPI 지수(0001) 채널 스냅샷 (종목무관·6h 캐시 → 배치당 KIS 1콜, 전 시그널 재사용).
            // V32 regime / V46 volRegime 처럼 지수 축(같은 날 전 시그널이 동일값)이라 캐시된 결과만 읽는다.
            // 미확정/조회 실패 = NULL(§4c). 산식 미편입 — 데이터 축적만.
            String indexChannelDirection = null;
            Integer indexChannelPosition = null;
            BigDecimal indexChannelWidthPct = null;
            try {
                KospiChannelService kospiChannel = kospiChannelProvider.getIfAvailable();
                if (kospiChannel != null) {
                    var ich = kospiChannel.currentKospiChannel();
                    if (ich != null) {
                        indexChannelDirection = ich.direction();
                        indexChannelPosition = (int) Math.round(ich.position() * 100);
                        indexChannelWidthPct = BigDecimal.valueOf(ich.widthPct())
                                .setScale(2, RoundingMode.HALF_UP);
                    }
                }
            } catch (Exception ignore) { /* 지수 채널 스냅샷은 best-effort */ }

            SignalOutcome outcome = SignalOutcome.builder()
                    .signalType(signalType)
                    .stockCode(stockCode)
                    .stockName(stockName)
                    .signalDate(today)
                    .signalScore(signalScore)
                    .priceAtSignal(priceAtSignal)
                    .bmPriceAtSignal(bmPrice)
                    // V30 계약: 각 0~20, NULL=미수집(집계 제외). 호출자(RecommendationDto)는
                    // 표시 계약상 NA 를 -1 로 넘기는데, 그대로 저장하면 IS NOT NULL 필터를 통과해
                    // 실점수 행세를 한다(AUDIT R7 — prod 실측 수급 36행·기술 16행). 경계에서 변환.
                    .earningsAtSignal(sanitizeCategorySnapshot(earnings))
                    .supplyDemandAtSignal(sanitizeCategorySnapshot(supplyDemand))
                    .technicalAtSignal(sanitizeCategorySnapshot(technical))
                    .sectorMomentumAtSignal(sanitizeCategorySnapshot(sectorMomentum))
                    .catalystTypeAtSignal(catalystType)
                    .catalystDirectionAtSignal(catalystDirection)
                    .regimeAtSignal(regime)
                    .rvolAtSignal(rvol)
                    .volRegimeAtSignal(volRegime)
                    .channelDirectionAtSignal(channelDirection)
                    .channelPositionAtSignal(channelPosition)
                    .indexChannelDirectionAtSignal(indexChannelDirection)
                    .indexChannelPositionAtSignal(indexChannelPosition)
                    .indexChannelWidthPctAtSignal(indexChannelWidthPct)
                    .build();
            // INSERT 는 REQUIRES_NEW 로 격리 — UNIQUE(uq_so_type_code_date) 위반(경합 패자)이
            // 호출부/이 메서드 tx 를 rollback-only 로 오염시키지 않게(새 tx 만 롤백).
            selfProvider.getObject().insertOutcomeIsolated(outcome);

            // 무작위 대조군 — 보드 시그널(STRONG_BUY/BUY)에만 짝을 만든다. 적중률의 기준선이 없으면
            // "35%가 잘한 건가"에 영원히 답할 수 없다(P2-19 ④). 이미 조회한 bmPrice·regime 을 넘겨
            // 추가 조회를 줄이고, 벤치마크를 시그널과 동일하게 맞춘다.
            // best-effort — 대조군 실패가 실제 시그널 기록을 절대 방해하지 않게 여기서 삼킨다.
            if (BOARD_SIGNAL_TYPES.contains(signalType)) {
                try {
                    ControlGroupService controlGroup = controlGroupProvider.getIfAvailable();
                    if (controlGroup != null) {
                        controlGroup.recordControlFor(stockCode, today, bmPrice, regime);
                    }
                } catch (Exception ignore) { /* 대조군은 best-effort */ }
            }
        } catch (DataIntegrityViolationException dup) {
            // 경합 패자 — 다른 스레드/인스턴스가 같은 (type, code, date)를 먼저 기록(UNIQUE 가 차단). 정상.
            log.debug("[SignalOutcome] 중복 record 무시(경합 UNIQUE): {}/{}", signalType, stockCode);
        } catch (Exception e) {
            log.debug("[SignalOutcome] record 실패 ({}/{}): {}", signalType, stockCode, e.getMessage());
        }
    }

    /** 오늘 장이 닫혔는가 — 달력을 모르면(미주입·조회 실패) 종전대로 기록한다(fail-open). */
    private boolean marketClosedToday() {
        try {
            MarketCalendarService calendar = calendarProvider != null ? calendarProvider.getIfAvailable() : null;
            return calendar != null && calendar.isMarketClosed();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 시그널 outcome INSERT — REQUIRES_NEW 로 격리(작업2, V36).
     *
     * <p>UNIQUE(uq_so_type_code_date) 위반 시 <b>이 새 트랜잭션만 롤백</b>되고, 호출부 {@link #record}
     * 는 {@link DataIntegrityViolationException} 을 benign 처리한다(winner 가 이미 기록 = 결과 정합).
     * 같은 클래스 자기호출은 트랜잭션 어드바이스를 우회하므로 record() 는 {@code selfProvider.getObject()}
     * (프록시)로 이 메서드를 호출해야 REQUIRES_NEW 가 적용된다.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void insertOutcomeIsolated(SignalOutcome outcome) {
        repository.save(outcome);
    }

    /**
     * 시그널 이후 3거래일 OHLC 에서 max_high / max_low / MFE / MAE 계산 채움 (phase 25).
     * KIS getDailyOhlcv 가 최신 N일 반환 — signalDate 이후 항목만 필터링하여 high/low 누적.
     * KIS 미설정 또는 조회 실패 시 모든 필드 NULL 유지 (기존 평가는 영향 없음).
     */
    private void fillMfeMae(SignalOutcome outcome) {
        try {
            KoreaInvestmentService kis = kisProvider.getIfAvailable();
            if (kis == null || !kis.isConfigured()) return;
            // 시그널 이후 3거래일 + 안전 마진 = 7일 조회. 주말/공휴일 포함.
            java.util.List<KoreaInvestmentService.OhlcvData> ohlcv =
                    kis.getDailyOhlcv(outcome.getStockCode(), 7);
            if (ohlcv == null || ohlcv.isEmpty()) return;
            BigDecimal maxHigh = null;
            BigDecimal minLow = null;
            for (KoreaInvestmentService.OhlcvData candle : ohlcv) {
                if (candle.getTradeDate() == null) continue;
                if (!candle.getTradeDate().isAfter(outcome.getSignalDate())) continue; // 시그널일 이후만
                if (candle.getHigh() != null && (maxHigh == null || candle.getHigh().compareTo(maxHigh) > 0)) {
                    maxHigh = candle.getHigh();
                }
                if (candle.getLow() != null && (minLow == null || candle.getLow().compareTo(minLow) < 0)) {
                    minLow = candle.getLow();
                }
            }
            if (maxHigh != null) {
                outcome.setMaxHigh3d(maxHigh);
                outcome.setMfePct3d(maxHigh.subtract(outcome.getPriceAtSignal())
                        .multiply(BigDecimal.valueOf(100))
                        .divide(outcome.getPriceAtSignal(), 4, RoundingMode.HALF_UP));
            }
            if (minLow != null) {
                outcome.setMaxLow3d(minLow);
                outcome.setMaePct3d(minLow.subtract(outcome.getPriceAtSignal())
                        .multiply(BigDecimal.valueOf(100))
                        .divide(outcome.getPriceAtSignal(), 4, RoundingMode.HALF_UP));
            }
        } catch (Exception e) {
            log.debug("[SignalOutcome] MFE/MAE 채우기 실패 id={}: {}", outcome.getId(), e.getMessage());
        }
    }

    /** KOSPI 종합지수 현재가 조회 — phase 20. KIS 미설정 시 null. */
    private BigDecimal fetchKospiPriceQuiet() {
        KoreaInvestmentService kis = kisProvider.getIfAvailable();
        if (kis == null || !kis.isConfigured()) return null;
        try {
            JsonNode resp = kis.getIndexPrice(KOSPI_INDEX_CODE);
            if (resp == null || !resp.has("output")) return null;
            JsonNode output = resp.get("output");
            JsonNode priceNode = output.has("bstp_nmix_prpr") ? output.get("bstp_nmix_prpr") : null;
            if (priceNode == null || priceNode.asText().isEmpty()) return null;
            return new BigDecimal(priceNode.asText().replace(",", ""));
        } catch (Exception e) {
            log.debug("[SignalOutcome] KOSPI 가격 조회 실패: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 매일 19:30 — 3일 전 unevaluated 시그널 평가.
     * batchScheduler 로 트레이딩 부담 0.
     *
     * <p><b>멱등성(확인됨 2026-06-29, 작업4)</b>: {@code findPendingEvaluation(cutoff)} 로 <b>이미 존재하는
     * pending 행을 조회 → 필드 채움 → {@code save()} 로 동일 PK UPDATE</b> 한다(신규 INSERT 아님). 평가 후
     * {@code evaluatedAt} 이 채워지면 다음 조회의 pending 에서 빠지므로, 배치 락(fail-open)이 Redis 장애로
     * 중복 실행돼도 같은 행을 같은 값으로 재기록할 뿐 <b>중복 레코드가 생기지 않는다</b>. 따라서 이 잡엔 별도
     * fail-closed 락이 불필요. (단 {@code checkStrongBuyAlphaHealth()} 텔레그램은 더블런 시 1회 중복 발송 — 경미.)
     * 시그널 <b>생성</b>(record())의 중복 INSERT 방지는 앱레벨 dedup 뿐 — DB unique 제약 검토는 VERIFICATION_BACKLOG 참조.
     */
    @Scheduled(scheduler = "batchScheduler", cron = "0 30 19 * * MON-FRI", zone = "Asia/Seoul")
    @Transactional
    public void evaluatePendingSignals() {
        LocalDate cutoff = resolveEvaluationCutoff(LocalDate.now());
        LocalDate oldestAllowed = LocalDate.now().minusDays(EVAL_GIVE_UP_DAYS);
        // 상한 — KIS 장애로 백로그가 쌓여도 한 배치가 커넥션을 장시간 물지 않게(초과분은 다음 실행에서 이어서).
        List<SignalOutcome> pending = repository.findPendingEvaluation(
                cutoff, oldestAllowed, org.springframework.data.domain.PageRequest.of(0, MAX_EVAL_PER_RUN));
        // give-up 잔량 가시화 — 상폐·정지 등으로 영구 미평가된 행이 조용히 사라지지 않게(§4c).
        // 이 수가 크면 적중률이 "평가 가능했던 종목"으로 편향(생존편향)됐다는 신호다.
        try {
            long abandoned = repository.countAbandonedPending(oldestAllowed);
            if (abandoned > 0) {
                log.warn("[SignalOutcome] 평가 포기(미평가 {}일 초과) 잔량 {}건 — 상폐/정지 의심, "
                        + "적중률 집계엔 미포함(생존편향 참고)", EVAL_GIVE_UP_DAYS, abandoned);
            }
        } catch (Exception e) {
            log.debug("[SignalOutcome] 포기 잔량 집계 실패: {}", e.getMessage());
        }
        if (pending.isEmpty()) {
            // 평가 대상 없어도 헬스 체크는 실행 — 누적 표본 기준이라 신규 평가 0건이어도 의미 있음.
            checkStrongBuyAlphaHealth();
            // 평가 0건도 "크론이 정상 돌았다"는 심박 — dead-man switch 는 크론 사망을 감시(결과 아님).
            beatEvaluationHeartbeat();
            return;
        }

        log.info("[SignalOutcome] 평가 대상 {}건 (signalDate ≤ {})", pending.size(), cutoff);
        // KOSPI 현재가 한 번 조회 (모든 outcome에 동일 시점) — phase 20 alpha 계산.
        BigDecimal kospiNow = fetchKospiPriceQuiet();
        int evaluated = 0;
        int failed = 0;
        for (SignalOutcome outcome : pending) {
            try {
                StockPriceDto current = stockPriceService.getStockPrice(outcome.getStockCode());
                if (current == null || current.getCurrentPrice() == null
                        || current.getCurrentPrice().signum() <= 0) {
                    continue;
                }
                BigDecimal priceNow = current.getCurrentPrice();
                BigDecimal pct = priceNow.subtract(outcome.getPriceAtSignal())
                        .multiply(BigDecimal.valueOf(100))
                        .divide(outcome.getPriceAtSignal(), 4, RoundingMode.HALF_UP);

                // BM 변동률 + alpha — phase 20.
                BigDecimal bmReturn = null;
                BigDecimal alpha = null;
                BigDecimal bmAtSignal = outcome.getBmPriceAtSignal();
                if (kospiNow != null && bmAtSignal != null && bmAtSignal.signum() > 0) {
                    bmReturn = kospiNow.subtract(bmAtSignal)
                            .multiply(BigDecimal.valueOf(100))
                            .divide(bmAtSignal, 4, RoundingMode.HALF_UP);
                    alpha = pct.subtract(bmReturn);
                }

                // hit 기준 — phase 20: alpha 양수 + 절대 수익 양수. BM 데이터 없으면 +3% 폴백. (isHit 로 분리)
                boolean hit = isHit(alpha, pct);

                outcome.setPriceAfter3d(priceNow);
                outcome.setPctChange3d(pct);
                outcome.setBmReturn3d(bmReturn);
                outcome.setAlpha3d(alpha);
                outcome.setHit(hit);

                // MFE / MAE — phase 25. 시그널일 이후 3거래일 OHLC 수집.
                // KIS getDailyOhlcv 가 최신순 반환. signalDate 이후 항목만 필터링.
                fillMfeMae(outcome);

                outcome.setEvaluatedAt(LocalDateTime.now());
                repository.save(outcome);
                evaluated++;
            } catch (org.springframework.dao.DataAccessException e) {
                // 저장 실패는 트랜잭션을 rollback-only 로 마킹해 커밋 시 전체 평가분이 소실된다 —
                // debug 로 삼키면 원인 없이 "평가 완료" 로그만 남으므로 ERROR 로 노출.
                log.error("[SignalOutcome] 저장 실패 id={} — 이번 배치 전체 롤백 가능: {}",
                        outcome.getId(), e.getMessage(), e);
                ScheduledJobRun.markFailed("시그널 평가 저장", e);
            } catch (Exception e) {
                log.debug("[SignalOutcome] 평가 실패 id={}: {}", outcome.getId(), e.getMessage());
                failed++;
            }
        }
        ScheduledJobRun.markFailedIfMost("시그널 평가", failed, pending.size());
        if (pending.size() >= MAX_EVAL_PER_RUN) {
            log.warn("[SignalOutcome] 평가 상한({}) 도달 — 잔여 백로그는 다음 실행에서 처리", MAX_EVAL_PER_RUN);
        }
        log.info("[SignalOutcome] 평가 완료 {}/{} (BM alpha: {})",
                evaluated, pending.size(), kospiNow != null ? "활성" : "비활성(폴백)");
        checkStrongBuyAlphaHealth();
        beatEvaluationHeartbeat();
    }

    /**
     * "3거래일 경과" 평가 컷오프 — 주말·공휴일 제외 역산(문서·집계가 전제하는 "3거래일 후"와 일치).
     * 캘린더 미가용(단위테스트 미주입 등) 시 달력일 폴백 — 종전 동작 보존.
     */
    private LocalDate resolveEvaluationCutoff(LocalDate today) {
        MarketCalendarService calendar = calendarProvider != null ? calendarProvider.getIfAvailable() : null;
        if (calendar != null) {
            return calendar.minusTradingDays(today, EVALUATION_DELAY_DAYS);
        }
        return today.minusDays(EVALUATION_DELAY_DAYS);
    }

    /** 19:30 평가 크론 성공 심박 — dead-man switch(BatchHeartbeatService). best-effort, 평가 본체 무영향. */
    private void beatEvaluationHeartbeat() {
        try {
            if (heartbeatProvider == null) return;   // 단위테스트 미주입 보존
            BatchHeartbeatService heartbeat = heartbeatProvider.getIfAvailable();
            if (heartbeat != null) heartbeat.recordSuccess(BatchHeartbeatService.JOB_SIGNAL_EVALUATION);
        } catch (Exception e) {
            log.debug("[SignalOutcome] 심박 기록 실패: {}", e.getMessage());
        }
    }

    /** 강력 매수 성적 경보가 보는 기간(달력일) — 성적은 기록 뒤 4거래일째 저녁에 나와 7일로는 하루 이틀치만 담긴다. */
    static final int ALPHA_HEALTH_WINDOW_DAYS = 14;
    /** 이보다 적은 거래일의 기록뿐이면 판정하지 않는다 — 같은 날 추천은 같은 시장을 겪어 한 표본이나 다름없다. */
    static final int ALPHA_HEALTH_MIN_SIGNAL_DAYS = 3;
    /** 나쁜 상태가 이어질 때 다시 알리는 간격(일). */
    static final int ALPHA_HEALTH_REPEAT_DAYS = 7;

    /**
     * 강력 매수(STRONG_BUY) 성적 헬스 체크 — phase 33.
     *
     * <p>최근 두 주에 기록한 강력 매수의 평균 alpha(코스피 대비, 교정 D+3)가 음수면 리스크 채널로 알린다.
     * 산식에 영향 주는 가드가 아니라 <b>관찰 가드</b>: 산식 튜닝이 over-fit 됐을 때 빠르게 감지하기 위함.
     *
     * <p>2026-12-28: 예전엔 최근 7일만 봤다 — D+3 성적이 D+4 저녁에야 굳어(§4c.32) 그 창엔 하루 이틀치만 들어 있었고,
     * 12/18 은 1건(−0.21%), 12/24 는 이틀치(두 주로는 +)로 '산식이 시장보다 못하다'고 매일 보냈다. 이제 두 주·사흘치 이상만 보고
     * 같은 상태가 이어지면 이레에 한 번만 알린다(회복하면 다음엔 바로).
     */
    void checkStrongBuyAlphaHealth() {
        checkStrongBuyAlphaHealth(LocalDate.now());
    }

    void checkStrongBuyAlphaHealth(LocalDate today) {
        try {
            // 현재 산식 표본(경계 이후 · 보드 신호 · 교정 D+3 OK · 종목·날짜당 1건) — 게이트·화면과 같은 정의(2026-10-19).
            // 예전엔 레거시 alpha3d(평가 배치 시점 가격)를 경계 없이 평균내 교정 값과 부호가 반대일 수 있었다. 경계가 미정이면 표본이 없다.
            CurrentSample cs = currentSample(ALPHA_HEALTH_WINDOW_DAYS);
            if (!cs.available()) return;
            List<SignalOutcome> rows = cs.rows().stream()
                    .filter(r -> "STRONG_BUY".equals(r.getSignalType()) && r.getD3Alpha() != null)
                    .collect(Collectors.toList());
            List<LocalDate> days = rows.stream().map(SignalOutcome::getSignalDate).distinct().sorted().collect(Collectors.toList());
            if (days.size() < ALPHA_HEALTH_MIN_SIGNAL_DAYS) return;
            BigDecimal avgAlpha = com.myplatform.backend.controlroom.TrustGateRules.meanOf(
                    rows.stream().map(SignalOutcome::getD3Alpha).collect(Collectors.toList()));
            if (avgAlpha.signum() >= 0) {
                forgetAlphaAlert();   // 회복 — 다시 나빠지면 바로 알린다
                return;
            }
            LocalDate last = lastAlphaAlert();
            if (last != null && today.isBefore(last.plusDays(ALPHA_HEALTH_REPEAT_DAYS))) return;

            java.time.format.DateTimeFormatter md = java.time.format.DateTimeFormatter.ofPattern("MM/dd");
            String scaled = avgAlpha.setScale(2, RoundingMode.HALF_UP).toPlainString();
            String period = days.get(0).format(md) + "~" + days.get(days.size() - 1).format(md);
            log.warn("[SignalOutcome] ⚠ 강력 매수 {} 기록 {}건({}거래일치) 평균 alpha(교정 D+3) 음수: {}%p",
                    period, rows.size(), days.size(), scaled);

            TelegramNotificationService telegram = telegramProvider.getIfAvailable();
            if (telegram != null) {
                try {
                    telegram.sendRisk(String.format(
                            "⚠️ <b>강력 매수 추천의 최근 성적이 코스피보다 나쁘다</b>\n\n"
                                    + "• %s 기록 %d건(%d거래일치) · 3거래일 뒤 종가까지 코스피보다 평균 <b>%s%%p</b>\n"
                                    + "• 두 주치라 우연일 수 있다 — 산식이 틀렸다는 판정이 아니다\n"
                                    + "• 무작위로 뽑은 종목과 견준 판정은 관제실 '믿고 사도 되나'에 있다",
                            period, rows.size(), days.size(), scaled));
                } catch (Exception e) {
                    log.debug("[SignalOutcome] alpha 헬스 텔레그램 발송 실패: {}", e.getMessage());
                    ScheduledJobRun.markFailed("강력 매수 성적 알림", e);
                }
            }
            rememberAlphaAlert(today);
        } catch (Exception e) {
            log.debug("[SignalOutcome] STRONG_BUY 헬스 체크 실패: {}", e.getMessage());
            ScheduledJobRun.markFailed("강력 매수 성적 점검", e);
        }
    }

    // 마지막으로 알린 날 — 메모리만 쓰면 재시작(저녁 배포)마다 이레 간격이 풀려 같은 경보가 되풀이된다(2026-12-28). Redis 로 잇는다.
    private static final String ALPHA_ALERT_CACHE = "signal-health";
    private static final String ALPHA_ALERT_KEY = "strong-buy-alpha-alerted";

    private LocalDate lastAlphaAlert() {
        if (lastAlphaAlertDate == null && redisCacheService != null) {
            String stored = redisCacheService.get(ALPHA_ALERT_CACHE, ALPHA_ALERT_KEY, String.class);
            if (stored != null) lastAlphaAlertDate = LocalDate.parse(stored);
        }
        return lastAlphaAlertDate;
    }

    private void rememberAlphaAlert(LocalDate day) {
        lastAlphaAlertDate = day;
        if (redisCacheService != null) {
            redisCacheService.put(ALPHA_ALERT_CACHE, ALPHA_ALERT_KEY, day.toString(), java.time.Duration.ofDays(ALPHA_HEALTH_REPEAT_DAYS + 1L));
        }
    }

    private void forgetAlphaAlert() {
        lastAlphaAlertDate = null;
        if (redisCacheService != null) redisCacheService.evict(ALPHA_ALERT_CACHE, ALPHA_ALERT_KEY);
    }

    /** 시그널별 적중률 통계 — 최근 days 일 기준. */
    public SignalAccuracyDto getAccuracy(int days) {
        LocalDate from = LocalDate.now().minusDays(Math.max(1, days));
        List<Object[]> rows = repository.aggregateStats(from);
        List<SignalStat> stats = new ArrayList<>();
        for (Object[] row : rows) {
            String type = (String) row[0];
            long total = ((Number) row[1]).longValue();
            long hits = row[2] == null ? 0L : ((Number) row[2]).longValue();
            // 평균 등락률 미산출은 null 유지(2026-08-05 감사) — 0 으로 대체하면 화면에
            // "평균 0%"로 떠서 '변동 없음'처럼 읽힌다(§4c: 결측을 값으로 위장 금지).
            BigDecimal avg = row[3] == null ? null : new BigDecimal(row[3].toString());
            BigDecimal hitRate = total == 0 ? BigDecimal.ZERO
                    : BigDecimal.valueOf(hits)
                            .multiply(BigDecimal.valueOf(100))
                            .divide(BigDecimal.valueOf(total), 2, RoundingMode.HALF_UP);
            stats.add(SignalStat.builder()
                    .signalType(type)
                    .totalSignals(total)
                    .hitCount(hits)
                    .hitRate(hitRate)
                    // avg null(미산출) 유지 — 위 주석의 §4c 선언대로. null.setScale 이던 잠재 NPE 도 제거
                    // (터지면 해당 타입 1건 때문에 엔드포인트 전체가 500 이었다 — 2026-08-21 감사 P3-I).
                    .avgPctChange(avg == null ? null : avg.setScale(2, RoundingMode.HALF_UP))
                    .build());
        }
        return SignalAccuracyDto.builder()
                .daysWindow(days)
                .stats(stats)
                .build();
    }

    /**
     * cutoff 시점 전후 windowDays 일 통계 비교 — phase 32.
     *
     * <p>용도: phase 31 추격매수 방지 산식이 alpha/hit-rate 를 실제로 개선했는지 검증.
     * 운영 관찰 기반 산식 변경이 누적되면 검증 없이는 over-fit 위험이 있어 도입.
     *
     * <p>구간: <b>[cutoff − windowDays, cutoff)</b> vs <b>[cutoff, cutoff + windowDays)</b>.
     * before 윈도우는 cutoff 미포함 (반열린 구간).
     *
     * <p>표본이 너무 적으면(< 3) delta 의 의미가 약하므로 sufficientSample 플래그로 표시.
     *
     * @param signalTypeFilter null/blank 이면 전체 시그널, 값이 있으면 해당 type 만
     * @param cutoff phase 변경 적용 시점
     * @param windowDays before/after 각 윈도우의 일수 (기본 30)
     */
    public SignalCompareDto compareAroundCutoff(String signalTypeFilter,
                                                LocalDate cutoff, int windowDays) {
        if (cutoff == null) cutoff = LocalDate.now();
        int w = windowDays < 1 ? 30 : windowDays;
        LocalDate beforeFrom = cutoff.minusDays(w);
        LocalDate afterTo = cutoff.plusDays(w);

        Map<String, SignalCompareDto.Stat> beforeStats =
                toStatMap(repository.aggregateStatsBetween(beforeFrom, cutoff));
        Map<String, SignalCompareDto.Stat> afterStats =
                toStatMap(repository.aggregateStatsBetween(cutoff, afterTo));

        // signalType 필터 적용 (있으면)
        if (signalTypeFilter != null && !signalTypeFilter.isBlank()) {
            beforeStats = filterByType(beforeStats, signalTypeFilter);
            afterStats = filterByType(afterStats, signalTypeFilter);
        }

        // delta 계산 — before/after 중 하나라도 등장한 타입 모두 포함, type 정렬 보존
        Set<String> allTypes = new LinkedHashSet<>();
        allTypes.addAll(beforeStats.keySet());
        allTypes.addAll(afterStats.keySet());

        List<SignalCompareDto.Delta> deltas = new ArrayList<>();
        for (String type : allTypes) {
            SignalCompareDto.Stat b = beforeStats.get(type);
            SignalCompareDto.Stat a = afterStats.get(type);
            deltas.add(SignalCompareDto.Delta.builder()
                    .signalType(type)
                    .hitRateChange(subtractOrNull(
                            a != null ? a.getHitRate() : null,
                            b != null ? b.getHitRate() : null))
                    .avgAlphaChange(subtractOrNull(
                            a != null ? a.getAvgAlpha() : null,
                            b != null ? b.getAvgAlpha() : null))
                    .avgPctChange(subtractOrNull(
                            a != null ? a.getAvgPctChange() : null,
                            b != null ? b.getAvgPctChange() : null))
                    .avgMfeChange(subtractOrNull(
                            a != null ? a.getAvgMfe() : null,
                            b != null ? b.getAvgMfe() : null))
                    .avgMaeChange(subtractOrNull(
                            a != null ? a.getAvgMae() : null,
                            b != null ? b.getAvgMae() : null))
                    .sufficientSample(b != null && b.getTotalSignals() >= 3
                            && a != null && a.getTotalSignals() >= 3)
                    .build());
        }

        return SignalCompareDto.builder()
                .cutoff(cutoff)
                .windowDays(w)
                .signalTypeFilter(signalTypeFilter)
                .before(SignalCompareDto.Window.builder()
                        .from(beforeFrom).to(cutoff)
                        .stats(new ArrayList<>(beforeStats.values()))
                        .build())
                .after(SignalCompareDto.Window.builder()
                        .from(cutoff).to(afterTo)
                        .stats(new ArrayList<>(afterStats.values()))
                        .build())
                .deltas(deltas)
                .build();
    }

    /** aggregateStatsBetween 결과 row 를 signalType → Stat 맵으로 변환. */
    private static Map<String, SignalCompareDto.Stat> toStatMap(List<Object[]> rows) {
        Map<String, SignalCompareDto.Stat> map = new HashMap<>();
        for (Object[] row : rows) {
            String type = (String) row[0];
            long total = ((Number) row[1]).longValue();
            long hits = row[2] == null ? 0L : ((Number) row[2]).longValue();
            BigDecimal hitRate = total == 0 ? BigDecimal.ZERO
                    : BigDecimal.valueOf(hits)
                            .multiply(BigDecimal.valueOf(100))
                            .divide(BigDecimal.valueOf(total), 2, RoundingMode.HALF_UP);
            map.put(type, SignalCompareDto.Stat.builder()
                    .signalType(type)
                    .totalSignals(total)
                    .hitCount(hits)
                    .hitRate(hitRate)
                    .avgPctChange(scaleOrNull(row[3]))
                    .avgAlpha(scaleOrNull(row[4]))
                    .avgMfe(scaleOrNull(row[5]))
                    .avgMae(scaleOrNull(row[6]))
                    .build());
        }
        return map;
    }

    private static Map<String, SignalCompareDto.Stat> filterByType(
            Map<String, SignalCompareDto.Stat> source, String type) {
        Map<String, SignalCompareDto.Stat> filtered = new HashMap<>();
        if (source.containsKey(type)) filtered.put(type, source.get(type));
        return filtered;
    }

    private static BigDecimal scaleOrNull(Object value) {
        if (value == null) return null;
        return new BigDecimal(value.toString()).setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal subtractOrNull(BigDecimal a, BigDecimal b) {
        if (a == null || b == null) return null;
        return a.subtract(b).setScale(2, RoundingMode.HALF_UP);
    }

    // ================================================================
    // 조건부 적중률 — 점수 구간별 + 카테고리 강세별 (V30)
    // ================================================================

    /** 점수 구간 정의 — BUY 컷(55)부터. [from, to] 닫힌 구간. */
    private static final int[][] SCORE_BANDS = {{55, 64}, {65, 74}, {75, 84}, {85, 100}};
    // 카테고리 "강세" 판정 임계 — 카테고리별(척도·분포 상이). 단일 15는 섹터(실측 max14→강세 0건)·실적
    // (19/20만 존재해 뭉침) 오측정이라 분리. P1-6 n=88 실측 근거(측정 전용 — getAccuracyByBand, 라이브 산식 무관).
    static final int EARNINGS_STRONG_THRESHOLD = 20;     // 20=53.8% > 19=42.7% (19/20 중 상위 격리)
    static final int SUPPLY_STRONG_THRESHOLD = 15;       // 과다매수=혼잡 tier(역상관, 20=21.4%) — 강세 bucket이 낮은 hitRate=정상
    static final int TECHNICAL_STRONG_THRESHOLD = 13;    // 11~13 표본·변별 집중(13=+7.20 최고), board TECH_STRONG=13 정합
    // 만점이 18(테마 가산 10 포함)이던 때의 14 와 같은 비율 — 10/6 에 만점이 8(SECTOR_SCORE_MAX)이 된 뒤 14 는 닿을 수 없어 늘 0건이었다(2026-12-24).
    static final int SECTOR_STRONG_THRESHOLD = 6;

    /**
     * phase-38 anti-추격 튜닝(과열 페널티 단계화·tie-break changeRate asc·BULL 섹터 승수 1.0·신규진입 감점 복원)
     * 완료일(25d4247, 2026-06-25). 이전 signalDate 는 "추격 점수"라 <b>현재 점수 예측력 측정에서 제외</b>
     * — forward 측정 창의 시작. 이전 표본은 phase 36~38 혼재라 지금 산식 성적이 아님.
     */
    public static final LocalDate PHASE38_CUTOFF = LocalDate.of(2026, 6, 25);

    /** 보드 종합점수 시그널 타입 — 다른 소스(AI/Composite/Surge)와 점수 스케일이 달라 격리(혼합 집계 방지). */
    static final Set<String> BOARD_SIGNAL_TYPES = Set.of("STRONG_BUY", "BUY");

    /** 보드 종합점수 시그널만(STRONG_BUY/BUY) 격리 — 순수 함수(테스트 대상). 다른 소스는 점수 스케일이 달라 제외. */
    static List<SignalOutcome> filterBoardSignals(List<SignalOutcome> rows) {
        return rows.stream()
                .filter(s -> BOARD_SIGNAL_TYPES.contains(s.getSignalType()))
                .collect(Collectors.toList());
    }

    /**
     * "믿고 사도 되나" 게이트 입력을 만들어 판정까지 돌린다 — 관제실 카드({@link com.myplatform.backend.controlroom.TrustGateRules}).
     *
     * <p><b>여기서 만드는 이유</b>: 측정 위생(최초 기록 dedup·공통 날짜 교집합·평가 완료 행만)이
     * 이미 이 클래스에 있다. 관제실이 원시 행을 다시 긁어 자기 방식으로 접으면 그 규칙이 두 벌이 되고,
     * 이 저장소가 반복해 겪은 "같은 계산이 몇 벌인가" 결함이 하나 더 생긴다.
     *
     * <p><b>일 단위로 접는다</b> — 하루에 10건 몰린 날이 그날 시장 등락을 10배로 반영하지 않도록
     * 시그널·대조군을 각각 그날 평균으로 만든 뒤 짝지어 넘긴다. 손익 분포(이익시/손실시/최악/평균낙폭)는
     * 짝이 성립한 날의 시그널 행에서만 뽑는다 — 비교창 밖 행이 분포에만 섞이면 두 숫자가 다른 표본이 된다.
     *
     * @param from 집계 시작일(phase-38 컷오프 이전은 컷오프로 당겨진다)
     */
    public com.myplatform.backend.controlroom.TrustGateRules.Verdict trustGate(LocalDate from) {
        // 2026-09-21 전환 — 교정 평가(V59, d3_*) OK 행만. 구값(pct_change_3d)은 컬럼에 남아 있지만 여기서 읽지 않는다.
        LocalDate start = from == null ? PHASE38_CUTOFF : (from.isBefore(PHASE38_CUTOFF) ? PHASE38_CUTOFF : from);
        List<SignalOutcome> all = repository.findD3OkSince(start, SignalD3Evaluator.Status.OK.name());
        // 평가에서 빠진 시그널(거래정지·봉 없음 등)도 센다 — 표본에서 조용히 사라지지 않게(2026-10-19, §4c)
        List<SignalOutcome> notOk = repository.findD3NotOkSince(start, SignalD3Evaluator.Status.OK.name());
        return aggregateTrustGate(all, notEvaluatedBreakdown(notOk, all));
    }

    /**
     * 표본에서 빠진 시그널 수(교정 평가 상태별) — 순수 함수. 게이트와 같은 측정 위생: 보드 시그널만(대조군 제외), 종목·날짜당
     * 최초 기록 1건, 그 종목·날짜에 OK 행이 있으면 빠진 것이 아니다(승격 2행 중 한 행만 OK 인 경우).
     */
    static Map<String, Integer> notEvaluatedBreakdown(List<SignalOutcome> notOk, List<SignalOutcome> ok) {
        if (notOk == null || notOk.isEmpty()) return Map.of();
        java.util.Set<String> okKeys = new java.util.HashSet<>();
        for (SignalOutcome s : filterBoardSignals(ok == null ? List.of() : ok)) {
            okKeys.add(s.getStockCode() + "|" + s.getSignalDate());
        }
        Map<String, Integer> out = new java.util.TreeMap<>();
        for (SignalOutcome s : dedupPerStockDay(filterBoardSignals(notOk))) {
            if (s.getD3Status() == null || okKeys.contains(s.getStockCode() + "|" + s.getSignalDate())) continue;
            out.merge(s.getD3Status(), 1, Integer::sum);
        }
        return out;
    }

    /**
     * {@link #trustGate(LocalDate)} 의 구간판 — {@code [from, toExclusive)} 행만 접는다(2026-10-01).
     * 관제실이 <b>표본 경계 이전(이전 산식) 성적을 참고치로</b> 따로 보여주는 데 쓴다 — 현재 산식 표본과
     * 한 집계에 섞지 않는다. 같은 측정 위생(dedup·공통 날짜·교정 OK 행만)을 그대로 탄다.
     */
    public com.myplatform.backend.controlroom.TrustGateRules.Verdict trustGateBetween(LocalDate from, LocalDate toExclusive) {
        LocalDate start = from == null ? PHASE38_CUTOFF : (from.isBefore(PHASE38_CUTOFF) ? PHASE38_CUTOFF : from);
        if (toExclusive == null || !toExclusive.isAfter(start)) {
            return aggregateTrustGate(List.of());
        }
        return aggregateTrustGate(repository.findD3OkBetween(start, toExclusive, SignalD3Evaluator.Status.OK.name()));
    }

    /**
     * 게이트 집계 — 순수 함수(테스트 대상, {@code SignalOutcomeTrustGateTest}). 행 선택은 호출부(리포지토리)가 하지만
     * 여기서도 교정 OK 행만 센다 — 구값이 있어도 교정이 OK 가 아니면 표본이 아니다(봉 결측을 구값으로 메우지 않는다).
     */
    static com.myplatform.backend.controlroom.TrustGateRules.Verdict aggregateTrustGate(List<SignalOutcome> rowsIn) {
        return aggregateTrustGate(rowsIn, Map.of());
    }

    /** {@link #aggregateTrustGate(List)} + 평가에서 빠진 시그널 수(설명에 드러낸다). */
    static com.myplatform.backend.controlroom.TrustGateRules.Verdict aggregateTrustGate(
            List<SignalOutcome> rowsIn, Map<String, Integer> notEvaluated) {
        List<SignalOutcome> all = rowsIn == null ? List.of() : rowsIn;
        List<SignalOutcome> signals = dedupPerStockDay(filterBoardSignals(all));
        // 대조군은 표본 경계(9/1) 이후만 — 그 전 대조군은 유니버스가 달라 base rate 가 낮다(edge 과대 방향).
        // 이전 산식 참고치(trustGateBetween)가 6/25 부터 접으면서 섞였다(2026-10-01). 짝을 잃은 날은 excludedDays 로 드러난다.
        List<SignalOutcome> controls = pairableControls(all);

        Map<LocalDate, List<BigDecimal>> sByDay = pctByDay(signals);
        Map<LocalDate, List<BigDecimal>> cByDay = pctByDay(controls);
        java.util.TreeSet<LocalDate> common = new java.util.TreeSet<>(sByDay.keySet());
        common.retainAll(cByDay.keySet());
        // 시그널은 있었는데 대조군 짝이 없어 빠진 날 — 조용히 빼지 않고 노출한다(§4c).
        int excludedDays = sByDay.size() - common.size();

        List<com.myplatform.backend.controlroom.TrustGateRules.DayPair> pairs = new ArrayList<>();
        for (LocalDate d : common) {
            pairs.add(new com.myplatform.backend.controlroom.TrustGateRules.DayPair(
                    d,
                    com.myplatform.backend.controlroom.TrustGateRules.meanOf(sByDay.get(d)),
                    com.myplatform.backend.controlroom.TrustGateRules.meanOf(cByDay.get(d))));
        }

        List<SignalOutcome> inWindow = signals.stream()
                .filter(s -> d3Ok(s) && common.contains(s.getSignalDate()))
                .collect(Collectors.toList());
        int controlRows = (int) controls.stream()
                .filter(s -> d3Ok(s) && common.contains(s.getSignalDate())).count();

        return com.myplatform.backend.controlroom.TrustGateRules.judge(
                pairs, inWindow.size(), controlRows, shapeOf(inWindow), excludedDays, notEvaluated);
    }

    /** 교정 평가(V59)가 OK 인 행인가 — 게이트가 읽는 유일한 조건. 레거시 evaluatedAt 은 보지 않는다. */
    private static boolean d3Ok(SignalOutcome s) {
        return s != null && s.getSignalDate() != null
                && SignalD3Evaluator.Status.OK.name().equals(s.getD3Status())
                && s.getD3PctChange() != null;
    }

    /** 교정 평가 OK 행의 일자별 수익률(d3PctChange) 목록. 그 외 행은 제외(§4c — 0 으로 세지 않는다). */
    private static Map<LocalDate, List<BigDecimal>> pctByDay(List<SignalOutcome> rows) {
        Map<LocalDate, List<BigDecimal>> out = new java.util.TreeMap<>();
        for (SignalOutcome s : rows) {
            if (!d3Ok(s)) continue;
            out.computeIfAbsent(s.getSignalDate(), k -> new ArrayList<>()).add(s.getD3PctChange());
        }
        return out;
    }

    /**
     * 손익의 모양 — 평균만으론 "큰 손실 한 번에 무너지는" 분포를 못 본다.
     * 각 축은 표본이 없으면 null 이다(0 으로 위장 금지 §4c).
     */
    private static com.myplatform.backend.controlroom.TrustGateRules.Shape shapeOf(List<SignalOutcome> rows) {
        List<BigDecimal> wins = new ArrayList<>(), losses = new ArrayList<>(), maes = new ArrayList<>();
        BigDecimal worst = null;
        for (SignalOutcome s : rows) {
            if (!d3Ok(s)) continue;
            BigDecimal pct = s.getD3PctChange();
            if (pct.signum() > 0) wins.add(pct); else losses.add(pct);
            if (worst == null || pct.compareTo(worst) < 0) worst = pct;
            if (s.getD3MaePct() != null) maes.add(s.getD3MaePct());
        }
        return new com.myplatform.backend.controlroom.TrustGateRules.Shape(
                scale2(com.myplatform.backend.controlroom.TrustGateRules.meanOf(wins)),
                scale2(com.myplatform.backend.controlroom.TrustGateRules.meanOf(losses)),
                scale2(worst),
                scale2(com.myplatform.backend.controlroom.TrustGateRules.meanOf(maes)));
    }

    private static BigDecimal scale2(BigDecimal v) {
        return v == null ? null : v.setScale(2, RoundingMode.HALF_UP);
    }


    /**
     * 같은 종목·같은 날 중복 시그널 dedup — 순수 함수(테스트 대상). <b>최초 기록(createdAt 최소)</b>만 남긴다.
     *
     * <p>V36 UNIQUE 는 (signal_type, stock_code, signal_date) 라, 장중 점수가 73→76 으로 오르면
     * 같은 종목·같은 날이 BUY 와 STRONG_BUY <b>두 행</b>으로 남는다(2026-08-21 감사 P2-F).
     * 두 행은 같은 3일 수익률 창을 공유해 독립 관측이 아니고, 65~74 와 75~84 밴드에 동시 계상된다.
     *
     * <p><b>왜 "최초"인가(2026-08-21 적대적 리뷰 A-1로 "마지막"에서 전환)</b>: 마지막 기록을 대표로
     * 삼으면 장중 STRONG_BUY 였다가 오후에 BUY 로 강등된 종목(= 이후 수익률이 나쁠 부류)이
     * STRONG_BUY 밴드에서 <b>체계적으로 제거</b>되는 생존편향이 생긴다. 최초 기록은 "사용자가 실제로
     * 그 시그널을 보고 행동할 수 있었던 시점"의 점수·가격이라 look-ahead 가 없다 — 측정 질문
     * ("점수 X 시그널을 보고 사면 어떻게 되나")의 정의와 일치한다. 승격분이 BUY 밴드에 남는 것은
     * 그 시점 실제 등급이 BUY 였으므로 편향이 아니라 사실이다. <b>"마지막 기록"으로 되돌리지 말 것.</b>
     *
     * <p>createdAt 은 V26 스키마상 NOT NULL 이지만 방어적으로: null 은 이기지 못함(기존 유지).
     * 동시각(초 단위 동률, 크론 더블런)은 id 작은 쪽(먼저 삽입) — DB 반환 순서 비의존 결정성.
     */
    static List<SignalOutcome> dedupPerStockDay(List<SignalOutcome> rows) {
        if (rows == null) return List.of();
        java.util.LinkedHashMap<String, SignalOutcome> byKey = new java.util.LinkedHashMap<>();
        for (SignalOutcome s : rows) {
            if (s == null) continue;
            String key = s.getStockCode() + "|" + s.getSignalDate();
            SignalOutcome existing = byKey.get(key);
            if (existing == null || isEarlierRecord(s, existing)) byKey.put(key, s);
        }
        return new ArrayList<>(byKey.values());
    }

    /** candidate 가 existing 보다 이른 기록인가 — createdAt 오름차순, 동률이면 id 작은 쪽. 순수. */
    private static boolean isEarlierRecord(SignalOutcome candidate, SignalOutcome existing) {
        LocalDateTime a = existing.getCreatedAt(), b = candidate.getCreatedAt();
        if (b == null) return false;              // 미상은 이기지 못함
        if (a == null) return true;
        if (b.isBefore(a)) return true;
        if (!b.equals(a)) return false;
        long idA = existing.getId() == null ? Long.MAX_VALUE : existing.getId();
        long idB = candidate.getId() == null ? Long.MAX_VALUE : candidate.getId();
        return idB < idA;
    }

    /**
     * 무작위 대조군만 격리 — 순수 함수. {@link #filterBoardSignals} 와 <b>교집합이 없어야 한다</b>
     * (CONTROL_RANDOM ∉ BOARD_SIGNAL_TYPES). 이 불변식이 깨지면 대조군이 밴드 집계를 오염시킨다.
     */
    static List<SignalOutcome> filterControlSignals(List<SignalOutcome> rows) {
        return rows.stream()
                .filter(s -> ControlGroupService.isControl(s.getSignalType()))
                .collect(Collectors.toList());
    }

    /**
     * 짝지은 비교에 쓸 수 있는 대조군 — 타입 + 대조군 표본 경계(9/1) 이후. 그 전 대조군은 유니버스가 달라 base rate 가
     * 낮다(edge 과대 방향, ControlGroupService 주석). 이전 산식 참고치가 6/25 부터 접으면서 섞였다(2026-10-01). 순수.
     */
    static List<SignalOutcome> pairableControls(List<SignalOutcome> rows) {
        return filterControlSignals(rows).stream()
                .filter(s -> s.getSignalDate() != null
                        && !s.getSignalDate().isBefore(ControlGroupService.CONTROL_SAMPLE_SINCE))
                .collect(Collectors.toList());
    }

    // ==================== 현재 산식 표본 — 화면 성적의 단일 출처(2026-10-01) ====================

    /**
     * 현재 산식 표본 — 경계 이후 · 보드 신호 · 교정 D+3 OK · 종목·날짜당 최초 기록 1건. 대조군은 짝지은 비교용으로 따로.
     * 경계가 미정이면 둘 다 비어 있다(화면은 '검증 중' — 옛 값으로 채우지 않는다).
     */
    public record CurrentSample(SignalSampleBoundary.Boundary boundary, LocalDate from,
                                List<SignalOutcome> rows, List<SignalOutcome> controls) {
        public boolean available() {
            return boundary.isSet();
        }
    }

    /**
     * 현재 산식 표본을 읽는다. 화면(오늘 탭·결론 카드·종합판단 이력·종목 신호 이력)이 같은 행을 보게 하는 단일 경로다.
     *
     * @param windowDays 0 이하면 경계부터 전부, 아니면 최근 N일과 경계 중 늦은 쪽부터
     */
    public CurrentSample currentSample(int windowDays) {
        SignalSampleBoundary.Boundary b = sampleBoundary();
        if (!b.isSet()) return new CurrentSample(b, null, List.of(), List.of());
        LocalDate from = currentSampleFrom(b.since(), windowDays, LocalDate.now());
        List<SignalOutcome> all = repository.findD3OkSince(from, SignalD3Evaluator.Status.OK.name());
        return new CurrentSample(b, from, currentSampleRows(all, from), currentSampleControls(all, from));
    }

    /** 표본 시작 — 경계·최근 N일·phase-38 컷오프 중 가장 늦은 날. 순수 함수(테스트 대상). */
    static LocalDate currentSampleFrom(LocalDate since, int windowDays, LocalDate today) {
        LocalDate from = since.isBefore(PHASE38_CUTOFF) ? PHASE38_CUTOFF : since;
        if (windowDays > 0) {
            LocalDate window = today.minusDays(windowDays);
            if (window.isAfter(from)) from = window;
        }
        return from;
    }

    /** 보드 신호만 · 최초 기록 1건 · 교정 OK · 시작일 이후. 쿼리 결과를 한 번 더 걸러 쿼리 조건에 기대지 않는다. 순수. */
    static List<SignalOutcome> currentSampleRows(List<SignalOutcome> all, LocalDate from) {
        if (all == null || from == null) return List.of();
        return dedupPerStockDay(filterBoardSignals(all)).stream()
                .filter(s -> d3Ok(s) && !s.getSignalDate().isBefore(from))
                .collect(Collectors.toList());
    }

    private static List<SignalOutcome> currentSampleControls(List<SignalOutcome> all, LocalDate from) {
        if (all == null || from == null) return List.of();
        return pairableControls(all).stream()
                .filter(s -> d3Ok(s) && !s.getSignalDate().isBefore(from))
                .collect(Collectors.toList());
    }

    /**
     * 교정 D+3 값을 레거시 자리(hit·pctChange3d·alpha3d·mfe/mae)에 얹은 <b>읽기 전용 사본</b> — 기존 집계 함수를 그대로 쓴다.
     * id 를 비워 둔다: 실수로 저장돼도 원본 행(레거시 값)을 덮어쓰지 못한다. 순수 함수.
     */
    static SignalOutcome correctedView(SignalOutcome s) {
        return s.toBuilder()
                .id(null)
                .hit(s.getD3Hit())
                .pctChange3d(s.getD3PctChange())
                .alpha3d(s.getD3Alpha())
                .mfePct3d(s.getD3MfePct())
                .maePct3d(s.getD3MaePct())
                .priceAfter3d(s.getD3Close())
                .evaluatedAt(s.getD3EvaluatedAt())
                .build();
    }

    static List<SignalOutcome> correctedViews(List<SignalOutcome> rows) {
        return rows.stream().map(SignalOutcomeService::correctedView).collect(Collectors.toList());
    }

    /**
     * 종합판단 보드 '이력' 열 — 현재 산식 표본에서 종목별 [코드, 평가 수, 적중 수, 평균 α(교정)].
     * 형식은 예전 레거시 집계 쿼리와 같아 {@code JudgmentBoardService.toTrackRecordMap} 를 그대로 쓴다.
     */
    public List<Object[]> currentTrackAggregates(java.util.Collection<String> codes) {
        if (codes == null || codes.isEmpty()) return List.of();
        CurrentSample cs = currentSample(SignalHistoryService.WINDOW_DAYS);
        return trackAggregates(cs.rows(), new java.util.HashSet<>(codes));
    }

    /** 순수 — 표본 행 → 종목별 집계. avgAlpha 는 교정 α 가 있는 행만 평균(없으면 null, §4c). */
    static List<Object[]> trackAggregates(List<SignalOutcome> sampleRows, java.util.Set<String> codes) {
        Map<String, List<SignalOutcome>> byCode = new java.util.LinkedHashMap<>();
        for (SignalOutcome s : sampleRows) {
            if (s.getStockCode() == null || !codes.contains(s.getStockCode())) continue;
            byCode.computeIfAbsent(s.getStockCode(), k -> new ArrayList<>()).add(s);
        }
        List<Object[]> out = new ArrayList<>();
        for (Map.Entry<String, List<SignalOutcome>> e : byCode.entrySet()) {
            List<SignalOutcome> rows = e.getValue();
            long hits = rows.stream().filter(s -> Boolean.TRUE.equals(s.getD3Hit())).count();
            List<BigDecimal> alphas = rows.stream().map(SignalOutcome::getD3Alpha)
                    .filter(java.util.Objects::nonNull).collect(Collectors.toList());
            BigDecimal avgAlpha = alphas.isEmpty() ? null
                    : com.myplatform.backend.controlroom.TrustGateRules.meanOf(alphas);
            out.add(new Object[]{e.getKey(), (long) rows.size(), hits, avgAlpha});
        }
        return out;
    }

    /** 결론 카드 매매계획 — 현재 산식 표본에서 그 등급 시그널의 D+1~D+3 평균 최고·최저(교정). */
    public record MfeMae(int count, BigDecimal avgMfePct, BigDecimal avgMaePct, SignalSampleBoundary.Boundary boundary) {}

    public MfeMae currentMfeMae(String signalType, int windowDays) {
        CurrentSample cs = currentSample(windowDays);
        return mfeMaeOf(cs.rows(), signalType, cs.boundary());
    }

    /** 순수 — 표본 행 중 그 등급만. 값이 없는 축은 null(0 으로 위장 금지). */
    static MfeMae mfeMaeOf(List<SignalOutcome> sampleRows, String signalType, SignalSampleBoundary.Boundary boundary) {
        List<SignalOutcome> rows = sampleRows.stream()
                .filter(s -> signalType != null && signalType.equals(s.getSignalType()))
                .collect(Collectors.toList());
        List<BigDecimal> mfes = rows.stream().map(SignalOutcome::getD3MfePct)
                .filter(java.util.Objects::nonNull).collect(Collectors.toList());
        List<BigDecimal> maes = rows.stream().map(SignalOutcome::getD3MaePct)
                .filter(java.util.Objects::nonNull).collect(Collectors.toList());
        return new MfeMae(rows.size(),
                mfes.isEmpty() ? null : scale2(com.myplatform.backend.controlroom.TrustGateRules.meanOf(mfes)),
                maes.isEmpty() ? null : scale2(com.myplatform.backend.controlroom.TrustGateRules.meanOf(maes)),
                boundary);
    }

    /** 결론 카드 첫 줄 — 등급별 현재 산식 성적(교정 D+3). 순수. */
    static List<com.myplatform.backend.dto.SignalBandAccuracyDto.TypeStat> aggregateTypeStats(List<SignalOutcome> sampleRows) {
        List<com.myplatform.backend.dto.SignalBandAccuracyDto.TypeStat> out = new ArrayList<>();
        for (String type : List.of("STRONG_BUY", "BUY")) {
            List<SignalOutcome> rows = sampleRows.stream()
                    .filter(s -> type.equals(s.getSignalType())).collect(Collectors.toList());
            if (rows.isEmpty()) continue;
            long hits = rows.stream().filter(s -> Boolean.TRUE.equals(s.getD3Hit())).count();
            List<BigDecimal> pcts = rows.stream().map(SignalOutcome::getD3PctChange)
                    .filter(java.util.Objects::nonNull).collect(Collectors.toList());
            List<BigDecimal> alphas = rows.stream().map(SignalOutcome::getD3Alpha)
                    .filter(java.util.Objects::nonNull).collect(Collectors.toList());
            out.add(com.myplatform.backend.dto.SignalBandAccuracyDto.TypeStat.builder()
                    .signalType(type)
                    .totalSignals(rows.size())
                    .hitCount(hits)
                    .hitRate(BigDecimal.valueOf(hits * 100).divide(BigDecimal.valueOf(rows.size()), 2, RoundingMode.HALF_UP))
                    .avgPctChange(pcts.isEmpty() ? null : scale2(com.myplatform.backend.controlroom.TrustGateRules.meanOf(pcts)))
                    .avgAlpha(alphas.isEmpty() ? null : scale2(com.myplatform.backend.controlroom.TrustGateRules.meanOf(alphas)))
                    .build());
        }
        return out;
    }

    /**
     * 조건부 적중률 — <b>보드 종합점수(STRONG_BUY/BUY) 격리 + phase-38 컷오프</b> 이후 평가 완료분 기준.
     * 다른 시그널 소스(AI/Composite/수급급등)는 점수 스케일이 달라 제외하고, phase-38 이전 "추격 점수" 표본도 제외해
     * "현재 산식의 종합점수가 실제 수익과 상관있나"만 측정한다.
     */
    public com.myplatform.backend.dto.SignalBandAccuracyDto getAccuracyByBand(int days) {
        int d = days < 1 ? 90 : days;
        // 현재 산식 표본만(2026-10-01): 경계 이후 · 교정 D+3 OK · 종목·날짜당 최초 기록 1건. 경계 미정이면 전부 빈 집계 —
        // 예전엔 phase-38 이후 레거시 평가값(배치 시점 가격)을 "실측"으로 보여줘 이전 산식 성적이 현재 점수의 성적처럼 읽혔다.
        // 대조군 행은 무작위 독립 추출이라 dedup 대상 아님(단 승격일엔 대조군이 시그널보다 1행 많아지는 잔여 비대칭 — R9).
        CurrentSample cs = currentSample(d);
        // 집계 함수는 레거시 자리를 읽으므로 교정값을 얹은 사본을 넘긴다(원본 행은 건드리지 않는다).
        List<SignalOutcome> rows = correctedViews(cs.rows());
        // 대조군은 비교용으로만 — 아래 bands/categories/regimes 집계에는 절대 넘기지 않는다.
        List<SignalOutcome> controls = correctedViews(cs.controls());
        return com.myplatform.backend.dto.SignalBandAccuracyDto.builder()
                .daysWindow(d)
                .since(cs.from())
                .sampleStatus(cs.boundary().status().name())
                .sampleSince(cs.boundary().since())
                .basis("D3_CORRECTED")
                .evaluatedCount(rows.size())
                .typeStats(aggregateTypeStats(cs.rows()))
                .controlComparison(aggregateControlComparison(rows, controls))
                .bands(aggregateBands(rows))
                .categories(aggregateCategories(rows))
                .catalysts(aggregateCatalysts(rows))
                .regimes(aggregateRegimes(rows))
                .channels(aggregateChannels(rows))
                .indexChannels(aggregateIndexChannels(rows))
                .build();
    }

    /**
     * 시장 국면별 집계 (V32) — 순수 함수. "하락장에서도 먹히나" 검증용.
     * regime 컬럼 NULL(미수집) 행은 제외.
     *
     * <p><b>⚠ 유효 표본 = distinctDays(고유 signal_date)</b>(P3-11): regime 은 지수 축이라 같은 날 전 시그널이
     * 동일 국면값 = 서로 독립이 아니다. rows(행 수)로 재면 표본부족을 표본충분으로 위장(§4c). 지수 채널
     * (aggregateIndexChannels)과 동일 원칙 — 유의 판정은 distinctDays &lt; {@link #MIN_DISTINCT_DAYS} 기준.
     */
    static List<com.myplatform.backend.dto.SignalBandAccuracyDto.RegimeStat> aggregateRegimes(
            List<SignalOutcome> rows) {
        String[][] defs = {
                {"BULL", "상승장"},
                {"BEAR", "하락장"},
                {"SIDEWAYS", "횡보장"},
        };
        List<com.myplatform.backend.dto.SignalBandAccuracyDto.RegimeStat> result = new ArrayList<>();
        for (String[] def : defs) {
            long total = 0, hits = 0;
            BigDecimal pctSum = BigDecimal.ZERO;
            long pctCount = 0;
            Set<LocalDate> days = new java.util.HashSet<>();   // 고유 signal_date = 진짜 독립 표본 수
            for (SignalOutcome s : rows) {
                if (!def[0].equals(s.getRegimeAtSignal())) continue;
                total++;
                if (s.getSignalDate() != null) days.add(s.getSignalDate());
                if (Boolean.TRUE.equals(s.getHit())) hits++;
                if (s.getPctChange3d() != null) { pctSum = pctSum.add(s.getPctChange3d()); pctCount++; }
            }
            long distinctDays = days.size();
            result.add(com.myplatform.backend.dto.SignalBandAccuracyDto.RegimeStat.builder()
                    .regime(def[0])
                    .label(def[1])
                    .totalSignals(total)
                    .hitCount(hits)
                    .hitRate(rate(hits, total))
                    .avgPctChange(avg(pctSum, pctCount))
                    .distinctDays(distinctDays)
                    .insufficientSample(distinctDays < MIN_DISTINCT_DAYS)
                    .build());
        }
        return result;
    }

    /**
     * 재료 방향별 집계 (V31) — 순수 함수. "재료 있는 추천이 더 먹히나" 검증용.
     * catalyst 컬럼 NULL(미수집) 행은 제외. NONE = 뉴스는 봤으나 재료 없음.
     */
    static List<com.myplatform.backend.dto.SignalBandAccuracyDto.CatalystStat> aggregateCatalysts(
            List<SignalOutcome> rows) {
        String[][] defs = {
                {"POSITIVE", "호재"},
                {"NEGATIVE", "악재"},
                {"NEUTRAL", "중립"},
                {"NONE", "재료없음"},
        };
        List<com.myplatform.backend.dto.SignalBandAccuracyDto.CatalystStat> result = new ArrayList<>();
        for (String[] def : defs) {
            long total = 0, hits = 0;
            BigDecimal pctSum = BigDecimal.ZERO;
            long pctCount = 0;
            for (SignalOutcome s : rows) {
                if (!def[0].equals(s.getCatalystDirectionAtSignal())) continue;
                total++;
                if (Boolean.TRUE.equals(s.getHit())) hits++;
                if (s.getPctChange3d() != null) { pctSum = pctSum.add(s.getPctChange3d()); pctCount++; }
            }
            result.add(com.myplatform.backend.dto.SignalBandAccuracyDto.CatalystStat.builder()
                    .direction(def[0])
                    .label(def[1])
                    .totalSignals(total)
                    .hitCount(hits)
                    .hitRate(rate(hits, total))
                    .avgPctChange(avg(pctSum, pctCount))
                    .build());
        }
        return result;
    }

    /** 대조군 비교 판정 최소 표본 — 양쪽 각각 이 수 미만이면 판정 보류(§4c: 표본부족을 결론으로 위장 금지). */
    static final int MIN_CONTROL_SAMPLE = 30;

    /**
     * 대조군 비교 최소 <b>고유일수</b> — 행 수(MIN_CONTROL_SAMPLE)만으로는 부족하다.
     * 보드 시그널은 하루 최대 10건이 같은 날 기록되고 대조군도 1:1로 붙으므로, 행 수 30건은
     * 최소 3거래일치일 수 있다. 같은 날 행들은 같은 시장 충격을 공유해 독립 표본이 아니며
     * 유효 자유도가 과대평가되면 SE 과소 → |z| 과대 → 우연을 "유의"로 선언한다.
     * P3-11 이 regime/vol_regime/지수채널(지수 축)에 적용한 distinctDays 원리와 동일한 이유다.
     */
    static final int MIN_CONTROL_DISTINCT_DAYS = 10;

    /** 양측 5% 유의 임계 z. */
    private static final double Z_CRITICAL_95 = 1.96;

    /**
     * 무작위 대조군 대비 집계 — 순수 함수(테스트 대상). <b>적중률 해석의 기준선</b>(P2-19 ④).
     *
     * <p>대조군은 시그널과 <b>같은 날·같은 유니버스·같은 가격기준·같은 벤치마크</b>로 기록되므로,
     * 두 적중률의 차이가 곧 "점수가 더한 값"이다.
     *
     * <p><b>비교 창 정렬(2026-08-21)</b>: 호출자가 넘기는 두 목록은 창이 다를 수 있다 — 대조군은
     * 2026-08-05 도입이라 그 이전 시그널에는 짝이 없고, 그대로 빼면 edge 가 "점수의 기여"가 아니라
     * <b>기간(시장) 차이</b>를 담는다. 그래서 여기서 <b>양쪽 모두 평가 완료 행이 있는 날짜</b>로 교집합을
     * 잡아 두 집합을 함께 좁힌다(설계 5조건 중 "같은 날"을 집계 단위에서도 지킴). 좁힌 결과는
     * {@code comparisonFrom/To/Days} 로 응답에 노출한다. <b>이 정렬을 제거하지 말 것</b> —
     * 제거하면 대조군을 만든 목적 자체가 무효가 된다. 밴드/카테고리 집계는 전체 창을 그대로 쓴다.
     *
     * <p>주의: 유의하지 않다({@code significant=false})는 것은 "우위가 없다"가 아니라 <b>"있다고 말할 근거가
     * 없다"</b>이다. 표본이 작으면 실제 우위가 있어도 검출되지 않는다 — 그래서 n 을 함께 노출한다.
     */
    static com.myplatform.backend.dto.SignalBandAccuracyDto.ControlComparison aggregateControlComparison(
            List<SignalOutcome> boardRows, List<SignalOutcome> controlRows) {
        // ── 비교 창 정렬(2026-08-21) ────────────────────────────────────────────────
        // 대조군(CONTROL_RANDOM)은 2026-08-05 도입이라 그 이전 시그널에는 짝이 없다. 정렬하지 않으면
        // 시그널은 컷오프(6/25)부터, 대조군은 8/5부터 집계돼 두 비율이 서로 다른 기간에서 나온다
        // → edge 가 "점수의 기여"가 아니라 "기간(시장) 차이"를 포함해 해석 불가가 된다.
        // 대조군 설계의 5조건 중 "같은 날"을 집계 단위에서도 지키기 위해, 양쪽 모두 평가 완료 행이
        // 있는 날짜만 비교 대상으로 삼는다. (밴드/카테고리 집계는 전체 창 그대로 — 여기서만 좁힌다)
        List<SignalOutcome> sRows = comparableRows(boardRows);
        List<SignalOutcome> cRows = comparableRows(controlRows);
        java.util.TreeSet<LocalDate> sDates = signalDatesOf(sRows);
        java.util.TreeSet<LocalDate> common = new java.util.TreeSet<>(sDates);
        common.retainAll(signalDatesOf(cRows));
        // 짝(대조군) 없는 날의 시그널은 비교에서 빠진다 — 대조군 기록 실패(유니버스 캐시 공백·시세 미확보)는
        // 변동성 큰 날에 몰릴 수 있어 이 제외 자체가 편향일 수 있다(리뷰 A-4). 빠진 날 수를 노출해
        // 관측 가능하게 한다(§4c: 조용한 제외 금지) — 이 값이 크면 비교창이 평온한 날로 치우친 것.
        int excludedSignalDays = sDates.size() - common.size();

        long sN = 0, sHits = 0, cN = 0, cHits = 0;
        BigDecimal sPct = BigDecimal.ZERO, cPct = BigDecimal.ZERO;
        long sPctN = 0, cPctN = 0;

        for (SignalOutcome s : sRows) {
            if (!common.contains(s.getSignalDate())) continue;
            sN++;
            if (Boolean.TRUE.equals(s.getHit())) sHits++;
            if (s.getPctChange3d() != null) { sPct = sPct.add(s.getPctChange3d()); sPctN++; }
        }
        for (SignalOutcome c : cRows) {
            if (!common.contains(c.getSignalDate())) continue;
            cN++;
            if (Boolean.TRUE.equals(c.getHit())) cHits++;
            if (c.getPctChange3d() != null) { cPct = cPct.add(c.getPctChange3d()); cPctN++; }
        }

        BigDecimal sRate = rate(sHits, sN), cRate = rate(cHits, cN);
        BigDecimal sAvg = avg(sPct, sPctN), cAvg = avg(cPct, cPctN);
        // 행 수 + 고유일수 이중 게이트 — 하루 최대 10건이 뭉쳐 들어오므로 행 수만 보면 3거래일치로도
        // MIN_CONTROL_SAMPLE(30)을 넘겨 "유의" 판정이 나온다. 같은 날 행들은 같은 시장 충격을 공유해
        // 독립 표본이 아니다(P3-11 이 지수 축에 적용한 distinctDays 원리를 여기에도 적용).
        int comparisonDays = common.size();
        boolean insufficient = sN < MIN_CONTROL_SAMPLE || cN < MIN_CONTROL_SAMPLE
                || comparisonDays < MIN_CONTROL_DISTINCT_DAYS;

        BigDecimal edgeRate = (sRate != null && cRate != null) ? sRate.subtract(cRate) : null;
        BigDecimal edgePct = (sAvg != null && cAvg != null) ? sAvg.subtract(cAvg) : null;

        Double z = twoProportionZ(sHits, sN, cHits, cN);
        boolean significant = !insufficient && z != null && Math.abs(z) >= Z_CRITICAL_95;

        return com.myplatform.backend.dto.SignalBandAccuracyDto.ControlComparison.builder()
                .comparisonFrom(common.isEmpty() ? null : common.first())
                .comparisonTo(common.isEmpty() ? null : common.last())
                .comparisonDays(comparisonDays)
                .excludedSignalDays(excludedSignalDays)
                .signalCount(sN).signalHitRate(sRate).signalAvgPctChange(sAvg)
                .controlCount(cN).controlHitRate(cRate).controlAvgPctChange(cAvg)
                .edgeHitRate(edgeRate).edgePctChange(edgePct)
                .zScore(z == null ? null : BigDecimal.valueOf(z).setScale(2, RoundingMode.HALF_UP))
                .significant(significant)
                .insufficientSample(insufficient)
                .verdict(controlVerdict(insufficient, significant, edgeRate, sN, cN, comparisonDays))
                .build();
    }

    /** 비교 대상 정규화 — 평가 완료 + 일자 있는 행만. 순수 함수. */
    private static List<SignalOutcome> comparableRows(List<SignalOutcome> rows) {
        if (rows == null) return List.of();
        List<SignalOutcome> out = new ArrayList<>();
        for (SignalOutcome s : rows) {
            if (s != null && s.getEvaluatedAt() != null && s.getSignalDate() != null) out.add(s);
        }
        return out;
    }

    /** 행 목록의 고유 시그널 일자(정렬 집합). 순수 함수. */
    private static java.util.TreeSet<LocalDate> signalDatesOf(List<SignalOutcome> rows) {
        java.util.TreeSet<LocalDate> dates = new java.util.TreeSet<>();
        for (SignalOutcome s : rows) dates.add(s.getSignalDate());
        return dates;
    }

    /**
     * 2비율 z검정 통계량 — 순수 함수. 합동비율 사용.
     * 표본이 0이거나 합동비율이 0/1(전부 적중 또는 전무)이면 계산 불가 → null(§4c).
     */
    static Double twoProportionZ(long hits1, long n1, long hits2, long n2) {
        if (n1 <= 0 || n2 <= 0) return null;
        double p1 = (double) hits1 / n1;
        double p2 = (double) hits2 / n2;
        double pooled = (double) (hits1 + hits2) / (n1 + n2);
        if (pooled <= 0 || pooled >= 1) return null;
        double se = Math.sqrt(pooled * (1 - pooled) * (1.0 / n1 + 1.0 / n2));
        if (se <= 0) return null;
        return (p1 - p2) / se;
    }

    /** 사람이 읽는 한 줄 결론 — 표본부족/무의미/우위/열위를 구분해 과장 없이 말한다. */
    static String controlVerdict(boolean insufficient, boolean significant, BigDecimal edgeRate,
                                 long signalCount, long controlCount, int comparisonDays) {
        if (insufficient) {
            return String.format("표본 부족(시그널 %d / 대조군 %d — 각 %d건 필요 · 공통 관측 %d일 — %d일 필요) "
                            + "— 아직 판정할 수 없음",
                    signalCount, controlCount, MIN_CONTROL_SAMPLE, comparisonDays, MIN_CONTROL_DISTINCT_DAYS);
        }
        if (edgeRate == null) return "적중률 산출 불가 — 판정 보류";
        if (!significant) {
            return String.format("무작위와 구분되지 않음(차이 %+.1f%%p, 통계적으로 유의하지 않음) "
                    + "— 점수를 매수 근거로 쓸 근거 없음", edgeRate.doubleValue());
        }
        return edgeRate.signum() > 0
                ? String.format("무작위 대비 유의한 우위 (+%.1f%%p)", edgeRate.doubleValue())
                : String.format("무작위보다 유의하게 나쁨 (%.1f%%p) — 산식 점검 필요", edgeRate.doubleValue());
    }

    /**
     * V30 카테고리 스냅샷 위생 — <b>순수 함수(테스트 대상)</b>. 음수는 표시 계약의 NA sentinel(-1)이지
     * 점수가 아니다(실점수는 0~20) → NULL(미수집)로 변환. 0 은 진짜 약세라 보존한다(AUDIT R7).
     */
    static Integer sanitizeCategorySnapshot(Integer score) {
        return (score == null || score < 0) ? null : score;
    }

    /** 점수 구간별 집계 — 순수 함수 (테스트 대상). signalScore 없는 행은 제외. */
    static List<com.myplatform.backend.dto.SignalBandAccuracyDto.BandStat> aggregateBands(
            List<SignalOutcome> rows) {
        List<com.myplatform.backend.dto.SignalBandAccuracyDto.BandStat> result = new ArrayList<>();
        for (int[] band : SCORE_BANDS) {
            long total = 0, hits = 0;
            BigDecimal pctSum = BigDecimal.ZERO, alphaSum = BigDecimal.ZERO;
            long pctCount = 0, alphaCount = 0;
            for (SignalOutcome s : rows) {
                Integer score = s.getSignalScore();
                if (score == null || score < band[0] || score > band[1]) continue;
                total++;
                if (Boolean.TRUE.equals(s.getHit())) hits++;
                if (s.getPctChange3d() != null) { pctSum = pctSum.add(s.getPctChange3d()); pctCount++; }
                if (s.getAlpha3d() != null) { alphaSum = alphaSum.add(s.getAlpha3d()); alphaCount++; }
            }
            result.add(com.myplatform.backend.dto.SignalBandAccuracyDto.BandStat.builder()
                    .band(band[0] + "~" + band[1])
                    .scoreFrom(band[0])
                    .scoreTo(band[1])
                    .totalSignals(total)
                    .hitCount(hits)
                    .hitRate(rate(hits, total))
                    .avgPctChange(avg(pctSum, pctCount))
                    .avgAlpha(avg(alphaSum, alphaCount))
                    .build());
        }
        return result;
    }

    /** 카테고리 강세 표본별 집계 — 순수 함수. <b>카테고리별 임계</b>(척도 상이, P1-6 실측). V30 NULL 행 제외. */
    static List<com.myplatform.backend.dto.SignalBandAccuracyDto.CategoryStat> aggregateCategories(
            List<SignalOutcome> rows) {
        // {key, label, strongThreshold} — 카테고리별 임계
        Object[][] defs = {
                {"earnings", "실적", EARNINGS_STRONG_THRESHOLD},
                {"supplyDemand", "수급", SUPPLY_STRONG_THRESHOLD},
                {"technical", "기술", TECHNICAL_STRONG_THRESHOLD},
                {"sectorMomentum", "섹터", SECTOR_STRONG_THRESHOLD},
        };
        List<com.myplatform.backend.dto.SignalBandAccuracyDto.CategoryStat> result = new ArrayList<>();
        for (Object[] def : defs) {
            String key = (String) def[0];
            String label = (String) def[1];
            int threshold = (int) def[2];
            long total = 0, hits = 0;
            BigDecimal pctSum = BigDecimal.ZERO, alphaSum = BigDecimal.ZERO;
            long pctCount = 0, alphaCount = 0;
            for (SignalOutcome s : rows) {
                Integer score = categoryScore(s, key);
                if (score == null || score < threshold) continue;   // 카테고리별 임계
                total++;
                if (Boolean.TRUE.equals(s.getHit())) hits++;
                if (s.getPctChange3d() != null) { pctSum = pctSum.add(s.getPctChange3d()); pctCount++; }
                if (s.getAlpha3d() != null) { alphaSum = alphaSum.add(s.getAlpha3d()); alphaCount++; }
            }
            result.add(com.myplatform.backend.dto.SignalBandAccuracyDto.CategoryStat.builder()
                    .key(key)
                    .label(label)
                    .strongThreshold(threshold)
                    .totalSignals(total)
                    .hitCount(hits)
                    .hitRate(rate(hits, total))
                    .avgPctChange(avg(pctSum, pctCount))
                    .avgAlpha(avg(alphaSum, alphaCount))
                    .build());
        }
        return result;
    }

    /**
     * 히스토리(최신→과거 순) → 회귀 채널 — 순수 함수(테스트 대상). 차트/보드와 동일 산식
     * ({@link com.myplatform.backend.util.TrendChannelCalculator}). 가격 결측 봉은 건너뛰고,
     * 유효 봉 &lt;10 이면 null(§4c — 위장 금지).
     */
    static com.myplatform.backend.util.TrendChannelCalculator.Channel computeChannelFromHistory(
            List<com.myplatform.backend.entity.StockPriceHistory> newestFirst) {
        if (newestFirst == null || newestFirst.isEmpty()) return null;
        List<com.myplatform.backend.util.TrendChannelCalculator.Bar> bars = new ArrayList<>();
        for (int i = newestFirst.size() - 1; i >= 0; i--) {   // 최신→과거 입력을 과거→최신으로
            var h = newestFirst.get(i);
            if (h == null || h.getHighPrice() == null || h.getLowPrice() == null || h.getClosePrice() == null) continue;
            bars.add(new com.myplatform.backend.util.TrendChannelCalculator.Bar(
                    h.getHighPrice().doubleValue(), h.getLowPrice().doubleValue(), h.getClosePrice().doubleValue()));
        }
        return com.myplatform.backend.util.TrendChannelCalculator.compute(bars);
    }

    /** V49 채널 위치 밴드 경계 — ≤33 하단 / 34~66 중단 / ≥67 상단. */
    static final int CHANNEL_LOW_BAND_MAX = 33;
    static final int CHANNEL_HIGH_BAND_MIN = 67;

    /**
     * 채널 상태별 집계 (V49) — 순수 함수. "상승 채널 하단(눌림목) 매수가 실제로 먹히나 /
     * 상단(추격)이 실제로 부진한가" 검증용. 방향(UP/DOWN/FLAT) × 위치 밴드(하단/중단/상단) 9칸.
     * channel 컬럼 NULL(미수집) 행은 제외. 표본 적은 칸은 n 으로 노출(§4c — 표본부족 위장 금지).
     */
    static List<com.myplatform.backend.dto.SignalBandAccuracyDto.ChannelStat> aggregateChannels(
            List<SignalOutcome> rows) {
        String[][] dirDefs = {{"UP", "상승채널"}, {"DOWN", "하락채널"}, {"FLAT", "박스권"}};
        String[][] posDefs = {{"LOW", "하단(≤33%)"}, {"MID", "중단(34~66%)"}, {"HIGH", "상단(≥67%)"}};
        List<com.myplatform.backend.dto.SignalBandAccuracyDto.ChannelStat> result = new ArrayList<>();
        for (String[] dir : dirDefs) {
            for (String[] pos : posDefs) {
                long total = 0, hits = 0;
                BigDecimal pctSum = BigDecimal.ZERO, alphaSum = BigDecimal.ZERO;
                long pctCount = 0, alphaCount = 0;
                for (SignalOutcome s : rows) {
                    if (!dir[0].equals(s.getChannelDirectionAtSignal())) continue;
                    Integer p = s.getChannelPositionAtSignal();
                    if (p == null || !pos[0].equals(positionBand(p))) continue;
                    total++;
                    if (Boolean.TRUE.equals(s.getHit())) hits++;
                    if (s.getPctChange3d() != null) { pctSum = pctSum.add(s.getPctChange3d()); pctCount++; }
                    if (s.getAlpha3d() != null) { alphaSum = alphaSum.add(s.getAlpha3d()); alphaCount++; }
                }
                result.add(com.myplatform.backend.dto.SignalBandAccuracyDto.ChannelStat.builder()
                        .direction(dir[0])
                        .positionBand(pos[0])
                        .label(dir[1] + " " + pos[1])
                        .totalSignals(total)
                        .hitCount(hits)
                        .hitRate(rate(hits, total))
                        .avgPctChange(avg(pctSum, pctCount))
                        .avgAlpha(avg(alphaSum, alphaCount))
                        .build());
            }
        }
        return result;
    }

    /**
     * 유효 표본 최소 고유일 수 (V50 지수 채널) — 지수 축은 같은 날 전 시그널이 동일값이라 <b>고유 signal_date</b>
     * 로 센다. 행 수가 아무리 많아도 distinctDays 가 이 값 미만이면 insufficientSample(§4c 위장 금지).
     */
    static final int MIN_DISTINCT_DAYS = 10;

    /**
     * KOSPI 지수 채널 상태별 집계 (V50) — 순수 함수. 방향(UP/DOWN/FLAT) × 위치 밴드(하단/중단/상단) 9칸.
     * index_channel 컬럼 NULL(미수집) 행은 제외.
     *
     * <p><b>⚠ 유효 표본 = distinct signal_date 수</b>(행 수 아님): 지수 축은 종목 무관이라 같은 날 전 시그널이
     * 동일 채널값 = 서로 독립이 아니다. rows 기준으로 재면 표본부족을 표본충분으로 위장하는 셈(§4c). 각 셀에
     * distinctDays 를 함께 반환하고 insufficientSample 판정은 distinctDays &lt; {@link #MIN_DISTINCT_DAYS} 기준.
     */
    static List<com.myplatform.backend.dto.SignalBandAccuracyDto.IndexChannelStat> aggregateIndexChannels(
            List<SignalOutcome> rows) {
        String[][] dirDefs = {{"UP", "지수 상승채널"}, {"DOWN", "지수 하락채널"}, {"FLAT", "지수 박스권"}};
        String[][] posDefs = {{"LOW", "하단(≤33%)"}, {"MID", "중단(34~66%)"}, {"HIGH", "상단(≥67%)"}};
        List<com.myplatform.backend.dto.SignalBandAccuracyDto.IndexChannelStat> result = new ArrayList<>();
        for (String[] dir : dirDefs) {
            for (String[] pos : posDefs) {
                long total = 0, hits = 0;
                BigDecimal pctSum = BigDecimal.ZERO, alphaSum = BigDecimal.ZERO;
                long pctCount = 0, alphaCount = 0;
                Set<LocalDate> days = new java.util.HashSet<>();   // 고유 signal_date = 진짜 독립 표본 수
                for (SignalOutcome s : rows) {
                    if (!dir[0].equals(s.getIndexChannelDirectionAtSignal())) continue;
                    Integer p = s.getIndexChannelPositionAtSignal();
                    if (p == null || !pos[0].equals(positionBand(p))) continue;
                    total++;
                    if (s.getSignalDate() != null) days.add(s.getSignalDate());
                    if (Boolean.TRUE.equals(s.getHit())) hits++;
                    if (s.getPctChange3d() != null) { pctSum = pctSum.add(s.getPctChange3d()); pctCount++; }
                    if (s.getAlpha3d() != null) { alphaSum = alphaSum.add(s.getAlpha3d()); alphaCount++; }
                }
                long distinctDays = days.size();
                result.add(com.myplatform.backend.dto.SignalBandAccuracyDto.IndexChannelStat.builder()
                        .direction(dir[0])
                        .positionBand(pos[0])
                        .label(dir[1] + " " + pos[1])
                        .totalSignals(total)
                        .hitCount(hits)
                        .hitRate(rate(hits, total))
                        .avgPctChange(avg(pctSum, pctCount))
                        .avgAlpha(avg(alphaSum, alphaCount))
                        .distinctDays(distinctDays)
                        .insufficientSample(distinctDays < MIN_DISTINCT_DAYS)
                        .build());
            }
        }
        return result;
    }

    /** 채널 위치(0~100) → 밴드 키. 순수 함수(테스트 대상). */
    static String positionBand(int position) {
        if (position <= CHANNEL_LOW_BAND_MAX) return "LOW";
        if (position >= CHANNEL_HIGH_BAND_MIN) return "HIGH";
        return "MID";
    }

    private static Integer categoryScore(SignalOutcome s, String key) {
        return switch (key) {
            case "earnings" -> s.getEarningsAtSignal();
            case "supplyDemand" -> s.getSupplyDemandAtSignal();
            case "technical" -> s.getTechnicalAtSignal();
            case "sectorMomentum" -> s.getSectorMomentumAtSignal();
            default -> null;
        };
    }

    private static BigDecimal rate(long hits, long total) {
        if (total == 0) return BigDecimal.ZERO;
        return BigDecimal.valueOf(hits)
                .multiply(BigDecimal.valueOf(100))
                .divide(BigDecimal.valueOf(total), 2, RoundingMode.HALF_UP);
    }

    private static BigDecimal avg(BigDecimal sum, long count) {
        if (count == 0) return null;
        return sum.divide(BigDecimal.valueOf(count), 2, RoundingMode.HALF_UP);
    }

    /**
     * 일별 시계열 — phase 33. 프론트 그래프용.
     * 최근 N일 (signalDate 기준) 의 시그널별 hit-rate / 평균 변동률 / 평균 alpha 를 일자별로 반환.
     */
    public SignalTimeseriesDto getTimeseries(String signalTypeFilter, int days) {
        int d = days < 1 ? 60 : days;
        LocalDate from = LocalDate.now().minusDays(d);
        List<Object[]> rows = repository.aggregateDailyTimeseries(from);
        List<SignalTimeseriesDto.Point> points = new ArrayList<>();
        boolean filterActive = signalTypeFilter != null && !signalTypeFilter.isBlank();
        for (Object[] row : rows) {
            LocalDate date = (LocalDate) row[0];
            String type = (String) row[1];
            if (filterActive && !signalTypeFilter.equals(type)) continue;
            long total = ((Number) row[2]).longValue();
            long hits = row[3] == null ? 0L : ((Number) row[3]).longValue();
            BigDecimal hitRate = total == 0 ? BigDecimal.ZERO
                    : BigDecimal.valueOf(hits)
                            .multiply(BigDecimal.valueOf(100))
                            .divide(BigDecimal.valueOf(total), 2, RoundingMode.HALF_UP);
            points.add(SignalTimeseriesDto.Point.builder()
                    .date(date)
                    .signalType(type)
                    .totalSignals(total)
                    .hitCount(hits)
                    .hitRate(hitRate)
                    .avgPctChange(scaleOrNull(row[4]))
                    .avgAlpha(scaleOrNull(row[5]))
                    .build());
        }
        return SignalTimeseriesDto.builder()
                .daysWindow(d)
                .signalTypeFilter(signalTypeFilter)
                .points(points)
                .build();
    }
}
