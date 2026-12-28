package com.myplatform.backend.service;

import com.myplatform.backend.controller.RecommendationController;
import com.myplatform.backend.dartfinancial.DartCompany;
import com.myplatform.backend.dartfinancial.DartCompanyRepository;
import com.myplatform.backend.entity.StockQuarterlyFinancial;
import com.myplatform.backend.preliminaryresult.PreliminaryResult;
import com.myplatform.backend.preliminaryresult.PreliminaryResultService;
import com.myplatform.backend.repository.StockQuarterlyFinancialRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 저평가·주도주 카드의 최근 분기 이익(2026-12-28) — PER 은 지난 네 분기 이익이라 방금 적자로 돌아선 회사도 싸 보인다. 표시 전용. */
class RecentQuarterResultServiceTest {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final LocalDate SEP = LocalDate.of(2026, 9, 30);

    private final StockQuarterlyFinancialRepository repository = mock(StockQuarterlyFinancialRepository.class);
    private final DartCompanyRepository companies = mock(DartCompanyRepository.class);
    private final PreliminaryResultService preliminary = mock(PreliminaryResultService.class);

    private RecentQuarterResultService service(LocalDate today) {
        return new RecentQuarterResultService(repository, companies, preliminary, new MarketCalendarService(), Clock.fixed(today.atTime(12, 0).atZone(KST).toInstant(), KST));
    }

    private RecentQuarterResultService service() {
        return service(LocalDate.of(2026, 12, 28));
    }

    /** DART 로 채운 개별 분기 행. */
    private static StockQuarterlyFinancial row(String code, LocalDate end, String operating, String net) {
        return StockQuarterlyFinancial.builder().stockCode(code).periodEnd(end)
                .fiscalPeriod(String.format("%04d%02d", end.getYear(), end.getMonthValue())).source("DART_FNLTT")
                .revenue(new BigDecimal("1000")).operatingProfit(operating == null ? null : new BigDecimal(operating))
                .netIncome(net == null ? null : new BigDecimal(net)).build();
    }

    private void stored(StockQuarterlyFinancial... rows) {
        when(repository.findByStockCodeInAndPeriodEndGreaterThanEqual(anyCollection(), any())).thenReturn(List.of(rows));
    }

    private void fiscalMonth(String code, String month) {
        when(companies.findAllById(any())).thenReturn(List.of(DartCompany.builder().stockCode(code).fiscalMonth(month).build()));
    }

    @Test
    @DisplayName("재현: 금호석유화학 7~9월 영업손실 208억 — 1년 전 같은 분기(844억 이익)와 나란히 준다. 표에 없는 종목은 0 이 아니라 없다")
    void latestQuarterBesideTheYearAgoQuarter() {
        stored(row("011780", LocalDate.of(2025, 9, 30), "844.34", "1069.26"), row("011780", LocalDate.of(2025, 12, 31), "600", "500"),
                row("011780", LocalDate.of(2026, 6, 30), "500", "400"), row("011780", SEP, "-208.28", "-220"));

        RecentQuarterResultService.Quarters q = service().of(List.of("011780", "005930"));

        assertThat(q.available()).isTrue();
        assertThat(q.byCode()).containsOnlyKeys("011780");
        RecentQuarterResultService.Quarter own = q.byCode().get("011780");
        assertThat(own.periodEnd()).isEqualTo(SEP);
        assertThat(own.operatingProfitEok()).isEqualByComparingTo("-208.28");
        assertThat(own.yearAgoOperatingProfitEok()).isEqualByComparingTo("844.34");
        assertThat(own.netIncomeEok()).isEqualByComparingTo("-220");
        assertThat(own.yearAgoNetIncomeEok()).isEqualByComparingTo("1069.26");
        verify(repository).findByStockCodeInAndPeriodEndGreaterThanEqual(eq(List.of("011780", "005930")), eq(LocalDate.of(2024, 12, 28)));
    }

    @Test
    @DisplayName("1년 전 분기를 모르면 null 이다 — 다른 분기로 메우지 않는다")
    void unknownYearAgoStaysUnknown() {
        stored(row("0011A0", LocalDate.of(2026, 6, 30), "10", "8"), row("0011A0", SEP, "12", null));

        RecentQuarterResultService.Quarter own = service().of(List.of("0011A0")).byCode().get("0011A0");

        assertThat(own.operatingProfitEok()).isEqualByComparingTo("12");
        assertThat(own.yearAgoOperatingProfitEok()).isNull();
        assertThat(own.netIncomeEok()).isNull();
        assertThat(own.yearAgoNetIncomeEok()).isNull();
    }

    /** 운영 12/28: 펄어비스 3분기 206.65억. 작년에 낸 3분기는 106.19억이지만 올해 보고서의 비교 칸은 227.13억이다(작년 숫자를 다시 적었다). */
    @Test
    @DisplayName("재현: 회사가 작년 분기를 다시 적어 냈으면 그 값과 견준다 — '두 배로 늘었다'가 아니라 줄었다. 비교 칸이 없는 항목은 작년에 낸 값")
    void restatedYearAgoQuarterWins() {
        StockQuarterlyFinancial latest = row("263750", SEP, "206.65", "108.07");
        latest.setYearAgoOperatingProfit(new BigDecimal("227.13"));
        stored(row("263750", LocalDate.of(2025, 9, 30), "106.19", "289.95"), latest);

        RecentQuarterResultService.Quarter own = service().of(List.of("263750")).byCode().get("263750");

        assertThat(own.yearAgoOperatingProfitEok()).isEqualByComparingTo("227.13");
        assertThat(own.yearAgoNetIncomeEok()).isEqualByComparingTo("289.95");
    }

    /** 카프로(006380)는 작년 보고서에 영업손실 48.42억을 양수로 적었고, 올해 비교 칸은 −48.42억이다. 비교 칸이 거꾸로인 회사도 있다. */
    @Test
    @DisplayName("크기는 같고 부호만 반대면 어느 쪽이 맞는지 모른다 — 이익으로도 손실로도 말하지 않는다. 다른 항목은 그대로")
    void flippedSignIsUnknown() {
        StockQuarterlyFinancial latest = row("006380", SEP, "0.05", "1");
        latest.setYearAgoOperatingProfit(new BigDecimal("-48.42"));
        stored(row("006380", LocalDate.of(2025, 9, 30), "48.42", "2"), latest);

        RecentQuarterResultService.Quarter own = service().of(List.of("006380")).byCode().get("006380");
        assertThat(own.yearAgoOperatingProfitEok()).isNull();
        assertThat(own.yearAgoNetIncomeEok()).isEqualByComparingTo("2");
    }

    @Test
    @DisplayName("작년 분기 행이 없는 새 상장 종목도 비교 칸이 있으면 견준다")
    void newlyListedStockUsesTheComparativeColumn() {
        StockQuarterlyFinancial latest = row("0011A0", SEP, "12", "9");
        latest.setYearAgoOperatingProfit(new BigDecimal("7"));
        latest.setYearAgoNetIncome(new BigDecimal("5"));
        stored(row("0011A0", LocalDate.of(2026, 6, 30), "10", "8"), latest);

        RecentQuarterResultService.Quarter own = service().of(List.of("0011A0")).byCode().get("0011A0");
        assertThat(own.yearAgoOperatingProfitEok()).isEqualByComparingTo("7");
        assertThat(own.yearAgoNetIncomeEok()).isEqualByComparingTo("5");
    }

    @Test
    @DisplayName("다음 분기 보고서 기한이 지났는데도 그대로인 분기는 '최근 실적'이라 하지 않는다 — 실적 판정과 같은 규칙")
    void outdatedQuarterIsNotSaid() {
        stored(row("000001", LocalDate.of(2025, 6, 30), "5", "5"), row("000001", LocalDate.of(2026, 6, 30), "10", "8"));
        fiscalMonth("000001", "12");

        assertThat(service(LocalDate.of(2026, 12, 14)).of(List.of("000001")).byCode()).containsOnlyKeys("000001");
        assertThat(service(LocalDate.of(2026, 12, 15)).of(List.of("000001")).byCode()).isEmpty();
    }

    @Test
    @DisplayName("못 읽으면 조회 실패(available=false) · 종목이 없으면 부르지 않는다")
    void failureIsNotEmpty() {
        assertThat(service().of(List.of()).available()).isTrue();
        verifyNoInteractions(repository);

        when(repository.findByStockCodeInAndPeriodEndGreaterThanEqual(anyCollection(), any())).thenThrow(new IllegalStateException("db"));
        RecentQuarterResultService.Quarters q = service().of(List.of("011780"));
        assertThat(q.available()).isFalse();
        assertThat(q.byCode()).isEmpty();
    }

    @Test
    @DisplayName("저평가 목록 응답에 그 목록 종목들의 최근 분기를 싣는다 — 점수·순서는 그대로")
    void valueListResponseCarriesTheQuarter() {
        stored(row("011780", LocalDate.of(2025, 9, 30), "844.34", "1069.26"), row("011780", SEP, "-208.28", "-220"));
        RecommendationService recommendations = mock(RecommendationService.class);
        when(recommendations.getValueTop10View(10000, false)).thenReturn(new RecommendationService.Top5Response(
                List.of(RecommendationService.RecommendationDto.builder().stockCode("011780").build()), "10:00 기준", true, Map.of()));

        Map<?, ?> body = (Map<?, ?>) new RecommendationController(recommendations, mock(JudgmentBoardService.class),
                mock(ValueListPerformanceService.class), mock(RecentNetBuyService.class), mock(ValueDividendService.class), service())
                .getValueTop10(10000, false).getBody();

        assertThat(((RecentQuarterResultService.Quarters) body.get("quarter")).byCode()).containsOnlyKeys("011780");
    }

    @Test
    @DisplayName("오늘 매수후보 응답에도 싣는다 — 며칠 갖고 있을 종목이면 다음 실적이 언제인지가 더 중요하다")
    void buyCandidatesResponseCarriesTheQuarter() {
        stored(row("005930", LocalDate.of(2025, 9, 30), "90", "80"), row("005930", SEP, "130", "100"));
        RecommendationService recommendations = mock(RecommendationService.class);
        when(recommendations.getTop5()).thenReturn(new RecommendationService.Top5Response(
                List.of(RecommendationService.RecommendationDto.builder().stockCode("005930").build()), "11:30 기준", true, Map.of()));

        Map<?, ?> body = (Map<?, ?>) new RecommendationController(recommendations, mock(JudgmentBoardService.class),
                mock(ValueListPerformanceService.class), mock(RecentNetBuyService.class), mock(ValueDividendService.class), service()).getTop5().getBody();

        assertThat(((RecentQuarterResultService.Quarters) body.get("quarter")).byCode()).containsOnlyKeys("005930");
    }

    private void announced(LocalDate end, String operating, String yearAgo) {
        when(preliminary.latestOf(anyCollection(), any())).thenReturn(Map.of("005930", PreliminaryResult.builder().stockCode("005930")
                .periodEnd(end).announcedOn(LocalDate.of(2027, 1, 8)).operatingProfit(new BigDecimal(operating))
                .operatingProfitYearAgo(new BigDecimal(yearAgo)).build()));
    }

    @Test
    @DisplayName("4분기 보고서는 3월 말에야 나온다 — 회사가 먼저 낸 잠정실적이 있으면 그것을 '잠정'으로, 비교는 공시가 적은 작년 값으로")
    void preliminaryResultOfANewerQuarter() {
        stored(row("005930", LocalDate.of(2025, 12, 31), "90", "80"), row("005930", SEP, "130", "100"));
        announced(LocalDate.of(2026, 12, 31), "200", "100");

        RecentQuarterResultService.Quarter own = service(LocalDate.of(2027, 1, 11)).of(List.of("005930")).byCode().get("005930");

        assertThat(own.periodEnd()).isEqualTo(LocalDate.of(2026, 12, 31));
        assertThat(own.operatingProfitEok()).isEqualByComparingTo("200");
        assertThat(own.yearAgoOperatingProfitEok()).isEqualByComparingTo("100");
        assertThat(own.netIncomeEok()).as("아직 내지 않은 순이익은 모른다").isNull();
        assertThat(own.preliminaryOn()).isEqualTo(LocalDate.of(2027, 1, 8));
    }

    @Test
    @DisplayName("같은 분기의 정기보고서가 들어오면 보고서 값이다 — 지난 분기의 잠정실적으로 되돌아가지 않는다")
    void reportWinsOverItsOwnPreliminaryResult() {
        stored(row("005930", LocalDate.of(2025, 9, 30), "90", "80"), row("005930", SEP, "130", "100"));
        announced(SEP, "128", "91");
        RecentQuarterResultService.Quarter own = service().of(List.of("005930")).byCode().get("005930");
        assertThat(own.operatingProfitEok()).isEqualByComparingTo("130");
        assertThat(own.preliminaryOn()).isNull();

        announced(LocalDate.of(2026, 6, 30), "77", "66");
        assertThat(service().of(List.of("005930")).byCode().get("005930").operatingProfitEok()).isEqualByComparingTo("130");
    }

    @Test
    @DisplayName("잠정실적도 묵으면 말하지 않는다 — 보고서가 끝내 들어오지 않은 회사")
    void outdatedPreliminaryResultIsNotShown() {
        stored(row("005930", LocalDate.of(2025, 9, 30), "90", "80"), row("005930", SEP, "130", "100"));
        announced(LocalDate.of(2026, 12, 31), "200", "100");
        assertThat(service(LocalDate.of(2027, 9, 1)).of(List.of("005930")).byCode()).isEmpty();
    }

    @Test
    @DisplayName("회사가 다음 실적을 언제 내겠다고 예고했으면 그 날짜를 같이 준다 — 그 분기 숫자가 이미 나왔으면 말하지 않는다")
    void carriesTheDateOfTheNextResult() {
        stored(row("005930", LocalDate.of(2025, 9, 30), "90", "80"), row("005930", SEP, "130", "100"));
        when(preliminary.upcomingOf(anyCollection())).thenReturn(Map.of("005930", PreliminaryResult.builder().stockCode("005930")
                .status(PreliminaryResult.NOTICE).periodEnd(LocalDate.of(2026, 12, 31)).expectedOn(LocalDate.of(2027, 1, 22)).build()));
        LocalDate day = LocalDate.of(2027, 1, 11);

        assertThat(service(day).of(List.of("005930")).byCode().get("005930").nextResultOn()).isEqualTo(LocalDate.of(2027, 1, 22));
        assertThat(service(day).historyOf("005930").latest().nextResultOn()).isEqualTo(LocalDate.of(2027, 1, 22));

        announced(LocalDate.of(2026, 12, 31), "200", "100");
        RecentQuarterResultService.Quarter own = service(day).of(List.of("005930")).byCode().get("005930");
        assertThat(own.preliminaryOn()).isEqualTo(LocalDate.of(2027, 1, 8));
        assertThat(own.nextResultOn()).as("예고한 그 분기를 앞당겨 냈다").isNull();
    }

    @Test
    @DisplayName("재현: 삼성전자·SK하이닉스·현대차는 예고 공시를 내지 않아 다음 실적이 언제인지 화면이 말하지 못했다 — 1년 전 같은 분기가 나온 날을 같이 준다")
    void saysWhenTheSameQuarterCameOutAYearAgo() {
        stored(row("005930", LocalDate.of(2025, 9, 30), "90", "80"), row("005930", SEP, "130", "100"));
        LocalDate samsung = LocalDate.of(2026, 1, 8);
        when(preliminary.firstAnnouncedOf(anyCollection(), any(), any())).thenReturn(Map.of("005930",
                Map.of(YearMonth.of(2025, 12), samsung, YearMonth.of(2026, 3), LocalDate.of(2026, 4, 7))));

        RecentQuarterResultService.Quarter own = service().of(List.of("005930")).byCode().get("005930");
        assertThat(own.nextResultYearAgoOn()).isEqualTo(samsung);
        assertThat(own.nextResultAround()).as("목요일에 냈으니 올해도 그 주 목요일").isEqualTo(LocalDate.of(2027, 1, 7));
        assertThat(own.nextResultOn()).as("회사가 말한 날짜가 아니다").isNull();
        assertThat(service().historyOf("005930").latest().nextResultYearAgoOn()).isEqualTo(samsung);
        verify(preliminary, times(2)).firstAnnouncedOf(List.of("005930"), LocalDate.of(2025, 7, 28), LocalDate.of(2026, 12, 28));

        assertThat(service(LocalDate.of(2027, 1, 7)).of(List.of("005930")).byCode().get("005930").nextResultYearAgoOn()).isEqualTo(samsung);
        assertThat(service(LocalDate.of(2027, 1, 8)).of(List.of("005930")).byCode().get("005930")).satisfies(q -> {
            assertThat(q.nextResultAround()).as("어림한 날이 지났다 — '1/7쯤'이라 할 수 없다").isNull();
            assertThat(q.nextResultYearAgoOn()).isNull();
        });

        // 그 분기를 냈으면 그다음 분기의 1년 전을 말한다
        announced(LocalDate.of(2026, 12, 31), "200", "100");
        assertThat(service(LocalDate.of(2027, 1, 11)).of(List.of("005930")).byCode().get("005930").nextResultYearAgoOn()).isEqualTo(LocalDate.of(2026, 4, 7));
    }

    @Test
    @DisplayName("회사가 날짜를 예고했으면 1년 전 날짜는 주지 않는다 — 어림보다 회사 말이 먼저다")
    void theCompanysOwnDateWins() {
        stored(row("005930", LocalDate.of(2025, 9, 30), "90", "80"), row("005930", SEP, "130", "100"));
        when(preliminary.firstAnnouncedOf(anyCollection(), any(), any())).thenReturn(Map.of("005930", Map.of(YearMonth.of(2025, 12), LocalDate.of(2026, 1, 29))));
        when(preliminary.upcomingOf(anyCollection())).thenReturn(Map.of("005930", PreliminaryResult.builder().stockCode("005930")
                .status(PreliminaryResult.NOTICE).periodEnd(LocalDate.of(2026, 12, 31)).expectedOn(LocalDate.of(2027, 1, 22)).build()));

        RecentQuarterResultService.Quarter own = service(LocalDate.of(2027, 1, 11)).of(List.of("005930")).byCode().get("005930");
        assertThat(own.nextResultOn()).isEqualTo(LocalDate.of(2027, 1, 22));
        assertThat(own.nextResultAround()).isNull();
        assertThat(own.nextResultYearAgoOn()).isNull();
    }

    @Test
    @DisplayName("재현: 실적이 이미 나왔으면(작년을 다시 적어 우리가 숫자를 못 쓰거나 별도 기준이어도) '2/11쯤'이라 하지 않는다 — 회사가 따로 말한 날짜는 그대로")
    void noEstimateOnceTheResultIsOut() {
        stored(row("005930", LocalDate.of(2025, 9, 30), "90", "80"), row("005930", SEP, "130", "100"));
        when(preliminary.firstAnnouncedOf(anyCollection(), any(), any())).thenReturn(Map.of("005930",
                Map.of(YearMonth.of(2025, 12), LocalDate.of(2026, 2, 12), YearMonth.of(2026, 12), LocalDate.of(2027, 2, 4))));
        LocalDate day = LocalDate.of(2027, 2, 5);

        assertThat(service(day).of(List.of("005930")).byCode().get("005930")).satisfies(q -> {
            assertThat(q.periodEnd()).isEqualTo(SEP);
            assertThat(q.nextResultAround()).isNull();
            assertThat(q.nextResultYearAgoOn()).isNull();
        });
        assertThat(service(day).historyOf("005930").latest().nextResultAround()).isNull();

        when(preliminary.upcomingOf(anyCollection())).thenReturn(Map.of("005930", PreliminaryResult.builder().stockCode("005930")
                .status(PreliminaryResult.NOTICE).periodEnd(LocalDate.of(2026, 12, 31)).expectedOn(LocalDate.of(2027, 2, 18)).build()));
        assertThat(service(day).of(List.of("005930")).byCode().get("005930").nextResultOn()).as("별도를 먼저 내고 연결은 2/18 에 낸다고 했다")
                .isEqualTo(LocalDate.of(2027, 2, 18));
    }

    @Test
    @DisplayName("재현: 52주 뒤가 휴장일이면 다음 거래일 — SK 는 1년 전 2/10 에 냈고 2027-02-09 는 설 대체공휴일이다. 그대로 두면 어느 주의 일정에도 안 든다")
    void aClosedDayMovesToTheNextTradingDay() {
        stored(row("034730", LocalDate.of(2025, 9, 30), "90", "80"), row("034730", SEP, "130", "100"));
        when(preliminary.firstAnnouncedOf(anyCollection(), any(), any())).thenReturn(Map.of("034730",
                Map.of(YearMonth.of(2025, 12), LocalDate.of(2026, 2, 10))));

        for (LocalDate day : List.of(LocalDate.of(2027, 2, 1), LocalDate.of(2027, 2, 10))) {
            assertThat(service(day).of(List.of("034730")).byCode().get("034730").nextResultAround()).as("%s", day).isEqualTo(LocalDate.of(2027, 2, 10));
        }
        assertThat(service(LocalDate.of(2027, 2, 11)).of(List.of("034730")).byCode().get("034730").nextResultAround()).isNull();
    }

    // ===== 종목 상세의 분기 실적 표(최근 다섯 분기) =====

    private static List<LocalDate> ends(RecentQuarterResultService.History h) {
        return h.rows().stream().map(RecentQuarterResultService.QuarterRow::periodEnd).toList();
    }

    @Test
    @DisplayName("상세 표 — 최근 다섯 분기를 새 것부터. 맨 위와 맨 아래가 같은 계절이고, 머리 줄은 목록 카드와 같은 값이다")
    void fiveQuartersNewestFirst() {
        stored(row("011780", LocalDate.of(2025, 6, 30), "300", "200"), row("011780", LocalDate.of(2025, 9, 30), "844.34", "1069.26"),
                row("011780", LocalDate.of(2025, 12, 31), "600", "500"), row("011780", LocalDate.of(2026, 3, 31), "550", "450"),
                row("011780", LocalDate.of(2026, 6, 30), "500", "400"), row("011780", SEP, "-208.28", "-220"));

        RecentQuarterResultService.History h = service().historyOf("011780");

        assertThat(h.available()).isTrue();
        assertThat(ends(h)).containsExactly(SEP, LocalDate.of(2026, 6, 30), LocalDate.of(2026, 3, 31), LocalDate.of(2025, 12, 31), LocalDate.of(2025, 9, 30));
        assertThat(h.rows().get(0).operatingProfitEok()).isEqualByComparingTo("-208.28");
        assertThat(h.rows().get(0).revenueEok()).isEqualByComparingTo("1000");
        assertThat(h.rows().get(4).netIncomeEok()).isEqualByComparingTo("1069.26");
        assertThat(h.latest()).isEqualTo(service().of(List.of("011780")).byCode().get("011780"));
    }

    @Test
    @DisplayName("작년 같은 분기 칸은 머리 줄이 견준 값이다 — 회사가 다시 적은 227억 옆에 옛 106억을 두면 '줄었다'는 말과 표가 어긋난다")
    void yearAgoRowIsTheValueTheHeadlineCompares() {
        StockQuarterlyFinancial latest = row("263750", SEP, "206.65", "108.07");
        latest.setYearAgoOperatingProfit(new BigDecimal("227.13"));
        stored(row("263750", LocalDate.of(2025, 9, 30), "106.19", "300"), row("263750", LocalDate.of(2026, 6, 30), "500", "400"), latest);

        RecentQuarterResultService.History h = service().historyOf("263750");

        RecentQuarterResultService.QuarterRow yearAgo = h.rows().get(4);
        assertThat(yearAgo.periodEnd()).isEqualTo(LocalDate.of(2025, 9, 30));
        assertThat(yearAgo.operatingProfitEok()).isEqualByComparingTo("227.13");
        assertThat(yearAgo.netIncomeEok()).isEqualByComparingTo("300");
        assertThat(yearAgo.revenueEok()).as("영업이익을 다시 적었으면 매출도 바뀌었을 텐데 그 값은 모른다 — 옛 매출을 새 이익 옆에 두지 않는다").isNull();
    }

    @Test
    @DisplayName("영업이익이 그대로면(순이익만 고쳤거나 반올림 차) 작년 매출은 작년에 낸 값이다")
    void yearAgoRevenueStaysWhenTheOperatingProfitDid() {
        StockQuarterlyFinancial latest = row("263750", SEP, "206.65", "108.07");
        latest.setYearAgoOperatingProfit(new BigDecimal("107.00"));
        latest.setYearAgoNetIncome(new BigDecimal("150"));
        stored(row("263750", LocalDate.of(2025, 9, 30), "106.19", "300"), row("263750", LocalDate.of(2026, 6, 30), "500", "400"), latest);
        assertThat(service().historyOf("263750").rows().get(4)).satisfies(r -> {
            assertThat(r.revenueEok()).isEqualByComparingTo("1000");
            assertThat(r.netIncomeEok()).isEqualByComparingTo("150");
        });

        latest.setYearAgoOperatingProfit(new BigDecimal("0.00"));
        stored(row("263750", LocalDate.of(2025, 9, 30), "0", "300"), latest);
        assertThat(service().historyOf("263750").rows().get(4).revenueEok()).as("둘 다 0").isEqualByComparingTo("1000");
    }

    @Test
    @DisplayName("가운데 빠진 분기는 '모름' 줄로 남긴다 — 건너뛰면 이어진 분기로 읽힌다. 그 앞이 아예 없으면(새 상장) 줄을 만들지 않는다")
    void missingQuarterStaysAsUnknown() {
        stored(row("0011A0", LocalDate.of(2026, 3, 31), "10", "8"), row("0011A0", SEP, "12", "9"));

        RecentQuarterResultService.History h = service().historyOf("0011A0");

        assertThat(ends(h)).containsExactly(SEP, LocalDate.of(2026, 6, 30), LocalDate.of(2026, 3, 31));
        assertThat(h.rows().get(1).operatingProfitEok()).isNull();
        assertThat(h.rows().get(1).revenueEok()).isNull();
        assertThat(h.rows().get(1).netIncomeEok()).isNull();
    }

    @Test
    @DisplayName("회사가 먼저 낸 잠정실적은 맨 위 줄 — 발표일을 같이 주고, 작년 칸은 그 공시가 적은 값(없으면 보고서 값)")
    void preliminaryResultIsTheTopRow() {
        stored(row("005930", LocalDate.of(2025, 9, 30), "70", "60"), row("005930", LocalDate.of(2025, 12, 31), "90", "80"), row("005930", SEP, "130", "100"));
        announced(LocalDate.of(2026, 12, 31), "200", "95");

        RecentQuarterResultService.History h = service(LocalDate.of(2027, 1, 11)).historyOf("005930");

        assertThat(h.rows()).hasSize(5);
        assertThat(h.rows().get(0).periodEnd()).isEqualTo(LocalDate.of(2026, 12, 31));
        assertThat(h.rows().get(0).operatingProfitEok()).isEqualByComparingTo("200");
        assertThat(h.rows().get(0).preliminaryOn()).isEqualTo(LocalDate.of(2027, 1, 8));
        assertThat(h.rows().get(1).periodEnd()).isEqualTo(SEP);
        assertThat(h.rows().get(1).preliminaryOn()).isNull();
        assertThat(h.rows().get(4).periodEnd()).isEqualTo(LocalDate.of(2025, 12, 31));
        assertThat(h.rows().get(4).operatingProfitEok()).isEqualByComparingTo("95");
        assertThat(h.rows().get(4).netIncomeEok()).isEqualByComparingTo("80");
        assertThat(h.latest().preliminaryOn()).isEqualTo(LocalDate.of(2027, 1, 8));
    }

    @Test
    @DisplayName("분기 실적이 없는 종목은 빈 표, 읽지 못했으면 조회 실패 — 둘을 섞지 않는다")
    void historyFailureIsNotEmpty() {
        stored();
        assertThat(service().historyOf("069500")).isEqualTo(new RecentQuarterResultService.History(true, null, List.of()));

        when(repository.findByStockCodeInAndPeriodEndGreaterThanEqual(anyCollection(), any())).thenThrow(new IllegalStateException("db"));
        assertThat(service().historyOf("011780").available()).isFalse();
    }
}
