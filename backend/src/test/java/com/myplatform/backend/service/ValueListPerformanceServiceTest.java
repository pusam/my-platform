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

    @BeforeEach
    void setUp() {
        financials = mock(StockFinancialDataRepository.class);
        loader = mock(DailyCloseLoader.class);
        redis = mock(RedisCacheService.class);
        status = mock(StockStatusService.class);
        when(status.isActive(anyString())).thenReturn(false);          // 오늘의 거래정지 목록은 지난 날의 순위에 쓰지 않는다
        when(status.shareCountRatioOf(any())).thenReturn(BigDecimal.ONE);
        recommendation = mock(RecommendationService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(recommendation, "stockStatusService", status);
        when(loader.load(any(), any())).thenAnswer(i -> new DailyCloses(stocks, kospi));
    }

    private LocalDate day(int n) {
        return n >= 0 ? calendar.plusTradingDays(FIRST, n) : calendar.minusTradingDays(FIRST, -n);
    }

    private ValueListPerformanceService service(LocalDateTime now) {
        return new ValueListPerformanceService(recommendation, financials, loader, new ListPerformanceStore(redis), calendar,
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

        Horizon large = month(s.of(10000));
        assertThat(large.holdingDays()).isEqualTo(20);
        assertThat(large.listPct()).isEqualByComparingTo("6.00");
        assertThat(large.peerPct()).isEqualByComparingTo("3.00");            // 15조 두 종목의 평균
        assertThat(month(s.of(3000)).listPct()).isEqualByComparingTo("-2.00");   // −10 과 +6
        assertThat(month(s.of(0)).listPct()).isEqualByComparingTo("5.33");
        assertThat(month(s.of(0)).peerPct()).isEqualByComparingTo("4.00");       // 네 종목 전체
        assertThat(large.startDays()).isEqualTo(4);                          // 판 날이 24거래일 뒤까지인 시작일 0~3
        assertThat(s.of(10000).through()).isEqualTo(day(24));
        assertThat(s.of(10000).horizons()).extracting(Horizon::holdingDays).containsExactly(20, 40, 60);
        assertThat(s.of(10000).horizons().get(2).startDays()).isZero();
        assertThat(s.of(10000).horizons().get(2).firstResultDay()).isEqualTo(day(61));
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

        assertThat(month(s.of(3000)).listPct()).isEqualByComparingTo("10.00");
        assertThat(month(s.of(3000)).peerPct()).isEqualByComparingTo("10.00");
    }

    @Test
    @DisplayName("부팅 뒤에는 잰 결과가 없을 때만 잰다 — 있으면 자료를 읽지 않는다")
    void bootMeasuresOnlyWhenNothingIsStored() {
        prices("300001", 100, 110);
        rowsEveryDay(List.of(row("300001", "5000", "4.0")));
        ValueListPerformanceService s = service(day(24).atTime(17, 20));
        s.measureValueListPerformanceOnBoot();
        assertThat(month(s.of(3000)).startDays()).isEqualTo(4);
        s.measureValueListPerformanceOnBoot();
        verify(loader, times(1)).load(any(), any());
    }

    @Test
    @DisplayName("목록 응답에 그 보기의 성적을 싣는다 — '거래되는 종목만' 보기에는 다른 목록의 성적을 대신 주지 않는다")
    void responseCarriesThePerformanceOfThatView() {
        ValueListPerformanceService performance = mock(ValueListPerformanceService.class);
        Report report = new Report(FIRST, List.of());
        when(performance.of(3000)).thenReturn(report);
        RecommendationService service = mock(RecommendationService.class);
        when(service.getValueTop10View(org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenReturn(new RecommendationService.Top5Response(List.of(), "10:00 기준", true, Map.of()));
        var controller = new com.myplatform.backend.controller.RecommendationController(service, mock(JudgmentBoardService.class), performance, mock(RecentNetBuyService.class));

        assertThat(((Map<?, ?>) controller.getValueTop10(3000, false).getBody()).get("performance")).isSameAs(report);
        assertThat(((Map<?, ?>) controller.getValueTop10(3000, true).getBody()).get("performance")).isNull();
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
