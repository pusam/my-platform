package com.myplatform.backend.service;

import com.myplatform.backend.dto.StockPriceDto;
import com.myplatform.backend.entity.InvestorStockDaily;
import com.myplatform.backend.entity.StockWatchlist;
import com.myplatform.backend.repository.AlertHistoryRepository;
import com.myplatform.backend.repository.InvestorStockDailyRepository;
import com.myplatform.backend.repository.StockWatchlistRepository;
import com.myplatform.core.util.DateTimeUtil;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 관심종목 '외국인 순매도 전환' 알림 — 종목별 확정치로 본다(2026-12-24).
 *
 * <p>재현(운영): 만든 뒤(3월) 한 번도 나가지 않았다. 투자자 순위표의 BUY 행(그날 순매수 상위 — 6,420행 중 음수 0)만 읽어 '−50억 이하'가
 * 성립할 수 없었다. 같은 기간 관심종목 둘의 전환은 11/5 뒤로만 여덟 번이었다(삼성전자 11/25 +4,500억 → −10,044억).
 */
class WatchlistForeignSelloffTest {

    private static final LocalDate PREV = LocalDate.of(2026, 11, 24);
    private static final LocalDate TODAY = LocalDate.of(2026, 11, 25);

    private static InvestorStockDaily row(LocalDate date, String foreignNet) {
        return InvestorStockDaily.builder().stockCode("005930").tradeDate(date)
                .foreignNet(foreignNet == null ? null : new BigDecimal(foreignNet)).build();
    }

    private static WatchlistRiskMonitorService.RiskDetail judge(InvestorStockDaily... rows) {
        return WatchlistRiskMonitorService.foreignSelloff(TODAY, PREV, List.of(rows));
    }

    @Test
    @DisplayName("재현: 직전 거래일에 사던 외국인이 오늘 크게 팔았다 — 두 날의 확정치를 날짜와 함께 말한다")
    void reversalIsReported() {
        WatchlistRiskMonitorService.RiskDetail r = judge(row(PREV, "4500.12"), row(TODAY, "-10044.38"));

        assertThat(r).isNotNull();
        assertThat(r.getType()).isEqualTo("FOREIGN_SELLOFF");
        assertThat(r.getMessage()).isEqualTo("외국인 순매도 전환 -10,044억");
        assertThat(r.getDetail()).isEqualTo("장 마감 확정치 — 직전 거래일(11/24) +4,500억 → 오늘 -10,044억");
        assertThat(judge(row(PREV, "0.5"), row(TODAY, "-50"))).isNotNull();        // 경계 포함
    }

    /** 관심종목의 확정치는 화면용(V81 display_only)으로만 받는 것이 많다 — 그 값으로도 알린다. 이 알림은 순위·추천이 아니라 관심종목을 보는 일이다. */
    @Test
    @DisplayName("화면용으로만 받은 관심종목의 확정치로도 알린다")
    void displayOnlyRowsStillAlert() {
        InvestorStockDaily previous = row(PREV, "120");
        InvestorStockDaily today = row(TODAY, "-80");
        previous.setDisplayOnly(true);
        today.setDisplayOnly(true);

        assertThat(judge(previous, today)).isNotNull();
    }

    @Test
    @DisplayName("전환이 아니면 말하지 않는다 — 작은 순매도·이미 팔던 종목·모르는 값")
    void notAReversal() {
        assertThat(judge(row(PREV, "4500"), row(TODAY, "-49.99"))).isNull();
        assertThat(judge(row(PREV, "-10"), row(TODAY, "-9000"))).isNull();
        assertThat(judge(row(PREV, "0"), row(TODAY, "-9000"))).isNull();
        assertThat(judge(row(PREV, "4500"), row(TODAY, null))).isNull();
        assertThat(judge(row(PREV, null), row(TODAY, "-9000"))).isNull();
    }

    @Test
    @DisplayName("오늘 확정치가 아직 없으면(16:15 전) 말하지 않는다 — 어제의 전환을 다음 날 아침 '오늘'로 되풀이하지 않는다")
    void waitsForTodaysConfirmedValue() {
        assertThat(judge(row(PREV, "-9000"))).isNull();
        assertThat(judge(row(TODAY, "-9000"))).isNull();                           // 직전 거래일 값이 비었으면 전환인지 모른다
        assertThat(judge()).isNull();
    }

    @Test
    @DisplayName("재현: 감시가 돌면 리스크 채널로 나간다 — 오늘과 달력의 직전 거래일 두 날만 읽는다")
    void monitorSendsIt() {
        MarketCalendarService calendar = new MarketCalendarService();
        LocalDate today = DateTimeUtil.kstNow().toLocalDate();
        LocalDate previous = calendar.minusTradingDays(today, 1);
        StockWatchlist w = new StockWatchlist();
        w.setStockCode("005930");
        w.setStockName("삼성전자");
        StockWatchlistRepository watchlist = mock(StockWatchlistRepository.class);
        when(watchlist.findByIsActiveTrue()).thenReturn(List.of(w));
        StockPriceService prices = mock(StockPriceService.class);
        when(prices.getStockPrices(anyList())).thenReturn(Map.of("005930", new StockPriceDto()));
        InvestorStockDailyRepository daily = mock(InvestorStockDailyRepository.class);
        when(daily.findByStockCodeAndTradeDateBetween("005930", previous, today))
                .thenReturn(List.of(row(previous, "4500"), row(today, "-10044")));
        TelegramNotificationService telegram = mock(TelegramNotificationService.class);

        new WatchlistRiskMonitorService(watchlist, mock(AlertHistoryRepository.class), prices, mock(DartService.class), daily, telegram,
                mock(SchedulerLockService.class), calendar, mock(RedisCacheService.class)).monitorWatchlistRisks();

        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(telegram).sendRisk(message.capture());
        assertThat(message.getValue()).contains("삼성전자", "외국인 순매도 전환 -10,044억", "장 마감 확정치");
    }
}
