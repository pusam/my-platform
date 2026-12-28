package com.myplatform.backend.service;

import com.myplatform.backend.entity.InvestorStockDaily;
import com.myplatform.backend.repository.InvestorStockDailyRepository;
import com.myplatform.backend.util.NetBuySum;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 목록 종목들의 외국인+기관 최근 20거래일 순매수(2026-12-28) — 💎저평가 카드와 '오늘' 후보 카드가 보인다. 수급 확정치 표({@code investor_stock_daily})에서 읽을 때
 * 더하고 따로 저장하지 않는다. 표시 전용 — 점수·순서·추천·봇·시그널에 넣지 않는다.
 *
 * <p>창은 <b>표에 있는 마지막 날</b>에서 끝난다 — 오늘 저녁 수급이 아직이면 어제까지 스무 날이다(그 날짜를 화면이 말한다).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class RecentNetBuyService {

    static final int WINDOW_DAYS = 20;
    /** 표가 며칠 뒤처져도 스무 날을 채우게 더 읽는 거래일. */
    private static final int SLACK_DAYS = 5;

    private final InvestorStockDailyRepository repository;
    private final MarketCalendarService marketCalendar;
    private final Clock clock;

    /**
     * @param available 표를 읽었는가 — false 면 조회 실패('순매수 없음'이 아니다)
     * @param through   창의 마지막 날. 목록의 어느 종목도 표에 없으면 null
     * @param byCode    종목별 합 — 표에 없는 종목은 없다(0 아님). {@code days} 가 창보다 작으면 그 날만 더한 값이다
     */
    public record Window(boolean available, int windowDays, LocalDate from, LocalDate through, Map<String, NetBuySum> byCode) {}

    public Window of(Collection<String> codes) {
        if (codes == null || codes.isEmpty()) return new Window(true, WINDOW_DAYS, null, null, Map.of());
        List<InvestorStockDaily> rows;
        try {
            LocalDate last = marketCalendar.lastClosedTradingDay(LocalDateTime.now(clock));
            rows = repository.findByStockCodeInAndTradeDateBetween(codes,
                    marketCalendar.minusTradingDays(last, WINDOW_DAYS + SLACK_DAYS), last);
        } catch (Exception e) {
            log.warn("[목록 순매수] 수급 확정치 조회 실패 — 순매수 없이 목록을 준다: {}", e.getMessage());
            return new Window(false, WINDOW_DAYS, null, null, Map.of());
        }
        LocalDate through = null;
        for (InvestorStockDaily r : rows) {
            if (through == null || r.getTradeDate().isAfter(through)) through = r.getTradeDate();
        }
        if (through == null) return new Window(true, WINDOW_DAYS, null, null, Map.of());

        LocalDate from = marketCalendar.minusTradingDays(through, WINDOW_DAYS - 1);
        Map<String, List<InvestorStockDaily>> rowsByCode = new HashMap<>();
        for (InvestorStockDaily r : rows) {
            if (!r.getTradeDate().isBefore(from)) rowsByCode.computeIfAbsent(r.getStockCode(), k -> new ArrayList<>()).add(r);
        }
        Map<String, NetBuySum> byCode = new HashMap<>();
        rowsByCode.forEach((code, own) -> {
            NetBuySum sum = NetBuySum.of(own);
            if (sum != null) byCode.put(code, sum);
        });
        return new Window(true, WINDOW_DAYS, from, through, byCode);
    }
}
