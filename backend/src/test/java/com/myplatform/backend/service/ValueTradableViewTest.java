package com.myplatform.backend.service;

import com.myplatform.backend.controller.RecommendationController;
import com.myplatform.backend.entity.StockFinancialData;
import com.myplatform.backend.repository.StockFinancialDataRepository;
import com.myplatform.backend.repository.StockMasterRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 저평가 목록의 '거래되는 종목만' 보기(2026-12-28) — 점수·순서·필터는 그대로 두고 하루 평균 거래대금이 하한(5억) 이상으로 확인된 종목만
 * 남긴다. 전체 목록({@code getValueTop10()} — 종합판단 보드·재료 워밍이 읽는다)의 뜻은 바뀌지 않는다.
 */
class ValueTradableViewTest {

    private static final LocalDate BASIS = LocalDate.of(2026, 12, 24);

    private RecommendationService service;
    private ValueTradedValueService traded;

    @BeforeEach
    void setUp() {
        service = mock(RecommendationService.class, CALLS_REAL_METHODS);
        traded = mock(ValueTradedValueService.class);
        StockFinancialDataRepository financials = mock(StockFinancialDataRepository.class);
        when(financials.findRecentPerStock(anyInt())).thenReturn(List.of(
                row("900001", "682", "0.5"), row("900002", "441", "0.6"), row("900003", "900", "0.9"),
                row("300001", "5050", "4.3"), row("300002", "8292", "5.6"), row("100001", "150000", "6.0")));
        StockStatusService status = mock(StockStatusService.class);
        when(status.isActive(anyString())).thenReturn(true);
        when(status.shareCountRatioOf(any())).thenReturn(BigDecimal.ONE);
        RiskManagementService risk = mock(RiskManagementService.class);
        StockMasterRepository master = mock(StockMasterRepository.class);
        when(master.findAll()).thenReturn(List.of());
        StockPriceService prices = mock(StockPriceService.class);
        when(prices.getStockPricesFromCacheOnly(anyList())).thenReturn(Map.of());
        LiquidityFloorService floor = mock(LiquidityFloorService.class);
        when(floor.floorOrNull()).thenReturn(5.0);
        ReflectionTestUtils.setField(service, "financialDataRepository", financials);
        ReflectionTestUtils.setField(service, "stockStatusService", status);
        ReflectionTestUtils.setField(service, "riskManagementService", risk);
        ReflectionTestUtils.setField(service, "stockMasterRepository", master);
        ReflectionTestUtils.setField(service, "stockPriceService", prices);
        ReflectionTestUtils.setField(service, "liquidityFloorService", floor);
        ReflectionTestUtils.setField(service, "valueTradedValueService", traded);
        ReflectionTestUtils.setField(service, "valueSizedCache", new java.util.concurrent.ConcurrentHashMap<>());
        measured("900001", "0.33", false);
        measured("900002", "4.96", false);
        measured("300001", "8.03", true);
        measured("100001", "908.9", true);
        // 900003·300002 는 재지 않았다(모름)
        when(traded.coverage(anyInt())).thenReturn(new ValueTradedValueService.Coverage(BASIS, 125));
    }

    private void measured(String code, String eok, boolean tradable) {
        when(traded.avgEok(code)).thenReturn(new BigDecimal(eok));
        when(traded.isTradable(code)).thenReturn(tradable);
    }

    private static StockFinancialData row(String code, String cap, String per) {
        StockFinancialData f = new StockFinancialData();
        f.setStockCode(code);
        f.setStockName("종목" + code);
        f.setReportDate(LocalDate.now());
        f.setMarketCap(new BigDecimal(cap));
        f.setPer(new BigDecimal(per));
        f.setPbr(new BigDecimal("0.40"));
        f.setRoe(new BigDecimal("20"));
        f.setDebtRatio(new BigDecimal("20"));
        BigDecimal income = f.getMarketCap().divide(f.getPer(), 2, java.math.RoundingMode.HALF_UP);
        f.setNetIncome(income);
        f.setOperatingProfit(income);
        f.setRevenue(income.multiply(BigDecimal.TEN));
        f.setTotalEquity(new BigDecimal("1000"));
        return f;
    }

    private static List<String> codes(RecommendationService.Top5Response r) {
        return r.getItems().stream().map(RecommendationService.RecommendationDto::getStockCode).toList();
    }

    @Test
    @DisplayName("재현: 전체 목록 카드에 하루 평균 거래대금을 싣는다 — 거래가 적어도 빼지 않고, 재지 않은 종목은 모름(null)")
    void fullListCarriesTradedValueButDropsNothing() {
        RecommendationService.Top5Response full = service.getValueTop10();

        assertThat(codes(full)).containsExactly("900001", "900002", "900003", "300001", "300002", "100001");
        assertThat(full.getItems().get(0).getAvgTradedValueEok()).isEqualByComparingTo("0.33");
        assertThat(full.getItems().get(2).getAvgTradedValueEok()).isNull();
        assertThat(full.getMinAvgTradedValueEok()).isEqualTo(5.0);
    }

    @Test
    @DisplayName("거래되는 종목만 — 하한 미달과 모르는 종목을 순위 전에 빼고, 남은 종목의 점수·순서는 그대로")
    void tradableViewKeepsOnlyConfirmedStocks() {
        RecommendationService.Top5Response view = service.getValueTop10View(0, true);

        assertThat(codes(view)).containsExactly("300001", "100001");
        assertThat(view.getItems().get(0).getValueStability()).isEqualTo(20);
        assertThat(view.getTradedBasisDate()).isEqualTo(BASIS);
        assertThat(view.getTradedDepth()).isEqualTo(125);
        assertThat(codes(service.getValueTop10View(10000, true))).containsExactly("100001");
        // 전체 목록·캐시는 그대로다
        assertThat(codes(service.getValueTop10())).hasSize(6);
        assertThat(codes(service.getValueTop10BySize(3000))).containsExactly("300001", "300002", "100001");
    }

    @Test
    @DisplayName("새로 재면(기준일이 바뀌면) 30분 캐시를 기다리지 않고 다시 만든다")
    void newMeasurementInvalidatesTheTradableCache() {
        assertThat(codes(service.getValueTop10View(0, true))).containsExactly("300001", "100001");

        measured("300002", "14.9", true);
        assertThat(codes(service.getValueTop10View(0, true))).containsExactly("300001", "100001");   // 같은 기준일이면 캐시
        when(traded.coverage(anyInt())).thenReturn(new ValueTradedValueService.Coverage(BASIS.plusDays(4), 130));
        assertThat(codes(service.getValueTop10View(0, true))).containsExactly("300001", "300002", "100001");
    }

    @Test
    @DisplayName("응답 — 고른 보기·하한·잰 날짜·어디까지 쟀는지. 아직 재지 못했으면 날짜가 null 이라 '조건에 맞는 종목 없음'과 구분된다")
    @SuppressWarnings("unchecked")
    void responseSaysWhatWasMeasured() {
        RecommendationController controller = new RecommendationController(service, mock(JudgmentBoardService.class), mock(ValueListPerformanceService.class), mock(com.myplatform.backend.service.RecentNetBuyService.class), mock(ValueDividendService.class), mock(com.myplatform.backend.service.RecentQuarterResultService.class));

        Map<String, Object> body = (Map<String, Object>) controller.getValueTop10(0, true).getBody();
        assertThat(body).containsEntry("tradable", true).containsEntry("minAvgTradedValueEok", 5.0)
                .containsEntry("tradedBasisDate", BASIS).containsEntry("tradedDepth", 125)
                .containsEntry("minCapEok", 0).containsEntry("dataAvailable", true);

        when(traded.coverage(anyInt())).thenReturn(null);
        when(traded.isTradable(anyString())).thenReturn(false);
        Map<String, Object> notYet = (Map<String, Object>) controller.getValueTop10(3000, true).getBody();
        assertThat((List<Object>) notYet.get("data")).isEmpty();
        assertThat(notYet).containsEntry("dataAvailable", true).containsEntry("tradedBasisDate", null);
    }

    @Test
    @DisplayName("보기마다의 순위 — 전체·3천억·1조. 거래대금을 어느 종목부터 잴지 정하는 데 쓴다(위험 공시는 묻지 않는다)")
    void rankingsPerView() {
        Map<Integer, List<String>> r = service.valueRankings();

        assertThat(r.keySet()).containsExactly(0, 3000, 10000);
        assertThat(r.get(0)).containsExactly("900001", "900002", "900003", "300001", "300002", "100001");
        assertThat(r.get(3000)).containsExactly("300001", "300002", "100001");
        assertThat(r.get(10000)).containsExactly("100001");
    }
}
