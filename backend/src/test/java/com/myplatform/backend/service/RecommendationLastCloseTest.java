package com.myplatform.backend.service;

import com.myplatform.backend.dto.StockPriceDto;
import com.myplatform.backend.entity.StockPriceHistory;
import com.myplatform.backend.repository.RecommendationSnapshotRepository;
import com.myplatform.backend.repository.StockPriceHistoryRepository;
import com.myplatform.backend.service.RecommendationService.RecommendationDto;
import com.myplatform.backend.service.RecommendationService.Top5Response;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * '오늘' 후보 카드의 가격 — 받아 둔 시세가 없으면 마지막 확정 봉의 종가를 날짜와 함께(2026-12-30).
 *
 * <p>재현: 장이 끝난 저녁·주말·연휴엔 시세 캐시가 비어 카드에 가격이 없었고, 재시작 뒤 DB 에서 되살린 목록은 등락률까지 없었다.
 */
class RecommendationLastCloseTest {

    private static final LocalDate DAY1 = LocalDate.of(2026, 12, 29), DAY2 = LocalDate.of(2026, 12, 30);

    private final StockPriceHistoryRepository history = mock(StockPriceHistoryRepository.class);

    private static StockPriceHistory bar(String code, LocalDate day, String close, String rate) {
        return StockPriceHistory.builder().stockCode(code).tradeDate(day)
                .closePrice(close == null ? null : new BigDecimal(close)).changeRate(rate == null ? null : new BigDecimal(rate)).build();
    }

    private static RecommendationDto item(String code) {
        return RecommendationDto.builder().stockCode(code).stockName(code).totalScore(74).build();
    }

    private Top5Response respond(List<RecommendationDto> items, Map<String, StockPriceDto> quotes) {
        RecommendationService service = mock(RecommendationService.class, CALLS_REAL_METHODS);
        StockPriceService prices = mock(StockPriceService.class);
        when(prices.getStockPricesFromCacheOnly(anyList())).thenReturn(quotes);
        StockStatusService status = mock(StockStatusService.class);
        when(status.isActive(any())).thenReturn(true);
        ReflectionTestUtils.setField(service, "stockPriceService", prices);
        ReflectionTestUtils.setField(service, "stockStatusService", status);
        ReflectionTestUtils.setField(service, "priceHistoryRepository", history);
        ReflectionTestUtils.setField(service, "snapshotRepository", mock(RecommendationSnapshotRepository.class));
        ReflectionTestUtils.setField(service, "marketCalendar", new MarketCalendarService());
        return ReflectionTestUtils.invokeMethod(service, "buildResponse", items, "12/30 20:05 기준", false, null);
    }

    private static StockPriceDto quote(String code, String price, String rate) {
        StockPriceDto q = new StockPriceDto();
        q.setStockCode(code); q.setCurrentPrice(new BigDecimal(price)); q.setChangeRate(new BigDecimal(rate));
        return q;
    }

    @Test
    @DisplayName("재현: 시세가 없으면 카드에 가격이 없었다 — 마지막 확정 봉의 종가·등락률·날짜를 한 벌로 싣고, 현재가라 하지 않는다")
    void lastCloseWithItsDay() {
        when(history.findByStockCodesSince(anyList(), any())).thenReturn(List.of(bar("196170", DAY2, "412000", "8.45"), bar("196170", DAY1, "379900", "1.10")));

        RecommendationDto it = respond(List.of(item("196170")), Map.of()).getItems().get(0);

        assertThat(it.getClosePrice()).isEqualByComparingTo("412000");
        assertThat(it.getChangeRate()).isEqualByComparingTo("8.45");
        assertThat(it.getChangeRateBasisDate()).isEqualTo(DAY2);
        assertThat(it.getCurrentPrice()).isNull();
    }

    @Test
    @DisplayName("재현(12/30 재검토): 연휴 앞 저녁의 봉은 아직 저녁 값인데 나흘 동안 '12/30 종가'라 했다 — 다음 거래일 아침부터 종가")
    void eveningValueIsNotAClose() {
        RecommendationService service = mock(RecommendationService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(service, "marketCalendar", new MarketCalendarService());
        RecommendationDto held = item("196170"), live = item("005930");
        held.setChangeRateBasisDate(DAY2);
        List<RecommendationDto> items = List.of(held, live);

        for (LocalDateTime evening : List.of(DAY2.atTime(20, 10), LocalDateTime.of(2027, 1, 2, 9, 0), LocalDateTime.of(2027, 1, 4, 7, 59))) {
            ReflectionTestUtils.invokeMethod(service, "markCloseFinal", items, evening);
            assertThat(held.getCloseFinal()).as("%s", evening).isFalse();
        }
        ReflectionTestUtils.invokeMethod(service, "markCloseFinal", items, LocalDateTime.of(2027, 1, 4, 8, 0));
        assertThat(held.getCloseFinal()).isTrue();
        assertThat(live.getCloseFinal()).as("실시간 시세엔 기준일이 없다").isNull();
    }

    @Test
    @DisplayName("계산할 때의 등락률(전날 봉)에 그 뒤 봉의 종가를 붙이지 않는다 — 셋 다 같은 봉")
    void neverMixesTwoDays() {
        RecommendationDto calculated = item("196170");
        calculated.setChangeRate(new BigDecimal("1.10")); calculated.setChangeRateBasisDate(DAY1);
        when(history.findByStockCodesSince(anyList(), any())).thenReturn(List.of(bar("196170", DAY2, "412000", null)));

        RecommendationDto it = respond(List.of(calculated), Map.of()).getItems().get(0);

        assertThat(it.getClosePrice()).isEqualByComparingTo("412000");
        assertThat(it.getChangeRateBasisDate()).isEqualTo(DAY2);
        assertThat(it.getChangeRate()).as("그 봉의 등락률을 모르면 전날 등락률을 남기지 않는다").isNull();
    }

    @Test
    @DisplayName("받아 둔 시세가 있으면 그 값 그대로 — 봉을 찾아보지도 않는다")
    void liveQuoteWins() {
        RecommendationDto it = respond(List.of(item("196170")), Map.of("196170", quote("196170", "415500", "0.85"))).getItems().get(0);

        assertThat(it.getCurrentPrice()).isEqualByComparingTo("415500");
        assertThat(it.getClosePrice()).isNull();
        assertThat(it.getChangeRateBasisDate()).isNull();
        verify(history, never()).findByStockCodesSince(anyList(), any());
    }

    @Test
    @DisplayName("봉이 없거나 조회가 실패하면 종전 그대로 — 값을 만들지 않고 목록도 죽지 않는다")
    void unknownStaysUnknown() {
        RecommendationDto calculated = item("196170");
        calculated.setChangeRate(new BigDecimal("1.10")); calculated.setChangeRateBasisDate(DAY1);
        when(history.findByStockCodesSince(anyList(), any())).thenReturn(List.of(bar("196170", DAY2, null, "8.45")));
        assertThat(respond(List.of(calculated), Map.of()).getItems().get(0).getClosePrice()).isNull();

        when(history.findByStockCodesSince(anyList(), any())).thenThrow(new IllegalStateException("db"));
        RecommendationDto it = respond(List.of(calculated), Map.of()).getItems().get(0);
        assertThat(it.getClosePrice()).isNull();
        assertThat(it.getChangeRate()).isEqualByComparingTo("1.10");
        assertThat(it.getChangeRateBasisDate()).isEqualTo(DAY1);
    }
}
