package com.myplatform.backend.service;

import com.myplatform.backend.entity.StockFinancialData;
import com.myplatform.backend.repository.StockFinancialDataRepository;
import com.myplatform.backend.service.StoredPriceMoveService.Move;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 저평가 목록의 20·60거래일 등락(2026-12-30). 재현: 목록은 싸다는 말만 해서 한 달 사이 57% 오른 종목과 제자리인 종목이 같은 모양이었다.
 * 재무 수집이 날마다 적는 주가로 재고, 주식 수가 바뀐 종목과 없는 날은 모른다고 한다.
 */
class StoredPriceMoveServiceTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 30);
    private static final LocalDateTime AFTERNOON = TODAY.atTime(15, 55);

    private final StockFinancialDataRepository financials = mock(StockFinancialDataRepository.class);
    private final BonusIssueService bonusIssues = mock(BonusIssueService.class);
    private final MarketCalendarService calendar = new MarketCalendarService();
    private final StoredPriceMoveService service = new StoredPriceMoveService(financials, calendar, bonusIssues,
            Clock.fixed(TODAY.atTime(18, 0).atZone(ZoneId.of("Asia/Seoul")).toInstant(), ZoneId.of("Asia/Seoul")));

    private static StockFinancialData row(String code, LocalDate day, String price, String capEok, LocalDateTime writtenAt) {
        StockFinancialData f = new StockFinancialData();
        f.setStockCode(code);
        f.setReportDate(day);
        f.setCurrentPrice(price == null ? null : new BigDecimal(price));
        f.setMarketCap(capEok == null ? null : new BigDecimal(capEok));
        f.setUpdatedAt(writtenAt);
        return f;
    }

    /** 물은 날짜의 행만 돌려준다 — 엉뚱한 날을 물으면 빈다. */
    private void stored(StockFinancialData newest, StockFinancialData... past) {
        when(financials.findDailyRowsOf(anyCollection(), any())).thenReturn(List.of(newest));
        when(financials.findDailyRowsOn(anyCollection(), anyCollection())).thenAnswer(inv -> {
            Collection<LocalDate> asked = inv.getArgument(1);
            List<StockFinancialData> out = new ArrayList<>();
            for (StockFinancialData f : Arrays.asList(past)) if (asked.contains(f.getReportDate())) out.add(f);
            return out;
        });
    }

    private Move move() {
        return service.movesOf(List.of("007700")).get("007700");
    }

    @Test
    @DisplayName("재현: 한 달 사이 57% 오른 종목은 그렇게 말한다 — 달력이 정한 20·60거래일 전 주가와 견준다")
    void movesAgainstTradingDaysAgo() {
        stored(row("007700", TODAY, "20650", "8070", AFTERNOON),
                row("007700", calendar.minusTradingDays(TODAY, 20), "13180", "5151", null),
                row("007700", calendar.minusTradingDays(TODAY, 60), "13380", "5229", null));
        assertThat(move().return20d()).isEqualByComparingTo("56.7");
        assertThat(move().return60d()).isEqualByComparingTo("54.3");
    }

    @Test
    @DisplayName("아침(08:30)에 적힌 새 행의 주가는 전 거래일 종가다 — 그날부터 센다")
    void morningRowCountsFromPreviousSession() {
        LocalDate priceDay = calendar.minusTradingDays(TODAY, 1);
        stored(row("007700", TODAY, "11000", "1100", TODAY.atTime(8, 45)),
                row("007700", calendar.minusTradingDays(priceDay, 20), "10000", "1000", null),
                row("007700", calendar.minusTradingDays(TODAY, 20), "9000", "900", null));
        assertThat(move().return20d()).isEqualByComparingTo("10.0");
    }

    @Test
    @DisplayName("그 날짜의 행이 없으면 3거래일 앞까지만 찾는다 — 더 묵은 값을 20거래일 전이라 하지 않는다")
    void smallGapOnly() {
        stored(row("007700", TODAY, "11000", "1100", AFTERNOON),
                row("007700", calendar.minusTradingDays(TODAY, 23), "10000", "1000", null),
                row("007700", calendar.minusTradingDays(TODAY, 64), "5000", "500", null));
        assertThat(move().return20d()).isEqualByComparingTo("10.0");
        assertThat(move().return60d()).isNull();
    }

    @Test
    @DisplayName("재현: 5대 1 액면분할을 -80% 라 하지 않는다 — 주식 수가 3% 넘게 바뀌었으면 모른다")
    void shareCountChangeIsUnknown() {
        stored(row("007700", TODAY, "2000", "1000", AFTERNOON),
                row("007700", calendar.minusTradingDays(TODAY, 20), "10000", "1000", null));
        assertThat(service.movesOf(List.of("007700"))).isEmpty();
    }

    @Test
    @DisplayName("재현: 무상증자 권리락 뒤 신주 상장 전에도 모른다 — 시가총액도 같이 반으로 줄어 주식 수가 그대로로 보인다")
    void pendingBonusIssueIsUnknown() {
        stored(row("007700", TODAY, "5000", "500", AFTERNOON),
                row("007700", calendar.minusTradingDays(TODAY, 20), "10000", "1000", null));
        when(bonusIssues.pendingShares(anyString(), any(), anyLong())).thenAnswer(inv ->
                TODAY.equals(inv.getArgument(1)) ? inv.<Long>getArgument(2) : 0L);
        assertThat(service.movesOf(List.of("007700"))).isEmpty();
    }

    @Test
    @DisplayName("주가를 모르거나 조회가 실패하면 줄이 없다 — 목록은 그대로 나온다")
    void unknownAndFailure() {
        stored(row("007700", TODAY, "0", "1000", AFTERNOON));
        assertThat(service.movesOf(List.of("007700"))).isEmpty();
        verify(financials, never()).findDailyRowsOn(anyCollection(), anyCollection());
        when(financials.findDailyRowsOf(anyCollection(), any())).thenThrow(new RuntimeException("db"));
        assertThat(service.movesOf(List.of("007700"))).isEqualTo(Map.of());
        assertThat(service.movesOf(List.of())).isEmpty();
    }
}
