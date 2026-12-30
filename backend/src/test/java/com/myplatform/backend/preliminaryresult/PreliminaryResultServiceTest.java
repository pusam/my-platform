package com.myplatform.backend.preliminaryresult;

import com.myplatform.backend.dartfinancial.DartCompany;
import com.myplatform.backend.dartfinancial.DartCompanyRepository;
import com.myplatform.backend.dartfinancial.DartControllingFinancial;
import com.myplatform.backend.dartfinancial.DartControllingFinancialRepository;
import com.myplatform.backend.entity.EarningsDisclosure;
import com.myplatform.backend.entity.StockQuarterlyFinancial;
import com.myplatform.backend.repository.EarningsDisclosureRepository;
import com.myplatform.backend.repository.StockQuarterlyFinancialRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static com.myplatform.backend.preliminaryresult.PreliminaryResultDocumentTest.annual;
import static com.myplatform.backend.preliminaryresult.PreliminaryResultDocumentTest.notice;
import static com.myplatform.backend.preliminaryresult.PreliminaryResultDocumentTest.period;
import static com.myplatform.backend.preliminaryresult.PreliminaryResultDocumentTest.results;
import static com.myplatform.backend.preliminaryresult.PreliminaryResultDocumentTest.row;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 잠정실적 공시 원문을 받아 읽고, 우리가 가진 보고서와 맞을 때만 쓴다(2026-12-29) — 표시 전용. */
class PreliminaryResultServiceTest {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final String CONSOLIDATED = "연결재무제표기준영업(잠정)실적(공정공시)              ";

    private final PreliminaryResultRepository repository = mock(PreliminaryResultRepository.class);
    private final EarningsDisclosureRepository disclosures = mock(EarningsDisclosureRepository.class);
    private final DartCompanyRepository companies = mock(DartCompanyRepository.class);
    private final DartControllingFinancialRepository reports = mock(DartControllingFinancialRepository.class);
    private final StockQuarterlyFinancialRepository quarters = mock(StockQuarterlyFinancialRepository.class);
    private final RestTemplate restTemplate = mock(RestTemplate.class);
    private final List<PreliminaryResult> saved = new ArrayList<>();

    @BeforeEach
    void setUp() {
        when(repository.save(any())).thenAnswer(i -> {
            saved.add(i.getArgument(0));
            return i.getArgument(0);
        });
        filedAs("CFS");
        // 1월 8일 — 정기보고서는 7~9월까지 들어와 있다
        stored(quarter(LocalDate.of(2025, 12, 31), "1000", "100", "80"), quarter(LocalDate.of(2026, 9, 30), "1200", "130", "90"));
    }

    private PreliminaryResultService service() {
        PreliminaryResultService s = new PreliminaryResultService(repository, disclosures, companies, reports, quarters, restTemplate,
                Clock.fixed(LocalDate.of(2027, 1, 8).atTime(16, 35).atZone(KST).toInstant(), KST));
        s.callIntervalMillis = 0;
        ReflectionTestUtils.setField(s, "dartApiKey", "test-key");
        return s;
    }

    private static StockQuarterlyFinancial quarter(LocalDate end, String revenue, String operating, String net) {
        return StockQuarterlyFinancial.builder().stockCode("005930").periodEnd(end).source("DART_FNLTT")
                .fiscalPeriod(String.format("%04d%02d", end.getYear(), end.getMonthValue())).revenue(new BigDecimal(revenue))
                .operatingProfit(new BigDecimal(operating)).netIncome(new BigDecimal(net)).build();
    }

    private void stored(StockQuarterlyFinancial... rows) {
        when(quarters.findByStockCodeInAndPeriodEndGreaterThanEqual(anyCollection(), any())).thenReturn(List.of(rows));
    }

    private void filedAs(String fsDiv) {
        when(reports.findByStockCodeAndStatus(anyString(), eq("OK"))).thenReturn(List.of(
                DartControllingFinancial.builder().stockCode("005930").fsDiv(fsDiv).filedOn(LocalDate.of(2026, 11, 14)).build()));
    }

    private static EarningsDisclosure filing(String rceptNo, String title) {
        return EarningsDisclosure.builder().rceptNo(rceptNo).rceptDt(rceptNo.substring(0, 8)).reportNm(title).corpCode("00126380")
                .corpName("삼성전자").stockCode("005930").build();
    }

    private void listed(EarningsDisclosure... rows) {
        when(disclosures.findPreliminaryResultsSince("20260930")).thenReturn(List.of(rows));
    }

    /** 10~12월 실적: 당기 · 직전 분기 · 작년 같은 분기. */
    private static String form(String unit, String operating, String previous, String yearAgo) {
        return period("2026-10-01", "2026-12-31") + results(unit, row("매출액", "당해실적", "1,300", previous, "8", "-", yearAgo, "30", "-"),
                row("영업이익", "당해실적", operating, "130", "-", "-", "100", "-", "-"));
    }

    private static byte[] zip(String html) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("doc.xml"));
            zip.write(html.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return bytes.toByteArray();
    }

    private static byte[] error(String status) {
        return ("<?xml version=\"1.0\"?><result><status>" + status + "</status><message>-</message></result>").getBytes(StandardCharsets.UTF_8);
    }

    private void answers(String rceptNo, byte[] body) {
        when(restTemplate.getForObject(argThat((URI u) -> u != null && u.getQuery().endsWith("rcept_no=" + rceptNo)), eq(byte[].class))).thenReturn(body);
    }

    @Test
    @DisplayName("새 공시의 원문을 읽어 분기 실적을 남긴다 — 직전 분기나 작년 같은 분기가 우리 보고서 값과 맞을 때만 OK")
    void readsAndVerifies() {
        listed(filing("20270108800001", CONSOLIDATED));
        answers("20270108800001", zip(form("억원", "200", "1,200", "1,000")));

        service().readNew();

        assertThat(saved).singleElement().satisfies(r -> {
            assertThat(r.getStatus()).isEqualTo(PreliminaryResult.OK);
            assertThat(r.getStockCode()).isEqualTo("005930");
            assertThat(r.getPeriodEnd()).isEqualTo(LocalDate.of(2026, 12, 31));
            assertThat(r.getAnnouncedOn()).isEqualTo(LocalDate.of(2027, 1, 8));
            assertThat(r.getConsolidated()).isTrue();
            assertThat(r.getOperatingProfit()).isEqualByComparingTo("200");
            assertThat(r.getOperatingProfitYearAgo()).isEqualByComparingTo("100");
            assertThat(r.getNetIncome()).as("순이익은 아직 내지 않았다").isNull();
        });
    }

    @Test
    @DisplayName("단위를 잘못 적은 공시(억원 자리에 백만원)는 우리 보고서와 하나도 맞지 않는다 — 값은 남기되 쓰지 않는다")
    void wrongUnitIsNotUsed() {
        listed(filing("20270108800001", CONSOLIDATED));
        answers("20270108800001", zip(form("백만원", "200", "1,200", "1,000")));

        service().readNew();

        assertThat(saved).singleElement().satisfies(r -> {
            assertThat(r.getStatus()).isEqualTo(PreliminaryResult.MISMATCH);
            assertThat(r.getOperatingProfit()).isEqualByComparingTo("2");
        });
    }

    @Test
    @DisplayName("지난 매출을 다시 적은 회사(사업을 떼어 냈다)는 순이익이 그대로라 통과한다")
    void restatedRevenueStillMatchesOnNetIncome() {
        listed(filing("20270108800001", CONSOLIDATED));
        answers("20270108800001", zip(period("2026-10-01", "2026-12-31") + results("억원",
                row("매출액", "당해실적", "700", "650", "8", "-", "600", "17", "-"), row("영업이익", "당해실적", "90", "70", "-", "-", "60", "-", "-"),
                row("당기순이익", "당해실적", "95", "90", "-", "-", "80", "-", "-"))));

        service().readNew();

        assertThat(saved).singleElement().extracting(PreliminaryResult::getStatus).isEqualTo(PreliminaryResult.OK);
    }

    @Test
    @DisplayName("연결로 보고서를 내는 회사의 별도 실적, 한 달·일 년 치, 매출뿐인 공시, 모르는 서식은 쓰지 않는다")
    void notTheQuarterWeShow() {
        listed(filing("20270108800004", "영업(잠정)실적(공정공시)"), filing("20270108800003", CONSOLIDATED), filing("20270108800002", CONSOLIDATED),
                filing("20270108800001", CONSOLIDATED));
        answers("20270108800004", zip(form("억원", "200", "1,200", "1,000")));
        answers("20270108800003", zip(period("2026-12-01", "2026-12-31") + results("억원", row("영업이익", "당해실적", "9", "9", "-", "-", "9", "-", "-"))));
        answers("20270108800002", zip(form("억원", "-", "1,200", "1,000")));
        answers("20270108800001", zip("<p>첨부 참조</p>"));

        service().readNew();

        assertThat(saved).extracting(PreliminaryResult::getStatus).containsExactly(PreliminaryResult.OTHER_BASIS, PreliminaryResult.NOT_QUARTER,
                PreliminaryResult.NO_PROFIT, PreliminaryResult.UNREADABLE);
    }

    @Test
    @DisplayName("별도로 보고서를 내는 회사는 별도 실적을 쓴다. 종목코드가 빈 옛 공시는 회사코드로 찾고, 못 찾으면 읽지 않는다")
    void separateFilerAndMissingStockCode() {
        filedAs("OFS");
        when(companies.findAll()).thenReturn(List.of(DartCompany.builder().stockCode("005930").corpCode("00126380").build()));
        EarningsDisclosure known = filing("20270108800002", "영업(잠정)실적(공정공시)");
        known.setStockCode(null);
        EarningsDisclosure unknown = filing("20270108800001", "영업(잠정)실적(공정공시)");
        unknown.setStockCode("");
        unknown.setCorpCode("99999999");
        listed(known, unknown);
        answers("20270108800002", zip(form("억원", "200", "1,200", "1,000")));

        service().readNew();

        assertThat(saved).singleElement().satisfies(r -> {
            assertThat(r.getStatus()).isEqualTo(PreliminaryResult.OK);
            assertThat(r.getStockCode()).isEqualTo("005930");
            assertThat(r.getConsolidated()).isFalse();
        });
    }

    private static DartControllingFinancial report(int year, String code, String revenue, String operating, String net,
                                                   String revenuePrev, String operatingPrev, String netPrev) {
        return DartControllingFinancial.builder().stockCode("005930").bsnsYear(year).reprtCode(code).fsDiv("CFS").status("OK")
                .filedOn(LocalDate.of(year + ("11011".equals(code) ? 1 : 0), "11011".equals(code) ? 3 : 11, 14))
                .revenue(new BigDecimal(revenue)).operatingProfit(new BigDecimal(operating)).totalNetIncome(new BigDecimal(net))
                .revenuePrev(new BigDecimal(revenuePrev)).operatingProfitPrev(new BigDecimal(operatingPrev))
                .totalNetIncomePrev(new BigDecimal(netPrev)).build();
    }

    /** 2025 사업보고서(매출 1,000)와 2026 3분기보고서(누적 900 · 작년 누적 720)를 가진 회사가 낸 2026년 한 해 실적. */
    private void annualFiling(String corpName, String kind, String lastYearRevenue) {
        when(reports.findByStockCodeAndStatus(anyString(), eq("OK"))).thenReturn(List.of(
                report(2025, "11011", "1000", "100", "80", "900", "90", "70"), report(2026, "11014", "900", "60", "50", "720", "75", "55")));
        when(companies.findAll()).thenReturn(List.of(DartCompany.builder().stockCode("005930").corpCode("00126380").fiscalMonth("12").build()));
        EarningsDisclosure d = filing("20270108800001", "매출액또는손익구조30%(대규모법인은15%)이상변동              ");
        d.setCorpName(corpName);
        listed(d);
        answers("20270108800001", zip(annual(kind, "억원", row("- 매출액(재화의 판매 …에 한함)", "1,300", lastYearRevenue, "300", "30", "-"),
                row("- 영업이익", "50", "100", "-50", "-50", "-"), row("- 당기순이익", "90", "80", "10", "12.5", "-"))));
    }

    @Test
    @DisplayName("한 해 실적 공시는 3분기 누적을 빼 4분기로 — 작은 회사들은 이것만 낸다. 작년 4분기도 같은 방법으로")
    void annualResultBecomesTheFourthQuarter() {
        annualFiling("작은회사", "연결", "1,000");

        service().readNew();

        assertThat(saved).singleElement().satisfies(r -> {
            assertThat(r.getStatus()).isEqualTo(PreliminaryResult.OK);
            assertThat(r.getPeriodEnd()).isEqualTo(LocalDate.of(2026, 12, 31));
            assertThat(r.getRevenue()).isEqualByComparingTo("400");
            assertThat(r.getOperatingProfit()).as("50 − 60: 4분기에 적자").isEqualByComparingTo("-10");
            assertThat(r.getOperatingProfitYearAgo()).as("100 − 75").isEqualByComparingTo("25");
            assertThat(r.getNetIncome()).isEqualByComparingTo("40");
            assertThat(r.getNetIncomeYearAgo()).isEqualByComparingTo("25");
        });
    }

    @Test
    @DisplayName("작년 매출을 다시 적은 회사·종류가 다른 재무제표·읽지 못한 종류는 4분기를 만들지 않는다 — 뺄 누적이 같은 기준이 아니다")
    void annualResultOnAnotherBasisIsNotUsed() {
        annualFiling("작은회사", "연결", "700");
        service().readNew();
        annualFiling("작은회사", "별도", "1,000");
        service().readNew();
        annualFiling("작은회사", "О", "1,000");
        service().readNew();

        assertThat(saved).extracting(PreliminaryResult::getStatus).containsOnly(PreliminaryResult.MISMATCH);
        assertThat(saved).extracting(PreliminaryResult::getOperatingProfit).containsOnlyNulls();
        assertThat(saved).extracting(PreliminaryResult::getPeriodEnd).as("언제 냈는지는 안다 — 내년에 '1년 전 발표일'로 쓴다")
                .containsOnly(LocalDate.of(2026, 12, 31));
    }

    @Test
    @DisplayName("회계연도를 모르면(결산월을 모르는 회사) 한 해 실적에서 분기를 만들지 않는다")
    void annualResultNeedsTheFiscalYear() {
        annualFiling("작은회사", "연결", "1,000");
        when(companies.findAll()).thenReturn(List.of(DartCompany.builder().stockCode("005930").corpCode("00126380").build()));
        service().readNew();
        assertThat(saved).extracting(PreliminaryResult::getStatus).containsExactly(PreliminaryResult.NOT_QUARTER);
    }

    @Test
    @DisplayName("이미 읽은 것은 다시 묻지 않는다 · 못 받은 것과 갓 접수된 공시의 '파일 없음'은 적지 않고 다음 회차에 다시 묻는다")
    void retriesWhatWasNotReceived() {
        when(repository.findRceptNosSince(LocalDate.of(2025, 12, 25))).thenReturn(Set.of("20270108800009"));   // 1년 전 것까지
        listed(filing("20270108800009", CONSOLIDATED), filing("20270108800003", CONSOLIDATED), filing("20270108800002", CONSOLIDATED),
                filing("20261102800001", CONSOLIDATED));
        when(restTemplate.getForObject(argThat((URI u) -> u != null && u.getQuery().endsWith("800003")), eq(byte[].class)))
                .thenThrow(new ResourceAccessException("timeout"));
        answers("20270108800002", error("014"));
        answers("20261102800001", error("014"));

        service().readNew();

        assertThat(saved).singleElement().satisfies(r -> {
            assertThat(r.getRceptNo()).as("두 달 전 공시의 파일 없음은 믿는다").isEqualTo("20261102800001");
            assertThat(r.getStatus()).isEqualTo(PreliminaryResult.NO_FILE);
        });
        verify(restTemplate, never()).getForObject(argThat((URI u) -> u != null && u.getQuery().endsWith("800009")), eq(byte[].class));
    }

    @Test
    @DisplayName("한도 초과·키 오류면 그 회차를 그만두고, 연달아 못 받아도 그만둔다 — 나머지는 다음 회차")
    void stopsWhenDartRefuses() {
        listed(IntStream.range(0, 40).mapToObj(i -> filing(String.format("202701088%05d", i), CONSOLIDATED)).toArray(EarningsDisclosure[]::new));
        when(restTemplate.getForObject(any(URI.class), eq(byte[].class))).thenReturn(error("020"));
        service().readNew();
        verify(restTemplate, times(1)).getForObject(any(URI.class), eq(byte[].class));

        when(restTemplate.getForObject(any(URI.class), eq(byte[].class))).thenThrow(new ResourceAccessException("timeout"));
        service().readNew();
        verify(restTemplate, times(1 + PreliminaryResultService.FAILURE_TRIP)).getForObject(any(URI.class), eq(byte[].class));
        assertThat(saved).isEmpty();
    }

    @Test
    @DisplayName("재현: 공시 하나에 DART 가 '부적절한 값'(100)·'정의되지 않은 오류'(900)를 주면 그 공시만 건너뛴다 — 매 회차 거기서 멈추면 뒤의 공시를 영영 못 읽는다")
    void anErrorAboutOneFilingDoesNotStopTheRun() {
        listed(filing("20270108800003", CONSOLIDATED), filing("20270108800002", CONSOLIDATED), filing("20270108800001", CONSOLIDATED));
        answers("20270108800003", error("900"));
        answers("20270108800002", error("100"));
        answers("20270108800001", zip(form("억원", "200", "1,200", "1,000")));

        service().readNew();

        assertThat(saved).extracting(PreliminaryResult::getRceptNo).containsExactly("20270108800001");

        // 모든 공시가 그러면 DART 쪽 장애다 — 연달아 열 번이면 그만둔다
        saved.clear();
        listed(IntStream.range(0, 40).mapToObj(i -> filing(String.format("202701088%05d", i), CONSOLIDATED)).toArray(EarningsDisclosure[]::new));
        when(restTemplate.getForObject(any(URI.class), eq(byte[].class))).thenReturn(error("900"));
        service().readNew();
        verify(restTemplate, times(3 + PreliminaryResultService.FAILURE_TRIP)).getForObject(any(URI.class), eq(byte[].class));
        assertThat(saved).isEmpty();
    }

    @Test
    @DisplayName("갓 접수돼 원본 파일이 아직 없는 공시가 이어져도 멈추지 않는다 — 그 뒤의 공시를 읽는다")
    void freshFilingsWithoutAFileDoNotStopTheRun() {
        List<EarningsDisclosure> rows = new ArrayList<>(IntStream.range(0, 15)
                .mapToObj(i -> filing(String.format("202701088%05d", 90 - i), CONSOLIDATED)).toList());
        rows.add(filing("20261230800001", CONSOLIDATED));
        listed(rows.toArray(EarningsDisclosure[]::new));
        when(restTemplate.getForObject(any(URI.class), eq(byte[].class))).thenReturn(error("014"));
        answers("20261230800001", zip(form("억원", "200", "1,200", "1,000")));

        service().readNew();

        assertThat(saved).extracting(PreliminaryResult::getRceptNo).containsExactly("20261230800001");
    }

    @Test
    @DisplayName("한 건에서 예외가 나도 나머지를 읽는다 — 최근 것부터 읽으니 그 한 건이 매번 앞을 막으면 안 된다")
    void oneBadFilingDoesNotBlockTheRest() {
        listed(filing("20270108800002", CONSOLIDATED), filing("20270108800001", CONSOLIDATED));
        answers("20270108800002", zip(form("억원", "200", "1,200", "1,000")));
        answers("20270108800001", zip(form("억원", "201", "1,200", "1,000")));
        when(quarters.findByStockCodeInAndPeriodEndGreaterThanEqual(anyCollection(), any()))
                .thenThrow(new IllegalStateException("boom"))
                .thenReturn(List.of(quarter(LocalDate.of(2026, 9, 30), "1200", "130", "90")));

        service().readNew();

        assertThat(saved).extracting(PreliminaryResult::getRceptNo).containsExactly("20270108800001");
    }

    @Test
    @DisplayName("저장이 연달아 실패하면(DB 장애) 끝까지 묻지 않고 그만둔다")
    void stopsWhenNothingCanBeSaved() {
        listed(IntStream.range(0, 40).mapToObj(i -> filing(String.format("202701088%05d", i), CONSOLIDATED)).toArray(EarningsDisclosure[]::new));
        when(restTemplate.getForObject(any(URI.class), eq(byte[].class))).thenReturn(zip("<p></p>"));
        when(repository.save(any())).thenThrow(new IllegalStateException("db down"));
        service().readNew();
        verify(restTemplate, times(PreliminaryResultService.FAILURE_TRIP)).getForObject(any(URI.class), eq(byte[].class));
    }

    @Test
    @DisplayName("회차당 상한이 있다 — 밀린 것은 다음 회차가 잇는다. 키가 없으면 묻지 않는다")
    void capPerRun() {
        listed(IntStream.range(0, PreliminaryResultService.MAX_PER_RUN + 20)
                .mapToObj(i -> filing(String.format("202701088%05d", i), CONSOLIDATED)).toArray(EarningsDisclosure[]::new));
        when(restTemplate.getForObject(any(URI.class), eq(byte[].class))).thenReturn(zip("<p></p>"));
        assertThat(service().readNew()).as("더 읽을 것이 남았다").isTrue();
        assertThat(saved).hasSize(PreliminaryResultService.MAX_PER_RUN);

        PreliminaryResultService noKey = service();
        ReflectionTestUtils.setField(noKey, "dartApiKey", "");
        RestTemplate untouched = mock(RestTemplate.class);
        ReflectionTestUtils.setField(noKey, "restTemplate", untouched);
        noKey.readNew();
        verifyNoInteractions(untouched);
    }

    @Test
    @DisplayName("다 읽었거나 DART 가 그만하라고 하면 '더 없다' — 부팅 뒤 따라잡기가 이어 돌지 않게. 겹쳐 부르면 뒤엣것은 바로 돌아간다")
    void saysWhetherMoreIsLeft() {
        listed(filing("20270108800001", CONSOLIDATED));
        answers("20270108800001", zip(form("억원", "150", "1,200", "1,000")));
        PreliminaryResultService s = service();
        List<Boolean> second = new ArrayList<>();
        when(repository.findRceptNosSince(any())).thenAnswer(i -> {
            if (second.isEmpty()) second.add(s.readNew());   // 읽는 중에 또 부른다
            return Set.of();
        });
        assertThat(s.readNew()).isFalse();
        assertThat(second).containsExactly(false);
        assertThat(saved).hasSize(1);

        saved.clear();
        listed(IntStream.range(0, PreliminaryResultService.MAX_PER_RUN + 20)
                .mapToObj(i -> filing(String.format("202701088%05d", i), CONSOLIDATED)).toArray(EarningsDisclosure[]::new));
        when(restTemplate.getForObject(any(URI.class), eq(byte[].class)))
                .thenReturn("<result><status>020</status></result>".getBytes(StandardCharsets.UTF_8));
        assertThat(s.readNew()).isFalse();
    }

    private void listedYearAgo(EarningsDisclosure... rows) {
        when(disclosures.findFirstResultsBetween("20251225", "20260418")).thenReturn(List.of(rows));
    }

    @Test
    @DisplayName("1년 전 같은 철의 공시는 '언제 나왔나'만 남긴다 — 달마다 내는 매출은 가려내고, 한 해 실적은 원문 없이 접수일로 어느 해인지 안다")
    void yearAgoFilingsOnlySayWhen() {
        EarningsDisclosure annual = filing("20260210800001", "매출액또는손익구조30%(대규모법인은15%)이상변동              ");
        EarningsDisclosure unknownYear = filing("20260211800001", "매출액또는손익구조30%(대규모법인은15%)이상변경              ");
        unknownYear.setStockCode("000001");
        unknownYear.setCorpCode("99999999");   // 회사 표에 없는 회사 — 적힌 종목코드를 쓰고 결산월은 모른다
        listedYearAgo(filing("20260105800001", CONSOLIDATED), filing("20260108800001", CONSOLIDATED), annual, unknownYear);
        when(companies.findAll()).thenReturn(List.of(DartCompany.builder().stockCode("005930").corpCode("00126380").fiscalMonth("12").build()));
        answers("20260105800001", zip(period("2025-12-01", "2025-12-31") + results("억원", row("매출액", "당해실적", "400", "390", "3", "-", "380", "5", "-"))));
        answers("20260108800001", zip(period("2025-10-01", "2025-12-31") + results("억원",
                row("영업이익", "당해실적", "200", "120", "66", "-", "65", "208", "-"))));

        service().readNew();

        assertThat(saved).extracting(PreliminaryResult::getRceptNo).containsExactly("20260105800001", "20260108800001", "20260210800001", "20260211800001");
        assertThat(saved).extracting(PreliminaryResult::getStatus).containsExactly(PreliminaryResult.NOT_QUARTER, PreliminaryResult.PAST,
                PreliminaryResult.PAST, PreliminaryResult.NOT_QUARTER);
        LocalDate dec = LocalDate.of(2025, 12, 31);
        assertThat(saved.get(1).getPeriodEnd()).isEqualTo(dec);
        assertThat(saved.get(1).getOperatingProfit()).as("금액은 남기지 않는다").isNull();
        assertThat(saved.get(2).getPeriodEnd()).isEqualTo(dec);
        verify(restTemplate, times(2)).getForObject(any(URI.class), eq(byte[].class));
    }

    /** 운영 12/28: 이런 공시가 25건 — LG전자 10건이 SK 에, 삼성에스디에스 11건이 삼성SDI 에, HMM 4건이 삼성전기에 붙어 있었다. */
    @Test
    @DisplayName("재현: 적힌 종목코드가 아니라 DART 회사코드로 회사를 찾는다 — SK 카드에 LG전자의 발표일(1/9)이 '1년 전'으로 뜰 뻔했다")
    void theCompanyComesFromItsDartCode() {
        when(companies.findAll()).thenReturn(List.of(DartCompany.builder().stockCode("034730").corpCode("00181712").fiscalMonth("12").build(),
                DartCompany.builder().stockCode("066570").corpCode("00401731").fiscalMonth("12").build()));
        EarningsDisclosure lg = filing("20260109800001", CONSOLIDATED);
        lg.setCorpCode("00401731");
        lg.setCorpName("LG전자");
        lg.setStockCode("034730");
        listedYearAgo(lg);
        answers("20260109800001", zip(period("2025-10-01", "2025-12-31") + results("억원",
                row("영업이익", "당해실적", "-1,094", "6,889", "-", "-", "1,354", "-", "-"))));

        service().readNew();

        assertThat(saved).singleElement().satisfies(r -> {
            assertThat(r.getStatus()).isEqualTo(PreliminaryResult.PAST);
            assertThat(r.getStockCode()).isEqualTo("066570");
        });
    }

    @Test
    @DisplayName("새 공시가 먼저다 — 회차당 상한을 새 공시가 다 쓰면 1년 전 원문은 다음 회차, 원문이 필요 없는 것은 그대로 적는다")
    void newFilingsComeFirst() {
        listed(IntStream.range(0, PreliminaryResultService.MAX_PER_RUN).mapToObj(i -> filing(String.format("202701088%05d", i), CONSOLIDATED))
                .toArray(EarningsDisclosure[]::new));
        listedYearAgo(filing("20260108800001", CONSOLIDATED), filing("20260210800001", "매출액또는손익구조30%(대규모법인은15%)이상변동"));
        when(companies.findAll()).thenReturn(List.of(DartCompany.builder().stockCode("005930").corpCode("00126380").fiscalMonth("12").build()));
        when(restTemplate.getForObject(any(URI.class), eq(byte[].class))).thenReturn(zip(form("억원", "200", "1,200", "1,000")));

        service().readNew();

        assertThat(saved).hasSize(PreliminaryResultService.MAX_PER_RUN + 1);
        assertThat(saved.get(saved.size() - 1).getRceptNo()).isEqualTo("20260210800001");
    }

    @Test
    @DisplayName("그 분기 실적이 처음 나온 날 — 같은 분기를 두 번 냈으면(잠정 → 확정) 이른 날이다")
    void firstDayOfEachQuarter() {
        LocalDate from = LocalDate.of(2025, 8, 1);
        LocalDate to = LocalDate.of(2026, 5, 1);
        when(repository.findByStockCodeInAndStatusInAndPeriodEndBetween(eq(List.of("A", "B")),
                argThat(s -> s.contains(PreliminaryResult.PAST) && s.contains(PreliminaryResult.OK) && !s.contains(PreliminaryResult.NOTICE)
                        && !s.contains(PreliminaryResult.NOT_QUARTER)), eq(from), eq(to))).thenReturn(List.of(
                past("A", "2026-01-29", "2025-12-31"), past("A", "2026-01-08", "2025-12-31"), past("A", "2026-04-07", "2026-03-31"),
                past("B", "2026-02-10", "2025-12-31")));

        assertThat(service().firstAnnouncedOf(List.of("A", "B"), from, to)).isEqualTo(Map.of(
                "A", Map.of(YearMonth.of(2025, 12), LocalDate.of(2026, 1, 8), YearMonth.of(2026, 3), LocalDate.of(2026, 4, 7)),
                "B", Map.of(YearMonth.of(2025, 12), LocalDate.of(2026, 2, 10))));
    }

    private static PreliminaryResult past(String code, String announcedOn, String periodEnd) {
        return PreliminaryResult.builder().rceptNo(announcedOn).stockCode(code).status(PreliminaryResult.PAST)
                .announcedOn(LocalDate.parse(announcedOn)).periodEnd(LocalDate.parse(periodEnd)).build();
    }

    private static final String NOTICE_TITLE = "결산실적공시예고(안내공시)              ";

    @Test
    @DisplayName("'결산실적공시예고'에선 발표 예정일을 남긴다 — 정정 공시도. 접수일보다 앞서거나 석 달 넘게 먼 날짜는 잘못 읽은 것으로 본다")
    void readsTheExpectedDateOfAResult() {
        listed(filing("20270108800001", NOTICE_TITLE), filing("20270108800002", "[기재정정]결산실적공시예고              "),
                filing("20270108800003", NOTICE_TITLE), filing("20270108800004", NOTICE_TITLE));
        answers("20270108800001", zip(notice("2026-10-01", "2026-12-31", "2027-01-22")));
        answers("20270108800002", zip(notice("2026-01-01", "2026-12-31", "2027-01-25")));
        answers("20270108800003", zip(notice("2026-10-01", "2026-12-31", "2026-01-22")));
        answers("20270108800004", zip(notice("2026-10-01", "2026-12-31", "2028-01-22")));

        service().readNew();

        assertThat(saved).extracting(PreliminaryResult::getStatus).as("날짜를 못 읽어도 예고는 예고다").containsOnly(PreliminaryResult.NOTICE);
        assertThat(saved.get(2).getExpectedOn()).isNull();
        assertThat(saved.get(3).getExpectedOn()).isNull();
        assertThat(saved.get(0).getExpectedOn()).isEqualTo(LocalDate.of(2027, 1, 22));
        assertThat(saved.get(0).getPeriodEnd()).isEqualTo(LocalDate.of(2026, 12, 31));
        assertThat(saved.get(0).getOperatingProfit()).isNull();
        assertThat(saved.get(1).getExpectedOn()).isEqualTo(LocalDate.of(2027, 1, 25));
    }

    @Test
    @DisplayName("재현: 날짜를 '미정'으로 고친 예고(또는 원본이 없는 정정)도 예고로 남긴다 — 버리면 거둬들인 옛 날짜가 '1/28 발표 예정'으로 계속 뜬다")
    void aWithdrawnDateIsStillTheLatestNotice() {
        listed(filing("20270108800002", "[기재정정]결산실적공시예고(안내공시)"), filing("20261220800001", "[기재정정]결산실적공시예고(안내공시)"));
        answers("20270108800002", zip(notice("2026-10-01", "2026-12-31", "미정")));
        answers("20261220800001", error("014"));

        service().readNew();

        assertThat(saved).hasSize(2).allSatisfy(r -> {
            assertThat(r.getStatus()).isEqualTo(PreliminaryResult.NOTICE);
            assertThat(r.getExpectedOn()).isNull();
        });

        when(repository.findByStockCodeInAndStatusAndAnnouncedOnGreaterThanEqual(List.of("A"), PreliminaryResult.NOTICE, LocalDate.of(2026, 9, 30)))
                .thenReturn(List.of(noticed("A", "20270102000001", LocalDate.of(2027, 1, 28)), noticed("A", "20270108800002", null)));
        assertThat(service().upcomingOf(List.of("A"))).as("나중 예고가 날짜를 거뒀다").isEmpty();
    }

    private static PreliminaryResult noticed(String code, String rceptNo, LocalDate expected) {
        return PreliminaryResult.builder().stockCode(code).rceptNo(rceptNo).status(PreliminaryResult.NOTICE)
                .periodEnd(LocalDate.of(2026, 12, 31)).expectedOn(expected).build();
    }

    @Test
    @DisplayName("다음 발표일은 나중에 낸 예고를 따른다 — 당겨져 이미 지났으면 옛 예고의 날짜로 되돌아가지 않는다. 오늘까지는 '예정'이다")
    void upcomingResultFollowsTheLatestNotice() {
        when(repository.findByStockCodeInAndStatusAndAnnouncedOnGreaterThanEqual(List.of("A", "B", "C"), PreliminaryResult.NOTICE, LocalDate.of(2026, 9, 30)))
                .thenReturn(List.of(noticed("A", "20270102000001", LocalDate.of(2027, 1, 20)), noticed("A", "20270105000001", LocalDate.of(2027, 1, 25)),
                        noticed("B", "20270102000002", LocalDate.of(2027, 1, 20)), noticed("B", "20270106000001", LocalDate.of(2027, 1, 7)),
                        noticed("C", "20270104000001", LocalDate.of(2027, 1, 8))));

        assertThat(service().upcomingOf(List.of("A", "B", "C"))).satisfies(m -> {
            assertThat(m).containsOnlyKeys("A", "C");
            assertThat(m.get("A").getExpectedOn()).isEqualTo(LocalDate.of(2027, 1, 25));
        });
    }

    @Test
    @DisplayName("카드에 줄 값은 종목마다 가장 최근 분기, 같은 분기를 다시 냈으면 나중 공시")
    void latestPerStock() {
        LocalDate since = LocalDate.of(2026, 1, 1);
        LocalDate dec = LocalDate.of(2026, 12, 31);
        when(repository.findByStockCodeInAndStatusAndPeriodEndGreaterThanEqual(List.of("A", "B"), PreliminaryResult.OK, since)).thenReturn(List.of(
                result("20270128000001", "A", dec, "210"), result("20270108000001", "A", dec, "200"),
                result("20270201000001", "A", LocalDate.of(2026, 9, 30), "150"), result("20261030000001", "B", LocalDate.of(2026, 9, 30), "5")));

        Map<String, PreliminaryResult> latest = service().latestOf(List.of("A", "B"), since);

        assertThat(latest).containsOnlyKeys("A", "B");
        assertThat(latest.get("A").getOperatingProfit()).isEqualByComparingTo("210");
        assertThat(latest.get("B").getOperatingProfit()).isEqualByComparingTo("5");
    }

    private static PreliminaryResult result(String rceptNo, String code, LocalDate end, String operating) {
        return PreliminaryResult.builder().rceptNo(rceptNo).stockCode(code).periodEnd(end).status(PreliminaryResult.OK)
                .operatingProfit(new BigDecimal(operating)).build();
    }

    @Test
    @DisplayName("알림용 한 건: 읽은 값을 돌려주고 남겨 둔다 — 이미 읽은 것은 다시 묻지 않고, 두 공시가 아니면 묻지 않는다")
    void readsOneForTheAlert() {
        EarningsDisclosure d = filing("20270108800001", CONSOLIDATED);
        d.setStockCode("005930");
        answers("20270108800001", zip(form("억원", "200", "1,200", "1,000")));

        PreliminaryResult r = service().readOne(d);

        assertThat(r.getOperatingProfit()).isEqualByComparingTo("200");
        assertThat(saved).containsExactly(r);

        when(repository.findById("20270108800001")).thenReturn(Optional.of(r));
        assertThat(service().readOne(d)).isSameAs(r);
        EarningsDisclosure report = filing("20270108000002", "분기보고서 (2026.09)");
        EarningsDisclosure subsidiary = filing("20270108800003", "연결재무제표기준영업(잠정)실적(공정공시)(자회사의 주요경영사항)");
        assertThat(service().readOne(report)).isNull();
        assertThat(service().readOne(subsidiary)).isNull();
        verify(restTemplate, times(1)).getForObject(any(URI.class), eq(byte[].class));
    }

    @Test
    @DisplayName("알림용 한 건: 파일이 아직 없으면 남기지 않고(다음 회차가 읽는다), 지난 값이 맞지 않으면 남기되 숫자를 주지 않는다")
    void givesNoNumbersItCannotStandBehind() {
        EarningsDisclosure d = filing("20270108800001", CONSOLIDATED);
        d.setStockCode("005930");
        when(restTemplate.getForObject(any(URI.class), eq(byte[].class))).thenReturn(error("014"));
        assertThat(service().readOne(d)).isNull();
        assertThat(saved).isEmpty();

        answers("20270108800001", zip(form("백만원", "200", "1,200", "1,000")));
        assertThat(service().readOne(d)).isNull();
        assertThat(saved).extracting(PreliminaryResult::getStatus).containsExactly(PreliminaryResult.MISMATCH);
    }
}
