package com.myplatform.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import static org.mockito.Mockito.clearInvocations;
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
    private final KoreaInvestmentService kis = mock(KoreaInvestmentService.class);

    private ValueDividendService service(LocalDateTime now) {
        Clock clock = Clock.fixed(now.atZone(KST).toInstant(), KST);
        MarketCalendarService calendar = new MarketCalendarService();
        ValueDividendService s = new ValueDividendService(naver, list, new DividendScheduleService(kis, calendar, clock), redis, calendar, clock);
        s.pauseMillis = 0;
        return s;
    }

    /** KIS 예탁원 배당일정 응답 — 칸 이름은 공식 샘플, 값은 지어낸 것이다. */
    private void kisSays(String code, String rowsJson) throws Exception {
        when(kis.getDividendSchedulePage(eq(code), any(), any())).thenReturn(new KoreaInvestmentService.KisPage(
                new ObjectMapper().readTree("{\"rt_cd\":\"0\",\"output1\":" + rowsJson + "}"), ""));
    }

    private static String row(String code, String recordDate, String cash) {
        return "{\"sht_cd\":\"" + code + "\",\"record_date\":\"" + recordDate + "\",\"per_sto_divi_amt\":\"" + cash + "\",\"divi_pay_dt\":\"\"}";
    }

    private void naverSays(String code, String yieldPct) {
        when(naver.fetch(code)).thenReturn(new NaverConsensusService.Snapshot(
                yieldPct == null ? null : new BigDecimal(yieldPct), null, null));
    }

    private void stored(LocalDate basis, Map<String, BigDecimal> yields) {
        when(redis.get(ValueDividendService.CACHE, ValueDividendService.CACHE_KEY, ValueDividendService.Snapshot.class))
                .thenReturn(new ValueDividendService.Snapshot(basis, yields, basis, Map.of()));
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

        ValueDividendService.Cards cards = s.of(List.of("003800", "225590", "005930"));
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
        ValueDividendService.Cards kept = s.of(List.of("000001"));
        assertThat(kept.basisDate()).isEqualTo(LocalDate.of(2026, 12, 23));
        assertThat(kept.yieldPct()).containsEntry("000001", new BigDecimal("4.00"));
        verify(redis, never()).put(anyString(), anyString(), any(), any());
    }

    @Test
    @DisplayName("앞으로의 배당은 '언제까지 사야 하나'까지 — 기준일이 지난 배당과 금액이 안 정해진 배당은 말하지 않는다(2026-12-29)")
    void cardsSayByWhenToBuy() throws Exception {
        when(list.supplyDisplayCodes()).thenReturn(List.of("003800", "000270", "225590"));
        kisSays("003800", "[" + row("003800", "20260630", "500") + "," + row("003800", "20270226", "1200") + "]");
        kisSays("000270", "[" + row("000270", "20261231", "0") + "]");
        kisSays("225590", "[]");
        ValueDividendService s = service(MORNING);

        s.collectDividendsDaily();

        var upcoming = s.of(List.of("003800", "000270", "225590")).upcoming();
        assertThat(upcoming).containsOnlyKeys("003800");
        assertThat(upcoming.get("003800").recordDate()).isEqualTo(LocalDate.of(2027, 2, 26));
        assertThat(upcoming.get("003800").buyBy()).isEqualTo(LocalDate.of(2027, 2, 24));
        assertThat(upcoming.get("003800").cashPerShare()).isEqualByComparingTo("1200");
        verify(kis).getDividendSchedulePage("003800", LocalDate.of(2026, 3, 3), LocalDate.of(2027, 3, 2));   // 지난 300일 ~ 앞으로 64일
    }

    @Test
    @DisplayName("배당 일정을 못 받아도 배당수익률은 보이고, 직전에 받은 일정을 잇는다 — 연속 다섯 번이면 그만 부른다")
    void scheduleFailsOnItsOwn() {
        when(redis.get(ValueDividendService.CACHE, ValueDividendService.CACHE_KEY, ValueDividendService.Snapshot.class))
                .thenReturn(new ValueDividendService.Snapshot(LocalDate.of(2026, 12, 23), Map.of(), LocalDate.of(2026, 12, 23), Map.of("000007",
                        List.of(new DividendSchedule.Event(LocalDate.of(2027, 2, 26), new BigDecimal("1200"), null)))));
        List<String> codes = List.of("000001", "000002", "000003", "000004", "000005", "000006", "000007");
        when(list.supplyDisplayCodes()).thenReturn(codes);
        codes.forEach(c -> naverSays(c, "3.00"));   // KIS 는 답이 없다(null)
        ValueDividendService s = service(MORNING);

        assertThat(s.collectIfNeeded("CRON")).isEqualTo(ValueDividendService.Outcome.MEASURED);

        ValueDividendService.Cards cards = s.of(codes);
        assertThat(cards.yieldPct()).hasSize(7);
        assertThat(cards.upcoming()).containsOnlyKeys("000007");
        verify(kis, times(5)).getDividendSchedulePage(anyString(), any(), any());
    }

    @Test
    @DisplayName("재현: 네이버가 막혀도 KIS 배당 일정은 받는다 — 두 출처는 따로 실패한다. 같은 날 다시 돌면 못 받은 쪽만 묻는다")
    void aNaverOutageDoesNotStopTheSchedule() throws Exception {
        List<String> codes = List.of("000001", "000002", "000003", "000004", "000005", "000006");
        when(list.supplyDisplayCodes()).thenReturn(codes);   // 네이버는 답이 없다(null)
        for (String code : codes) kisSays(code, "[]");
        kisSays("000006", "[" + row("000006", "20270226", "1200") + "]");
        ValueDividendService s = service(MORNING);

        assertThat(s.collectIfNeeded("CRON")).isEqualTo(ValueDividendService.Outcome.MEASURED);

        ValueDividendService.Cards cards = s.of(codes);
        assertThat(cards.upcoming()).containsOnlyKeys("000006");
        assertThat(cards.yieldPct()).isEmpty();
        assertThat(cards.basisDate()).as("배당수익률은 아직 한 번도 못 받았다").isNull();

        clearInvocations(naver, kis);
        codes.forEach(c -> naverSays(c, "3.00"));
        assertThat(s.collectIfNeeded("BOOT")).isEqualTo(ValueDividendService.Outcome.MEASURED);
        assertThat(s.of(codes).yieldPct()).hasSize(6);
        assertThat(s.of(codes).upcoming()).containsOnlyKeys("000006");
        verify(kis, never()).getDividendSchedulePage(anyString(), any(), any());
        assertThat(s.collectIfNeeded("BOOT")).isEqualTo(ValueDividendService.Outcome.ALREADY_DONE);
    }

    @Test
    @DisplayName("배당수익률과 일정은 따로 묵는다 — 두 주 넘게 못 받은 쪽만 사라진다")
    void eachHalfExpiresOnItsOwn() {
        Map<String, List<DividendSchedule.Event>> schedule = Map.of("003800",
                List.of(new DividendSchedule.Event(LocalDate.of(2027, 2, 26), new BigDecimal("1200"), null)));
        when(redis.get(ValueDividendService.CACHE, ValueDividendService.CACHE_KEY, ValueDividendService.Snapshot.class)).thenReturn(
                new ValueDividendService.Snapshot(LocalDate.of(2026, 12, 10), Map.of("003800", new BigDecimal("7.10")), BASIS, schedule),
                new ValueDividendService.Snapshot(BASIS, Map.of("003800", new BigDecimal("7.10")), LocalDate.of(2026, 12, 10), schedule));

        assertThat(service(MORNING).of(List.of("003800"))).satisfies(c -> {
            assertThat(c.basisDate()).isNull();
            assertThat(c.yieldPct()).isEmpty();
            assertThat(c.upcoming()).containsOnlyKeys("003800");
        });
        assertThat(service(MORNING).of(List.of("003800"))).satisfies(c -> {
            assertThat(c.basisDate()).isEqualTo(BASIS);
            assertThat(c.yieldPct()).containsOnlyKeys("003800");
            assertThat(c.upcoming()).isEmpty();
        });
    }

    @Test
    @DisplayName("일정 칸이 생기기 전에 적은 사본이면 일정만 채운다 — 같은 날 받은 배당수익률을 다시 부르지 않는다")
    void olderCopyIsCompletedWithTheScheduleOnly() throws Exception {
        when(redis.get(ValueDividendService.CACHE, ValueDividendService.CACHE_KEY, ValueDividendService.Snapshot.class))
                .thenReturn(new ObjectMapper().findAndRegisterModules().readValue(
                        "{\"basisDate\":\"2026-12-24\",\"yieldPct\":{\"003800\":7.33}}", ValueDividendService.Snapshot.class));
        when(list.supplyDisplayCodes()).thenReturn(List.of("003800"));
        kisSays("003800", "[" + row("003800", "20270226", "1200") + "]");
        ValueDividendService s = service(MORNING);
        assertThat(s.of(List.of("003800")).upcoming()).as("아직 받지 않았다").isEmpty();

        s.collectDividendsOnBoot();
        s.collectDividendsOnBoot();   // 두 번째는 아무것도 부르지 않는다

        assertThat(s.of(List.of("003800")).upcoming()).containsOnlyKeys("003800");
        assertThat(s.of(List.of("003800")).yieldPct().get("003800")).isEqualByComparingTo("7.33");
        verify(naver, never()).fetch(anyString());
        verify(kis, times(1)).getDividendSchedulePage(anyString(), any(), any());
    }

    @Test
    @DisplayName("요청 URL 은 공식 샘플의 6개 그대로 — 빈칸 두 개(CTS·HIGH_GB)도 보낸다")
    void urlHasTheSixOfficialParams() {
        String url = KoreaInvestmentService.buildDividendScheduleUrl("https://openapi.koreainvestment.com:9443", "003800",
                LocalDate.of(2026, 3, 3), LocalDate.of(2027, 3, 2));

        assertThat(url).startsWith("https://openapi.koreainvestment.com:9443/uapi/domestic-stock/v1/ksdinfo/dividend?");
        assertThat(url.substring(url.indexOf('?') + 1).split("&")).containsExactlyInAnyOrder(
                "CTS=", "GB1=0", "F_DT=20260303", "T_DT=20270302", "SHT_CD=003800", "HIGH_GB=");
        assertThat(KoreaInvestmentService.TR_KSD_DIVIDEND).isEqualTo("HHKDB669102C0");
    }

    @Test
    @DisplayName("한 종목 일정은 하루 한 번만 부른다 — 못 받은 것은 기억하지 않고, KIS 가 오류를 주면 '배당 없음'이 아니라 모름이다")
    void scheduleIsAskedOncePerDay() throws Exception {
        Clock clock = Clock.fixed(MORNING.atZone(KST).toInstant(), KST);
        DividendScheduleService schedule = new DividendScheduleService(kis, new MarketCalendarService(), clock);
        when(kis.getDividendSchedulePage(eq("003800"), any(), any())).thenReturn(new KoreaInvestmentService.KisPage(
                new ObjectMapper().readTree("{\"rt_cd\":\"1\",\"msg1\":\"초당 거래건수를 초과\"}"), ""));
        assertThat(schedule.fetch("003800")).isNull();
        assertThat(schedule.next(schedule.fetch("003800"))).isNull();

        clearInvocations(kis);
        kisSays("003800", "[" + row("003800", "20270226", "1200") + "]");
        assertThat(schedule.fetch("003800")).hasSize(1);
        assertThat(schedule.fetch("003800")).hasSize(1);
        assertThat(schedule.fetch("KR7003800000")).as("종목코드가 아니면 부르지 않는다").isNull();
        verify(kis, times(1)).getDividendSchedulePage(anyString(), any(), any());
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
        ValueDividendService.Snapshot original = new ValueDividendService.Snapshot(BASIS, Map.of("003800", new BigDecimal("7.33")), BASIS,
                Map.of("003800", List.of(new DividendSchedule.Event(LocalDate.of(2027, 2, 26), new BigDecimal("1200"), null))));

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

        assertThat(((ValueDividendService.Cards) body.get("dividend")).yieldPct()).containsOnlyKeys("003800");
        assertThat(((List<?>) body.get("data"))).extracting("stockCode").containsExactly("225590", "003800");
    }
}
