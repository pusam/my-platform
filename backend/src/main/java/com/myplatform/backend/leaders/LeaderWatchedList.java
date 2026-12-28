package com.myplatform.backend.leaders;

import com.myplatform.backend.newcomer.WatchedList;
import com.myplatform.backend.util.EokText;
import lombok.RequiredArgsConstructor;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

/**
 * 👑주도주 상위 20(화면이 보이는 만큼)을 아침 '새로 든 종목' 알림에 내어 준다(2026-12-28, 표시 전용).
 *
 * <p>거래대금 순위에 새로 들었다는 사실만 말한다 — 오를 종목이라는 뜻이 아니라서 20거래일 등락률을 같이 적는다.
 */
@Component
@Order(2)
@RequiredArgsConstructor
class LeaderWatchedList implements WatchedList {

    private final LeaderStockService leaderStockService;

    @Override
    public String key() {
        return "leaders";
    }

    @Override
    public String title() {
        return "👑 주도주 상위 " + LeaderStockService.DEFAULT_LIMIT + " (거래대금 순)";
    }

    @Override
    public boolean checksTrading() {
        return false;
    }

    @Override
    public List<Stock> stocks() {
        return leaderStockService.getLeaders(LeaderStockService.DEFAULT_LIMIT).items().stream()
                .map(i -> new Stock(i.stockCode(), i.stockName(), i.rank() + "위"
                        + (i.avgTradedValueEok() == null ? "" : " · 하루 거래 " + EokText.of(i.avgTradedValueEok()))
                        + (i.return20d() == null ? "" : " · 20거래일 " + signed(i.return20d()))))
                .toList();
    }

    private static String signed(BigDecimal pct) {
        BigDecimal v = pct.setScale(1, RoundingMode.HALF_UP);
        return (v.signum() > 0 ? "+" : "") + v.toPlainString() + "%";
    }
}
