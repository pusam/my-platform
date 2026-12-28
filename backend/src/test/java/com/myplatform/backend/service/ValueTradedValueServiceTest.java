package com.myplatform.backend.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 저평가 목록 종목의 하루 평균 거래대금(2026-12-28).
 *
 * <p>재현(12/24 운영 순위): 저평가 '전체' 상위 150종목 가운데 20거래일 평균 거래대금이 5억 원을 넘는 종목은 19개이고 첫 종목이 16위였다 —
 * 상위 10 이 전부 하루 5억 원도 거래되지 않는데 화면은 그 사실을 말하지 않았다(대산F&B 하루 0.33억).
 */
class ValueTradedValueServiceTest {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    /** 2026-12-28(월) 08:52:40 — 직전 거래일은 12/24(목, 12/25 성탄절 휴장). */
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 28, 8, 52, 40);
    private static final LocalDate BASIS = LocalDate.of(2026, 12, 24);

    private final MarketCalendarService calendar = new MarketCalendarService();
    private KoreaInvestmentService kis;
    private RedisCacheService redis;
    private LiquidityFloorService floor;
    private RecommendationService recommendation;
    private ValueTradedHistory history;

    @BeforeEach
    void setUp() {
        history = mock(ValueTradedHistory.class);
        kis = mock(KoreaInvestmentService.class);
        redis = mock(RedisCacheService.class);
        floor = mock(LiquidityFloorService.class);
        recommendation = mock(RecommendationService.class);
        when(floor.floorOrNull()).thenReturn(5.0);
    }

    @SuppressWarnings("unchecked")
    private ValueTradedValueService service(LocalDateTime now) {
        ObjectProvider<RecommendationService> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(recommendation);
        ValueTradedValueService s = new ValueTradedValueService(kis, redis, floor, calendar, provider, history,
                Clock.fixed(now.atZone(KST).toInstant(), KST));
        s.pauseMillis = 0;
        return s;
    }

    private static String code(int rank) {
        return String.format("%06d", rank);
    }

    /** 보기(시가총액 하한)별 순위. */
    private void rankings(List<String> all, List<String> mid, List<String> large) {
        Map<Integer, List<String>> m = new LinkedHashMap<>();
        m.put(0, all);
        m.put(3000, mid);
        m.put(10000, large);
        when(recommendation.valueRankings()).thenReturn(m);
    }

    /** 기준일까지 25거래일의 봉 — 종가 1,000원, 하루 거래대금이 {@code eok}억 원이 되는 거래량. 21번째부터(오래된 봉)는 100배. */
    private List<KoreaInvestmentService.OhlcvData> bars(double eok) {
        List<KoreaInvestmentService.OhlcvData> out = new ArrayList<>();
        BigDecimal price = BigDecimal.valueOf(1000);
        for (int k = 0; k < 25; k++) {
            double value = k < 20 ? eok : eok * 100;
            KoreaInvestmentService.OhlcvData d = new KoreaInvestmentService.OhlcvData(price, price, price, price,
                    BigDecimal.valueOf(Math.round(value * 100_000)));
            d.setTradeDate(calendar.minusTradingDaysInclusive(BASIS, k));
            out.add(d);
        }
        return out;
    }

    private void kisGives(String code, List<KoreaInvestmentService.OhlcvData> bars) {
        when(kis.getDailyOhlcvRange(eq(code), any(LocalDate.class), any(LocalDate.class))).thenReturn(bars);
    }

    @Test
    @DisplayName("순위 위에서부터 재고, 하한(5억)을 넘는 종목을 보기마다 20개 찾으면 멈춘다 — 여러 보기에 든 종목은 한 번만 부른다")
    void measuresDownTheRankingUntilEnoughLiquidStocks() {
        List<String> all = new ArrayList<>();
        for (int i = 1; i <= 100; i++) {
            all.add(code(i));
            kisGives(code(i), bars(i % 3 == 0 ? 15.4 : 0.33));   // 셋 중 하나만 하한을 넘는다
        }
        rankings(all, List.of(code(3), code(6), code(9)), List.of(code(3)));

        ValueTradedValueService s = service(NOW);
        s.measureTradedValueDaily();

        verify(kis, times(60)).getDailyOhlcvRange(anyString(), any(), any());      // 60위에서 20번째 종목을 찾았다
        verify(kis, times(1)).getDailyOhlcvRange(eq(code(3)), any(), eq(BASIS));    // 일봉 창의 끝은 값이 굳은 마지막 거래일
        verify(kis, never()).getDailyOhlcvRange(eq(code(61)), any(), any());
        assertThat(s.avgEok(code(3))).isEqualByComparingTo("15.40");                // 최근 20봉만 — 오래된 봉(100배)은 들어가지 않는다
        assertThat(s.avgEok(code(1))).isEqualByComparingTo("0.33");
        assertThat(s.avgEok(code(61))).isNull();                                    // 재지 않은 종목은 모른다(0 아님)
        assertThat(s.isTradable(code(3))).isTrue();
        assertThat(s.isTradable(code(1))).isFalse();
        assertThat(s.isTradable(code(61))).isFalse();                               // 모르는 것을 '거래된다'고 하지 않는다
        assertThat(s.coverage(0)).isEqualTo(new ValueTradedValueService.Coverage(BASIS, 60));
        assertThat(s.coverage(3000)).isEqualTo(new ValueTradedValueService.Coverage(BASIS, 3));
    }

    /** 재현(12/28 08:30): 아침 알림의 일곱 종목 중 셋이 하루 5억 원도 거래되지 않는데 문구가 말하지 않았다(동방선기 2.0억). */
    @Test
    @DisplayName("재현: 텔레그램에 붙일 한 줄 — 거래가 적으면 금액, 적지 않으면 없음, 재지 못하면 확인하지 못했다고 말한다")
    void tradingNoteForMessages() {
        kisGives("099410", bars(2.03));
        kisGives("383220", bars(48.5));
        kisGives("123456", bars(0.33));
        when(kis.getDailyOhlcvRange(eq("461300"), any(), any())).thenThrow(new RuntimeException("시간 초과"));
        ValueTradedValueService s = service(LocalDateTime.of(2026, 12, 28, 8, 30, 0));

        assertThat(s.tradingNote("099410")).isEqualTo("거래 적음 — 하루 평균 2.03억 원(최근 20거래일)");
        assertThat(s.tradingNote("123456")).isEqualTo("거래 적음 — 하루 평균 3,300만 원(최근 20거래일)");
        assertThat(s.tradingNote("383220")).isNull();
        assertThat(s.tradingNote("461300")).isEqualTo("하루 거래대금을 확인하지 못했습니다");
        assertThat(s.tradingNote("999999")).isEqualTo("하루 거래대금을 확인하지 못했습니다");   // 빈 응답
        verify(kis, times(1)).getDailyOhlcvRange(eq("099410"), any(), eq(BASIS));
        verifyNoInteractions(history);                                                     // 순위 밖 종목이 성적 표에 섞이지 않는다
        verify(redis, never()).put(anyString(), anyString(), any(), any());
    }

    @Test
    @DisplayName("이미 잰 종목은 다시 부르지 않고, 하한이 꺼져 있으면 아무것도 묻지 않는다")
    void tradingNoteReusesTheMeasuredValue() {
        kisGives(code(1), bars(0.33));
        rankings(List.of(code(1)), List.of(), List.of());
        ValueTradedValueService s = service(NOW);
        s.measureTradedValueDaily();

        assertThat(s.tradingNote(code(1))).startsWith("거래 적음 — 하루 평균 3,300만 원");
        verify(kis, times(1)).getDailyOhlcvRange(eq(code(1)), any(), any());

        when(floor.floorOrNull()).thenReturn(null);
        assertThat(s.tradingNote(code(77))).isNull();
        verify(kis, never()).getDailyOhlcvRange(eq(code(77)), any(), any());
    }

    @Test
    @DisplayName("금액 — 1억 미만은 만 원, 10억 미만은 소수 둘째 자리까지")
    void amountText() {
        assertThat(ValueTradedValueService.amountText(new BigDecimal("0.0789"))).isEqualTo("789만 원");
        assertThat(ValueTradedValueService.amountText(new BigDecimal("2.0"))).isEqualTo("2억 원");
        assertThat(ValueTradedValueService.amountText(new BigDecimal("4.964"))).isEqualTo("4.96억 원");
        assertThat(ValueTradedValueService.amountText(new BigDecimal("12.34"))).isEqualTo("12.3억 원");
    }

    @Test
    @DisplayName("저녁에 수급을 받을 종목 — 보기마다 위에서 20종목과 '거래되는 종목만' 골랐을 때의 위에서 20종목")
    void supplyDisplayCodesCoverBothLists() {
        List<String> all = new ArrayList<>();
        for (int i = 1; i <= 100; i++) {
            all.add(code(i));
            kisGives(code(i), bars(i % 3 == 0 ? 15.4 : 0.33));
        }
        rankings(all, List.of(code(3), code(200)), List.of());
        ValueTradedValueService s = service(NOW);
        s.measureTradedValueDaily();

        List<String> codes = s.supplyDisplayCodes();

        assertThat(codes).doesNotHaveDuplicates().contains(code(1), code(20), code(200));
        assertThat(codes).contains(code(60)).doesNotContain(code(61), code(22));   // 60위 = 거래되는 20번째, 22위는 거래도 적고 20위 밖
    }

    @Test
    @DisplayName("같은 기준일을 이미 쟀으면 다시 부르지 않는다 — 부팅 따라잡기가 아침 회차를 되풀이하지 않는다")
    void measuresOncePerBasisDay() {
        rankings(List.of(code(1)), List.of(), List.of());
        kisGives(code(1), bars(7));
        ValueTradedValueService s = service(NOW);

        s.measureTradedValueDaily();
        s.measureTradedValueOnBoot();

        verify(kis, times(1)).getDailyOhlcvRange(anyString(), any(), any());
    }

    /** 재현(리뷰): 토요일에 다시 뜨면 금요일 봉(다음 거래일 08:00 까지 저녁 값)으로 재고 '다 쟀다'고 굳혀, 월요일 아침에도 다시 재지 않았다. */
    @Test
    @DisplayName("쉬는 날 다시 뜨면 봉 값이 굳은 마지막 거래일까지만 잰다 — 금요일은 월요일 아침에 잰다")
    void closedDayBootUsesTheLastFinalBar() {
        rankings(List.of(code(1)), List.of(), List.of());
        kisGives(code(1), bars(7));

        service(LocalDateTime.of(2026, 12, 19, 13, 57)).measureTradedValueOnBoot();     // 토
        verify(history).record(eq(LocalDate.of(2026, 12, 17)), any());
        service(LocalDateTime.of(2026, 12, 21, 8, 52, 40)).measureTradedValueDaily();     // 월
        verify(history).record(eq(LocalDate.of(2026, 12, 18)), any());
        service(LocalDateTime.of(2027, 1, 2, 12, 0)).measureTradedValueOnBoot();          // 연말연시 휴장 중(12/30 이 마지막 거래일)
        verify(history).record(eq(LocalDate.of(2026, 12, 29)), any());
    }

    @Test
    @DisplayName("장이 닫힌 날엔 돌지 않는다")
    void skipsClosedDays() {
        service(LocalDateTime.of(2026, 12, 31, 8, 52, 40)).measureTradedValueDaily();   // 연말 휴장

        verifyNoInteractions(kis, recommendation);
    }

    @Test
    @DisplayName("재시작하면 Redis 에 남긴 값을 되읽는다 — 저녁 배포 뒤에도 화면이 비지 않고 다시 재지도 않는다")
    void restoresFromRedisAfterRestart() {
        rankings(List.of(code(1), code(2)), List.of(), List.of());
        kisGives(code(1), bars(7));
        kisGives(code(2), bars(0.5));
        service(NOW).measureTradedValueDaily();
        ArgumentCaptor<Object> saved = ArgumentCaptor.forClass(Object.class);
        verify(redis).put(eq(ValueTradedValueService.CACHE), eq(ValueTradedValueService.CACHE_KEY), saved.capture(), any(Duration.class));

        when(redis.get(ValueTradedValueService.CACHE, ValueTradedValueService.CACHE_KEY, ValueTradedValueService.Snapshot.class))
                .thenReturn((ValueTradedValueService.Snapshot) saved.getValue());
        ValueTradedValueService restarted = service(NOW.plusHours(9));
        restarted.measureTradedValueOnBoot();

        assertThat(restarted.avgEok(code(1))).isEqualByComparingTo("7.00");
        assertThat(restarted.isTradable(code(2))).isFalse();
        verify(kis, times(2)).getDailyOhlcvRange(anyString(), any(), any());      // 아침에 잰 두 번뿐
    }

    @Test
    @DisplayName("Redis 에 적은 글을 그대로 되읽을 수 있다 — 기준일 · 종목별 값(모름 포함) · 순위 깊이")
    @SuppressWarnings("unchecked")
    void survivesTheRealRedisFormat() {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(template.opsForValue()).thenReturn(ops);
        RedisCacheService real = new RedisCacheService(template);
        Map<String, BigDecimal> values = new LinkedHashMap<>();
        values.put(code(1), new BigDecimal("12.345678"));
        values.put(code(2), null);
        ValueTradedValueService.Snapshot original = new ValueTradedValueService.Snapshot(BASIS, true, values, Map.of(0, 125, 3000, 22));

        real.put(ValueTradedValueService.CACHE, ValueTradedValueService.CACHE_KEY, original, Duration.ofDays(1));
        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(ops).set(anyString(), json.capture(), any(Duration.class));
        when(ops.get(anyString())).thenReturn(json.getValue());

        assertThat(real.get(ValueTradedValueService.CACHE, ValueTradedValueService.CACHE_KEY, ValueTradedValueService.Snapshot.class))
                .isEqualTo(original);
    }

    @Test
    @DisplayName("KIS 가 연속으로 실패하면 멈추고 직전 값을 그대로 둔다 — 장애 중에 끝까지 두드리지 않고, 화면의 값도 지우지 않는다")
    void keepsPreviousValuesWhenKisIsDown() {
        List<String> all = new ArrayList<>();
        for (int i = 1; i <= 40; i++) all.add(code(i));
        rankings(all, List.of(), List.of());
        when(kis.getDailyOhlcvRange(anyString(), any(), any())).thenReturn(List.of());
        Map<String, BigDecimal> yesterday = new LinkedHashMap<>();
        yesterday.put(code(1), new BigDecimal("12.34"));
        LocalDate before = calendar.minusTradingDays(BASIS, 1);
        when(redis.get(ValueTradedValueService.CACHE, ValueTradedValueService.CACHE_KEY, ValueTradedValueService.Snapshot.class))
                .thenReturn(new ValueTradedValueService.Snapshot(before, true, yesterday, Map.of(0, 1)));

        ValueTradedValueService s = service(NOW);
        s.measureTradedValueDaily();

        verify(kis, times(ValueTradedValueService.ABORT_AFTER_CONSECUTIVE_FAILURES)).getDailyOhlcvRange(anyString(), any(), any());
        assertThat(s.avgEok(code(1))).isEqualByComparingTo("12.34");
        assertThat(s.coverage(0).basisDate()).isEqualTo(before);                   // 기준일도 직전 그대로 — 새로 잰 것처럼 말하지 않는다
    }

    @Test
    @DisplayName("봉이 모자란 종목(신규 상장)은 모른다 — 0 으로 만들지 않는다")
    void tooFewBarsIsUnknown() {
        rankings(List.of(code(1)), List.of(), List.of());
        kisGives(code(1), bars(7).subList(0, 5));
        ValueTradedValueService s = service(NOW);
        s.measureTradedValueDaily();

        assertThat(s.avgEok(code(1))).isNull();
        assertThat(s.isTradable(code(1))).isFalse();
    }

    @Test
    @DisplayName("너무 오래된 값은 쓰지 않는다 — 두 주 넘게 못 재면 모른다")
    void oldSnapshotIsUnknown() {
        when(redis.get(ValueTradedValueService.CACHE, ValueTradedValueService.CACHE_KEY, ValueTradedValueService.Snapshot.class))
                .thenReturn(new ValueTradedValueService.Snapshot(BASIS.minusDays(30), true, Map.of(code(1), BigDecimal.TEN), Map.of(0, 1)));

        ValueTradedValueService s = service(NOW);

        assertThat(s.avgEok(code(1))).isNull();
        assertThat(s.coverage(0)).isNull();
    }

    @Test
    @DisplayName("하한이 꺼져 있으면 '거래되는 종목' 판정을 하지 않는다 — 전부 통과, 값은 표시용으로만 잰다")
    void floorOffPassesEverything() {
        when(floor.floorOrNull()).thenReturn(null);
        List<String> all = new ArrayList<>();
        for (int i = 1; i <= 100; i++) {
            all.add(code(i));
            kisGives(code(i), bars(0.1));
        }
        rankings(all, List.of(), List.of());
        ValueTradedValueService s = service(NOW);
        s.measureTradedValueDaily();

        verify(kis, times(ValueTradedValueService.WANTED_PER_VIEW)).getDailyOhlcvRange(anyString(), any(), any());
        assertThat(s.isTradable(code(1))).isTrue();
        assertThat(s.isTradable(code(99))).isTrue();
    }

    @Test
    @DisplayName("잰 값은 그 기준일로 기록한다(지난 성적용) — 기록하지 못해도 오늘 화면의 값은 그대로다")
    void recordsTheDayForPastPerformance() {
        kisGives(code(1), bars(7.5));
        rankings(List.of(code(1)), List.of(code(1)), List.of(code(1)));
        doThrow(new IllegalStateException("DB 끊김")).when(history).record(any(), any());
        ValueTradedValueService s = service(NOW);

        assertThat(s.measureIfNeeded("CRON")).isEqualTo(ValueTradedValueService.Outcome.MEASURED);

        verify(history).record(eq(BASIS), argThat(m -> m.keySet().equals(java.util.Set.of(code(1)))
                && m.get(code(1)).compareTo(new BigDecimal("7.5")) == 0));
        assertThat(s.avgEok(code(1))).isEqualByComparingTo("7.5");
    }

    @Test
    @DisplayName("재지 못한 날은 기록하지 않는다")
    void nothingRecordedWhenAborted() {
        List<String> all = new ArrayList<>();
        for (int i = 1; i <= 30; i++) all.add(code(i));       // 전부 빈 응답
        rankings(all, List.of(), List.of());
        assertThat(service(NOW).measureIfNeeded("CRON")).isEqualTo(ValueTradedValueService.Outcome.FAILED);
        verify(history, never()).record(any(), any());
    }
}
