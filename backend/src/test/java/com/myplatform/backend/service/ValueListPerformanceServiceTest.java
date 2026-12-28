package com.myplatform.backend.service;

import com.myplatform.backend.entity.StockFinancialData;
import com.myplatform.backend.listperformance.DailyCloseLoader;
import com.myplatform.backend.listperformance.DailyCloses;
import com.myplatform.backend.listperformance.ListPerformance.Horizon;
import com.myplatform.backend.listperformance.ListPerformanceStore;
import com.myplatform.backend.listperformance.ListPerformanceStore.Report;
import com.myplatform.backend.repository.StockFinancialDataRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 저평가 목록의 지난 성적(2026-12-28) — 날마다 그날 재무 행에 <b>화면과 같은 순위 규칙</b>을 적용해 뽑은 상위 10종목으로 잰다.
 */
class ValueListPerformanceServiceTest {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final LocalDate FIRST = ValueListPerformanceService.SINCE;

    private final MarketCalendarService calendar = new MarketCalendarService();
    private final TreeMap<LocalDate, Map<String, Double>> stocks = new TreeMap<>();
    private final Map<LocalDate, Double> kospi = new HashMap<>();
    private StockFinancialDataRepository financials;
    private DailyCloseLoader loader;
    private RedisCacheService redis;
    private RecommendationService recommendation;
    private StockStatusService status;
    private ValueTradedHistory traded;
    private LiquidityFloorService floor;

    @BeforeEach
    void setUp() {
        financials = mock(StockFinancialDataRepository.class);
        loader = mock(DailyCloseLoader.class);
        redis = mock(RedisCacheService.class);
        status = mock(StockStatusService.class);
        floor = mock(LiquidityFloorService.class);
        when(floor.floorOrNull()).thenReturn(5.0);
        traded = mock(ValueTradedHistory.class);
        tradable("300001", "100001", "300002", "900001");
        when(status.isActive(anyString())).thenReturn(false);          // 오늘의 거래정지 목록은 지난 날의 순위에 쓰지 않는다
        when(status.shareCountRatioOf(any())).thenReturn(BigDecimal.ONE);
        recommendation = mock(RecommendationService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(recommendation, "stockStatusService", status);
        when(loader.load(any(), any())).thenAnswer(i -> new DailyCloses(stocks, kospi));
    }

    /** 하한을 넘게 거래된 종목 — 받은 순위에서 이 종목만 위에서부터 고른다. */
    private void tradable(String... codes) {
        try {
            org.mockito.Mockito.doAnswer(i -> {
                java.util.NavigableMap<LocalDate, Map<Integer, List<String>>> rankings = i.getArgument(0);
                Map<LocalDate, Map<Integer, List<String>>> out = new HashMap<>();
                rankings.forEach((day, views) -> {
                    Map<Integer, List<String>> chosen = new HashMap<>();
                    views.forEach((cap, ranked) -> chosen.put(cap, ranked.stream().filter(List.of(codes)::contains)
                            .limit(i.<Integer>getArgument(2)).toList()));
                    out.put(day, chosen);
                });
                return new ValueTradedHistory.Picks(out, true, 0, 0);
            }).when(traded).picks(any(), org.mockito.ArgumentMatchers.anyDouble(), org.mockito.ArgumentMatchers.anyInt());
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private LocalDate day(int n) {
        return n >= 0 ? calendar.plusTradingDays(FIRST, n) : calendar.minusTradingDays(FIRST, -n);
    }

    private ValueListPerformanceService service(LocalDateTime now) {
        return new ValueListPerformanceService(recommendation, financials, loader, traded, floor, new ListPerformanceStore(redis), calendar,
                Clock.fixed(now.atZone(KST).toInstant(), KST));
    }

    /** 첫날 열흘 전부터 24거래일 뒤까지 — 시작일 0~3 이 사는 날(1~4)까지 앞 값, 그 뒤로 뒤 값. 값이 그대로면 거래정지로 보이니 조금씩 흔든다. */
    private void prices(String code, double beforeBuy, double afterwards) {
        for (int i = -10; i <= 24; i++) {
            double base = i <= 4 ? beforeBuy : afterwards;
            stocks.computeIfAbsent(day(i), k -> new HashMap<>()).put(code, base * (1 + (i % 2 == 0 ? 0 : 0.0000001)));
            kospi.put(day(i), 4000.0);
        }
    }

    private static StockFinancialData row(String code, String cap, String per) {
        StockFinancialData f = new StockFinancialData();
        f.setStockCode(code);
        f.setStockName("종목" + code);
        f.setMarketCap(new BigDecimal(cap));
        f.setPer(new BigDecimal(per));
        f.setPbr(new BigDecimal("0.40"));
        f.setRoe(new BigDecimal("20"));
        f.setDebtRatio(new BigDecimal("20"));
        BigDecimal income = f.getMarketCap().divide(f.getPer(), 2, RoundingMode.HALF_UP);
        f.setNetIncome(income);
        f.setOperatingProfit(income);
        f.setRevenue(income.multiply(BigDecimal.TEN));
        f.setTotalEquity(new BigDecimal("1000"));
        return f;
    }

    private void rowsEveryDay(List<StockFinancialData> rows) {
        when(financials.findDailyRowsOn(any())).thenReturn(rows);
    }

    private static Horizon month(Report r) {
        return r.horizons().get(0);
    }

    @Test
    @DisplayName("보기마다 따로 잰다 — 화면과 같은 순위 규칙, 견줄 것은 같은 크기 종목 전체")
    void measuresEachViewWithTheSameRules() {
        prices("900001", 100, 120);      // 작은 회사, 저평가 — 한 달 뒤 +20%
        prices("300001", 100, 90);       // 5천억, 저평가 — −10%
        prices("100001", 100, 106);      // 15조, 저평가 — +6%
        prices("100002", 100, 100);      // 15조, 순이익이 영업이익의 2배 초과(일회성) — 순위에서 빠지고 견줄 전체에만 든다
        StockFinancialData oneOff = row("100002", "150000", "2.0");
        oneOff.setOperatingProfit(new BigDecimal("100"));
        rowsEveryDay(List.of(row("900001", "700", "1.5"), row("300001", "5000", "4.0"), row("100001", "150000", "6.0"), oneOff));

        ValueListPerformanceService s = service(day(24).atTime(16, 37, 20));
        s.measureValueListPerformance();

        Horizon large = month(s.of(10000, false));
        assertThat(large.holdingDays()).isEqualTo(20);
        assertThat(large.listPct()).isEqualByComparingTo("6.00");
        assertThat(large.peerPct()).isEqualByComparingTo("3.00");            // 15조 두 종목의 평균
        assertThat(month(s.of(3000, false)).listPct()).isEqualByComparingTo("-2.00");   // −10 과 +6
        assertThat(month(s.of(0, false)).listPct()).isEqualByComparingTo("5.33");
        assertThat(month(s.of(0, false)).peerPct()).isEqualByComparingTo("4.00");       // 네 종목 전체
        assertThat(large.startDays()).isEqualTo(4);                          // 판 날이 24거래일 뒤까지인 시작일 0~3
        assertThat(s.of(10000, false).through()).isEqualTo(day(24));
        assertThat(s.of(10000, false).horizons()).extracting(Horizon::holdingDays).containsExactly(20, 40, 60);
        assertThat(s.of(10000, false).horizons().get(2).startDays()).isZero();
        assertThat(s.of(10000, false).horizons().get(2).firstResultDay()).isEqualTo(day(61));
        verify(status, never()).isActive(anyString());
    }

    @Test
    @DisplayName("그날 거래정지로 보이는 종목(열흘 내내 같은 값)은 순위에도 견줄 전체에도 넣지 않는다")
    void haltedStocksAreLeftOut() {
        prices("300001", 100, 110);
        prices("300002", 100, 110);
        for (int i = -10; i <= 24; i++) stocks.get(day(i)).put("300002", 5000.0);
        rowsEveryDay(List.of(row("300001", "5000", "4.0"), row("300002", "5000", "1.0")));

        ValueListPerformanceService s = service(day(24).atTime(16, 37, 20));
        s.measureValueListPerformance();

        assertThat(month(s.of(3000, false)).listPct()).isEqualByComparingTo("10.00");
        assertThat(month(s.of(3000, false)).peerPct()).isEqualByComparingTo("10.00");
    }

    @Test
    @DisplayName("부팅 뒤에는 잰 결과가 없을 때만 잰다 — 있으면 자료를 읽지 않는다")
    void bootMeasuresOnlyWhenNothingIsStored() {
        prices("300001", 100, 110);
        rowsEveryDay(List.of(row("300001", "5000", "4.0")));
        ValueListPerformanceService s = service(day(24).atTime(17, 20));
        s.measureValueListPerformanceOnBoot();
        assertThat(month(s.of(3000, false)).startDays()).isEqualTo(4);
        s.measureValueListPerformanceOnBoot();
        verify(loader, times(1)).load(any(), any());
    }

    @Test
    @DisplayName("'거래되는 종목만' 골랐을 때의 성적을 따로 잰다 — 순위 전체에서 골라 상위 10 밖의 종목도 들어오고, 견줄 전체는 같다")
    void measuresTheTradableViewSeparately() {
        // 상위 10종목은 하루 몇천만 원도 거래되지 않고 +20%, 11위(거래되는 종목)는 −10% — 12/28 실측의 모양
        List<StockFinancialData> rows = new java.util.ArrayList<>();
        for (int i = 0; i < 10; i++) {
            String code = "80000" + i;
            prices(code, 100, 120);
            rows.add(row(code, "5000", "2." + i));
        }
        prices("300001", 100, 90);
        rows.add(row("300001", "5000", "4.0"));
        rowsEveryDay(rows);
        tradable("300001");

        ValueListPerformanceService s = service(day(24).atTime(16, 37, 20));
        s.measureValueListPerformance();

        assertThat(month(s.of(3000, false)).listPct()).isEqualByComparingTo("20.00");
        assertThat(month(s.of(3000, true)).listPct()).isEqualByComparingTo("-10.00");
        assertThat(month(s.of(3000, true)).peerPct()).isEqualByComparingTo(month(s.of(3000, false)).peerPct());
        assertThat(month(s.of(3000, true)).startDays()).isEqualTo(4);
        assertThat(month(s.of(10000, true)).startDays()).isZero();                 // 1조 이상 종목이 없다 — 0% 로 지어내지 않는다
    }

    @Test
    @DisplayName("지난 거래대금을 다 받지 못했으면 그 보기만 앞서 잰 값을 둔다 — 순위 그대로의 성적은 그대로 낸다")
    void tradableViewKeepsTheOldReportWhenIncomplete() throws Exception {
        prices("300001", 100, 110);
        rowsEveryDay(List.of(row("300001", "5000", "4.0")));
        org.mockito.Mockito.doReturn(new ValueTradedHistory.Picks(Map.of(), false, 11, 10)).when(traded)
                .picks(any(), org.mockito.ArgumentMatchers.anyDouble(), org.mockito.ArgumentMatchers.anyInt());
        ValueListPerformanceService s = service(day(24).atTime(16, 37, 20));
        s.measureValueListPerformance();

        assertThat(month(s.of(3000, false)).listPct()).isEqualByComparingTo("10.00");
        assertThat(s.of(3000, true)).isNull();
        tradable("300001");
        s.measureValueListPerformanceOnBoot();                                     // 한쪽이 비었으면 부팅 뒤 다시 잰다
        assertThat(month(s.of(3000, true)).listPct()).isEqualByComparingTo("10.00");
    }

    @Test
    @DisplayName("거래대금 하한을 끄면 두 보기가 같은 목록이다 — 거래대금을 묻지 않는다")
    void floorOffMeansTheSameList() {
        when(floor.floorOrNull()).thenReturn(null);
        prices("300001", 100, 110);
        rowsEveryDay(List.of(row("300001", "5000", "4.0")));
        ValueTradedHistory untouched = mock(ValueTradedHistory.class);
        traded = untouched;
        ValueListPerformanceService s = service(day(24).atTime(16, 37, 20));
        s.measureValueListPerformance();

        assertThat(s.of(3000, true)).isEqualTo(s.of(3000, false)).isNotNull();
        verifyNoInteractions(untouched);
    }

    @Test
    @DisplayName("목록 응답에 그 보기의 성적을 싣는다 — 순위 그대로의 보기에는 거래되는 종목만 골랐을 때의 성적도 같이")
    void responseCarriesThePerformanceOfThatView() {
        ValueListPerformanceService performance = mock(ValueListPerformanceService.class);
        Report report = new Report(FIRST, List.of());
        Report tradable = new Report(FIRST.plusDays(1), List.of());
        when(performance.of(3000, false)).thenReturn(report);
        when(performance.of(3000, true)).thenReturn(tradable);
        RecommendationService service = mock(RecommendationService.class);
        when(service.getValueTop10View(org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenReturn(new RecommendationService.Top5Response(List.of(), "10:00 기준", true, Map.of()));
        var controller = new com.myplatform.backend.controller.RecommendationController(service, mock(JudgmentBoardService.class), performance, mock(RecentNetBuyService.class), mock(ValueDividendService.class), mock(com.myplatform.backend.service.RecentQuarterResultService.class));

        Map<?, ?> all = (Map<?, ?>) controller.getValueTop10(3000, false).getBody();
        assertThat(all.get("performance")).isSameAs(report);
        assertThat(all.get("tradablePerformance")).isSameAs(tradable);
        Map<?, ?> only = (Map<?, ?>) controller.getValueTop10(3000, true).getBody();
        assertThat(only.get("performance")).isSameAs(tradable);
        assertThat(only.get("tradablePerformance")).isNull();                       // 같은 말을 두 번 하지 않는다
        assertThat(((Map<?, ?>) controller.getValueTop10(0, false).getBody()).get("performance")).isNull();     // 아직 재지 않음
    }

    @Test
    @DisplayName("장이 닫힌 날엔 돌지 않는다")
    void skipsClosedDays() {
        service(LocalDateTime.of(2026, 12, 31, 16, 37, 20)).measureValueListPerformance();
        verifyNoInteractions(loader, financials);
    }

    @Test
    @DisplayName("아직 결과가 나올 수 없는 날의 순위는 매기지 않는다 — 자료를 헛되이 읽지 않는다")
    void doesNotRankDaysWithoutResults() {
        prices("300001", 100, 110);
        rowsEveryDay(List.of(row("300001", "5000", "4.0")));
        ValueListPerformanceService s = service(day(24).atTime(16, 37, 20));
        s.measureValueListPerformance();

        verify(financials, times(4)).findDailyRowsOn(any());        // 시작일 0~3 만
        verify(financials, never()).findDailyRowsOn(day(4));
    }
}
