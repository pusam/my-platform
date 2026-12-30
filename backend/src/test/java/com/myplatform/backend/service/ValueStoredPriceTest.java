package com.myplatform.backend.service;

import com.myplatform.backend.dto.StockPriceDto;
import com.myplatform.backend.entity.StockFinancialData;
import com.myplatform.backend.repository.StockFinancialDataRepository;
import com.myplatform.backend.repository.StockMasterRepository;
import com.myplatform.backend.service.RecommendationService.RecommendationDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 저평가 카드의 주가(2026-12-30). 재현: 목록 종목은 대개 아무도 시세를 부르지 않는 회사라(운영 — 한국앤컴퍼니의 마지막 시세가 8/28) 5분 시세 캐시만
 * 보던 카드엔 가격이 없었다. 싼 종목을 고르는 목록에서 얼마인지 보이지 않는 것이다. PER·PBR 을 나눈 그 주가를 언제 것인지와 함께 싣는다.
 */
class ValueStoredPriceTest {

    private static final LocalDate TODAY = LocalDate.now();
    private static final String DAY = TODAY.getMonthValue() + "/" + TODAY.getDayOfMonth();

    private RecommendationService service;
    private StockFinancialDataRepository financials;
    private StockPriceService prices;

    @BeforeEach
    void setUp() {
        service = mock(RecommendationService.class, CALLS_REAL_METHODS);
        financials = mock(StockFinancialDataRepository.class);
        prices = mock(StockPriceService.class);
        when(financials.findRecentPerStock(anyInt())).thenReturn(List.of(row("000240", TODAY, "21700", null)));
        when(prices.getStockPricesFromCacheOnly(anyList())).thenReturn(Map.of());
        StockStatusService status = mock(StockStatusService.class);
        when(status.isActive(anyString())).thenReturn(true);
        when(status.shareCountRatioOf(any())).thenReturn(BigDecimal.ONE);
        StockMasterRepository master = mock(StockMasterRepository.class);
        when(master.findAll()).thenReturn(List.of());
        ReflectionTestUtils.setField(service, "financialDataRepository", financials);
        ReflectionTestUtils.setField(service, "stockStatusService", status);
        ReflectionTestUtils.setField(service, "riskManagementService", mock(RiskManagementService.class));
        ReflectionTestUtils.setField(service, "stockMasterRepository", master);
        ReflectionTestUtils.setField(service, "stockPriceService", prices);
        ReflectionTestUtils.setField(service, "valueTradedValueService", mock(ValueTradedValueService.class));
        ReflectionTestUtils.setField(service, "marketCalendar", new MarketCalendarService());
        ReflectionTestUtils.setField(service, "valueSizedCache", new java.util.concurrent.ConcurrentHashMap<>());
    }

    private static StockFinancialData row(String code, LocalDate day, String price, LocalDateTime writtenAt) {
        StockFinancialData f = new StockFinancialData();
        f.setStockCode(code);
        f.setStockName("종목" + code);
        f.setReportDate(day);
        f.setCurrentPrice(price == null ? null : new BigDecimal(price));
        f.setMarketCap(new BigDecimal("20600"));
        f.setPer(new BigDecimal("6.6"));
        f.setPbr(new BigDecimal("0.43"));
        f.setRoe(new BigDecimal("20"));
        f.setDebtRatio(new BigDecimal("20"));
        f.setNetIncome(new BigDecimal("3100"));
        f.setOperatingProfit(new BigDecimal("3100"));
        f.setRevenue(new BigDecimal("31000"));
        f.setTotalEquity(new BigDecimal("48000"));
        f.setUpdatedAt(writtenAt);
        return f;
    }

    private RecommendationDto card(StockFinancialData... stored) {
        when(financials.findDailyRowsOf(anyCollection(), any())).thenReturn(List.of(stored));
        return service.getValueTop10().getItems().get(0);
    }

    @Test
    @DisplayName("재현: 시세를 받아 둔 게 없으면 재무 수집 때의 주가를 언제 것인지와 함께 싣는다 — 실시간 가격 칸은 비워 둔다")
    void carriesStoredPriceWithItsTime() {
        RecommendationDto d = card(row("000240", TODAY, "21700", TODAY.atTime(8, 45)));
        assertThat(d.getValuePrice()).isEqualByComparingTo("21700");
        assertThat(d.getValuePriceBasis()).isEqualTo(DAY + " 아침");
        assertThat(d.getCurrentPrice()).as("저장된 값을 현재가라 하지 않는다").isNull();
        assertThat(d.getChangeRate()).isNull();
    }

    @Test
    @DisplayName("가장 새 행에 주가가 없으면 그 앞 행의 주가를 그날 날짜로")
    void usesNewestRowThatHasPrice() {
        LocalDate before = TODAY.minusDays(1);
        RecommendationDto d = card(row("000240", TODAY, null, TODAY.atTime(8, 45)), row("000240", before, "21900", before.atTime(15, 55)),
                row("000240", before.minusDays(1), "22700", null));
        assertThat(d.getValuePrice()).isEqualByComparingTo("21900");
        assertThat(d.getValuePriceBasis()).isEqualTo(before.getMonthValue() + "/" + before.getDayOfMonth() + " 오후");
    }

    @Test
    @DisplayName("어느 행에도 주가가 없으면(0 포함) 모른다 — 0원이라 하지 않는다")
    void noStoredPriceStaysUnknown() {
        RecommendationDto d = card(row("000240", TODAY, "0", null), row("000240", TODAY.minusDays(1), null, null));
        assertThat(d.getValuePrice()).isNull();
        assertThat(d.getValuePriceBasis()).isNull();
    }

    @Test
    @DisplayName("받아 둔 실시간 시세가 있으면 그 값을 쓰고 저장된 주가는 찾지 않는다")
    void liveQuoteWins() {
        StockPriceDto quote = new StockPriceDto();
        quote.setCurrentPrice(new BigDecimal("21550"));
        quote.setChangeRate(new BigDecimal("-0.69"));
        when(prices.getStockPricesFromCacheOnly(anyList())).thenReturn(Map.of("000240", quote));

        RecommendationDto d = card(row("000240", TODAY, "21700", TODAY.atTime(8, 45)));
        assertThat(d.getCurrentPrice()).isEqualByComparingTo("21550");
        assertThat(d.getValuePrice()).isNull();
        org.mockito.Mockito.verify(financials, org.mockito.Mockito.never()).findDailyRowsOf(anyCollection(), any());
    }

    @Test
    @DisplayName("저장된 주가 조회가 실패해도 목록은 나온다 — 가격만 모른다")
    void lookupFailureKeepsList() {
        when(financials.findDailyRowsOf(anyCollection(), any())).thenThrow(new RuntimeException("db"));
        RecommendationDto d = service.getValueTop10().getItems().get(0);
        assertThat(d.getStockCode()).isEqualTo("000240");
        assertThat(d.getValuePrice()).isNull();
    }

    @Test
    @DisplayName("아침·오후는 그날 장 마감 시각으로 가른다 — 늦게 닫는 날(수능일)의 16시 값은 아직 장중이다")
    void morningOrAfternoon() {
        LocalDate day = LocalDate.of(2026, 12, 29);
        assertThat(RecommendationService.storedPriceBasis(day, day.atTime(8, 45), LocalTime.of(15, 40))).isEqualTo("12/29 아침");
        assertThat(RecommendationService.storedPriceBasis(day, day.atTime(15, 40), LocalTime.of(15, 40))).isEqualTo("12/29 오후");
        assertThat(RecommendationService.storedPriceBasis(day, day.atTime(16, 0), LocalTime.of(16, 40))).isEqualTo("12/29 아침");
        assertThat(RecommendationService.storedPriceBasis(day, null, LocalTime.of(15, 40))).as("언제 적혔는지 모르면 날짜만").isEqualTo("12/29");
    }

    /**
     * 재현: 휴장일(12/31)에 목록 머리가 '12/31 10:05 기준'이었다 — 그 시각은 목록을 계산한 때이고, 값(주가·PER)은 12/30 것이다(카드의
     * 가격 줄은 '12/30 아침'이라 말한다). 계산한 시각은 '계산'이라고 부른다.
     */
    @Test
    @DisplayName("재현: 목록 머리의 시각은 값의 기준이 아니라 계산한 때라고 말한다 — 전체·크기별 목록과 캐시 응답 모두")
    void headerSaysWhenItWasCalculated() {
        assertThat(service.getValueTop10().getDataTime()).matches("\\d{2}/\\d{2} \\d{2}:\\d{2} 계산");
        assertThat(service.getValueTop10().getDataTime()).endsWith(" 계산");   // 두 번째는 캐시
        assertThat(service.getValueTop10BySize(3000).getDataTime()).endsWith(" 계산");
        assertThat(service.getValueTop10BySize(3000).getDataTime()).endsWith(" 계산");
    }
}
