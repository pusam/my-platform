package com.myplatform.backend.service;

import com.myplatform.backend.entity.BotTradingPosition;
import com.myplatform.backend.entity.StockWatchlist;
import com.myplatform.backend.repository.BotTradingPositionRepository;
import com.myplatform.backend.repository.ManualTradeJournalRepository;
import com.myplatform.backend.repository.StockWatchlistRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 내가 보는 종목의 수급 수집 대상(2026-12-28) — 관심·봇 보유·안 판 매수 기록·열어 본 종목. */
class MyStocksSupplySourceTest {

    private final StockWatchlistRepository watchlist = mock(StockWatchlistRepository.class);
    private final BotTradingPositionRepository positions = mock(BotTradingPositionRepository.class);
    private final ManualTradeJournalRepository journal = mock(ManualTradeJournalRepository.class);
    private final MyStocksSupplySource source = new MyStocksSupplySource(watchlist, positions, journal);

    private static StockWatchlist watch(String code) {
        StockWatchlist w = mock(StockWatchlist.class);
        when(w.getStockCode()).thenReturn(code);
        return w;
    }

    private static BotTradingPosition held(String code) {
        BotTradingPosition p = mock(BotTradingPosition.class);
        when(p.getStockCode()).thenReturn(code);
        return p;
    }

    @Test
    @DisplayName("관심·봇 보유·안 판 매수 기록·열어 본 종목을 한 번씩만 — 새 형식 코드(0011A0)도, 코드가 아닌 값은 뺀다")
    void collectsEveryKindOnce() {
        List<StockWatchlist> watched = List.of(watch("005930"), watch("0011A0"));
        List<BotTradingPosition> heldNow = List.of(held("000660"), held("005930"));
        when(watchlist.findByIsActiveTrue()).thenReturn(watched);
        when(positions.findAll()).thenReturn(heldNow);
        when(journal.findOpenStockCodes()).thenReturn(java.util.Arrays.asList("105630", null, "KOSPI"));
        source.rememberOpened("225590");
        source.rememberOpened("삼성전자");

        assertThat(source.supplyDisplayCodes()).containsExactly("005930", "0011A0", "000660", "105630", "225590");
    }

    @Test
    @DisplayName("한 곳을 못 읽어도 나머지는 받는다")
    void oneBrokenSourceKeepsTheRest() {
        when(watchlist.findByIsActiveTrue()).thenThrow(new IllegalStateException("DB"));
        when(journal.findOpenStockCodes()).thenReturn(List.of("105630"));

        assertThat(source.supplyDisplayCodes()).containsExactly("105630");
    }

    @Test
    @DisplayName("열어 본 종목은 가장 최근에 본 100개만 기억한다 — 다시 보면 뒤로 밀리지 않는다")
    void remembersTheLatestOpened() {
        for (int i = 1; i <= MyStocksSupplySource.OPENED_KEPT; i++) source.rememberOpened(String.format("%06d", i));
        source.rememberOpened("000001");      // 다시 봤다
        source.rememberOpened("900001");      // 하나 넘친다 → 가장 오래 안 본 000002 가 빠진다

        assertThat(source.supplyDisplayCodes()).hasSize(MyStocksSupplySource.OPENED_KEPT)
                .contains("000001", "900001").doesNotContain("000002");
    }
}
