package com.myplatform.backend.dartfinancial;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.myplatform.backend.dartfinancial.ControllingEarnings.ReportCode;
import com.myplatform.backend.dartfinancial.ControllingEarnings.ReportKey;
import com.myplatform.backend.repository.StockFinancialDataRepository;
import com.myplatform.backend.repository.StockQuarterlyFinancialRepository;
import com.myplatform.backend.service.DartService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 정기보고서는 <b>접수되면</b> 읽는다(2026-12-28, §4c.71) — 기한 전에 낸 사업보고서와 정정된 보고서.
 *
 * <p>종전엔 제출 기한이 지난 보고서만 물었다. 2025 사업보고서는 85% 가 기한(3/31)보다 7일 넘게 일찍 나왔다(가운데 값 12일).
 * 한 번 받은 보고서는 다시 묻지 않아 정정된 숫자가 영영 들어오지 않았다 — 12월에만 태영건설·성일하이텍·키움증권 등이 다시 냈다.
 */
class DartRecentFilingTest {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final String CODE = "009410";
    private static final String CORP = "C1";

    private final List<DartControllingFinancial> saved = new ArrayList<>();
    private final Map<String, String> responses = new HashMap<>();
    /** 보고서 호출 — corp/표기 연도/보고서 코드/구분. 접수 목록 호출은 여기 넣지 않는다. */
    private final List<String> calls = new ArrayList<>();
    private String filings = NO_DATA;

    private static final String NO_DATA = "{\"status\":\"013\",\"message\":\"조회된 데이타가 없습니다.\"}";

    private DartControllingFinancialService on(LocalDate day) {
        DartControllingFinancialRepository repo = mock(DartControllingFinancialRepository.class);
        DartCompanyRepository companyRepo = mock(DartCompanyRepository.class);
        DartService dart = mock(DartService.class);
        StockFinancialDataRepository financialRepo = mock(StockFinancialDataRepository.class);
        StockQuarterlyFinancialRepository quarterRepo = mock(StockQuarterlyFinancialRepository.class);
        RestTemplate rest = mock(RestTemplate.class);
        when(repo.findAll()).thenAnswer(inv -> new ArrayList<>(saved));
        when(repo.save(any(DartControllingFinancial.class))).thenAnswer(inv -> {
            DartControllingFinancial row = inv.getArgument(0);
            if (saved.stream().noneMatch(r -> r == row)) saved.add(row);
            return row;
        });
        when(companyRepo.findAll()).thenReturn(List.of(new DartCompany(CODE, CORP, "12", LocalDateTime.of(2026, 10, 1, 0, 0))));
        when(dart.getCorpCodeByStockCode(anyString())).thenReturn(CORP);
        when(financialRepo.findAllStockCodes()).thenReturn(List.of(CODE));
        when(quarterRepo.findAllSince(any())).thenReturn(List.of());
        when(rest.getForObject(any(URI.class), eq(String.class))).thenAnswer(inv -> {
            URI uri = inv.getArgument(0);
            Map<String, List<String>> q = UriComponentsBuilder.fromUri(uri).build().getQueryParams();
            if (uri.getPath().endsWith("/list.json")) {
                if ("THROW".equals(filings)) throw new ResourceAccessException("timeout");
                assertThat(q.get("pblntf_ty")).as("정기공시만").containsExactly("A");
                return "K".equals(q.get("corp_cls").get(0)) ? NO_DATA : filings;
            }
            String key = q.get("bsns_year").get(0) + "/" + q.get("reprt_code").get(0) + "/" + q.get("fs_div").get(0);
            calls.add(key);
            String body = responses.get(key);
            if ("THROW".equals(body)) throw new ResourceAccessException("timeout");
            return body != null ? body : NO_DATA;
        });
        Clock clock = Clock.fixed(day.atTime(21, 30).atZone(KST).toInstant(), KST);
        DartControllingFinancialService service = new DartControllingFinancialService(repo, companyRepo, dart, financialRepo, quarterRepo,
                rest, new ObjectMapper(), clock);
        ReflectionTestUtils.setField(service, "dartApiKey", "test-key");
        service.callIntervalMillis = 0;
        service.latestReportBasis = true;
        service.fillAll = true;
        return service;
    }

    /** 이미 받아 둔 보고서 — 순이익은 {@code net}억. */
    private void stored(int year, ReportCode code, LocalDate filedOn, LocalDate collectedOn, String net) {
        saved.add(DartControllingFinancial.builder().stockCode(CODE).corpCode(CORP).bsnsYear(year).reprtCode(code.code).fsDiv("CFS")
                .status(DartControllingFinancial.STATUS_OK).filedOn(filedOn).collectedAt(collectedOn.atTime(21, 31))
                .revenue(new BigDecimal("100")).operatingProfit(new BigDecimal("10")).totalNetIncome(new BigDecimal(net))
                .ctrlNetIncome(new BigDecimal(net)).ctrlEquity(new BigDecimal("500")).totalEquity(new BigDecimal("500"))
                .incomeParsed(true).quarterParsed(true).quarterPrevParsed(true).build());
    }

    /** 2026 3분기까지 다 받아 둔 회사 — 보고서 9건(2024 3분기 ~ 2026 3분기), 전부 기한 날 접수·수집. */
    private void everythingUpToThirdQuarter() {
        for (ReportKey key : ControllingEarnings.candidates(LocalDate.of(2026, 11, 16), DartQuarterly.REPORTS_TO_KEEP)) {
            stored(key.bsnsYear(), key.code(), key.dueDate(), LocalDate.of(2026, 11, 16), "5");
        }
    }

    private DartControllingFinancial row(int year, ReportCode code) {
        return saved.stream().filter(r -> r.getBsnsYear() == year && code.code.equals(r.getReprtCode())).findFirst().orElse(null);
    }

    /** 보고서 응답 — 연결, 금액은 억원으로 받아 원으로 적는다. */
    private static String report(String rcept, String net) {
        String won = net + "00000000";
        String line = "{\"rcept_no\":\"%s\",\"sj_div\":\"%s\",\"account_id\":\"%s\",\"thstrm_amount\":\"%s\",\"thstrm_add_amount\":\"%s\","
                + "\"frmtrm_amount\":\"0\",\"frmtrm_add_amount\":\"0\"}";
        return "{\"status\":\"000\",\"list\":["
                + String.join(",",
                line.formatted(rcept, "IS", "ifrs-full_Revenue", "20000000000", "20000000000"),
                line.formatted(rcept, "IS", "dart_OperatingIncomeLoss", "2000000000", "2000000000"),
                line.formatted(rcept, "IS", "ifrs-full_ProfitLoss", won, won),
                line.formatted(rcept, "IS", "ifrs-full_ProfitLossAttributableToOwnersOfParent", won, won),
                line.formatted(rcept, "BS", "ifrs-full_Equity", "51000000000", ""),
                line.formatted(rcept, "BS", "ifrs-full_EquityAttributableToOwnersOfParent", "51000000000", "")) + "]}";
    }

    private static String filing(String name, String received) {
        return "{\"status\":\"000\",\"page_no\":1,\"total_page\":1,\"list\":[" + item(name, received) + "]}";
    }

    private static String item(String name, String received) {
        return "{\"corp_code\":\"" + CORP + "\",\"corp_cls\":\"Y\",\"stock_code\":\"" + CODE + "\",\"report_nm\":\"" + name
                + "\",\"rcept_no\":\"" + received + "000001\",\"rcept_dt\":\"" + received + "\"}";
    }

    @Test
    @DisplayName("재현 — 기한(3/31) 전에 낸 사업보고서를 그날 저녁에 읽는다. 종전엔 3주 가까이 3분기 숫자로 저평가 순위를 매겼다")
    void annualReportIsReadOnTheDayItIsFiled() {
        everythingUpToThirdQuarter();
        filings = filing("사업보고서 (2026.12)", "20270318");
        responses.put("2026/11011/CFS", report("20270318000001", "77"));

        on(LocalDate.of(2027, 3, 18)).collect();

        assertThat(calls).containsExactly("2026/11011/CFS");
        assertThat(row(2026, ReportCode.FY).getTotalNetIncome()).isEqualByComparingTo("77");

        calls.clear();
        on(LocalDate.of(2027, 3, 19)).collect();
        assertThat(calls).as("받은 보고서는 다시 묻지 않는다").isEmpty();
    }

    @Test
    @DisplayName("재현(태영건설형) — 정정된 보고서를 다시 읽어 값을 바꾼다. 종전엔 한 번 받은 보고서를 다시 묻지 않아 옛 숫자가 남았다")
    void amendedReportIsReadAgain() {
        everythingUpToThirdQuarter();
        filings = filing("[기재정정]분기보고서 (2026.09)", "20261221");
        responses.put("2026/11014/CFS", report("20261221000001", "42"));

        on(LocalDate.of(2026, 12, 28)).collect();

        assertThat(calls).containsExactly("2026/11014/CFS");
        DartControllingFinancial q3 = row(2026, ReportCode.Q3);
        assertThat(q3.getTotalNetIncome()).isEqualByComparingTo("42");
        assertThat(q3.getCtrlNetIncome()).isEqualByComparingTo("42");
        assertThat(q3.getFiledOn()).isEqualTo(LocalDate.of(2026, 12, 21));

        calls.clear();
        on(LocalDate.of(2026, 12, 29)).collect();
        assertThat(calls).as("그 정정분을 읽었으면 끝이다").isEmpty();
    }

    @Test
    @DisplayName("정정분을 쓸 수 없으면(데이터 없음·실패) 있던 값을 지우지 않는다 — 실패는 다음 회차에 다시, 없음은 그만 묻는다")
    void unusableAmendmentKeepsTheOldFigures() {
        everythingUpToThirdQuarter();
        filings = filing("[기재정정]분기보고서 (2026.09)", "20261221");
        responses.put("2026/11014/CFS", "THROW");
        on(LocalDate.of(2026, 12, 28)).collect();
        assertThat(row(2026, ReportCode.Q3).getTotalNetIncome()).isEqualByComparingTo("5");

        responses.put("2026/11014/CFS", NO_DATA);
        calls.clear();
        on(LocalDate.of(2026, 12, 29)).collect();
        assertThat(calls).as("실패한 다음 날 다시 묻는다").containsExactly("2026/11014/CFS");
        assertThat(row(2026, ReportCode.Q3).getTotalNetIncome()).isEqualByComparingTo("5");
        assertThat(row(2026, ReportCode.Q3).getStatus()).isEqualTo(DartControllingFinancial.STATUS_OK);

        calls.clear();
        on(LocalDate.of(2026, 12, 30)).collect();
        assertThat(calls).as("접수 뒤 여러 날이 지나 물었는데도 없으면 매일 헛호출하지 않는다").isEmpty();
    }

    /** 재현(리뷰): 회사가 표준 계정을 떼고 다시 냈거나 응답에 일부만 실려 오면, 알던 매출·이익이 빈칸으로 덮이고 분기 행까지 지워졌다. */
    @Test
    @DisplayName("정정분에 알던 항목이 빠져 있으면 있던 값을 통째로 그대로 둔다 — 빈칸으로 덮지 않고, 매일 다시 묻지도 않는다")
    void amendmentWithoutKnownAccountsKeepsTheOldFigures() {
        everythingUpToThirdQuarter();
        filings = filing("[기재정정]분기보고서 (2026.09)", "20261221");
        responses.put("2026/11014/CFS", report("20261221000001", "42").replace("dart_OperatingIncomeLoss", "-표준계정코드 미사용-"));

        on(LocalDate.of(2026, 12, 28)).collect();

        DartControllingFinancial q3 = row(2026, ReportCode.Q3);
        assertThat(q3.getOperatingProfit()).isEqualByComparingTo("10");
        assertThat(q3.getTotalNetIncome()).as("한 보고서의 숫자는 함께만 바꾼다").isEqualByComparingTo("5");
        assertThat(q3.getRevenue()).isEqualByComparingTo("100");

        calls.clear();
        on(LocalDate.of(2026, 12, 29)).collect();
        assertThat(calls).isEmpty();
    }

    @Test
    @DisplayName("접수는 됐는데 재무제표 API 에 아직 없으면 다음 날 다시 묻는다(일주일을 기다리지 않는다) — 그날도 옛 보고서의 정정은 읽는다")
    void filedButNotYetServedIsAskedAgainTheNextDay() {
        everythingUpToThirdQuarter();
        filings = "{\"status\":\"000\",\"total_page\":1,\"list\":["
                + item("사업보고서 (2026.12)", "20270318") + "," + item("[기재정정]분기보고서 (2026.09)", "20270318") + "]}";
        responses.put("2026/11014/CFS", report("20270318000002", "42"));

        on(LocalDate.of(2027, 3, 18)).collect();
        assertThat(calls).as("사업보고서는 연결·별도를 한 번씩만 묻는다").containsExactly("2026/11011/CFS", "2026/11011/OFS", "2026/11014/CFS");
        assertThat(row(2026, ReportCode.Q3).getTotalNetIncome()).isEqualByComparingTo("42");

        calls.clear();
        responses.put("2026/11011/CFS", report("20270318000001", "77"));
        on(LocalDate.of(2027, 3, 19)).collect();
        assertThat(calls).containsExactly("2026/11011/CFS");
        assertThat(row(2026, ReportCode.FY).getTotalNetIncome()).isEqualByComparingTo("77");
    }

    @Test
    @DisplayName("보고서 이름의 괄호는 기간이 끝난 달이다 — 3월 결산의 '분기보고서 (2026.12)'는 3분기, 결산월과 맞지 않는 달(결산월을 바꾼 회사)은 읽지 않는다")
    void filingNamesFollowTheFiscalCalendar() throws Exception {
        assertThat(keyOf("분기보고서 (2026.12)", 3)).isEqualTo(new ReportKey(2027, ReportCode.Q3, 3));
        assertThat(keyOf("사업보고서 (2027.03)", 3)).isEqualTo(new ReportKey(2027, ReportCode.FY, 3));
        assertThat(keyOf("[기재정정]반기보고서 (2026.06)", 12)).isEqualTo(new ReportKey(2026, ReportCode.H1, 12));
        assertThat(keyOf("분기보고서 (2026.03)", 12)).isEqualTo(new ReportKey(2026, ReportCode.Q1, 12));
        assertThat(keyOf("사업보고서 (2026.10)", 12)).as("10월에 끝난 사업보고서는 12월 결산의 것이 아니다").isNull();
        assertThat(PeriodicFilings.parse(new ObjectMapper().readTree("[" + item("사업보고서제출기한연장신고서", "20270318") + "]"))).isEmpty();
    }

    private static ReportKey keyOf(String name, int fiscalMonth) throws Exception {
        return PeriodicFilings.parse(new ObjectMapper().readTree("[" + item(name, "20270318") + "]")).get(0).key(fiscalMonth);
    }

    @Test
    @DisplayName("첨부만 고친 정정·접수 목록 실패·목록에 없는 회사는 종전 그대로다 — 추가 호출이 없다")
    void nothingChangesWithoutANewFiling() {
        everythingUpToThirdQuarter();
        filings = filing("[첨부정정]분기보고서 (2026.09)", "20261221");
        on(LocalDate.of(2026, 12, 28)).collect();
        assertThat(calls).as("첨부만 고쳤다 — 숫자는 그대로다").isEmpty();

        filings = "THROW";
        on(LocalDate.of(2026, 12, 28)).collect();
        assertThat(calls).as("목록을 못 받으면 기한이 지난 보고서만 묻는다 — 다 받아 둔 회사라 부를 것이 없다").isEmpty();

        filings = NO_DATA;
        on(LocalDate.of(2026, 12, 28)).collect();
        assertThat(calls).isEmpty();
    }
}
