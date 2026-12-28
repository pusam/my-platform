package com.myplatform.backend.service;

import com.myplatform.backend.dto.StockPriceDto;
import com.myplatform.backend.repository.AlertHistoryRepository;
import com.myplatform.backend.repository.InvestorStockDailyRepository;
import com.myplatform.backend.repository.StockWatchlistRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * '오늘' 탭 관심종목의 🔴/🟡 (2026-12-28).
 *
 * <p>'거래량 급감'(전일의 30% 이하)은 한 번도 뜬 적이 없다 — KIS 현재가 응답엔 전일 거래량 칸({@code prdy_vol})이 없어 늘 0 이었다(공식 샘플의
 * 응답 항목 목록으로 확인). 그 칸을 채우기만 하면 아침마다 전 종목이 '급감'이 된다: 장중 누적은 어제 하루치보다 늘 적다. 그래서 채우지 않고 뺐다.
 */
class WatchlistRiskStatusTest {

    private final StockPriceService prices = mock(StockPriceService.class);
    private final WatchlistRiskMonitorService service = new WatchlistRiskMonitorService(mock(StockWatchlistRepository.class),
            mock(AlertHistoryRepository.class), prices, mock(DartService.class), mock(InvestorStockDailyRepository.class),
            mock(TelegramNotificationService.class), mock(SchedulerLockService.class), mock(MarketCalendarService.class),
            mock(RedisCacheService.class));

    private Map<String, WatchlistRiskMonitorService.WatchlistRiskDto> statusAt(String changeRate) {
        StockPriceDto p = new StockPriceDto();
        p.setChangeRate(new BigDecimal(changeRate));
        p.setVolume(new BigDecimal("100000"));              // 09:10 까지의 누적
        p.setPreviousDayVolume(new BigDecimal("1000000"));  // 어제 하루치
        when(prices.getStockPrices(anyList())).thenReturn(Map.of("000660", p));
        return service.getCurrentRiskStatus(List.of("000660"));
    }

    @Test
    @DisplayName("재현: 아침의 누적 거래량이 어제 하루치보다 적은 것은 위험이 아니다")
    void morningVolumeIsNotADrop() {
        assertThat(statusAt("0.5")).isEmpty();
    }

    @Test
    @DisplayName("하락은 그대로 알린다")
    void priceDropStays() {
        assertThat(statusAt("-3.5").get("000660").getRisks())
                .extracting(WatchlistRiskMonitorService.RiskDetail::getType).containsExactly("PRICE_DROP");
    }
}
