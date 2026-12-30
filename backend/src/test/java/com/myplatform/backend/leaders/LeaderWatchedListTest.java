package com.myplatform.backend.leaders;

import com.myplatform.backend.dto.ScreenerResultDto;
import com.myplatform.backend.leaders.LeaderStockService.LeaderItem;
import com.myplatform.backend.leaders.LeaderStockService.LeaderList;
import com.myplatform.backend.newcomer.WatchedList;
import com.myplatform.backend.service.QuantScreenerService;
import com.myplatform.backend.service.RecommendationService;
import com.myplatform.backend.service.RecommendationService.RecommendationDto;
import com.myplatform.backend.service.RecommendationService.Top5Response;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 아침 '새로 든 종목' 알림이 지켜보는 목록 넷 — 순서와 근거 한 줄. 모르는 값은 적지 않는다. */
class LeaderWatchedListTest {

    private final RecommendationService recommendation = mock(RecommendationService.class);
    private final QuantScreenerService screener = mock(QuantScreenerService.class);
    private final LeaderStockService leaders = mock(LeaderStockService.class);

    @Test
    @DisplayName("네 목록이 저평가 → 주도주 → 마법의 공식 → 턴어라운드 순으로 붙고, 저마다 화면과 같은 수를 본다")
    void fourListsInOrder() throws Exception {
        when(recommendation.getValueTop10()).thenReturn(new Top5Response(List.of(
                RecommendationDto.builder().stockCode("192440").stockName("슈피겐코리아").valuePer(new BigDecimal("4.68"))
                        .valuePbr(new BigDecimal("0.418")).valueMarketCapEok(new BigDecimal("1457.3")).return20d(new BigDecimal("-3.2")).build(),
                RecommendationDto.builder().stockCode("007700").stockName("F&F홀딩스").valueMarketCapEok(new BigDecimal("12345")).build()),
                "08:30 기준", false, Map.of()));
        when(leaders.getLeaders(20)).thenReturn(new LeaderList(LocalDate.of(2026, 12, 28), true, false, 282, BigDecimal.TEN, 20,
                true, null, null, List.of(item(1, "005930", "삼성전자", "81234", "3"), item(19, "086790", "하나금융지주", "2345.6", "5.26"), item(20, "267260", "HD현대일렉트릭", "2301", "-7.04"),
                item(21, "000001", "모름", null, null))));
        when(screener.getMagicFormulaStocks(5, null)).thenReturn(List.of(ScreenerResultDto.builder().stockCode("032580").stockName("피델릭스")
                .per(new BigDecimal("3.4")).roe(new BigDecimal("28.1")).operatingMargin(new BigDecimal("17.24")).build()));
        when(screener.getTurnaroundStocks(2)).thenReturn(List.of(ScreenerResultDto.builder().stockCode("297890").stockName("HB솔루션")
                .turnaroundType("LOSS_TO_PROFIT").currentPeriod("2026.3Q").build()));

        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.registerBean(RecommendationService.class, () -> recommendation);
            ctx.registerBean(QuantScreenerService.class, () -> screener);
            ctx.registerBean(LeaderStockService.class, () -> leaders);
            ctx.register(LeaderWatchedList.class, Class.forName("com.myplatform.backend.newcomer.WatchedLists"));
            ctx.refresh();
            List<WatchedList> lists = ctx.getBeanProvider(WatchedList.class).orderedStream().toList();

            assertThat(lists).extracting(WatchedList::title).containsExactly("💎 저평가 TOP 10", "👑 주도주 상위 20 (거래대금 순)",
                    "✨ 마법의 공식 상위 5", "🔄 턴어라운드 상위 2");
            assertThat(lists).extracting(WatchedList::checksTrading).containsExactly(true, false, true, true);
            assertThat(lists.get(0).stocks()).extracting(WatchedList.Stock::detail)
                    .containsExactly("1위 · PER 4.7배 · PBR 0.42배 · 시가총액 1,457억 · 20거래일 -3.2%", "2위 · 시가총액 1.2조");
            assertThat(lists.get(1).stocks()).extracting(WatchedList.Stock::detail)
                    .containsExactly("1위 · 하루 거래 8.1조 · 20거래일 +3.0%", "19위 · 하루 거래 2,346억 · 20거래일 +5.3%", "20위 · 하루 거래 2,301억 · 20거래일 -7.0%", "21위");
            assertThat(lists.get(2).stocks()).extracting(WatchedList.Stock::detail).containsExactly("1위 · PER 3.4배 · ROE 28.1% · 영업이익률 17.2%");
            assertThat(lists.get(3).stocks()).extracting(WatchedList.Stock::detail).containsExactly("1위 · 적자 → 흑자 전환 (2026.3Q)");
        }
    }

    @Test
    @DisplayName("저평가 목록을 계산하지 못했으면 빈 목록이 아니라 실패다")
    void unavailableValueListIsAFailure() throws Exception {
        Top5Response failed = mock(Top5Response.class);   // 계산 실패 응답 — dataAvailable=false
        when(recommendation.getValueTop10()).thenReturn(failed);
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.registerBean(RecommendationService.class, () -> recommendation);
            ctx.registerBean(QuantScreenerService.class, () -> screener);
            ctx.register(Class.forName("com.myplatform.backend.newcomer.WatchedLists"));
            ctx.refresh();
            WatchedList value = ctx.getBean("valueWatchedList", WatchedList.class);
            assertThatThrownBy(value::stocks).isInstanceOf(IllegalStateException.class);
        }
    }

    private static LeaderItem item(int rank, String code, String name, String tradedEok, String return20) {
        return new LeaderItem(rank, code, name, "KOSPI", null, null, tradedEok == null ? null : new BigDecimal(tradedEok),
                return20 == null ? null : new BigDecimal(return20), null, null, null, null, null);
    }
}
