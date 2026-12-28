package com.myplatform.backend.service;

import com.myplatform.backend.dto.AiAnalysisResponseDto;
import com.myplatform.backend.dto.ConsecutiveBuyDto;
import com.myplatform.backend.dto.StockPriceDto;
import com.myplatform.backend.repository.InvestorDailyTradeRepository;
import com.myplatform.backend.repository.StockFinancialDataRepository;
import com.myplatform.backend.repository.StockPriceHistoryRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * AI 종목 분석은 시세를 5분 캐시에서만 읽는다 — 캐시가 비어 있던 회차를 '분석했더니 추천이 없다'로 치지 않는다(2026-12-28).
 *
 * <p>재현(운영 로그): 12/24 08:01 24/50종목 채점 → 09:00 정각 0/50 → 빈 목록이 앞 결과를 덮어 10:01 까지 'AI 추천' 신호가 모든 종목에서
 * '안 맞음'이었다(12/15·17·18·22·28 도 같다). 저녁엔 16:01 5/50 · 17:27 1/50 이 낮의 23~26/50 결과를 덮었다.
 */
class AiAnalysisPriceCoverageTest {

    private final InvestorTradeService investorTrade = mock(InvestorTradeService.class);
    private final StockPriceService prices = mock(StockPriceService.class);
    private final MarketCalendarService calendar = new MarketCalendarService();
    private final RedisCacheService redis = mock(RedisCacheService.class);
    private AiStockAnalysisService service;

    @SuppressWarnings("unchecked")
    private AiStockAnalysisService newService() {
        return new AiStockAnalysisService(mock(InvestorDailyTradeRepository.class), mock(StockFinancialDataRepository.class),
                mock(StockPriceHistoryRepository.class), investorTrade, prices, mock(TelegramNotificationService.class),
                mock(MarketTimingService.class), mock(GeminiService.class), redis,
                mock(TechnicalIndicatorService.class), mock(ObjectProvider.class), calendar);
    }

    @BeforeEach
    void setUp() {
        service = newService();
        List<ConsecutiveBuyDto> candidates = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            ConsecutiveBuyDto c = new ConsecutiveBuyDto();
            c.setStockCode(code(i));
            candidates.add(c);
        }
        when(investorTrade.getConsecutiveBuyStocks(eq("FOREIGN"), anyInt())).thenReturn(candidates);
        when(investorTrade.getConsecutiveBuyStocks(eq("INSTITUTION"), anyInt())).thenReturn(List.of());
    }

    private static String code(int i) {
        return String.format("%06d", 100000 + i);
    }

    private void cachedPrices(int n) {
        Map<String, StockPriceDto> map = new HashMap<>();
        for (int i = 0; i < n; i++) {
            StockPriceDto p = new StockPriceDto();
            p.setStockCode(code(i));
            p.setCurrentPrice(new BigDecimal("1000"));
            map.put(code(i), p);
        }
        when(prices.getStockPricesFromCacheOnly(anyList())).thenReturn(map);
    }

    /** 다음 분석 때가 지난 것으로. */
    private void twoHoursLater() {
        ReflectionTestUtils.setField(service, "nextAnalysisAt", LocalDateTime.now().minusHours(1));
    }

    @Test
    @DisplayName("재현: 09:00 정각처럼 시세 캐시가 비었거나 저녁처럼 몇 종목뿐이면 앞서 낸 결과를 그대로 둔다")
    void sparsePricesDoNotReplaceTheResult() {
        cachedPrices(23);
        AiAnalysisResponseDto good = service.getComputedAnalysis();
        assertThat(good).isNotNull();

        for (int priced : new int[]{0, 1, 5, 9}) {
            cachedPrices(priced);
            twoHoursLater();
            assertThat(service.getComputedAnalysis()).as("시세 %d/50", priced).isSameAs(good);
        }
        cachedPrices(10);                                   // 5분의 1 부터는 분석으로 친다(12/21 09:00 은 11/50 으로 다섯 종목)
        twoHoursLater();
        assertThat(service.getComputedAnalysis()).isNotSameAs(good);
    }

    @Test
    @DisplayName("앞 결과가 없거나 지난 거래일 것이면 '추천 없음'이 아니라 모름(null) — 받는 쪽은 '조회 실패'로 센다")
    void unknownRatherThanEmpty() {
        cachedPrices(0);
        assertThat(service.getComputedAnalysis()).isNull();

        cachedPrices(23);
        twoHoursLater();
        AiAnalysisResponseDto old = service.getComputedAnalysis();
        old.setAnalyzedAt(LocalDateTime.now().minusDays(12));
        cachedPrices(0);
        twoHoursLater();
        assertThat(service.getComputedAnalysis()).isNull();
    }

    @Test
    @DisplayName("못 한 분석은 한 시간이 아니라 10분 뒤 다시 하되, 그 사이 부를 때마다 되풀이하지 않는다")
    void retriesSoonButNotOnEveryCall() {
        cachedPrices(0);
        service.getComputedAnalysis();
        service.getComputedAnalysis();                      // 종합 신호는 종목마다 부른다 — 결과가 없다고 매번 다시 돌면 안 된다
        verify(prices, times(1)).getStockPricesFromCacheOnly(anyList());

        assertThat(next()).isBetween(LocalDateTime.now().plusMinutes(9), LocalDateTime.now().plusMinutes(11));
        ReflectionTestUtils.setField(service, "nextAnalysisAt", next().minusMinutes(11));      // 10분이 지나면
        cachedPrices(23);
        assertThat(service.getComputedAnalysis()).isNotNull();
        assertThat(next()).as("성립한 분석은 한 시간").isBetween(LocalDateTime.now().plusMinutes(59), LocalDateTime.now().plusMinutes(61));
    }

    private LocalDateTime next() {
        return (LocalDateTime) ReflectionTestUtils.getField(service, "nextAnalysisAt");
    }

    @Test
    @DisplayName("저녁 배포로 재시작해도 그날 낸 결과가 남는다 — 성립한 결과를 Redis 에 두고, 지난 거래일 것이면 쓰지 않는다")
    void survivesARestart() {
        cachedPrices(23);
        AiAnalysisResponseDto good = service.getComputedAnalysis();
        verify(redis).put(eq("aiStrategy"), eq("last"), eq(good), any());

        when(redis.get("aiStrategy", "last", AiAnalysisResponseDto.class)).thenReturn(good);
        cachedPrices(1);
        service = newService();
        assertThat(service.getComputedAnalysis()).isSameAs(good);

        good.setAnalyzedAt(LocalDateTime.now().minusDays(12));
        service = newService();
        assertThat(service.getComputedAnalysis()).isNull();
    }

    @Test
    @DisplayName("분석이 예외로 끝나도 앞 결과를 두고 부를 때마다 되풀이하지 않는다")
    void failureKeepsTheResultWithoutLooping() {
        cachedPrices(23);
        AiAnalysisResponseDto good = service.getComputedAnalysis();
        twoHoursLater();
        when(investorTrade.getConsecutiveBuyStocks(any(), anyInt())).thenThrow(new IllegalStateException("db"));
        assertThat(service.getComputedAnalysis()).isSameAs(good);
        assertThat(service.getComputedAnalysis()).isSameAs(good);
        verify(investorTrade, times(3)).getConsecutiveBuyStocks(any(), anyInt());          // 첫 회차 둘 + 실패한 회차 하나
    }
}
