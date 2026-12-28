package com.myplatform.backend.newcomer;

import com.myplatform.backend.aspect.ScheduledJobRuns;
import com.myplatform.backend.entity.EarningsDisclosure;
import com.myplatform.backend.preliminaryresult.PreliminaryResult;
import com.myplatform.backend.preliminaryresult.PreliminaryResultRepository;
import com.myplatform.backend.preliminaryresult.PreliminaryResultService;
import com.myplatform.backend.repository.EarningsDisclosureRepository;
import com.myplatform.backend.service.DartDisclosureMonitorService;
import com.myplatform.backend.service.MarketCalendarService;
import com.myplatform.backend.service.RecentQuarterResultService;
import com.myplatform.backend.service.RecentQuarterResultService.Quarter;
import com.myplatform.backend.service.RecentQuarterResultService.Quarters;
import com.myplatform.backend.service.RedisCacheService;
import com.myplatform.backend.service.TelegramNotificationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 목록(저평가·주도주…)에 있는 회사가 실적을 내면 한 통으로 알린다(2026-12-29). 실적 알림은 보유·관심 종목만이라, 지난 분기 주도주 상위 20곳 가운데 아홉이
 * 실적을 냈는데 알림이 온 것은 관심종목인 둘뿐이었다.
 */
class ListResultAlertServiceTest {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final LocalDate YEAR_END = LocalDate.of(2026, 12, 31);

    private final PreliminaryResultRepository results = mock(PreliminaryResultRepository.class);
    private final PreliminaryResultService preliminary = mock(PreliminaryResultService.class);
    private final RecentQuarterResultService quarters = mock(RecentQuarterResultService.class);
    private final EarningsDisclosureRepository disclosures = mock(EarningsDisclosureRepository.class);
    private final TelegramNotificationService telegram = mock(TelegramNotificationService.class);
    private final RedisCacheService redis = mock(RedisCacheService.class);
    private final Map<String, Object> remembered = new HashMap<>();
    private final List<PreliminaryResult> rows = new ArrayList<>();
    private final WatchedList value = list("💎 저평가 TOP 10", stock("001750", "한양증권"), stock("105560", "KB금융"));
    private final WatchedList leaders = list("👑 주도주 상위 20 (거래대금 순)", stock("105560", "KB금융"), stock("066570", "LG전자"));

    @BeforeEach
    void setUp() {
        when(telegram.deliverBriefing(anyString())).thenReturn(true);
        when(redis.get(anyString(), anyString(), any(Class.class))).thenAnswer(i -> remembered.get(i.getArgument(0) + ":" + i.getArgument(1)));
        doAnswer(i -> remembered.put(i.getArgument(0) + ":" + i.getArgument(1), i.getArgument(2)))
                .when(redis).put(anyString(), anyString(), any(), any(Duration.class));
        when(results.findByStockCodeInAndStatusAndPeriodEndGreaterThanEqual(any(), any(), any())).thenAnswer(i -> rows.stream()
                .filter(r -> i.<Collection<String>>getArgument(0).contains(r.getStockCode()) && r.getStatus().equals(i.getArgument(1))
                        && !r.getPeriodEnd().isBefore(i.getArgument(2))).toList());
    }

    private ListResultAlertService service(LocalDate today, WatchedList... lists) {
        return new ListResultAlertService(List.of(lists), results, preliminary, quarters, new MarketCalendarService(), disclosures, telegram, redis,
                Clock.fixed(today.atTime(16, 41).atZone(KST).toInstant(), KST));
    }

    private void run(LocalDate today, WatchedList... lists) {
        service(today, lists).sendNew();
    }

    private List<String> sent(int times) {
        ArgumentCaptor<String> m = ArgumentCaptor.forClass(String.class);
        verify(telegram, times(times)).deliverBriefing(m.capture());
        return m.getAllValues();
    }

    private static PreliminaryResult.PreliminaryResultBuilder result(String code, LocalDate announced, String no) {
        return PreliminaryResult.builder().stockCode(code).announcedOn(announced).status(PreliminaryResult.OK).periodEnd(YEAR_END)
                .rceptNo(announced.toString().replace("-", "") + no);
    }

    private static BigDecimal eok(String v) {
        return new BigDecimal(v);
    }

    @Test
    @DisplayName("목록 회사가 낸 실적을 목록별로 한 통에 — 두 목록에 있으면 앞 목록에 한 번, 목록에 없는 회사는 말하지 않는다")
    void tellsTheResultsOfListedCompanies() {
        LocalDate day = LocalDate.of(2027, 2, 4);
        rows.add(result("066570", day, "800001").revenue(eok("227615")).revenueYearAgo(eok("231000")).operatingProfit(eok("-1354"))
                .operatingProfitYearAgo(eok("7000")).build());
        rows.add(result("105560", day, "800002").operatingProfit(eok("12000")).operatingProfitYearAgo(eok("9800")).netIncome(eok("8290"))
                .netIncomeYearAgo(eok("6800")).build());
        rows.add(result("000001", day, "800003").operatingProfit(eok("5")).build());
        rows.add(result("001750", day, "800004").operatingProfit(eok("5")).status(PreliminaryResult.MISMATCH).build());

        run(day, value, leaders);

        String m = sent(1).get(0);
        assertThat(m).isEqualTo("""
                <b>📊 목록에 있는 회사가 실적을 냈습니다</b>
                회사가 먼저 낸 값이라 보고서에서 바뀔 수 있습니다 · 매수 신호가 아닙니다

                <b>💎 저평가 TOP 10</b>

                <b>KB금융</b> (105560) 10~12월 실적(잠정)
                영업이익 1.2조 · 1년 전 9,800억
                순이익 8,290억 · 1년 전 6,800억
                🔗 https://dart.fss.or.kr/dsaf001/main.do?rcpNo=20270204800002

                <b>👑 주도주 상위 20 (거래대금 순)</b>

                <b>LG전자</b> (066570) 10~12월 실적(잠정)
                매출 22.8조 · 1년 전 23.1조
                영업손실 1,354억 · 1년 전엔 이익 7,000억
                🔗 https://dart.fss.or.kr/dsaf001/main.do?rcpNo=20270204800001
                """);
        assertThat(remembered).containsOnlyKeys(DartDisclosureMonitorService.CACHE_SEEN + ":20270204800001",
                DartDisclosureMonitorService.CACHE_SEEN + ":20270204800002");
    }

    private static PreliminaryResult expected(LocalDate on) {
        return PreliminaryResult.builder().status(PreliminaryResult.NOTICE).periodEnd(YEAR_END).expectedOn(on).build();
    }

    @Test
    @DisplayName("모닝브리핑 한 줄: 오늘 실적을 내겠다고 예고한 목록 회사만, 목록 순서로 — 두 목록에 있어도 한 번")
    void whoAnnouncesToday() {
        LocalDate day = LocalDate.of(2027, 2, 4);
        when(preliminary.upcomingOf(any())).thenReturn(Map.of("066570", expected(day), "105560", expected(day), "001750", expected(day.plusDays(1))));

        assertThat(service(day, value, leaders).expectedResults()).isEqualTo("📅 <b>오늘 실적 발표 예정</b>(회사 예고): KB금융 · LG전자\n\n");
        verify(preliminary).upcomingOf(argThat(codes -> List.copyOf(codes).equals(List.of("001750", "105560", "066570"))));

        when(preliminary.upcomingOf(any())).thenReturn(Map.of());
        assertThat(service(day, value, leaders).expectedResults()).as("없는 날은 줄이 없다").isEmpty();
    }

    private static Quarter next(LocalDate noticed, LocalDate around) {
        return new Quarter(LocalDate.of(2026, 9, 30), null, null, null, null, null, noticed, around, around == null ? null : around.minusWeeks(52));
    }

    @Test
    @DisplayName("모닝브리핑: 그 주 첫 거래일엔 이번 주에 나올 회사를 날짜별로 — 예고가 없으면 '쯤', 오늘 예고한 회사는 위 줄에서 한 번만")
    void whoAnnouncesThisWeek() {
        LocalDate monday = LocalDate.of(2027, 1, 25);
        WatchedList list = list("👑 주도주 상위 20 (거래대금 순)", stock("000660", "SK하이닉스"), stock("005930", "삼성전자"), stock("009150", "삼성전기"),
                stock("005380", "현대차"), stock("032830", "S&L"), stock("066570", "LG전자"), stock("000001", "모름"));
        when(preliminary.upcomingOf(any())).thenReturn(Map.of("009150", expected(monday)));
        when(quarters.of(any())).thenReturn(new Quarters(true, Map.of("000660", next(null, monday.plusDays(2)), "005930", next(monday.plusDays(3), null),
                "009150", next(monday, null), "005380", next(null, monday.plusDays(3)), "032830", next(null, monday.plusDays(2)),
                "066570", next(monday.plusDays(7), null))));

        assertThat(service(monday, list).expectedResults()).isEqualTo("""
                📅 <b>오늘 실적 발표 예정</b>(회사 예고): 삼성전기

                📅 <b>이번 주 실적 발표</b>(목록 회사 · '쯤'은 1년 전으로 어림)
                1/27쯤 SK하이닉스 · S&amp;L
                1/28 삼성전자
                1/28쯤 현대차

                """);
        assertThat(service(monday.plusDays(1), list).expectedResults()).as("화요일엔 다시 말하지 않는다").isEmpty();
    }

    @Test
    @DisplayName("월요일이 휴장이면 그 주 첫 거래일에 말한다 — 설 연휴(2/8·2/9) 뒤 수요일. 이번 주 것이 없으면 줄이 없다")
    void theFirstTradingDayOfAHolidayWeek() {
        LocalDate wednesday = LocalDate.of(2027, 2, 10);
        when(quarters.of(any())).thenReturn(new Quarters(true, Map.of("105560", next(null, wednesday), "001750", next(null, wednesday.plusDays(2)))));

        assertThat(service(wednesday, value).expectedResults()).isEqualTo("""
                📅 <b>이번 주 실적 발표</b>(목록 회사 · '쯤'은 1년 전으로 어림)
                2/10쯤 KB금융
                2/12쯤 한양증권

                """);
        assertThat(service(wednesday.plusDays(1), value).expectedResults()).isEmpty();

        when(quarters.of(any())).thenReturn(new Quarters(true, Map.of("105560", next(null, wednesday.plusDays(5)))));
        assertThat(service(wednesday, value).expectedResults()).isEmpty();
    }

    @Test
    @DisplayName("이번 주 일정을 못 읽으면 그 단락만 빠지고 배치 화면에 실패로 남는다 — 오늘 줄은 나간다")
    void anUnreadableWeekIsAFailure() throws Exception {
        LocalDate monday = LocalDate.of(2027, 1, 25);
        when(preliminary.upcomingOf(any())).thenReturn(Map.of("105560", expected(monday)));
        when(quarters.of(any())).thenReturn(new Quarters(false, Map.of()));
        List<String> said = new ArrayList<>();

        String failure = ScheduledJobRuns.failureOf(() -> said.add(service(monday, value).expectedResults()));

        assertThat(said).containsExactly("📅 <b>오늘 실적 발표 예정</b>(회사 예고): KB금융\n\n");
        assertThat(failure).contains("이번 주 실적 일정");
    }

    @Test
    @DisplayName("한 번만 알린다 — 5분 공시 감시가 먼저 보낸 것(관심종목)도 다시 보내지 않는다")
    void onlyOnce() {
        LocalDate day = LocalDate.of(2027, 2, 4);
        rows.add(result("066570", day, "800001").operatingProfit(eok("100")).build());
        rows.add(result("105560", day, "800002").operatingProfit(eok("12000")).build());
        remembered.put(DartDisclosureMonitorService.CACHE_SEEN + ":20270204800002", "1");

        run(day, leaders);
        run(day.plusDays(1), leaders);

        assertThat(sent(1).get(0)).contains("LG전자").doesNotContain("KB금융");
    }

    @Test
    @DisplayName("오래된 발표는 새 소식이 아니다 — 처음 도는 날 읽는 지난 분기 공시 수백 건을 알리지 않는다. 연휴를 건넌 발표는 알린다")
    void oldAnnouncementsAreNotNews() {
        rows.add(result("066570", LocalDate.of(2026, 10, 28), "800001").periodEnd(LocalDate.of(2026, 9, 30)).operatingProfit(eok("100")).build());
        run(LocalDate.of(2026, 12, 29), leaders);
        verify(telegram, never()).deliverBriefing(anyString());

        rows.add(result("066570", LocalDate.of(2027, 2, 5), "800009").operatingProfit(eok("77")).build());
        run(LocalDate.of(2027, 2, 10), leaders);
        assertThat(sent(1).get(0)).contains("영업이익 77억");
    }

    @Test
    @DisplayName("텔레그램에 닿지 않았으면 기억하지 않는다 — 다음 회차가 다시 보낸다")
    void undeliveredIsSentAgain() {
        LocalDate day = LocalDate.of(2027, 2, 4);
        rows.add(result("066570", day, "800001").operatingProfit(eok("100")).build());
        when(telegram.deliverBriefing(anyString())).thenReturn(false, true);

        run(day, leaders);
        assertThat(remembered).isEmpty();
        run(day.plusDays(1), leaders);

        sent(2);
        assertThat(remembered).hasSize(1);
    }

    @Test
    @DisplayName("같은 분기를 다시 낸 공시 — 숫자가 그대로면 조용히 넘기고, 달라졌거나 순이익이 더해졌으면 다시 낸 것이라고 적는다")
    void restatedResults() {
        LocalDate first = LocalDate.of(2027, 1, 8);
        rows.add(result("066570", first, "800001").operatingProfit(eok("100")).build());
        run(first, leaders);

        rows.add(result("066570", LocalDate.of(2027, 1, 12), "800002").operatingProfit(eok("100.00")).build());
        run(LocalDate.of(2027, 1, 12), leaders);
        assertThat(sent(1).get(0)).doesNotContain("다시 낸");

        rows.add(result("066570", LocalDate.of(2027, 1, 28), "800003").operatingProfit(eok("100")).netIncome(eok("80")).build());
        run(LocalDate.of(2027, 1, 28), leaders);
        assertThat(sent(2).get(1)).contains("<b>LG전자</b> (066570) 10~12월 실적(잠정) — 다시 낸 숫자\n영업이익 100억\n순이익 80억");
    }

    @Test
    @DisplayName("첫 공시를 못 보낸 채 같은 숫자의 정정이 나와도 묻히지 않는다")
    void aSameNumberCorrectionDoesNotHideAnUnsentResult() {
        LocalDate day = LocalDate.of(2027, 2, 4);
        rows.add(result("066570", day, "800001").operatingProfit(eok("100")).build());
        rows.add(result("066570", day, "800002").operatingProfit(eok("100")).build());

        run(day, leaders);

        assertThat(sent(1).get(0)).contains("rcpNo=20270204800002");
    }

    @Test
    @DisplayName("한 해 실적 공시에서 만든 4분기는 그렇게 적는다")
    void saysWhenItIsDerivedFromTheYear() {
        LocalDate day = LocalDate.of(2027, 2, 4);
        rows.add(result("001750", day, "800001").operatingProfit(eok("100")).build());
        when(disclosures.findByRceptNo("20270204800001")).thenReturn(Optional.of(EarningsDisclosure.builder()
                .reportNm("매출액또는손익구조30%(대규모법인은15%)이상변동").build()));

        run(day, value);

        assertThat(sent(1).get(0)).contains("<b>한양증권</b> (001750) 10~12월 실적(한 해 실적에서 1~9월을 뺀 값)");
    }

    @Test
    @DisplayName("목록 하나를 읽지 못하면 나머지는 보내고, 배치 화면엔 실패로 남긴다")
    void oneBrokenListDoesNotStopTheOthers() throws Exception {
        LocalDate day = LocalDate.of(2027, 2, 4);
        rows.add(result("066570", day, "800001").operatingProfit(eok("100")).build());
        WatchedList broken = mock(WatchedList.class);
        when(broken.title()).thenReturn("💎 저평가 TOP 10");
        when(broken.stocks()).thenThrow(new IllegalStateException("저평가 목록을 계산하지 못했다"));

        String failure = ScheduledJobRuns.failureOf(() -> run(day, broken, leaders));

        assertThat(failure).contains("저평가 TOP 10");
        assertThat(sent(1).get(0)).contains("LG전자");
    }

    private static WatchedList list(String title, WatchedList.Stock... stocks) {
        return new WatchedList() {
            @Override
            public String key() {
                return title;
            }

            @Override
            public String title() {
                return title;
            }

            @Override
            public List<Stock> stocks() {
                return List.of(stocks);
            }
        };
    }

    private static WatchedList.Stock stock(String code, String name) {
        return new WatchedList.Stock(code, name, "1위");
    }
}
