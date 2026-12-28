package com.myplatform.backend.leaders;

import com.myplatform.backend.listperformance.DailyCloseLoader;
import com.myplatform.backend.listperformance.DailyCloses;
import com.myplatform.backend.listperformance.ListPerformance.Horizon;
import com.myplatform.backend.listperformance.ListPerformanceStore;
import com.myplatform.backend.service.MarketCalendarService;
import com.myplatform.backend.service.RedisCacheService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 주도주 목록의 지난 성적(2026-12-28) — 날마다 저장해 둔 목록의 상위 20종목을 다음 거래일 종가에 샀다고 치고 잰다. */
class LeaderListPerformanceServiceTest {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final LocalDate BASIS = LocalDate.of(2026, 11, 18);

    private final MarketCalendarService calendar = new MarketCalendarService();
    private final LeaderStockDailyRepository repository = mock(LeaderStockDailyRepository.class);
    private final DailyCloseLoader loader = mock(DailyCloseLoader.class);
    private final TreeMap<LocalDate, Map<String, Double>> stocks = new TreeMap<>();
    private final Map<LocalDate, Double> kospi = new HashMap<>();

    private LocalDate day(int n) {
        return calendar.plusTradingDays(BASIS, n);
    }

    private LeaderListPerformanceService service(LocalDateTime now) {
        return new LeaderListPerformanceService(repository, loader, new ListPerformanceStore(mock(RedisCacheService.class)), calendar,
                Clock.fixed(now.atZone(KST).toInstant(), KST));
    }

    private static String code(int i) {
        return String.format("%06d", i);
    }

    /** 순위 1~20 은 한 달 뒤 +10%, 21위는 −11%. */
    private void data() {
        List<Object[]> rows = new ArrayList<>();
        for (int r = 1; r <= 21; r++) rows.add(new Object[]{BASIS, code(r)});
        when(repository.findRankedCodesSince(any())).thenReturn(rows);
        for (int d = 0; d <= 22; d++) {
            Map<String, Double> prices = new HashMap<>();
            for (int r = 1; r <= 21; r++) prices.put(code(r), d < 21 ? 100.0 : r <= 20 ? 110.0 : 89.0);
            stocks.put(day(d), prices);
            kospi.put(day(d), d < 21 ? 4000.0 : 4200.0);
        }
        when(loader.load(any(), any())).thenReturn(new DailyCloses(stocks, kospi));
    }

    @Test
    @DisplayName("상위 20종목의 평균을 그날 순위에 든 전체·코스피와 나란히 낸다")
    void measuresTopTwentyAgainstEveryRankedStock() {
        data();
        LeaderListPerformanceService s = service(day(22).atTime(16, 37, 50));
        s.measureLeaderListPerformance();

        Horizon month = s.latest().horizons().get(0);
        assertThat(month.holdingDays()).isEqualTo(20);
        assertThat(month.startDays()).isEqualTo(1);
        assertThat(month.listPct()).isEqualByComparingTo("10.00");
        assertThat(month.peerPct()).isEqualByComparingTo("9.00");       // (20 × 10 − 11) ÷ 21
        assertThat(month.kospiPct()).isEqualByComparingTo("5.00");
        assertThat(s.latest().horizons().get(2).firstResultDay()).isEqualTo(day(61));
    }

    @Test
    @DisplayName("장이 닫힌 날엔 돌지 않고, 부팅 뒤에는 잰 결과가 없을 때만 잰다")
    void runsOnlyWhenNeeded() {
        service(LocalDateTime.of(2026, 12, 31, 16, 37, 50)).measureLeaderListPerformance();
        verifyNoInteractions(loader, repository);

        data();
        LeaderListPerformanceService s = service(day(22).atTime(17, 30));
        s.measureLeaderListPerformanceOnBoot();
        s.measureLeaderListPerformanceOnBoot();
        verify(loader, times(1)).load(any(), any());
    }

    @Test
    @DisplayName("저장된 목록이 하나도 없으면(주도주 기능을 끈 서버) 아무 말도 하지 않는다")
    void silentWithoutLists() {
        when(repository.findRankedCodesSince(any())).thenReturn(List.of());
        LeaderListPerformanceService s = service(day(22).atTime(16, 37, 50));
        s.measureLeaderListPerformance();
        assertThat(s.latest()).isNull();
        verifyNoInteractions(loader);
    }

    @Test
    @DisplayName("목록 응답에 지난 성적을 같이 싣는다 — 성적을 못 읽어도 목록은 그대로 나간다")
    void responseCarriesPerformance() {
        LeaderStockService leaders = mock(LeaderStockService.class);
        LeaderStockService.LeaderList list = mock(LeaderStockService.LeaderList.class);
        when(list.items()).thenReturn(List.of(new LeaderStockService.LeaderItem(1, "000660", "SK하이닉스", "KOSPI", null, null, null, null, null,
                null, null, null, null)));
        when(leaders.getLeaders(anyInt())).thenReturn(list);
        // 카드의 최근 분기 이익(2026-12-28) — 목록에 든 종목만 묻는다
        var quarters = mock(com.myplatform.backend.service.RecentQuarterResultService.class);
        var quarter = new com.myplatform.backend.service.RecentQuarterResultService.Quarters(true, Map.of());
        when(quarters.of(List.of("000660"))).thenReturn(quarter);
        data();
        LeaderListPerformanceService s = service(day(22).atTime(16, 37, 50));
        s.measureLeaderListPerformance();

        Map<?, ?> body = (Map<?, ?>) new LeaderStockController(leaders, s, quarters).list(20).getBody();
        assertThat(body.get("data")).isSameAs(list);
        assertThat(body.get("performance")).isSameAs(s.latest());
        assertThat(body.get("quarter")).isSameAs(quarter);

        LeaderListPerformanceService broken = mock(LeaderListPerformanceService.class);
        when(broken.latest()).thenThrow(new IllegalStateException("redis"));
        Map<?, ?> kept = (Map<?, ?>) new LeaderStockController(leaders, broken, quarters).list(20).getBody();
        assertThat(kept.get("dataAvailable")).isEqualTo(true);
        assertThat(kept.get("data")).isSameAs(list);
        assertThat(kept.get("performance")).isNull();
    }
}
