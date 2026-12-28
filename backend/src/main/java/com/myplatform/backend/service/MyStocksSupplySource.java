package com.myplatform.backend.service;

import com.myplatform.backend.repository.BotTradingPositionRepository;
import com.myplatform.backend.repository.ManualTradeJournalRepository;
import com.myplatform.backend.repository.StockWatchlistRepository;
import com.myplatform.backend.util.StockCodeFormat;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 내가 보는 종목 — 관심 · 봇 보유 · 아직 안 판 매수 기록 · 종목 상세를 열어 본 종목(2026-12-28). 저녁마다 외국인·기관 수급을 받는다
 * ({@link SupplyDisplaySource}). 열어 본 종목은 메모리에만 둔다 — 서버가 다시 뜨면 잊고, 다시 열면 그날 저녁부터 또 받는다(한 번에 지난 30거래일이 온다).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class MyStocksSupplySource implements SupplyDisplaySource {

    /** 열어 본 종목을 기억하는 수 — 가장 오래 안 본 것부터 잊는다. */
    static final int OPENED_KEPT = 100;

    private final StockWatchlistRepository watchlistRepository;
    private final BotTradingPositionRepository botPositionRepository;
    private final ManualTradeJournalRepository journalRepository;

    private final Map<String, Boolean> opened = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > OPENED_KEPT;
        }
    });

    /** 종목 상세를 열었다 — 종목코드가 아니면 무시한다. */
    public void rememberOpened(String stockCode) {
        if (StockCodeFormat.isValid(stockCode)) opened.put(stockCode, Boolean.TRUE);
    }

    @Override
    public String supplySourceName() {
        return "관심·보유·열어 본 종목";
    }

    @Override
    public List<String> supplyDisplayCodes() {
        List<String> out = new ArrayList<>();
        out.addAll(read("관심종목", () -> watchlistRepository.findByIsActiveTrue().stream().map(w -> w.getStockCode()).toList()));
        out.addAll(read("봇 보유", () -> botPositionRepository.findAll().stream().map(p -> p.getStockCode()).toList()));
        out.addAll(read("매수 기록", journalRepository::findOpenStockCodes));
        synchronized (opened) {
            out.addAll(opened.keySet());
        }
        return out.stream().filter(StockCodeFormat::isValid).distinct().toList();
    }

    /** 한 곳이 실패해도 나머지는 받는다. */
    private static Collection<String> read(String what, Supplier<? extends Collection<String>> codes) {
        try {
            return codes.get();
        } catch (Exception e) {
            log.warn("[수급 확정치] {} 조회 실패 — 이번 회차는 빼고 받는다: {}", what, e.getMessage());
            return List.of();
        }
    }
}
