package com.myplatform.backend.listperformance;

import com.myplatform.backend.entity.MarketDailyStatus;
import com.myplatform.backend.repository.MarketDailyStatusRepository;
import com.myplatform.backend.repository.StockFinancialDataRepository;
import com.myplatform.backend.service.MarketCalendarService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 지난 날의 종가를 재무 일별 행에서 읽는다 — 장이 끝난 뒤 다시 받은 날만(2026-12-28). */
class DailyCloseLoaderTest {

    private final StockFinancialDataRepository financials = mock(StockFinancialDataRepository.class);
    private final MarketDailyStatusRepository market = mock(MarketDailyStatusRepository.class);
    private final DailyCloseLoader loader = new DailyCloseLoader(financials, market, new MarketCalendarService());

    private static Object[] row(String code, String price, LocalDate day, LocalTime updated) {
        return new Object[]{code, price == null ? null : new BigDecimal(price), updated == null ? null : LocalDateTime.of(day, updated)};
    }

    private static MarketDailyStatus index(LocalDate day, String close) {
        MarketDailyStatus m = new MarketDailyStatus();
        m.setMarketType("KOSPI");
        m.setTradeDate(day);
        m.setIndexClose(close == null ? null : new BigDecimal(close));
        return m;
    }

    @Test
    @DisplayName("재현(11/19 수능일): 장 마감 뒤 수집이 없던 날의 주가는 전날 종가다 — 그날을 통째로 모른다고 본다")
    void dayWithoutAfterCloseCollectionIsUnknown() {
        LocalDate normal = LocalDate.of(2026, 11, 18), exam = LocalDate.of(2026, 11, 19), noRows = LocalDate.of(2026, 11, 23);
        when(financials.findClosesOn(any())).thenReturn(List.of());
        when(financials.findClosesOn(normal)).thenReturn(List.of(
                row("000001", "1000", normal, LocalTime.of(15, 42)), row("000002", "2000", normal, LocalTime.of(15, 50)),
                row("000003", "3000", normal, LocalTime.of(8, 31))));        // 값이 그대로라 다시 적히지 않은 종목 — 그날 값이 맞다
        when(financials.findClosesOn(exam)).thenReturn(List.of(
                row("000001", "1000", exam, LocalTime.of(8, 40)), row("000002", "2000", exam, LocalTime.of(8, 41))));
        when(market.findByMarketTypeAndTradeDateBetweenOrderByTradeDateDesc(eq("KOSPI"), any(), any()))
                .thenReturn(List.of(index(exam, "4000.5"), index(normal, "3999.5"), index(noRows, null)));

        DailyCloses closes = loader.load(normal, LocalDate.of(2026, 11, 24));

        assertThat(closes.stocks().keySet()).containsExactly(normal);
        assertThat(closes.stocks().get(normal)).containsEntry("000001", 1000.0).containsEntry("000003", 3000.0);
        assertThat(closes.kospi()).containsEntry(normal, 3999.5).doesNotContainKey(noRows);
    }

    @Test
    @DisplayName("장이 열리지 않은 날은 묻지 않고, 0 원·모르는 값은 넣지 않는다")
    void skipsClosedDaysAndEmptyPrices() {
        LocalDate friday = LocalDate.of(2026, 12, 18);
        List<Object[]> rows = new ArrayList<>();
        rows.add(row("000001", "1000", friday, LocalTime.of(15, 45)));
        rows.add(row("000002", "0", friday, LocalTime.of(15, 45)));
        rows.add(row("000003", null, friday, LocalTime.of(15, 45)));
        when(financials.findClosesOn(any())).thenReturn(rows);
        when(market.findByMarketTypeAndTradeDateBetweenOrderByTradeDateDesc(any(), any(), any())).thenReturn(List.of());

        DailyCloses closes = loader.load(friday, LocalDate.of(2026, 12, 20));

        assertThat(closes.stocks().get(friday)).containsOnlyKeys("000001");
        verify(financials, never()).findClosesOn(LocalDate.of(2026, 12, 19));   // 토
    }
}
