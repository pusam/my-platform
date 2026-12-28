package com.myplatform.backend.service;

import com.myplatform.backend.controller.RecommendationController;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 💎저평가 카드의 배당수익률(2026-12-28) — 표시 전용. 값은 12/28 네이버 종목 응답에서 확인한 것이다
 * (에이스침대 7.33% · 기아 6.10%, 패션플랫폼은 'N/A').
 */
class ValueDividendServiceTest {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    /** 2026-12-28(월) 08:57:20 — 직전 거래일은 12/24(목). */
    private static final LocalDateTime MORNING = LocalDateTime.of(2026, 12, 28, 8, 57, 20);
    private static final LocalDate BASIS = LocalDate.of(2026, 12, 24);

    private final NaverConsensusService naver = mock(NaverConsensusService.class);
    private final ValueTradedValueService list = mock(ValueTradedValueService.class);
    private final RedisCacheService redis = mock(RedisCacheService.class);

    private ValueDividendService service(LocalDateTime now) {
        ValueDividendService s = new ValueDividendService(naver, list, redis, new MarketCalendarService(),
                Clock.fixed(now.atZone(KST).toInstant(), KST));
        s.pauseMillis = 0;
        return s;
    }

    private void naverSays(String code, String yieldPct) {
        when(naver.fetch(code)).thenReturn(new NaverConsensusService.Snapshot(
                yieldPct == null ? null : new BigDecimal(yieldPct), null, null));
    }

    private void stored(LocalDate basis, Map<String, BigDecimal> yields) {
        when(redis.get(ValueDividendService.CACHE, ValueDividendService.CACHE_KEY, ValueDividendService.Snapshot.class))
                .thenReturn(new ValueDividendService.Snapshot(basis, yields));
    }

    @Test
    @DisplayName("아침에 목록 종목만 한 번씩 받는다 — 배당이 없거나 모르는 종목은 값을 만들지 않는다(0% 아님)")
    void collectsOnceForTheListedStocks() {
        when(list.supplyDisplayCodes()).thenReturn(List.of("003800", "225590", "000270"));
        naverSays("003800", "7.33");
        naverSays("225590", null);
        naverSays("000270", "6.10");
        ValueDividendService s = service(MORNING);

        s.collectDividendsDaily();
        s.collectDividendsDaily();   // 같은 기준일 치는 다시 받지 않는다

        ValueDividendService.Snapshot cards = s.of(List.of("003800", "225590", "005930"));
        assertThat(cards.basisDate()).isEqualTo(BASIS);
        assertThat(cards.yieldPct()).containsOnlyKeys("003800");
        assertThat(cards.yieldPct().get("003800")).isEqualByComparingTo("7.33");
        verify(naver, times(3)).fetch(anyString());
        verify(redis, times(1)).put(eq(ValueDividendService.CACHE), eq(ValueDividendService.CACHE_KEY), any(), any());
    }

    @Test
    @DisplayName("아직 받지 못했으면 null — '배당이 없다'가 아니다. 두 주 넘게 묵은 값도 쓰지 않는다")
    void unknownIsNull() {
        assertThat(service(MORNING).of(List.of("003800"))).isNull();
        stored(LocalDate.of(2026, 12, 10), Map.of("003800", new BigDecimal("7.10")));
        assertThat(service(MORNING).of(List.of("003800"))).isNull();
        verify(naver, never()).fetch(anyString());
    }

    @Test
    @DisplayName("한 종목만 못 받으면 그 종목은 직전 값을 잇는다")
    void oneFailureKeepsItsPreviousValue() {
        stored(LocalDate.of(2026, 12, 23), Map.of("003800", new BigDecimal("7.10"), "000270", new BigDecimal("6.00")));
        when(list.supplyDisplayCodes()).thenReturn(List.of("003800", "000270"));
        naverSays("000270", "6.10");   // 003800 은 응답이 없다(null)
        ValueDividendService s = service(MORNING);

        assertThat(s.collectIfNeeded("CRON")).isEqualTo(ValueDividendService.Outcome.MEASURED);

        assertThat(s.of(List.of("003800", "000270")).yieldPct())
                .containsEntry("003800", new BigDecimal("7.10")).containsEntry("000270", new BigDecimal("6.10"));
    }

    @Test
    @DisplayName("연속 다섯 건을 못 받으면 멈추고 직전 값을 그대로 둔다 — 막혔는데 끝까지 두드리지 않는다")
    void stopsWhenTheSourceIsDown() {
        stored(LocalDate.of(2026, 12, 23), Map.of("000001", new BigDecimal("4.00")));
        when(list.supplyDisplayCodes()).thenReturn(List.of("000001", "000002", "000003", "000004", "000005", "000006", "000007"));
        ValueDividendService s = service(MORNING);

        assertThat(s.collectIfNeeded("CRON")).isEqualTo(ValueDividendService.Outcome.FAILED);

        verify(naver, times(5)).fetch(anyString());
        ValueDividendService.Snapshot kept = s.of(List.of("000001"));
        assertThat(kept.basisDate()).isEqualTo(LocalDate.of(2026, 12, 23));
        assertThat(kept.yieldPct()).containsEntry("000001", new BigDecimal("4.00"));
        verify(redis, never()).put(anyString(), anyString(), any(), any());
    }

    @Test
    @DisplayName("휴장일 아침엔 아무것도 부르지 않는다")
    void skipsOnHolidays() {
        service(LocalDateTime.of(2026, 12, 25, 8, 57, 20)).collectDividendsDaily();
        verifyNoInteractions(naver, list);
    }

    @Test
    @DisplayName("Redis 에 적은 글을 그대로 되읽을 수 있다")
    @SuppressWarnings("unchecked")
    void survivesTheRealRedisFormat() {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(template.opsForValue()).thenReturn(ops);
        RedisCacheService real = new RedisCacheService(template);
        ValueDividendService.Snapshot original = new ValueDividendService.Snapshot(BASIS, Map.of("003800", new BigDecimal("7.33")));

        real.put(ValueDividendService.CACHE, ValueDividendService.CACHE_KEY, original, Duration.ofDays(1));
        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(ops).set(anyString(), json.capture(), any(Duration.class));
        when(ops.get(anyString())).thenReturn(json.getValue());

        assertThat(real.get(ValueDividendService.CACHE, ValueDividendService.CACHE_KEY, ValueDividendService.Snapshot.class))
                .isEqualTo(original);
    }

    @Test
    @DisplayName("목록 응답이 그 종목들의 최근 분기 이익을 싣는다 — 크기를 고른 목록도 같다(2026-12-28)")
    void listResponseCarriesTheLatestQuarters() {
        RecommendationService recommendations = mock(RecommendationService.class);
        when(recommendations.getValueTop10View(10_000, false)).thenReturn(new RecommendationService.Top5Response(
                List.of(RecommendationService.RecommendationDto.builder().stockCode("011780").totalScore(100).build()),
                "10:00 기준", true, Map.of()));
        var quarters = mock(com.myplatform.backend.service.RecentQuarterResultService.class);
        var known = new com.myplatform.backend.service.RecentQuarterResultService.Quarters(true, Map.of());
        when(quarters.of(List.of("011780"))).thenReturn(known);

        Map<?, ?> body = (Map<?, ?>) new RecommendationController(recommendations, mock(JudgmentBoardService.class),
                mock(ValueListPerformanceService.class), mock(RecentNetBuyService.class), service(MORNING), quarters).getValueTop10(10_000, false).getBody();

        assertThat(body.get("quarter")).isSameAs(known);
    }

    @Test
    @DisplayName("목록 응답이 그 종목들의 배당수익률을 싣는다 — 점수·순서는 그대로다")
    void listResponseCarriesTheYields() {
        stored(BASIS, Map.of("003800", new BigDecimal("7.33"), "000270", new BigDecimal("6.10")));
        RecommendationService recommendations = mock(RecommendationService.class);
        when(recommendations.getValueTop10View(0, false)).thenReturn(new RecommendationService.Top5Response(
                List.of(RecommendationService.RecommendationDto.builder().stockCode("225590").totalScore(100).build(),
                        RecommendationService.RecommendationDto.builder().stockCode("003800").totalScore(100).build()),
                "10:00 기준", true, Map.of()));

        Map<?, ?> body = (Map<?, ?>) new RecommendationController(recommendations, mock(JudgmentBoardService.class),
                mock(ValueListPerformanceService.class), mock(RecentNetBuyService.class), service(MORNING), mock(com.myplatform.backend.service.RecentQuarterResultService.class)).getValueTop10(0, false).getBody();

        assertThat(((ValueDividendService.Snapshot) body.get("dividend")).yieldPct()).containsOnlyKeys("003800");
        assertThat(((List<?>) body.get("data"))).extracting("stockCode").containsExactly("225590", "003800");
    }
}
