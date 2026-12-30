package com.myplatform.backend.service;

import com.myplatform.backend.entity.StockFinancialData;
import com.myplatform.backend.repository.StockFinancialDataRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 저장된 주가로 본 20·60거래일 등락(2026-12-30, 표시 전용) — 저평가 목록의 카드와 08:30 '새로 든 종목' 알림이 쓴다.
 *
 * <p><b>왜</b>: 저평가 목록은 싸다는 말만 했다 — 12/30 후보 가운데 한 달 사이 57% 오른 종목(F&F 홀딩스)과 제자리인 종목이 같은 모양이었다.
 * 주도주 목록엔 같은 두 값이 이미 있다. 이 목록의 종목은 대개 일봉을 모으지 않는 회사라({@code stock_price_history} 는 추천 후보 풀만)
 * 재무 수집이 날마다 적는 주가로 잰다. KIS 를 부르지 않는다. 추천·봇·시그널에 넣지 말 것.
 *
 * <p><b>정의</b>: 가장 새 주가 ÷ 달력이 정한 20·60거래일 전 주가 − 1. 아침(08:30)에 적힌 새 행의 주가는 전 거래일 종가라 그날부터 센다. 그 날짜에
 * 행이 없으면(서버가 꺼져 있던 날) {@value #GAP_DAYS}거래일 앞까지만 찾고, 없으면 모른다. 두 날의 주식 수(시가총액 ÷ 주가에 상장을 기다리는 무상신주를
 * 더한 것)가 3% 넘게 다르면 액면분할·증자가 낀 것이라 모른다 — 주가만 견주면 분할한 종목이 −80% 로 나온다.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class StoredPriceMoveService {

    static final int SHORT_DAYS = 20;
    static final int LONG_DAYS = 60;
    static final int GAP_DAYS = 3;
    /** 가장 새 주가를 찾는 범위(달력일) — 가장 긴 연휴를 넘긴다. */
    private static final int NEWEST_WITHIN_DAYS = 10;
    private static final double MAX_SHARE_CHANGE = 0.03;

    private final StockFinancialDataRepository financials;
    private final MarketCalendarService calendar;
    private final BonusIssueService bonusIssues;
    private final Clock clock;

    /** 등락률(%, 소수 첫째 자리) — 모르면 null. */
    public record Move(BigDecimal return20d, BigDecimal return60d) {}

    /** 종목별 등락. 둘 다 모르는 종목은 넣지 않는다. 조회가 실패하면 빈 지도(줄 없이 보인다). */
    public Map<String, Move> movesOf(Collection<String> codes) {
        if (codes == null || codes.isEmpty()) return Map.of();
        try {
            Map<String, StockFinancialData> newest = new HashMap<>();
            for (StockFinancialData f : financials.findDailyRowsOf(codes, LocalDate.now(clock).minusDays(NEWEST_WITHIN_DAYS))) {
                if (priced(f)) newest.putIfAbsent(f.getStockCode(), f);   // 종목마다 새 날짜부터 온다
            }
            if (newest.isEmpty()) return Map.of();
            Map<String, LocalDate> priceDays = new HashMap<>();
            Set<LocalDate> wanted = new TreeSet<>();
            newest.forEach((code, f) -> {
                LocalDate day = priceDay(f);
                priceDays.put(code, day);
                wanted.addAll(daysBefore(day, SHORT_DAYS));
                wanted.addAll(daysBefore(day, LONG_DAYS));
            });
            Map<String, Map<LocalDate, StockFinancialData>> past = new HashMap<>();
            for (StockFinancialData f : financials.findDailyRowsOn(newest.keySet(), wanted)) {
                if (priced(f)) past.computeIfAbsent(f.getStockCode(), k -> new HashMap<>()).put(f.getReportDate(), f);
            }
            Map<String, Move> out = new HashMap<>();
            newest.forEach((code, f) -> {
                Map<LocalDate, StockFinancialData> rows = past.getOrDefault(code, Map.of());
                Move m = new Move(change(f, rows, daysBefore(priceDays.get(code), SHORT_DAYS)),
                        change(f, rows, daysBefore(priceDays.get(code), LONG_DAYS)));
                if (m.return20d() != null || m.return60d() != null) out.put(code, m);
            });
            return out;
        } catch (Exception e) {
            log.warn("[저장 주가 등락] 조회 실패 — 등락 없이 보인다: {}", e.getMessage());
            return Map.of();
        }
    }

    private static boolean priced(StockFinancialData f) {
        return f.getCurrentPrice() != null && f.getCurrentPrice().signum() > 0
                && f.getMarketCap() != null && f.getMarketCap().signum() > 0 && f.getReportDate() != null;
    }

    /** 이 행의 주가가 어느 날의 종가인가 — 장 마감 전에 적힌 행은 전 거래일 것이다. */
    private LocalDate priceDay(StockFinancialData f) {
        LocalDate day = f.getReportDate();
        boolean morning = RecommendationService.isMorningPrice(day, f.getUpdatedAt(), calendar.marketCloseOf(day));
        return morning ? calendar.minusTradingDays(day, 1) : day;
    }

    /** {@code n}거래일 전부터 {@value #GAP_DAYS}거래일 더 앞까지 — 앞에 있는 것부터 쓴다. */
    private List<LocalDate> daysBefore(LocalDate day, int n) {
        List<LocalDate> out = new ArrayList<>(GAP_DAYS + 1);
        for (int gap = 0; gap <= GAP_DAYS; gap++) out.add(calendar.minusTradingDays(day, n + gap));
        return out;
    }

    private BigDecimal change(StockFinancialData now, Map<LocalDate, StockFinancialData> rows, List<LocalDate> candidates) {
        for (LocalDate d : candidates) {
            StockFinancialData then = rows.get(d);
            if (then == null) continue;
            if (Math.abs(shares(now) / shares(then) - 1) > MAX_SHARE_CHANGE) return null;
            return now.getCurrentPrice().divide(then.getCurrentPrice(), 6, RoundingMode.HALF_UP)
                    .subtract(BigDecimal.ONE).movePointRight(2).setScale(1, RoundingMode.HALF_UP);
        }
        return null;
    }

    /** 그날의 주식 수 — 시가총액(억 원) ÷ 주가 + 권리락은 지났는데 아직 상장되지 않은 무상신주. */
    private double shares(StockFinancialData f) {
        double listed = f.getMarketCap().doubleValue() * 1e8 / f.getCurrentPrice().doubleValue();
        return listed + bonusIssues.pendingShares(f.getStockCode(), f.getReportDate(), Math.round(listed));
    }
}
