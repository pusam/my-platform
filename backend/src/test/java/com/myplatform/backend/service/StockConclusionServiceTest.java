package com.myplatform.backend.service;

import com.myplatform.backend.dto.StockConclusionDto;
import com.myplatform.backend.dto.StockConclusionDto.EntryPosition;
import com.myplatform.backend.dto.StockConclusionDto.Level;
import com.myplatform.backend.dto.StockPriceDto;
import com.myplatform.backend.entity.RecommendationSnapshot;
import com.myplatform.backend.entity.StockPriceHistory;
import com.myplatform.backend.repository.RecommendationSnapshotRepository;
import com.myplatform.backend.repository.SignalOutcomeRepository;
import com.myplatform.backend.repository.StockPriceHistoryRepository;
import com.myplatform.backend.service.StockConclusionService.OverheatSignals;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * StockConclusionService 룰 엔진 단위 테스트.
 *
 * 결론 룰의 5가지 우선순위 분기를 모두 커버:
 *  1. total ≥ 75 → STRONG_BUY
 *  2. value 강 + total 약 → HOLD (저평가 분할)
 *  3. supplyDemand 강 + technical 약 → BUY (수급 추격 신중)
 *  4. total ≥ 55 → BUY
 *  5. total < 55 → WAIT
 *  6. 스냅샷 부재 → dataAvailable=false
 */
@ExtendWith(MockitoExtension.class)
class StockConclusionServiceTest {

    @Mock private RecommendationSnapshotRepository snapshotRepository;
    @Mock private SignalOutcomeRepository signalOutcomeRepository;
    @Mock private StockPriceService stockPriceService;
    @Mock private StockPriceHistoryRepository stockPriceHistoryRepository;
    @Mock private ObjectProvider<ChartPatternService> chartPatternProvider;
    @Mock private ObjectProvider<SignalOutcomeService> signalOutcomeServiceProvider;

    /**
     * 2026-09-17(목) 14:00 KST 고정 — 이 테스트의 스냅샷은 같은 날 것이라 F4 신선도 게이트를 통과한다.
     * (노후·거래정지 분기는 {@code StockConclusionStalenessTest} 가 따로 고정한다)
     */
    private static final java.time.Clock FIXED_CLOCK = java.time.Clock.fixed(
            java.time.ZonedDateTime.of(2026, 9, 17, 14, 0, 0, 0, java.time.ZoneId.of("Asia/Seoul")).toInstant(),
            java.time.ZoneId.of("Asia/Seoul"));

    private StockConclusionService service;

    @BeforeEach
    void setUp() {
        StockStatusService statusService = org.mockito.Mockito.mock(StockStatusService.class);
        lenient().when(statusService.activeStatus(anyString()))
                .thenReturn(StockStatusService.ActiveStatus.ACTIVE);
        service = new StockConclusionService(snapshotRepository, signalOutcomeRepository,
                stockPriceService, stockPriceHistoryRepository, chartPatternProvider,
                statusService, new MarketCalendarService(), FIXED_CLOCK, signalOutcomeServiceProvider);
        // MFE/MAE 는 현재 산식 표본(SignalOutcomeService) — 기본은 표본 시작일 미정(검증 중). 개별 테스트에서 경계를 준다.
        SignalOutcomeService unsetSample = signalServiceWith("");   // 스터빙 안에서 만들면 Mockito 가 미완성 스터빙으로 본다
        lenient().when(signalOutcomeServiceProvider.getIfAvailable()).thenReturn(unsetSample);
        lenient().when(signalOutcomeRepository.findD3OkSince(any(), anyString())).thenReturn(List.of());
        // 지지선 조회는 기본 미가용(SR provider null) — entryPosition 은 과열 태그로만 판정. 개별 테스트에서 덮어씀.
        lenient().when(chartPatternProvider.getIfAvailable()).thenReturn(null);
        // 기본: 시세/MFE/일봉 데이터 없음 — tradePlan 은 % 만 채워짐, ATR 참고치 null. 개별 테스트에서 덮어씀.
        lenient().when(stockPriceService.getStockPrice(anyString())).thenReturn(null);
        lenient().when(signalOutcomeRepository.aggregateMfeMae(anyString(), any()))
                .thenReturn(List.of());
        lenient().when(stockPriceHistoryRepository.findByStockCodeOrderByTradeDateDesc(anyString(), any()))
                .thenReturn(List.of());
    }

    private RecommendationSnapshot snapshot(int total, int earnings, int supply, int technical, int sector, int value) {
        RecommendationSnapshot s = new RecommendationSnapshot();
        s.setStockCode("005930");
        s.setStockName("삼성전자");
        s.setTotalScore(total);
        s.setEarnings(earnings);
        s.setSupplyDemand(supply);
        s.setTechnical(technical);
        s.setSectorMomentum(sector);
        s.setValueStability(value);
        // P3-3: growth NULL=NA(팩터 숨김) — 기본은 산출됨(0점)으로 두어 기존 7-factor 기대 유지.
        // NA 시나리오는 개별 테스트에서 setGrowth(null) 로 지정.
        s.setGrowth(0);
        s.setSnapshotAt(LocalDateTime.now());
        return s;
    }

    @Test
    @DisplayName("total 80 → STRONG_BUY")
    void strongBuy() {
        when(snapshotRepository.findLatestByStockCode(anyString()))
                .thenReturn(Optional.of(snapshot(80, 16, 16, 15, 14, 10)));

        StockConclusionDto result = service.getConclusion("005930");

        assertThat(result.getLevel()).isEqualTo(Level.STRONG_BUY);
        assertThat(result.isDataAvailable()).isTrue();
        assertThat(result.getHeadline()).contains("매수 적기");
        // 종합·실적·수급·기술·섹터·밸류·성장성 = 7 factors (phase: 성장성 분리 추가)
        assertThat(result.getFactors()).hasSize(7);
    }

    @Test
    @DisplayName("value 12 + total 40 → HOLD (저평가 분할 매수)")
    void valueStrongButTotalLow_holdSplit() {
        when(snapshotRepository.findLatestByStockCode(anyString()))
                .thenReturn(Optional.of(snapshot(40, 10, 5, 5, 5, 15)));

        StockConclusionDto result = service.getConclusion("005930");

        assertThat(result.getLevel()).isEqualTo(Level.HOLD);
        assertThat(result.getHeadline()).contains("저평가");
        assertThat(result.getHeadline()).contains("분할");
        assertThat(result.getGuidance()).contains("순매수");
    }

    @Test
    @DisplayName("supplyDemand 18 + technical 5 + total 50 → WAIT (수급 강세는 관찰 문구로)")
    void supplyStrongButTechnicalWeak() {
        // ⚠ 기대값 변경 이유(F6, 2026-09-17 감사): 이 테스트는 원래 **총점 50 → BUY** 를 정상으로
        //   고정하고 있었다. 결론의 매수 등급이 추천의 55 컷과 어긋나 있었다는 뜻이다
        //   (수급≥15·기술<8 이면 총점과 무관하게 BUY). 현재 writer(RecommendationService.calculate)가
        //   55 점 이상만 저장하므로 운영에서 대량 유입되지는 않았지만, 입력이 넓어지거나 과거 행이
        //   들어오면 잘못 분류하는 잠재 결함이다. 등급은 55 를 따르고, 수급 강세는 관찰 문구로 남긴다.
        //   (총점 55 이상 + 수급 강 + 기술 약 = BUY 는 그대로 — StockConclusionStalenessTest 가 고정)
        when(snapshotRepository.findLatestByStockCode(anyString()))
                .thenReturn(Optional.of(snapshot(50, 8, 18, 5, 10, 5)));

        StockConclusionDto result = service.getConclusion("005930");

        assertThat(result.getLevel()).isEqualTo(Level.WAIT);
        assertThat(result.getHeadline()).contains("수급");
        assertThat(result.getHeadline()).contains("55");
    }

    @Test
    @DisplayName("total 60 → BUY (일반 매수 신호)")
    void buyGeneral() {
        when(snapshotRepository.findLatestByStockCode(anyString()))
                .thenReturn(Optional.of(snapshot(60, 12, 10, 10, 10, 8)));

        StockConclusionDto result = service.getConclusion("005930");

        assertThat(result.getLevel()).isEqualTo(Level.BUY);
    }

    @Test
    @DisplayName("total 40 + value 약 → WAIT")
    void wait_lowScore() {
        when(snapshotRepository.findLatestByStockCode(anyString()))
                .thenReturn(Optional.of(snapshot(40, 8, 8, 8, 8, 5)));

        StockConclusionDto result = service.getConclusion("005930");

        assertThat(result.getLevel()).isEqualTo(Level.WAIT);
        assertThat(result.getHeadline()).contains("관망");
    }

    @Test
    @DisplayName("스냅샷 없음 → dataAvailable=false, headline 일반 안내")
    void notAvailable() {
        when(snapshotRepository.findLatestByStockCode(anyString()))
                .thenReturn(Optional.empty());

        StockConclusionDto result = service.getConclusion("999999");

        assertThat(result.isDataAvailable()).isFalse();
        assertThat(result.getLevel()).isEqualTo(Level.WAIT);
        assertThat(result.getFactors()).isEmpty();
    }

    @Test
    @DisplayName("재현(10/7 에코프로): 스냅샷이 없는 이유를 사실대로 — 관심종목 등록은 스냅샷과 무관하다")
    void notAvailableGuidanceIsFactual() {
        when(snapshotRepository.findLatestByStockCode(anyString()))
                .thenReturn(Optional.empty());

        StockConclusionDto result = service.getConclusion("086520");

        // 종합추천 스냅샷은 컷(55점)을 넘은 상위 종목만 저장하고 7일 뒤 지운다 — 관심종목은 후보에 들어가지 않는다
        assertThat(result.getGuidance()).doesNotContain("관심종목");
        assertThat(result.getGuidance()).contains("55점").contains("7일");
        // 후보에 든 적이 없다는 것뿐이다 — 저평가·주도주 목록에서 연 종목은 대부분 이 카드를 본다(2026-12-28)
        assertThat(result.getHeadline()).contains("매수 후보에 든 적이 없는").doesNotContain("부족", "스냅샷");
        assertThat(result.getGuidance()).contains("사지 말라는 뜻도 아닙니다").contains("저평가", "주도주");
    }

    // ================================================================
    // phase 22b — 시그널 충돌 해설 (conflictNote)
    // ================================================================

    @Test
    @DisplayName("conflict: 단기 강(80) + 장기 가치 매우 약(2) → 익절 짧게 멘트")
    void conflict_strongMomentumLowValue() {
        when(snapshotRepository.findLatestByStockCode(anyString()))
                .thenReturn(Optional.of(snapshot(80, 16, 16, 14, 14, 2)));

        StockConclusionDto result = service.getConclusion("005930");

        assertThat(result.getConflictNote()).isNotNull();
        assertThat(result.getConflictNote()).contains("익절 3% 내");
    }

    @Test
    @DisplayName("conflict: 종합 강(80) + 기술 약(5) → 고점 추격 경고")
    void conflict_strongTotalWeakTechnical() {
        when(snapshotRepository.findLatestByStockCode(anyString()))
                .thenReturn(Optional.of(snapshot(80, 16, 16, 5, 14, 10)));

        StockConclusionDto result = service.getConclusion("005930");

        assertThat(result.getConflictNote()).contains("고점 추격");
    }

    @Test
    @DisplayName("conflict: 장기 강(15) + 수급 강(13) + 기술 약(7) → 분할 매수")
    void conflict_longTermSupplyButTechnicalWeak() {
        when(snapshotRepository.findLatestByStockCode(anyString()))
                .thenReturn(Optional.of(snapshot(45, 8, 13, 7, 6, 15)));

        StockConclusionDto result = service.getConclusion("005930");

        assertThat(result.getConflictNote()).contains("분할 매수");
    }

    @Test
    @DisplayName("conflict: 실적 강(16) + 종합 낮음(45) → 매집 후보")
    void conflict_strongEarningsLowAttention() {
        when(snapshotRepository.findLatestByStockCode(anyString()))
                .thenReturn(Optional.of(snapshot(45, 16, 5, 5, 5, 8)));

        StockConclusionDto result = service.getConclusion("005930");

        assertThat(result.getConflictNote()).contains("매집 후보");
    }

    @Test
    @DisplayName("conflict: 섹터 강(16) + 기술 약(5) → 섹터 ETF 대안")
    void conflict_strongSectorWeakTechnical() {
        when(snapshotRepository.findLatestByStockCode(anyString()))
                .thenReturn(Optional.of(snapshot(55, 12, 12, 5, 16, 6)));

        StockConclusionDto result = service.getConclusion("005930");

        assertThat(result.getConflictNote()).contains("섹터 ETF");
    }

    @Test
    @DisplayName("conflict: 모든 카테고리 6~10 평범 → 더 매력적 후보 우선")
    void conflict_allMidRange() {
        when(snapshotRepository.findLatestByStockCode(anyString()))
                .thenReturn(Optional.of(snapshot(50, 8, 9, 7, 10, 6)));

        StockConclusionDto result = service.getConclusion("005930");

        assertThat(result.getConflictNote()).contains("뚜렷한 강점 없음");
    }

    @Test
    @DisplayName("conflict: 깔끔한 STRONG_BUY (4 카테고리 균형) → 충돌 없음 null")
    void conflict_none_cleanStrongBuy() {
        when(snapshotRepository.findLatestByStockCode(anyString()))
                .thenReturn(Optional.of(snapshot(80, 16, 16, 14, 14, 12)));

        StockConclusionDto result = service.getConclusion("005930");

        assertThat(result.getConflictNote()).isNull();
    }

    // ================================================================
    // 매매 계획 (tradePlan) — 손절/목표가 + MFE/MAE
    // ================================================================

    @Test
    @DisplayName("tradePlan: STRONG_BUY + 현재가 70,000 → 손절 -3%(67,900) / 목표 +5%(73,500)")
    void tradePlan_strongBuy_defaultPcts() {
        when(snapshotRepository.findLatestByStockCode(anyString()))
                .thenReturn(Optional.of(snapshot(80, 16, 16, 15, 14, 10)));
        StockPriceDto price = new StockPriceDto();
        price.setCurrentPrice(new BigDecimal("70000"));
        when(stockPriceService.getStockPrice("005930")).thenReturn(price);

        StockConclusionDto result = service.getConclusion("005930");

        assertThat(result.getTradePlan()).isNotNull();
        assertThat(result.getTradePlan().getStopLossPct()).isEqualByComparingTo("-3");
        assertThat(result.getTradePlan().getTargetPct()).isEqualByComparingTo("5");
        assertThat(result.getTradePlan().getStopLossPrice()).isEqualByComparingTo("67900");
        assertThat(result.getTradePlan().getTargetPrice()).isEqualByComparingTo("73500");
        assertThat(result.getTradePlan().getBasePrice()).isEqualByComparingTo("70000");
    }

    @Test
    @DisplayName("tradePlan: 단기 강 + 밸류 매우 약(2) → 타이트 -2%/+3% (conflictNote 룰 1과 일관)")
    void tradePlan_tightWhenValueVeryLow() {
        when(snapshotRepository.findLatestByStockCode(anyString()))
                .thenReturn(Optional.of(snapshot(80, 16, 16, 14, 14, 2)));

        StockConclusionDto result = service.getConclusion("005930");

        assertThat(result.getTradePlan()).isNotNull();
        assertThat(result.getTradePlan().getStopLossPct()).isEqualByComparingTo("-2");
        assertThat(result.getTradePlan().getTargetPct()).isEqualByComparingTo("3");
    }

    @Test
    @DisplayName("tradePlan: WAIT 레벨 → tradePlan null")
    void tradePlan_nullForWait() {
        when(snapshotRepository.findLatestByStockCode(anyString()))
                .thenReturn(Optional.of(snapshot(40, 8, 8, 8, 8, 5)));

        StockConclusionDto result = service.getConclusion("005930");

        assertThat(result.getTradePlan()).isNull();
    }

    @Test
    @DisplayName("tradePlan: 현재가 조회 실패 → 가격 null, % 는 유지")
    void tradePlan_pctOnlyWhenPriceUnavailable() {
        when(snapshotRepository.findLatestByStockCode(anyString()))
                .thenReturn(Optional.of(snapshot(60, 12, 10, 10, 10, 8)));
        when(stockPriceService.getStockPrice(anyString())).thenReturn(null);

        StockConclusionDto result = service.getConclusion("005930");

        assertThat(result.getTradePlan()).isNotNull();
        assertThat(result.getTradePlan().getBasePrice()).isNull();
        assertThat(result.getTradePlan().getStopLossPrice()).isNull();
        assertThat(result.getTradePlan().getStopLossPct()).isEqualByComparingTo("-3");
    }

    @Test
    @DisplayName("tradePlan: 현재 산식 표본 시작일이 미정이면 MFE/MAE 를 옛 레거시 90일 집계로 채우지 않는다(검증 중)")
    void tradePlan_mfeMaeIgnoresLegacyWhenSampleUnset() {
        when(snapshotRepository.findLatestByStockCode(anyString()))
                .thenReturn(Optional.of(snapshot(60, 12, 10, 10, 10, 8)));
        // 옛 레거시 90일 집계(이전 산식·배치 시점 가격)는 있어도 읽지 않는다 — 수정 전엔 이 12건이 그대로 표시됐다
        lenient().when(signalOutcomeRepository.aggregateMfeMae(eq("BUY"), any()))
                .thenReturn(List.<Object[]>of(new Object[]{12L, new BigDecimal("4.1234"), new BigDecimal("-2.5678")}));

        StockConclusionDto result = service.getConclusion("005930");

        org.mockito.Mockito.verify(signalOutcomeRepository, org.mockito.Mockito.never()).aggregateMfeMae(any(), any());
        assertThat(result.getTradePlan().getMfeMaeSampleCount()).isZero();
        assertThat(result.getTradePlan().getMfeMaeSampleStatus()).isEqualTo("UNSET");
        assertThat(result.getTradePlan().getAvgMfePct()).isNull();
        assertThat(result.getTradePlan().getAvgMaePct()).isNull();
    }

    /** 현재 산식 표본 집계 서비스 — 저장소는 이 테스트의 mock 을 함께 쓴다. since 가 비면 미정. */
    private SignalOutcomeService signalServiceWith(String since) {
        ObjectProvider<SignalSampleBoundary> bp = org.mockito.Mockito.mock(ObjectProvider.class);
        lenient().when(bp.getIfAvailable()).thenReturn(new SignalSampleBoundary(since, true));
        return SignalOutcomeCurrentSampleTest.service(signalOutcomeRepository, bp);
    }

    @Test
    @DisplayName("tradePlan: 현재 산식 표본의 BUY 시그널 D+1~D+3 평균 최고·최저(교정) + 표본 수·시작일 동봉")
    void tradePlan_includesMfeMaeStats() {
        java.time.LocalDate since = java.time.LocalDate.now().minusDays(20);
        SignalOutcomeService sample = signalServiceWith(since.toString());
        when(signalOutcomeServiceProvider.getIfAvailable()).thenReturn(sample);
        com.myplatform.backend.entity.SignalOutcome a = SignalOutcomeCurrentSampleTest.row(
                1, "BUY", "A", since.plusDays(1), 60, true, true, "3.00", since.plusDays(1).atTime(11, 30));
        a.setD3MfePct(new BigDecimal("4.1234"));
        a.setD3MaePct(new BigDecimal("-2.5678"));
        com.myplatform.backend.entity.SignalOutcome b = SignalOutcomeCurrentSampleTest.row(
                2, "BUY", "B", since.plusDays(2), 60, false, false, "-1.00", since.plusDays(2).atTime(11, 30));
        b.setD3MfePct(new BigDecimal("2.0000"));
        b.setD3MaePct(new BigDecimal("-4.0000"));
        com.myplatform.backend.entity.SignalOutcome strong = SignalOutcomeCurrentSampleTest.row(
                3, "STRONG_BUY", "C", since.plusDays(2), 80, true, true, "5.00", since.plusDays(2).atTime(11, 30));
        when(signalOutcomeRepository.findD3OkSince(any(), anyString())).thenReturn(List.of(a, b, strong));
        when(snapshotRepository.findLatestByStockCode(anyString()))
                .thenReturn(Optional.of(snapshot(60, 12, 10, 10, 10, 8)));

        StockConclusionDto result = service.getConclusion("005930");

        assertThat(result.getTradePlan().getMfeMaeSampleCount()).as("BUY 만 — STRONG_BUY 는 다른 등급").isEqualTo(2);
        assertThat(result.getTradePlan().getAvgMfePct()).isEqualByComparingTo("3.06");   // (4.1234 + 2) / 2
        assertThat(result.getTradePlan().getAvgMaePct()).isEqualByComparingTo("-3.28");  // (-2.5678 - 4) / 2
        assertThat(result.getTradePlan().getMfeMaeSampleSince()).isEqualTo(since);
        assertThat(result.getTradePlan().getMfeMaeSampleStatus()).isEqualTo("CONFIRMED");
    }

    // ================================================================
    // ATR 참고 손절/목표 (unverified 병기) — AtrCalculator/AtrExitRule 재사용, PLAN_* 무변경
    // ================================================================

    /** n일치 동일 캔들(H105/L95/C100 → TR=10 상수 → ATR=10) — 최신순. */
    private List<StockPriceHistory> flatCandles(int n) {
        List<StockPriceHistory> rows = new java.util.ArrayList<>();
        for (int i = 0; i < n; i++) {
            rows.add(StockPriceHistory.builder()
                    .stockCode("005930").tradeDate(java.time.LocalDate.of(2026, 7, 7).minusDays(i))
                    .highPrice(new BigDecimal("105")).lowPrice(new BigDecimal("95"))
                    .closePrice(new BigDecimal("100")).build());
        }
        return rows;
    }

    @Test
    @DisplayName("ATR 참고치: 현재가 10,000 + ATR 10 → atrStop -0.3%/atrTarget +0.4%, 기본 PLAN 필드 불변")
    void tradePlan_atrReferenceFields() {
        when(snapshotRepository.findLatestByStockCode(anyString()))
                .thenReturn(Optional.of(snapshot(60, 12, 10, 10, 10, 8)));
        StockPriceDto price = new StockPriceDto();
        price.setCurrentPrice(new BigDecimal("10000"));
        when(stockPriceService.getStockPrice("005930")).thenReturn(price);
        when(stockPriceHistoryRepository.findByStockCodeOrderByTradeDateDesc(anyString(), any()))
                .thenReturn(flatCandles(30));   // ATR=10

        StockConclusionDto result = service.getConclusion("005930");

        // ATR 10, 진입 10,000 → 손절폭 = 2.5×10/10000×100 = 0.25% → scale1 = -0.3 / 목표 = ×5/3 ≈ +0.4
        assertThat(result.getTradePlan().getAtrStopPct()).isEqualByComparingTo("-0.3");
        assertThat(result.getTradePlan().getAtrTargetPct()).isEqualByComparingTo("0.4");
        // 기본 계획(PLAN_*)은 무변경 병기
        assertThat(result.getTradePlan().getStopLossPct()).isEqualByComparingTo("-3");
        assertThat(result.getTradePlan().getTargetPct()).isEqualByComparingTo("5");
    }

    @Test
    @DisplayName("ATR 참고치: 일봉 15개 미만(ATR 미산출, §4c) → atr 필드 null")
    void tradePlan_atrNullWhenInsufficientHistory() {
        when(snapshotRepository.findLatestByStockCode(anyString()))
                .thenReturn(Optional.of(snapshot(60, 12, 10, 10, 10, 8)));
        StockPriceDto price = new StockPriceDto();
        price.setCurrentPrice(new BigDecimal("10000"));
        when(stockPriceService.getStockPrice("005930")).thenReturn(price);
        when(stockPriceHistoryRepository.findByStockCodeOrderByTradeDateDesc(anyString(), any()))
                .thenReturn(flatCandles(10));   // 15개 미만 → ATR null

        StockConclusionDto result = service.getConclusion("005930");

        assertThat(result.getTradePlan().getAtrStopPct()).isNull();
        assertThat(result.getTradePlan().getAtrTargetPct()).isNull();
        assertThat(result.getTradePlan().getStopLossPct()).isEqualByComparingTo("-3");
    }

    @Test
    @DisplayName("ATR 참고치: 현재가 미조회면 산출 불가 → null (일봉 조회도 생략)")
    void tradePlan_atrNullWhenNoBasePrice() {
        when(snapshotRepository.findLatestByStockCode(anyString()))
                .thenReturn(Optional.of(snapshot(60, 12, 10, 10, 10, 8)));

        StockConclusionDto result = service.getConclusion("005930");

        assertThat(result.getTradePlan().getAtrStopPct()).isNull();
        assertThat(result.getTradePlan().getAtrTargetPct()).isNull();
    }

    // ================================================================
    // factor 근거 텍스트 — 스냅샷 태그 → 카테고리 매핑
    // ================================================================

    @Test
    @DisplayName("근거: 수급 factor 에 외국인/기관 태그, 기술 factor 에 골든크로스 태그 표시")
    void factorEvidence_tagsMappedToCategories() {
        RecommendationSnapshot s = snapshot(80, 16, 16, 15, 14, 10);
        s.setTags("외국인3일연속(초기),골든크로스,PBR저평가,기관순매수");
        when(snapshotRepository.findLatestByStockCode(anyString())).thenReturn(Optional.of(s));

        StockConclusionDto result = service.getConclusion("005930");

        String supplyNote = factorNote(result, "supplyDemand");
        assertThat(supplyNote).contains("근거:").contains("외국인3일연속(초기)").contains("기관순매수");
        assertThat(factorNote(result, "technical")).contains("골든크로스");
        assertThat(factorNote(result, "valueStability")).contains("PBR저평가");
        // 매칭 태그 없는 factor 는 base note 그대로
        assertThat(factorNote(result, "earnings")).doesNotContain("근거:");
    }

    @Test
    @DisplayName("근거: 태그 없으면 base note 그대로 (NPE/포맷 깨짐 없음)")
    void factorEvidence_noTags() {
        RecommendationSnapshot s = snapshot(60, 12, 10, 10, 10, 8);
        s.setTags(null);
        when(snapshotRepository.findLatestByStockCode(anyString())).thenReturn(Optional.of(s));

        StockConclusionDto result = service.getConclusion("005930");

        assertThat(factorNote(result, "supplyDemand")).isEqualTo("외국인/기관 순매수 추세");
    }

    @Test
    @DisplayName("근거: 카테고리당 최대 3개 태그까지만")
    void factorEvidence_capsAtThree() {
        String tags = "외국인3일연속,기관5일연속,외국인순매수200억,기관순매수,수급괴리";
        String note = StockConclusionService.withEvidence("base", tags, "supplyDemand");

        // "근거: " 뒤 콤마 구분 3개
        assertThat(note).startsWith("base · 근거: ");
        assertThat(note.substring(note.indexOf("근거: ")).split(",")).hasSize(3);
    }

    private String factorNote(StockConclusionDto dto, String key) {
        return dto.getFactors().stream()
                .filter(f -> f.getKey().equals(key))
                .findFirst().orElseThrow()
                .getNote();
    }

    @Test
    @DisplayName("verdictFor — NA(-1)는 N/A (기존 NEGATIVE 오판 버그 수정), 경계값 정상")
    void verdictFor_naGuard() {
        assertThat(StockConclusionService.verdictFor(-1, 8, 12)).isEqualTo("N/A");      // 버그: 기존엔 NEGATIVE
        assertThat(StockConclusionService.verdictFor(0, 8, 12)).isEqualTo("NEGATIVE");
        assertThat(StockConclusionService.verdictFor(8, 8, 12)).isEqualTo("NEUTRAL");
        assertThat(StockConclusionService.verdictFor(12, 8, 12)).isEqualTo("POSITIVE");
    }

    @Test
    @DisplayName("growth null(NA, P3-3) → 성장성 factor 숨김(6개), NEGATIVE 오표시 안 함")
    void growthNa_factorHidden() {
        RecommendationSnapshot s = snapshot(80, 16, 16, 15, 14, 10);
        s.setGrowth(null);   // NA(데이터 없음) — P3-3(V48): 구 -1 sentinel → null
        when(snapshotRepository.findLatestByStockCode(anyString())).thenReturn(Optional.of(s));

        StockConclusionDto result = service.getConclusion("005930");

        assertThat(result.getFactors()).hasSize(6);   // 성장성 빠짐(정상 7 → NA 숨김 6)
        assertThat(result.getFactors()).noneMatch(f -> "growth".equals(f.getKey()));
    }

    @Test
    @DisplayName("valueStability null(NA, P3-3) → 밸류 factor 숨김 + 강가치 룰 미발동(NA=미충족)")
    void valueStabilityNa_factorHiddenAndRulesSafe() {
        RecommendationSnapshot s = snapshot(80, 16, 16, 15, 14, 0);
        s.setValueStability(null);   // NA — 구 -1 sentinel → null (P3-3, V48)
        when(snapshotRepository.findLatestByStockCode(anyString())).thenReturn(Optional.of(s));

        StockConclusionDto result = service.getConclusion("005930");

        // NA 는 렌더에서 조용히 숨김('—' 규약) — NEGATIVE 오표시/NPE 없음
        assertThat(result.getFactors()).noneMatch(f -> "valueStability".equals(f.getKey()));
        // STRONG_BUY 가이던스는 강가치 분기(전량 진입) 대신 보수 분기 — NA=미충족(구 -1 동작 동일)
        assertThat(result.getLevel()).isEqualTo(Level.STRONG_BUY);
        assertThat(result.getGuidance()).contains("밸류 매력도는 보통");
        // NA 는 "매우 약(value<4)" 충돌 룰도 발동시키지 않는다 — 타이트 익절 경고 없음
        assertThat(result.getConflictNote() == null
                || !result.getConflictNote().contains("밸류 매력도 매우 낮음")).isTrue();
    }

    // ================================================================
    // 진입 위치 (entryPosition) — 과열 태그 재사용 + 지지선 거리 (순수 함수 + 통합)
    // ================================================================

    @Test
    @DisplayName("parseOverheat: 과열 태그에서 RSI·5일·볼린저 추출, 없으면 count 0")
    void parseOverheat_extractsSignals() {
        OverheatSignals sig = StockConclusionService.parseOverheat(
                "외국인3일연속,⚠RSI78과열,⚠볼린저상단돌파,⚠5일+18%과열");
        assertThat(sig.rsi()).isEqualTo(78);
        assertThat(sig.fiveDayPct()).isEqualTo(18);
        assertThat(sig.bollinger()).isTrue();
        assertThat(sig.count()).isEqualTo(3);

        assertThat(StockConclusionService.parseOverheat("외국인순매수,골든크로스").count()).isZero();
        assertThat(StockConclusionService.parseOverheat(null).count()).isZero();
    }

    @Test
    @DisplayName("classify: 과열 2개↑ → OVERHEATED(RSI·5일 병기) / 1개 → CAUTION")
    void classify_overheatedAndCaution() {
        EntryPosition over = StockConclusionService.classifyEntryPosition(
                new OverheatSignals(78, false, 18), null);
        assertThat(over.getZone()).isEqualTo("OVERHEATED");
        assertThat(over.getText()).contains("과열 구간").contains("RSI 78").contains("5일 +18%");

        EntryPosition caution = StockConclusionService.classifyEntryPosition(
                new OverheatSignals(72, false, null), null);
        assertThat(caution.getZone()).isEqualTo("CAUTION");
        assertThat(caution.getText()).contains("과열 주의").contains("RSI 72");
    }

    @Test
    @DisplayName("classify: 과열 0 + 지지선 근접 → PULLBACK, +3.0% 경계 포함 / +3.1%·음수·null → 미렌더")
    void classify_pullbackBoundary() {
        OverheatSignals calm = new OverheatSignals(null, false, null);
        EntryPosition pull = StockConclusionService.classifyEntryPosition(calm, 1.1);
        assertThat(pull.getZone()).isEqualTo("PULLBACK");
        assertThat(pull.getText()).contains("눌림 구간").contains("지지선 +1.1%");
        assertThat(StockConclusionService.classifyEntryPosition(calm, 3.0).getZone()).isEqualTo("PULLBACK");
        assertThat(StockConclusionService.classifyEntryPosition(calm, 3.1)).isNull();   // 3% 초과
        assertThat(StockConclusionService.classifyEntryPosition(calm, -0.5)).isNull();  // 지지 이탈
        assertThat(StockConclusionService.classifyEntryPosition(calm, null)).isNull();  // 지지선 미상 = 미렌더
    }

    @Test
    @DisplayName("통합: 스냅샷 과열 태그(RSI78+5일18) → entryPosition OVERHEATED")
    void getConclusion_entryPositionFromTags() {
        RecommendationSnapshot s = snapshot(80, 16, 16, 15, 14, 10);
        s.setTags("⚠RSI78과열,⚠5일+18%과열,외국인순매수");
        when(snapshotRepository.findLatestByStockCode(anyString())).thenReturn(Optional.of(s));

        StockConclusionDto result = service.getConclusion("005930");

        assertThat(result.getEntryPosition()).isNotNull();
        assertThat(result.getEntryPosition().getZone()).isEqualTo("OVERHEATED");
        assertThat(result.getEntryPosition().getText()).contains("RSI 78");
    }

    @Test
    @DisplayName("통합: 과열 태그 없음 + 지지선 미가용 → entryPosition null(미렌더, §4c)")
    void getConclusion_entryPositionNullWhenNeutral() {
        when(snapshotRepository.findLatestByStockCode(anyString()))
                .thenReturn(Optional.of(snapshot(60, 12, 10, 10, 10, 8)));   // tags null, SR provider null

        StockConclusionDto result = service.getConclusion("005930");

        assertThat(result.getEntryPosition()).isNull();
    }

    /**
     * 종합 점수 설명은 수급 상한이 걸렸을 때 그렇다고 말한다(2026-10-07 화면 점검).
     * 재현: 삼성SDI 결론 카드 — 실적 20·수급 20·기술 10·섹터 4 를 더하면 54(÷80 = 67.5)인데 종합 55. 총점의 수급 기여는 10점까지라
     * (P1-6 역상관 방어, 표시값은 원래 점수 그대로) 20+10+10+4 = 44 → 55 가 맞는데 설명엔 상한이 없었다.
     */
    @Test
    @DisplayName("재현: 수급이 상한(10)을 넘으면 종합 점수 설명에 '총점에는 최대 10점'을 붙인다")
    void totalNoteMentionsSupplyCapWhenItBites() {
        when(snapshotRepository.findLatestByStockCode(anyString()))
                .thenReturn(Optional.of(snapshot(55, 20, 20, 10, 4, 2)));

        String note = factorNote(service.getConclusion("005930"), "total");

        assertThat(note).contains("수급은 총점에 최대 10점");
    }

    @Test
    @DisplayName("수급이 상한 안이면 종전 설명 그대로")
    void totalNoteUnchangedWhenCapDoesNotBite() {
        when(snapshotRepository.findLatestByStockCode(anyString()))
                .thenReturn(Optional.of(snapshot(80, 16, 8, 15, 14, 10)));

        String note = factorNote(service.getConclusion("005930"), "total");

        assertThat(note).isEqualTo("실적·수급·기술·섹터 4카테고리 정규화 (가치는 미포함 — 75점↑·가치 12↑일 때만 +2)");
    }

    @Test
    @DisplayName("재현: '섹터 흐름' 설명은 실제 산식 — 섹터 거래대금이 아니라 종목의 마지막 확정 봉 등락률 + 강세장 가산(2026-10-19)")
    void sectorFactorNoteDescribesTheRealFormula() {
        // 섹터 점수는 2026-10-07 부터 종목 자신의 마지막 확정 봉 등락률 가점(최대 4) + BULL +4 + 장중 최소 2 다(RecommendationService
        // .scoreSectorMomentum) — 섹터 거래대금 유입·유출은 점수에 들어가지 않는다. 카드는 'INFLOW/OUTFLOW'라고 설명했다.
        when(snapshotRepository.findLatestByStockCode(anyString()))
                .thenReturn(Optional.of(snapshot(80, 16, 16, 15, 6, 10)));

        StockConclusionDto result = service.getConclusion("005930");
        String note = result.getFactors().stream().filter(f -> "sectorMomentum".equals(f.getKey()))
                .findFirst().orElseThrow().getNote();

        assertThat(note).doesNotContain("INFLOW").doesNotContain("거래대금 유입");
        assertThat(note).contains("마지막 확정 봉 등락률").contains("강세장 +4").contains("최대 8점");
    }

    // ==================== 거래대금 하한(2026-11-11) ====================

    @Test
    @DisplayName("재현: 스냅샷이 최신이어도 지금 20일 평균 거래대금이 하한 미달이면 매수 권고·매매계획을 내지 않는다")
    void belowLiquidityFloorIsNotCurrentBuy() {
        LiquidityFloorService floor = org.mockito.Mockito.mock(LiquidityFloorService.class);
        when(floor.assess("005930")).thenReturn(
                new LiquidityFloorService.Assessment(new BigDecimal("0.2311"), LiquidityFloor.Verdict.BELOW));
        when(floor.floorOrNull()).thenReturn(5.0);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "liquidityFloorService", floor);
        when(snapshotRepository.findLatestByStockCode(anyString()))
                .thenReturn(Optional.of(snapshot(80, 16, 16, 15, 14, 10)));

        StockConclusionDto result = service.getConclusion("005930");

        assertThat(result.isCurrentlyValid()).isFalse();
        assertThat(result.getLevel()).isEqualTo(Level.WAIT);
        assertThat(result.getTradePlan()).isNull();
        assertThat(result.getEntryPosition()).isNull();
        assertThat(result.getStaleReason()).isEqualTo(
                "20일 평균 거래대금 0.23억이 하한 5억 미만 — 매수 후보가 아닙니다(화면 가격으로 사고팔기 어렵습니다).");
        assertThat(result.getHeadline()).contains("STRONG_BUY").contains("거래대금이 하한 미달");
    }

    @Test
    @DisplayName("하한 판정 불가·조회 실패·통과면 막지 않는다")
    void unknownOrPassLiquidityDoesNotBlock() {
        LiquidityFloorService floor = org.mockito.Mockito.mock(LiquidityFloorService.class);
        lenient().when(floor.floorOrNull()).thenReturn(5.0);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "liquidityFloorService", floor);
        when(snapshotRepository.findLatestByStockCode(anyString()))
                .thenReturn(Optional.of(snapshot(80, 16, 16, 15, 14, 10)));
        for (LiquidityFloorService.Assessment a : java.util.Arrays.asList(
                new LiquidityFloorService.Assessment(null, LiquidityFloor.Verdict.UNKNOWN),
                new LiquidityFloorService.Assessment(new BigDecimal("19.7"), LiquidityFloor.Verdict.PASS),
                null)) {
            when(floor.assess("005930")).thenReturn(a);
            StockConclusionDto result = service.getConclusion("005930");
            assertThat(result.isCurrentlyValid()).as("%s", a).isTrue();
            assertThat(result.getLevel()).isEqualTo(Level.STRONG_BUY);
        }
    }
}
