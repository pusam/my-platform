package com.myplatform.backend.listperformance;

import com.myplatform.backend.entity.MarketDailyStatus;
import com.myplatform.backend.repository.MarketDailyStatusRepository;
import com.myplatform.backend.repository.StockFinancialDataRepository;
import com.myplatform.backend.service.MarketCalendarService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 지난 날들의 종가를 재무 일별 행에서 읽는다(2026-12-28) — 날마다 전 종목(약 2,600)의 주가가 있는 표는 이것뿐이다
 * ({@code stock_price_history} 는 추천 후보 풀만, 하루 700~1,400종목).
 *
 * <p>그 주가는 08:30(전날 종가)과 장 마감 뒤(15:38) 두 번 적힌다. 마감 뒤 회차가 없던 날(11/19 수능일은 장이 늦게 닫혀 건너뛰었다)의 값은 전날
 * 종가라 <b>그날을 통째로 모른다고 본다</b>. 행이 다시 적혔는지는 값이 바뀌었을 때만 남으므로(하루 200여 종목은 그대로다) 절반 넘게 다시 적힌
 * 날을 '받은 날'로 친다. KRX 종가와 견주면 절반은 같고 나머지는 대개 0.5% 안이다(장 마감 뒤 시세) — 그래서 이 값은 여러 종목·여러 날의 평균에만 쓴다.
 */
@Component
@RequiredArgsConstructor
public class DailyCloseLoader {

    private final StockFinancialDataRepository financialRepository;
    private final MarketDailyStatusRepository marketRepository;
    private final MarketCalendarService calendar;

    public DailyCloses load(LocalDate from, LocalDate to) {
        TreeMap<LocalDate, Map<String, Double>> stocks = new TreeMap<>();
        for (LocalDate day = from; !day.isAfter(to); day = day.plusDays(1)) {
            if (calendar.isMarketClosed(day)) continue;
            Map<String, Double> prices = closesOn(day);
            if (!prices.isEmpty()) stocks.put(day, prices);
        }
        Map<LocalDate, Double> kospi = new HashMap<>();
        for (MarketDailyStatus m : marketRepository.findByMarketTypeAndTradeDateBetweenOrderByTradeDateDesc("KOSPI", from, to)) {
            if (m.getIndexClose() != null && m.getIndexClose().signum() > 0) kospi.put(m.getTradeDate(), m.getIndexClose().doubleValue());
        }
        return new DailyCloses(stocks, kospi);
    }

    private Map<String, Double> closesOn(LocalDate day) {
        LocalDateTime close = day.atTime(calendar.marketCloseOf(day)).minusMinutes(10);   // 정규장 마감(평소 15:30)
        List<Object[]> rows = financialRepository.findClosesOn(day);
        Map<String, Double> prices = new HashMap<>();
        int afterClose = 0;
        for (Object[] r : rows) {
            if (r[2] instanceof LocalDateTime at && !at.isBefore(close)) afterClose++;
            if (r[0] != null && r[1] instanceof BigDecimal p && p.signum() > 0) prices.put((String) r[0], p.doubleValue());
        }
        return afterClose * 2 > rows.size() ? prices : Map.of();
    }
}
