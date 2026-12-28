package com.myplatform.backend.dartfinancial;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.myplatform.backend.dartfinancial.ControllingEarnings.Figures;
import com.myplatform.backend.dartfinancial.ControllingEarnings.Report;
import com.myplatform.backend.dartfinancial.ControllingEarnings.ReportCode;
import com.myplatform.backend.dartfinancial.ControllingEarnings.ReportKey;
import com.myplatform.backend.dartfinancial.ControllingEarnings.Ttm;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 지배주주 순이익 TTM — {@link ControllingEarnings}. 값은 2026-09-30 DART {@code fnlttSinglAcntAll} 실제 응답(원 단위).
 *
 * <p>다우기술(023590)은 연결 당기순이익의 56% 가 비지배지분(키움증권 소수주주) 몫이라, KIS 연결 순이익으로 만든 PER 이
 * 0.9 였다. 지배주주 기준 TTM 은 7,488.2억 — 네이버 분기 지배주주순이익 4개 합과 같다.
 */
class ControllingEarningsTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static String incomeRow(String sj, String id, String name, String amount, String addAmount) {
        return "{\"sj_div\":\"" + sj + "\",\"account_id\":\"" + id + "\",\"account_nm\":\"" + name + "\","
                + "\"thstrm_amount\":\"" + amount + "\",\"thstrm_add_amount\":\"" + addAmount + "\"}";
    }

    @Nested
    @DisplayName("매출·영업이익·자산·부채 — 분기를 KIS 가 주지 않는 회사를 채운다(2026-11-05)")
    class StatementParsing {

        @Test
        @DisplayName("표준 계정 — 분·반기는 누적 칸, 자산·부채는 시점 값")
        void standardAccounts() throws Exception {
            String json = "[" + incomeRow("CIS", "ifrs-full_Revenue", "매출액", "100000000", "220000000000") + ","
                    + incomeRow("CIS", "dart_OperatingIncomeLoss", "영업이익", "50000000", "70000000000") + ","
                    + "{\"sj_div\":\"BS\",\"account_id\":\"ifrs-full_Assets\",\"thstrm_amount\":\"600000000000\"},"
                    + "{\"sj_div\":\"BS\",\"account_id\":\"ifrs-full_Liabilities\",\"thstrm_amount\":\"100000000000\"}]";

            ControllingEarnings.Statement s = ControllingEarnings.parseStatement(list(json), ReportCode.H1);

            assertThat(s.revenue()).isEqualByComparingTo("2200");
            assertThat(s.operatingProfit()).isEqualByComparingTo("700");
            assertThat(s.totalAssets()).isEqualByComparingTo("6000");
            assertThat(s.totalLiabilities()).isEqualByComparingTo("1000");
        }

        @Test
        @DisplayName("전년 동기 누적은 이 보고서 자신의 비교 칸 — 분·반기는 누적 칸, 사업보고서는 전기 칸")
        void priorPeriodColumns() throws Exception {
            String row = "{\"sj_div\":\"CIS\",\"account_id\":\"ifrs-full_Revenue\",\"account_nm\":\"매출액\","
                    + "\"thstrm_amount\":\"100000000\",\"thstrm_add_amount\":\"220000000000\","
                    + "\"frmtrm_amount\":\"300000000000\",\"frmtrm_add_amount\":\"200000000000\"}";

            assertThat(ControllingEarnings.parseStatement(list("[" + row + "]"), ReportCode.H1).revenuePrev()).isEqualByComparingTo("2000");
            assertThat(ControllingEarnings.parseStatement(list("[" + row + "]"), ReportCode.FY).revenuePrev()).isEqualByComparingTo("3000");
        }

        @Test
        @DisplayName("사업보고서·1분기는 당기 칸 — 1분기는 누적 칸이 비어도 3개월이 곧 누적이다")
        void annualAndFirstQuarter() throws Exception {
            String json = "[" + incomeRow("IS", "ifrs-full_Revenue", "매출액", "400000000000", "") + "]";

            assertThat(ControllingEarnings.parseStatement(list(json), ReportCode.FY).revenue()).isEqualByComparingTo("4000");
            assertThat(ControllingEarnings.parseStatement(list(json), ReportCode.Q1).revenue()).isEqualByComparingTo("4000");
            assertThat(ControllingEarnings.parseStatement(list(json), ReportCode.H1).revenue()).as("반기의 누적 칸이 비면 모른다").isNull();
        }

        @Test
        @DisplayName("표준 계정이 없으면 정확히 같은 이름으로 — 공백 차이는 같은 이름이다")
        void byExactName() throws Exception {
            String json = "[" + incomeRow("CIS", "-표준계정코드 미사용-", "매 출 액", "100", "220000000000") + ","
                    + incomeRow("CIS", "-표준계정코드 미사용-", "영업이익(손실)", "50", "-70000000000") + "]";

            ControllingEarnings.Statement s = ControllingEarnings.parseStatement(list(json), ReportCode.H1);

            assertThat(s.revenue()).isEqualByComparingTo("2200");
            assertThat(s.operatingProfit()).isEqualByComparingTo("-700");
            assertThat(ControllingEarnings.foundByName(list(json))).isTrue();
        }

        @Test
        @DisplayName("'영업손실' 행은 쓰지 않는다 — 손실을 양수로 적는 행이라 흑자로 뒤집힌다. 상품매출액 같은 세부 행도 안 쓴다")
        void lossLabelNotUsed() throws Exception {
            String json = "[" + incomeRow("CIS", "-표준계정코드 미사용-", "영업손실", "50", "70000000000") + ","
                    + incomeRow("CIS", "-표준계정코드 미사용-", "상품매출액", "50", "70000000000") + "]";

            ControllingEarnings.Statement s = ControllingEarnings.parseStatement(list(json), ReportCode.H1);

            assertThat(s.operatingProfit()).isNull();
            assertThat(s.revenue()).isNull();
        }

        @Test
        @DisplayName("빈 응답 — 전부 모른다")
        void empty() throws Exception {
            ControllingEarnings.Statement s = ControllingEarnings.parseStatement(list("[]"), ReportCode.H1);

            assertThat(s.revenue()).isNull();
            assertThat(s.totalLiabilities()).isNull();
        }
    }

    private static JsonNode list(String json) throws Exception {
        return M.readTree(json);
    }

    /** 다우기술 2026 반기(연결) — 지배주주 귀속 순이익은 CIS 에만 있다. */
    private static final String DAOU_2026_H1 = "["
            + "{\"rcept_no\":\"20260814003900\",\"sj_div\":\"BS\",\"account_id\":\"ifrs-full_Equity\",\"account_nm\":\"자본총계\","
            + "\"thstrm_amount\":\"8400030034629\",\"frmtrm_amount\":\"7494224568073\"},"
            + "{\"rcept_no\":\"20260814003900\",\"sj_div\":\"BS\",\"account_id\":\"ifrs-full_EquityAttributableToOwnersOfParent\","
            + "\"account_nm\":\"지배기업소유주지분\",\"thstrm_amount\":\"3883281985289\",\"frmtrm_amount\":\"3446435267021\"},"
            + "{\"rcept_no\":\"20260814003900\",\"sj_div\":\"CIS\",\"account_id\":\"ifrs-full_ProfitLoss\",\"account_nm\":\"반기순이익\","
            + "\"thstrm_amount\":\"678203792305\",\"thstrm_add_amount\":\"1165367503401\",\"frmtrm_q_amount\":\"328369926570\","
            + "\"frmtrm_add_amount\":\"565842909578\"},"
            + "{\"rcept_no\":\"20260814003900\",\"sj_div\":\"CIS\",\"account_id\":\"ifrs-full_ProfitLossAttributableToOwnersOfParent\","
            + "\"account_nm\":\"지배기업소유주지분\",\"thstrm_amount\":\"281825969996\",\"thstrm_add_amount\":\"492382928525\","
            + "\"frmtrm_q_amount\":\"146633583747\",\"frmtrm_add_amount\":\"248744902085\"},"
            + "{\"rcept_no\":\"20260814003900\",\"sj_div\":\"CIS\",\"account_id\":\"ifrs-full_ComprehensiveIncomeAttributableToOwnersOfParent\","
            + "\"account_nm\":\"지배기업소유주지분\",\"thstrm_amount\":\"264000000000\",\"thstrm_add_amount\":\"512700000000\"}"
            + "]";

    /** 다우기술 2025 사업보고서(연결). */
    private static final String DAOU_2025_FY = "["
            + "{\"rcept_no\":\"20260318001606\",\"sj_div\":\"BS\",\"account_id\":\"ifrs-full_EquityAttributableToOwnersOfParent\","
            + "\"account_nm\":\"지배기업소유주지분\",\"thstrm_amount\":\"3446435267021\",\"frmtrm_amount\":\"2887288844494\"},"
            + "{\"rcept_no\":\"20260318001606\",\"sj_div\":\"CIS\",\"account_id\":\"ifrs-full_ProfitLossAttributableToOwnersOfParent\","
            + "\"account_nm\":\"지배기업소유주지분\",\"thstrm_amount\":\"505182368263\",\"frmtrm_amount\":\"355835455442\"}"
            + "]";

    @Nested
    @DisplayName("파싱")
    class Parse {

        @Test
        @DisplayName("통화 칸 — 재무제표 금액 행이 원화가 아니면 그 통화를, 원화·표시 없음이면 null 을 준다(공식 가이드 currency)")
        void foreignCurrency() throws Exception {
            String usd = "[{\"sj_div\":\"BS\",\"account_id\":\"ifrs-full_Equity\",\"thstrm_amount\":\"5100000000\",\"currency\":\"USD\"}]";
            String krw = "[{\"sj_div\":\"BS\",\"account_id\":\"ifrs-full_Equity\",\"thstrm_amount\":\"5100000000\",\"currency\":\"KRW\"}]";
            String none = "[{\"sj_div\":\"BS\",\"account_id\":\"ifrs-full_Equity\",\"thstrm_amount\":\"5100000000\"}]";
            String otherLine = "[{\"sj_div\":\"BS\",\"account_id\":\"ifrs-full_Equity\",\"currency\":\"KRW\"},"
                    + "{\"sj_div\":\"BS\",\"account_id\":\"dart_Something\",\"currency\":\"USD\"}]";

            assertThat(ControllingEarnings.foreignCurrency(list(usd))).isEqualTo("USD");
            assertThat(ControllingEarnings.foreignCurrency(list(krw))).isNull();
            assertThat(ControllingEarnings.foreignCurrency(list(none))).as("표시가 없으면 막을 근거가 없다").isNull();
            assertThat(ControllingEarnings.foreignCurrency(list(otherLine))).as("쓰지 않는 계정의 표시는 보지 않는다").isNull();
            assertThat(ControllingEarnings.foreignCurrency(null)).isNull();
        }

        @Test
        @DisplayName("다우기술 반기 — CIS 의 지배주주 귀속 순이익(누적·전년 동기 누적)과 지배지분 자본, 접수일")
        void daouHalfYear() throws Exception {
            Figures f = ControllingEarnings.parse(list(DAOU_2026_H1), ReportCode.H1, true);

            assertThat(f.ctrlNetIncome()).isEqualByComparingTo("4923.83");
            assertThat(f.ctrlNetIncomePrev()).isEqualByComparingTo("2487.45");
            assertThat(f.totalNetIncome()).as("비지배 포함 연결 순이익").isEqualByComparingTo("11653.68");
            assertThat(f.ctrlEquity()).isEqualByComparingTo("38832.82");
            assertThat(f.totalEquity()).isEqualByComparingTo("84000.30");
            assertThat(f.filedOn()).isEqualTo(LocalDate.of(2026, 8, 14));
        }

        @Test
        @DisplayName("포괄이익 귀속 계정(ComprehensiveIncome…)을 순이익으로 잡지 않는다 — 이름이 같아도 ID 가 다르다")
        void comprehensiveIncomeIsNotNetIncome() throws Exception {
            Figures f = ControllingEarnings.parse(list(DAOU_2026_H1), ReportCode.H1, true);
            assertThat(f.ctrlNetIncome()).isNotEqualByComparingTo("5127.00");
        }

        @Test
        @DisplayName("사업보고서는 연간값(thstrm_amount)과 전년 연간(frmtrm_amount)")
        void annualReport() throws Exception {
            Figures f = ControllingEarnings.parse(list(DAOU_2025_FY), ReportCode.FY, true);
            assertThat(f.ctrlNetIncome()).isEqualByComparingTo("5051.82");
            assertThat(f.ctrlNetIncomePrev()).isEqualByComparingTo("3558.35");
        }

        @Test
        @DisplayName("손익계산서(IS)에 있으면 IS 를 쓴다 — 삼성전자형")
        void incomeStatementPreferred() throws Exception {
            String json = "[{\"rcept_no\":\"20260814000001\",\"sj_div\":\"CIS\",\"account_id\":\"ifrs-full_ProfitLossAttributableToOwnersOfParent\","
                    + "\"thstrm_add_amount\":\"999900000000\",\"frmtrm_add_amount\":\"1\"},"
                    + "{\"rcept_no\":\"20260814000001\",\"sj_div\":\"IS\",\"account_id\":\"ifrs-full_ProfitLossAttributableToOwnersOfParent\","
                    + "\"thstrm_amount\":\"71269500000000\",\"thstrm_add_amount\":\"118370700000000\",\"frmtrm_add_amount\":\"50000000000000\"}]";
            Figures f = ControllingEarnings.parse(list(json), ReportCode.H1, true);
            assertThat(f.ctrlNetIncome()).isEqualByComparingTo("1183707.00");
            assertThat(f.ctrlNetIncomePrev()).isEqualByComparingTo("500000.00");
        }

        @Test
        @DisplayName("별도(OFS)는 비지배가 없다 — 지배주주 = 당기순이익·자본총계")
        void separateStatements() throws Exception {
            String json = "[{\"rcept_no\":\"20260813000100\",\"sj_div\":\"IS\",\"account_id\":\"ifrs-full_ProfitLoss\",\"account_nm\":\"반기순이익\","
                    + "\"thstrm_add_amount\":\"4500000000\",\"frmtrm_add_amount\":\"3000000000\"},"
                    + "{\"rcept_no\":\"20260813000100\",\"sj_div\":\"BS\",\"account_id\":\"ifrs-full_Equity\",\"thstrm_amount\":\"90000000000\"}]";
            Figures f = ControllingEarnings.parse(list(json), ReportCode.H1, false);
            assertThat(f.ctrlNetIncome()).isEqualByComparingTo("45.00");
            assertThat(f.ctrlNetIncomePrev()).isEqualByComparingTo("30.00");
            assertThat(f.ctrlEquity()).isEqualByComparingTo("900.00");
        }

        @Test
        @DisplayName("연결인데 표준 계정이 없으면 모른다(null) — 이름으로 추측하지 않는다")
        void nonStandardAccountsAreUnknown() throws Exception {
            String json = "[{\"rcept_no\":\"20260814000002\",\"sj_div\":\"CIS\",\"account_id\":\"-표준계정코드 미사용-\","
                    + "\"account_nm\":\"지배기업소유주지분\",\"thstrm_add_amount\":\"100000000000\"}]";
            Figures f = ControllingEarnings.parse(list(json), ReportCode.H1, true);
            assertThat(f.ctrlNetIncome()).isNull();
            assertThat(f.ctrlEquity()).isNull();
        }

        @Test
        @DisplayName("1분기는 누적 칸이 비어도 3개월 값이 곧 누적")
        void firstQuarterFallsBackToThreeMonths() throws Exception {
            String json = "[{\"rcept_no\":\"20260515000003\",\"sj_div\":\"IS\",\"account_id\":\"ifrs-full_ProfitLossAttributableToOwnersOfParent\","
                    + "\"thstrm_amount\":\"21060000000\",\"frmtrm_q_amount\":\"10210000000\"}]";
            Figures f = ControllingEarnings.parse(list(json), ReportCode.Q1, true);
            assertThat(f.ctrlNetIncome()).isEqualByComparingTo("210.60");
            assertThat(f.ctrlNetIncomePrev()).isEqualByComparingTo("102.10");
        }

        @Test
        @DisplayName("빈 값·'-'·숫자 아님은 모름(null)이지 0 이 아니다")
        void blankAmountIsUnknown() {
            assertThat(ControllingEarnings.eok("")).isNull();
            assertThat(ControllingEarnings.eok("-")).isNull();
            assertThat(ControllingEarnings.eok("abc")).isNull();
            assertThat(ControllingEarnings.eok("1,234,500,000,000")).isEqualByComparingTo("12345.00");
            assertThat(ControllingEarnings.eok("-50000000")).isEqualByComparingTo("-0.50");
        }
    }

    /** 표준 계정을 쓰지 않는 회사의 순이익 줄(2026-12-28) — 줄 이름은 DART 공개 뷰어에서 본 그대로, 금액은 당기 것만 실제 값이다. */
    @Nested
    @DisplayName("표준 계정이 없는 회사의 순이익")
    class NetIncomeWithoutStandardAccount {

        private static final String OWN = "-표준계정코드 미사용-";

        private static String row(String sj, String id, String name, String quarter, String cumulative, String prevQuarter, String prev) {
            return "{\"rcept_no\":\"20261116000001\",\"sj_div\":\"" + sj + "\",\"account_id\":\"" + id + "\",\"account_nm\":\"" + name + "\","
                    + "\"thstrm_amount\":\"" + quarter + "\",\"thstrm_add_amount\":\"" + cumulative + "\","
                    + "\"frmtrm_q_amount\":\"" + prevQuarter + "\",\"frmtrm_add_amount\":\"" + prev + "\"}";
        }

        @Test
        @DisplayName("회사가 만든 이름이라도 '분기순이익(손실)' 처럼 정확히 순이익이면 읽는다 — 누적·전년 동기·3개월(DH오토넥스)")
        void byName() throws Exception {
            for (String name : List.of("분기순이익(손실)", "당기순이익(손실)", "분기연결순이익(손실)", "연결분기순이익(손실)", "연결당기순이익",
                    "반기순이익", "Ⅸ.분기순이익(손실)", "Ⅵ. 당기순이익(손실)", "XI. 반기순이익", "당기순이익의 귀속")) {
                JsonNode list = list("[" + row("CIS", OWN, name, "-903820561", "-5473127185", "2887000000", "3860000000") + "]");

                assertThat(ControllingEarnings.parse(list, ReportCode.Q3, true).totalNetIncome()).as(name).isEqualByComparingTo("-54.73");
                ControllingEarnings.Statement s = ControllingEarnings.parseStatement(list, ReportCode.Q3);
                assertThat(s.netIncomePrev()).as(name).isEqualByComparingTo("38.60");
                assertThat(s.netIncomeQuarter()).as(name).isEqualByComparingTo("-9.04");
                assertThat(ControllingEarnings.foundByName(list)).as(name).isTrue();
            }
        }

        @Test
        @DisplayName("별도 회사는 그 줄이 곧 지배주주 순이익이다(대성미생물) — 연결 회사의 지배주주 몫은 이름으로 짐작하지 않는다")
        void separateFilerControllingIsNetIncome() throws Exception {
            JsonNode list = list("[" + row("CIS", OWN, "Ⅸ.분기순이익(손실)", "100000000", "-900000000", "0", "355000000") + "]");

            assertThat(ControllingEarnings.parse(list, ReportCode.Q3, false).ctrlNetIncome()).isEqualByComparingTo("-9");
            assertThat(ControllingEarnings.parse(list, ReportCode.Q3, false).ctrlNetIncomePrev()).isEqualByComparingTo("3.55");
            assertThat(ControllingEarnings.parse(list, ReportCode.Q3, true).ctrlNetIncome()).isNull();
        }

        @Test
        @DisplayName("'순손실'만 적은 줄·세부 줄은 쓰지 않는다 — 손실을 양수로 적는 회사가 있고, 계속영업·지배주주 몫은 전체가 아니다")
        void otherRowsAreNotNetIncome() throws Exception {
            for (String name : List.of("분기순손실", "반기순손실귀속", "법인세비용차감전순이익(손실)", "계속영업당기순이익(손실)", "중단영업당기순이익",
                    "지배기업의 소유주에게 귀속되는 당기순이익(손실)", "비지배지분에 귀속되는 당기순이익(손실)", "기본주당순이익", "분기순이익조정")) {
                JsonNode list = list("[" + row("CIS", OWN, name, "100", "500000000000", "100", "300000000000") + "]");

                assertThat(ControllingEarnings.parse(list, ReportCode.Q3, true).totalNetIncome()).as(name).isNull();
            }
        }

        @Test
        @DisplayName("금액 없는 머리줄은 건너뛰고 금액 있는 줄을 읽는다. 표준 계정이 있으면 표준 계정이 먼저다")
        void headingWithoutAmountIsSkipped() throws Exception {
            JsonNode heading = list("[" + row("CIS", OWN, "당기순이익(손실)", "", "", "", "") + ","
                    + row("CIS", OWN, "당기순이익(손실)의 귀속", "804208493", "1995195140", "1154904000", "1894000000") + "]");
            JsonNode standard = list("[" + row("CIS", OWN, "당기순이익(손실)", "1", "100000000", "1", "100000000") + ","
                    + row("CIS", "ifrs-full_ProfitLoss", "당기순이익(손실)", "1", "700000000", "1", "600000000") + "]");

            assertThat(ControllingEarnings.parse(heading, ReportCode.H1, true).totalNetIncome()).isEqualByComparingTo("19.95");
            assertThat(ControllingEarnings.parse(standard, ReportCode.H1, true).totalNetIncome()).isEqualByComparingTo("7");
        }

        /** 대한제강 2026년 3분기 — 순이익 합계 줄이 없고 계속영업·중단영업을 따로 적는다. 지배주주 몫도 같다. */
        @Test
        @DisplayName("합계 줄이 없는 회사(대한제강)는 계속영업 + 중단영업 — 작년 연간 이익으로 만든 PER 이 붙어 있었다")
        void continuingPlusDiscontinued() throws Exception {
            String continuing = row("IS", "ifrs-full_ProfitLossFromContinuingOperations", "계속영업이익(손실)",
                    "-3814483873", "6631047163", "14000000000", "31600000000");
            String discontinued = row("IS", "ifrs-full_ProfitLossFromDiscontinuedOperations", "중단영업이익(손실)",
                    "19364082", "-1392215615", "-50000000", "-153000000");
            String ctrlContinuing = row("IS", "ifrs-full_IncomeFromContinuingOperationsAttributableToOwnersOfParent", "계속영업이익(손실)",
                    "-3000000000", "7000000000", "13000000000", "30100000000");
            String ctrlDiscontinued = row("IS", "ifrs-full_IncomeFromDiscontinuedOperationsAttributableToOwnersOfParent", "중단영업이익(손실)",
                    "10000000", "-1000000000", "-40000000", "-42000000");

            JsonNode list = list("[" + String.join(",", continuing, discontinued, ctrlContinuing, ctrlDiscontinued) + "]");
            Figures f = ControllingEarnings.parse(list, ReportCode.Q3, true);
            ControllingEarnings.Statement s = ControllingEarnings.parseStatement(list, ReportCode.Q3);

            assertThat(f.totalNetIncome()).isEqualByComparingTo("52.39");
            assertThat(s.netIncomePrev()).isEqualByComparingTo("314.47");
            assertThat(s.netIncomeQuarter()).isEqualByComparingTo("-37.95");
            assertThat(f.ctrlNetIncome()).isEqualByComparingTo("60");
            assertThat(f.ctrlNetIncomePrev()).isEqualByComparingTo("300.58");

            JsonNode onlyContinuing = list("[" + continuing + "," + ctrlContinuing + "]");
            assertThat(ControllingEarnings.parse(onlyContinuing, ReportCode.Q3, true).totalNetIncome())
                    .as("중단영업을 모르면 전체도 모른다").isNull();
            assertThat(ControllingEarnings.parse(onlyContinuing, ReportCode.Q3, true).ctrlNetIncome()).isNull();
        }
    }

    @Nested
    @DisplayName("TTM")
    class TtmCalc {

        private final LocalDate today = LocalDate.of(2026, 9, 30);
        private final ReportKey h1 = new ReportKey(2026, ReportCode.H1);
        private final ReportKey fy = new ReportKey(2025, ReportCode.FY);

        private Report daouH1() {
            return new Report(h1, "CFS", new BigDecimal("4923.83"), new BigDecimal("2487.45"),
                    new BigDecimal("38832.82"), LocalDate.of(2026, 8, 14));
        }

        private Report daouFy() {
            return new Report(fy, "CFS", new BigDecimal("5051.82"), new BigDecimal("3558.35"),
                    new BigDecimal("34464.35"), LocalDate.of(2026, 3, 18));
        }

        @Test
        @DisplayName("다우기술 — 4,923.83 + 5,051.82 − 2,487.45 = 7,488.20억(네이버 분기 지배주주순이익 4개 합과 같다)")
        void daou() {
            Ttm t = ControllingEarnings.ttm(List.of(daouFy(), daouH1()), "12", today);
            assertThat(t.netIncome()).isEqualByComparingTo("7488.20");
            assertThat(t.equity()).as("최신 보고서의 지배지분 자본").isEqualByComparingTo("38832.82");
            assertThat(t.basedOn()).isEqualTo(h1);
        }

        @Test
        @DisplayName("최신이 사업보고서면 그 연간값이 TTM")
        void annualIsTtm() {
            Ttm t = ControllingEarnings.ttm(List.of(daouFy()), "12", LocalDate.of(2026, 4, 10));
            assertThat(t.netIncome()).isEqualByComparingTo("5051.82");
        }

        @Test
        @DisplayName("직전 사업보고서가 없으면 순이익은 모른다 — 자본은 최신 보고서 것으로 안다")
        void missingPriorAnnual() {
            Ttm t = ControllingEarnings.ttm(List.of(daouH1()), "12", today);
            assertThat(t.netIncome()).isNull();
            assertThat(t.equity()).isEqualByComparingTo("38832.82");
        }

        @Test
        @DisplayName("연결/별도가 다른 두 보고서는 섞지 않는다")
        void mixedStatementKindsAreUnknown() {
            Report fyOfs = new Report(fy, "OFS", new BigDecimal("5051.82"), new BigDecimal("3558.35"),
                    null, LocalDate.of(2026, 3, 18));
            assertThat(ControllingEarnings.ttm(List.of(fyOfs, daouH1()), "12", today).netIncome()).isNull();
        }

        @Test
        @DisplayName("최신 보고서가 200일 넘게 묵었으면 모른다")
        void staleLatestIsUnknown() {
            assertThat(ControllingEarnings.ttm(List.of(daouFy(), daouH1()), "12", LocalDate.of(2027, 3, 10))).isNull();
        }

        @Test
        @DisplayName("적자도 산술 그대로 — 부호를 바꾸거나 0 으로 만들지 않는다")
        void lossesAreArithmetic() {
            Report lossH1 = new Report(h1, "CFS", new BigDecimal("-120.00"), new BigDecimal("30.00"),
                    new BigDecimal("500.00"), LocalDate.of(2026, 8, 14));
            Report lossFy = new Report(fy, "CFS", new BigDecimal("-40.00"), null, null, LocalDate.of(2026, 3, 18));
            assertThat(ControllingEarnings.ttm(List.of(lossFy, lossH1), "12", today).netIncome()).isEqualByComparingTo("-190.00");
        }

        @Test
        @DisplayName("보고서가 없으면 null")
        void nothing() {
            assertThat(ControllingEarnings.ttm(List.of(), "12", today)).isNull();
        }

        @Test
        @DisplayName("3월 결산(동원모빌리티 실측) — 짝이 어긋나 296억이 나오던 것을 모름으로. 자본은 시점 값이라 쓴다")
        void nonDecemberFiscalYearIsUnknown() {
            // 2026-09-30 운영 저장값: '2026 1분기'(4~6월, 8/14 접수)와 '2025 사업보고서'(2025년 3월 결산, 2025-06-18 접수).
            // 12월 결산 짝(직전 연도 사업보고서)을 그대로 쓰면 139.22 + 211.64 − 54.71 = 296.15 — 실제 최근 4분기
            // 지배주주 순이익은 475억(네이버)이라 PER 1.3 이 2.1 로 틀렸다. 필요한 2026년 3월 결산 보고서는 12월 기준
            // 조회 계획에서 아예 빠진다.
            Report q1 = new Report(new ReportKey(2026, ReportCode.Q1), "CFS", new BigDecimal("139.22"),
                    new BigDecimal("54.71"), new BigDecimal("1947.90"), LocalDate.of(2026, 8, 14));
            Report fyMar2025 = new Report(new ReportKey(2025, ReportCode.FY), "CFS", new BigDecimal("211.64"),
                    new BigDecimal("182.81"), new BigDecimal("1329.62"), LocalDate.of(2025, 6, 18));

            Ttm t = ControllingEarnings.ttm(List.of(fyMar2025, q1), "03", today);

            assertThat(t.netIncome()).isNull();
            assertThat(t.equity()).as("최신 보고서 기준 지배지분 자본은 결산월과 무관").isEqualByComparingTo("1947.90");
        }

        @Test
        @DisplayName("결산월을 모르면 순이익도 모른다 — 12월로 가정하지 않는다")
        void unknownFiscalMonthIsUnknown() {
            Ttm t = ControllingEarnings.ttm(List.of(daouFy(), daouH1()), null, today);
            assertThat(t.netIncome()).isNull();
            assertThat(t.equity()).isEqualByComparingTo("38832.82");
        }
    }

    @Nested
    @DisplayName("조회 계획 — 제출 기한이 지난 보고서부터")
    class Candidates {

        @Test
        @DisplayName("9/30 — 반기(기한 8/14)가 최신, 3분기(기한 11/14)는 아직")
        void endOfSeptember() {
            assertThat(ControllingEarnings.candidates(LocalDate.of(2026, 9, 30), 4)).containsExactly(
                    new ReportKey(2026, ReportCode.H1), new ReportKey(2026, ReportCode.Q1),
                    new ReportKey(2025, ReportCode.FY), new ReportKey(2025, ReportCode.Q3));
        }

        @Test
        @DisplayName("기한 당일부터 후보 — 8/13 엔 1분기가 최신, 8/14 엔 반기")
        void dueDateBoundary() {
            assertThat(ControllingEarnings.candidates(LocalDate.of(2026, 8, 13), 1))
                    .containsExactly(new ReportKey(2026, ReportCode.Q1));
            assertThat(ControllingEarnings.candidates(LocalDate.of(2026, 8, 14), 1))
                    .containsExactly(new ReportKey(2026, ReportCode.H1));
        }

        @Test
        @DisplayName("사업보고서 기한은 3/31 — 3/30 엔 전년 3분기가 최신")
        void annualDue() {
            assertThat(ControllingEarnings.candidates(LocalDate.of(2026, 3, 30), 1))
                    .containsExactly(new ReportKey(2025, ReportCode.Q3));
            assertThat(ControllingEarnings.candidates(LocalDate.of(2026, 3, 31), 1))
                    .containsExactly(new ReportKey(2025, ReportCode.FY));
        }

        @Test
        @DisplayName("TTM 짝 — 분·반기의 직전 사업보고서")
        void priorAnnual() {
            assertThat(new ReportKey(2026, ReportCode.H1).priorAnnual()).isEqualTo(new ReportKey(2025, ReportCode.FY));
            assertThat(new ReportKey(2025, ReportCode.FY).priorAnnual()).isNull();
        }
    }

    @Test
    @DisplayName("작년 같은 3개월(frmtrm_q_amount, V83) — 반기·3분기 손익 행에서, 작년 누적 칸도 있을 때만. 실측 한화시스템 3분기 1,175.2억")
    void previousThreeMonthAmount() throws Exception {
        String income = "{\"sj_div\":\"IS\",\"account_id\":\"%s\",\"thstrm_amount\":\"99150000000\",\"thstrm_add_amount\":\"250000000000\","
                + "\"frmtrm_q_amount\":\"%s\",\"frmtrm_add_amount\":\"%s\"}";
        com.fasterxml.jackson.databind.JsonNode list = new com.fasterxml.jackson.databind.ObjectMapper().readTree("["
                + income.formatted("dart_OperatingIncomeLoss", "117520000000", "210000000000") + ","
                + income.formatted("ifrs-full_ProfitLoss", "80000000000", "") + "]");

        ControllingEarnings.Statement s = ControllingEarnings.parseStatement(list, ReportCode.Q3);
        assertThat(s.operatingProfitQuarterPrev()).isEqualByComparingTo("1175.20");
        assertThat(s.operatingProfitQuarter()).isEqualByComparingTo("991.50");
        assertThat(s.netIncomeQuarterPrev()).as("작년 누적 칸이 비면 3개월인지 누적인지 모른다").isNull();
        assertThat(ControllingEarnings.previousThreeMonth(list.get(0), ReportCode.H1)).isEqualByComparingTo("1175.20");
        assertThat(ControllingEarnings.previousThreeMonth(list.get(0), ReportCode.Q1)).as("1분기는 작년 누적이 곧 3개월").isNull();
        assertThat(ControllingEarnings.previousThreeMonth(list.get(0), ReportCode.FY)).isNull();
        assertThat(ControllingEarnings.previousThreeMonth(null, ReportCode.H1)).isNull();
    }

    @Test
    @DisplayName("3개월 금액(V77) — 반기·3분기 보고서의 thstrm_amount, 누적 칸이 있을 때만. 1분기·사업보고서는 두지 않는다")
    void threeMonthAmount() throws Exception {
        // 다우기술 2026 반기 실제 값: 3개월 6,782억 · 누적 1조 1,653억
        String row = "{\"sj_div\":\"CIS\",\"account_id\":\"ifrs-full_ProfitLoss\","
                + "\"thstrm_amount\":\"678203792305\",\"thstrm_add_amount\":\"1165367503401\"}";
        JsonNode node = M.readTree(row);
        assertThat(ControllingEarnings.threeMonth(node, ReportCode.H1)).isEqualByComparingTo("6782.04");
        assertThat(ControllingEarnings.threeMonth(node, ReportCode.Q3)).isEqualByComparingTo("6782.04");
        assertThat(ControllingEarnings.cumulative(node, ReportCode.H1)).isEqualByComparingTo("11653.68");
        assertThat(ControllingEarnings.threeMonth(node, ReportCode.Q1)).as("1분기는 3개월이 곧 누적").isNull();
        assertThat(ControllingEarnings.threeMonth(node, ReportCode.FY)).as("사업보고서엔 3개월 칸이 없다").isNull();
        assertThat(ControllingEarnings.threeMonth(null, ReportCode.H1)).isNull();

        // 누적 칸이 비어 있으면 thstrm_amount 가 3개월인지 누적인지 모른다 — 쓰지 않는다
        JsonNode noCumulative = M.readTree("{\"sj_div\":\"CIS\",\"account_id\":\"ifrs-full_ProfitLoss\",\"thstrm_amount\":\"678203792305\"}");
        assertThat(ControllingEarnings.threeMonth(noCumulative, ReportCode.H1)).isNull();

        String list = "[{\"rcept_no\":\"20260814000001\",\"sj_div\":\"IS\",\"account_id\":\"ifrs-full_Revenue\","
                + "\"thstrm_amount\":\"7700000000\",\"thstrm_add_amount\":\"16757000000\"},"
                + "{\"sj_div\":\"IS\",\"account_id\":\"dart_OperatingIncomeLoss\",\"thstrm_amount\":\"-11000000\",\"thstrm_add_amount\":\"376000000\"}]";
        ControllingEarnings.Statement s = ControllingEarnings.parseStatement(M.readTree(list), ReportCode.H1);
        assertThat(s.revenue()).isEqualByComparingTo("167.57");
        assertThat(s.revenueQuarter()).isEqualByComparingTo("77.00");
        assertThat(s.operatingProfitQuarter()).isEqualByComparingTo("-0.11");
        assertThat(s.netIncomeQuarter()).as("계정이 없으면 모른다").isNull();
    }
}
