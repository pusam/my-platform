package com.myplatform.backend.dartfinancial;

import com.myplatform.backend.dartfinancial.ControllingEarnings.ReportCode;
import com.myplatform.backend.dartfinancial.ControllingEarnings.ReportKey;
import com.myplatform.backend.dartfinancial.DartQuarterly.Prior;
import com.myplatform.backend.dartfinancial.DartQuarterly.Quarter;
import com.myplatform.backend.dartfinancial.DartQuarterly.Statement;
import com.myplatform.backend.dartfinancial.DartQuarterly.YearAgo;
import com.myplatform.backend.entity.StockQuarterlyFinancial;
import com.myplatform.backend.service.QuarterlyFinancials;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DART 보고서 → 개별 분기 — {@link DartQuarterly}(2026-11-05). KIS 분기는 연결재무제표 회사만 이어서 주므로(연결 2,083/2,095 최신,
 * 별도 11/488) 나머지 회사는 이 값이 유일한 최근 실적이다.
 */
class DartQuarterlyTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 11, 5);

    private static BigDecimal d(String v) {
        return v == null ? null : new BigDecimal(v);
    }

    private static Statement st(int year, ReportCode code, String fs, String revenue, String operating, String net) {
        return new Statement(new ReportKey(year, code), fs, d(revenue), d(operating), d(net));
    }

    private static Quarter q(List<Quarter> out, String period) {
        return out.stream().filter(x -> x.fiscalPeriod().equals(period)).findFirst().orElse(null);
    }

    private static StockQuarterlyFinancial row(String period, String revenue, String operating, String net, String source) {
        return StockQuarterlyFinancial.builder().stockCode("058470").fiscalPeriod(period)
                .periodEnd(java.time.YearMonth.parse(period.substring(0, 4) + "-" + period.substring(4)).atEndOfMonth())
                .revenue(d(revenue)).operatingProfit(d(operating)).netIncome(d(net))
                .cumulative(!StockQuarterlyFinancial.SOURCE_DART.equals(source)).source(source).build();
    }

    @Test
    @DisplayName("누적 보고서 → 개별 분기 — 2분기 = 반기 − 1분기, 3분기 = 3분기 누적 − 반기, 4분기 = 연간 − 3분기 누적")
    void cumulativeBecomesIndividual() {
        List<Quarter> out = DartQuarterly.individualQuarters(List.of(
                st(2025, ReportCode.Q1, "OFS", "100", "30", "20"),
                st(2025, ReportCode.H1, "OFS", "220", "70", "50"),
                st(2025, ReportCode.Q3, "OFS", "360", "120", "90"),
                st(2025, ReportCode.FY, "OFS", "500", "150", "100"),
                st(2026, ReportCode.Q1, "OFS", "130", "40", "30")));

        assertThat(out).extracting(Quarter::fiscalPeriod).containsExactly("202503", "202506", "202509", "202512", "202603");
        assertThat(q(out, "202503").revenue()).isEqualByComparingTo("100");
        assertThat(q(out, "202506").revenue()).isEqualByComparingTo("120");
        assertThat(q(out, "202509").operatingProfit()).isEqualByComparingTo("50");
        assertThat(q(out, "202512").revenue()).isEqualByComparingTo("140");
        assertThat(q(out, "202512").netIncome()).isEqualByComparingTo("10");
        assertThat(q(out, "202603").revenue()).isEqualByComparingTo("130");
        assertThat(q(out, "202512").periodEnd()).isEqualTo(LocalDate.of(2025, 12, 31));
    }

    @Test
    @DisplayName("1분기가 작년 연간보다 커도 회계연도를 틀리지 않는다 — KIS 경로는 '매출이 줄면 새 회계연도'로 짐작해 이런 회사를 잘못 뺀다")
    void hyperGrowthFirstQuarter() {
        List<Quarter> out = DartQuarterly.individualQuarters(List.of(
                st(2025, ReportCode.Q3, "OFS", "8", "1", "1"),
                st(2025, ReportCode.FY, "OFS", "10", "2", "2"),
                st(2026, ReportCode.Q1, "OFS", "12", "3", "3")));

        assertThat(q(out, "202603").revenue()).isEqualByComparingTo("12");
    }

    @Test
    @DisplayName("매출 행이 없는 회사(은행)도 영업이익·순이익 분기는 나온다 — 매출로 회계연도를 가르지 않기 때문")
    void noRevenueAccount() {
        List<Quarter> out = DartQuarterly.individualQuarters(List.of(
                st(2026, ReportCode.Q1, "OFS", null, "300", "200"),
                st(2026, ReportCode.H1, "OFS", null, "800", "500")));

        assertThat(q(out, "202606").revenue()).isNull();
        assertThat(q(out, "202606").operatingProfit()).isEqualByComparingTo("500");
    }

    @Test
    @DisplayName("§4c — 앞 누적이 없으면 그 분기를 모른다(반기 누적을 '2분기'로 쓰지 않는다)")
    void missingPreviousCumulative() {
        List<Quarter> out = DartQuarterly.individualQuarters(List.of(
                st(2026, ReportCode.H1, "OFS", "220", "70", "50"),
                st(2026, ReportCode.Q3, "OFS", "360", "120", "90")));

        assertThat(out).extracting(Quarter::fiscalPeriod).containsExactly("202609");
    }

    @Test
    @DisplayName("연결/별도가 다른 두 보고서는 빼지 않는다 — 정의가 다른 값의 차이는 분기 실적이 아니다")
    void differentBasisNotSubtracted() {
        List<Quarter> out = DartQuarterly.individualQuarters(List.of(
                st(2026, ReportCode.Q1, "OFS", "100", "10", "10"),
                st(2026, ReportCode.H1, "CFS", "900", "90", "90")));

        assertThat(out).extracting(Quarter::fiscalPeriod).containsExactly("202603");
    }

    @Test
    @DisplayName("한 칸만 없으면 그 칸만 모른다 — 다른 칸은 쓴다")
    void oneMissingFigure() {
        List<Quarter> out = DartQuarterly.individualQuarters(List.of(
                st(2026, ReportCode.Q1, "OFS", "100", null, "10"),
                st(2026, ReportCode.H1, "OFS", "220", "70", "50")));

        assertThat(q(out, "202606").operatingProfit()).isNull();
        assertThat(q(out, "202606").revenue()).isEqualByComparingTo("120");
    }

    @Test
    @DisplayName("재현(188260 실측): 재분류로 누적 매출이 줄면 그 분기를 모른다 — 2025 연간 153.54 < 3분기 누적 202.93 → 4분기 −49억이 아니다")
    void reclassifiedCumulativeIsUnknown() {
        List<Quarter> out = DartQuarterly.individualQuarters(List.of(
                st(2025, ReportCode.Q3, "OFS", "202.93", "-25.90", "-40"),
                st(2025, ReportCode.FY, "OFS", "153.54", "-43.74", "-72"),
                st(2026, ReportCode.Q1, "OFS", "33.10", "-8.72", "-9")));

        assertThat(out).extracting(Quarter::fiscalPeriod).containsExactly("202603");
    }

    private static DartControllingFinancial report(int year, String reprt, String fs, String revenue, String operating, String net,
                                                   String revenuePrev, String operatingPrev, String netPrev) {
        return DartControllingFinancial.builder().bsnsYear(year).reprtCode(reprt).fsDiv(fs).incomeParsed(true)
                .revenue(d(revenue)).operatingProfit(d(operating)).totalNetIncome(d(net))
                .revenuePrev(d(revenuePrev)).operatingProfitPrev(d(operatingPrev)).totalNetIncomePrev(d(netPrev)).build();
    }

    @Test
    @DisplayName("최근 4분기 = 최신 누적 + 직전 연간 − 전년 동기 누적 — 한화엔진: 분기 합은 2025 3분기(별도)·연간(연결)이 달라 못 만든다")
    void ttmFromReportsAcrossBasisChange() {
        BigDecimal[] ttm = DartQuarterly.ttm(List.of(
                report(2025, "11014", "OFS", "10032.28", "827.19", "600", null, null, null),
                report(2025, "11011", "CFS", "13710.57", "1300.66", "1738", null, null, null),
                report(2026, "11012", "CFS", "7074.59", "892.90", "861", "7058.82", "560.88", "500")), TODAY);

        assertThat(ttm[0]).isEqualByComparingTo("13726.34");   // 7,074.59 + 13,710.57 − 7,058.82
        assertThat(ttm[1]).isEqualByComparingTo("1632.68");
        assertThat(ttm[2]).isEqualByComparingTo("2099");
    }

    @Test
    @DisplayName("재분류해도 맞다 — 전년 동기를 최신 보고서의 비교 칸에서 읽어 옛 누적(162억)을 쓰지 않는다")
    void ttmUsesRestatedComparative() {
        BigDecimal[] ttm = DartQuarterly.ttm(List.of(
                report(2025, "11012", "OFS", "162.43", "-16.82", "-20", null, null, null),
                report(2025, "11011", "OFS", "153.54", "-43.74", "-72", null, null, null),
                report(2026, "11012", "OFS", "71.23", "-12.77", "-15", "81.00", "-21.00", "-25")), TODAY);

        assertThat(ttm[0]).isEqualByComparingTo("143.77");
    }

    @Test
    @DisplayName("최신이 사업보고서면 그 연간값 · §4c — 연결/별도가 다르거나 짝이 없거나 묵었으면 모른다 · 없는 칸은 그 칸만 모른다")
    void ttmEdges() {
        DartControllingFinancial fy = report(2025, "11011", "OFS", "400", "40", "30", null, null, null);
        assertThat(DartQuarterly.ttm(List.of(fy), LocalDate.of(2026, 4, 1))[0]).isEqualByComparingTo("400");
        assertThat(DartQuarterly.ttm(List.of(fy), TODAY)).as("2025 말 분기는 200일 넘었다").isNull();

        DartControllingFinancial h1 = report(2026, "11012", "CFS", "220", "70", "50", "200", "60", "40");
        assertThat(DartQuarterly.ttm(List.of(h1), TODAY)).as("직전 연간이 없다").isNull();
        assertThat(DartQuarterly.ttm(List.of(fy, h1), TODAY)).as("연결/별도가 다르다").isNull();

        DartControllingFinancial sameBasis = report(2026, "11012", "OFS", "220", "70", "50", null, "60", "40");
        BigDecimal[] partial = DartQuarterly.ttm(List.of(fy, sameBasis), TODAY);
        assertThat(partial[0]).as("비교 칸이 없는 항목만 모른다").isNull();
        assertThat(partial[1]).isEqualByComparingTo("50");
        assertThat(DartQuarterly.ttm(List.of(), TODAY)).isNull();
    }

    @Test
    @DisplayName("재현(진코스텍 실측): 자본 26조·시총 363억 — 단위를 잘못 공시한 보고서. 저 PBR 회사(87배)는 걸리지 않는다")
    void scaleSuspect() {
        assertThat(DartQuarterly.scaleSuspect(d("264212.03"), d("363"))).isTrue();
        assertThat(DartQuarterly.scaleSuspect(d("8721.7"), d("100"))).isFalse();
        assertThat(DartQuarterly.scaleSuspect(d("264212.03"), null)).as("시가총액을 모르면 판단하지 않는다").isFalse();
        assertThat(DartQuarterly.scaleSuspect(null, d("363"))).isFalse();
    }

    @Test
    @DisplayName("채울 종목 — KIS 분기가 끊긴 회사(0·0·0 행뿐) · 분기 행이 아예 없는 회사")
    void blankKisRowsNeedFill() {
        List<ReportKey> keys = ControllingEarnings.candidates(TODAY, DartQuarterly.REPORTS_TO_KEEP);

        assertThat(DartQuarterly.needsFill(List.of(), keys, TODAY)).isTrue();
        assertThat(DartQuarterly.needsFill(List.of(row("202606", "0", "0", "0", StockQuarterlyFinancial.SOURCE_KIS)), keys, TODAY)).isTrue();
    }

    @Test
    @DisplayName("채우지 않을 종목 — KIS 분기가 다 있는 회사. 곧 나올 연결 회사까지 호출하지 않는다")
    void completeKisRowsDoNotNeedFill() {
        List<ReportKey> keys = ControllingEarnings.candidates(TODAY, DartQuarterly.REPORTS_TO_KEEP);
        List<StockQuarterlyFinancial> rows = new ArrayList<>();
        for (ReportKey key : keys) {
            rows.add(row(DartQuarterly.fiscalPeriod(key), "100", "10", "10", StockQuarterlyFinancial.SOURCE_KIS));
        }

        assertThat(DartQuarterly.needsFill(rows, keys, TODAY)).isFalse();
        // 기한(8/14)이 막 지난 8/20 — KIS 가 아직 안 준 202606 은 빈 분기가 아니다
        LocalDate justAfterDue = LocalDate.of(2026, 8, 20);
        List<ReportKey> early = ControllingEarnings.candidates(justAfterDue, DartQuarterly.REPORTS_TO_KEEP);
        rows.removeIf(r -> r.getFiscalPeriod().equals("202606"));
        rows.add(row("202403", "100", "10", "10", StockQuarterlyFinancial.SOURCE_KIS));
        assertThat(DartQuarterly.needsFill(rows, early, justAfterDue)).isFalse();
    }

    @Test
    @DisplayName("이미 DART 로 채운 종목은 새 보고서를 기다리지 않는다 — 별도 회사는 KIS 에 영영 안 나온다")
    void dartRowsKeepFilling() {
        List<ReportKey> keys = ControllingEarnings.candidates(TODAY, DartQuarterly.REPORTS_TO_KEEP);

        assertThat(DartQuarterly.needsFill(List.of(row("202606", "100", "10", "10", StockQuarterlyFinancial.SOURCE_DART)), keys, TODAY)).isTrue();
    }

    @Test
    @DisplayName("저장 행 읽기 — DART 행은 누적 판정 없이 개별 분기, 같은 기간은 DART 가 이기고 KIS 빈 행은 분기가 아니다")
    void storedRowsReader() {
        List<StockQuarterlyFinancial> rows = List.of(
                row("202503", "100", "30", "20", StockQuarterlyFinancial.SOURCE_DART),
                row("202506", "120", "40", "30", StockQuarterlyFinancial.SOURCE_DART),
                row("202509", "0", "0", "0", StockQuarterlyFinancial.SOURCE_KIS));

        List<QuarterlyFinancials.Figures> out = QuarterlyFinancials.usableFromStored(rows);

        assertThat(out).extracting(QuarterlyFinancials.Figures::fiscalPeriod).containsExactly("202503", "202506");
        assertThat(out.get(1).revenue()).isEqualByComparingTo("120");
    }

    @Test
    @DisplayName("DART 행 4분기로 TTM 이 나온다 — KIS 경로였으면 판정 불가로 비었다")
    void ttmFromDartRows() {
        List<StockQuarterlyFinancial> rows = List.of(
                row("202509", "100", "10", "9", StockQuarterlyFinancial.SOURCE_DART),
                row("202512", "110", "20", "8", StockQuarterlyFinancial.SOURCE_DART),
                row("202603", "120", "30", "7", StockQuarterlyFinancial.SOURCE_DART),
                row("202606", "130", "40", "6", StockQuarterlyFinancial.SOURCE_DART));

        BigDecimal[] ttm = QuarterlyFinancials.ttmSum(QuarterlyFinancials.usableFromStored(rows));

        assertThat(ttm[0]).isEqualByComparingTo("460");
        assertThat(ttm[1]).isEqualByComparingTo("100");
        assertThat(ttm[2]).isEqualByComparingTo("30");
    }

    @Test
    @DisplayName("재무상태표 — 가장 최근 보고서의 값, 묵었거나 자본이 없으면 모른다")
    void latestBalance() {
        DartControllingFinancial oldReport = DartControllingFinancial.builder().bsnsYear(2025).reprtCode("11011")
                .incomeParsed(true).totalEquity(d("100")).totalAssets(d("150")).totalLiabilities(d("50"))
                .filedOn(LocalDate.of(2026, 3, 31)).build();
        DartControllingFinancial latest = DartControllingFinancial.builder().bsnsYear(2026).reprtCode("11012")
                .incomeParsed(true).totalEquity(d("120")).totalAssets(d("180")).totalLiabilities(d("60"))
                .filedOn(LocalDate.of(2026, 8, 14)).build();

        DartQuarterly.Balance balance = DartQuarterly.latestBalance(List.of(oldReport, latest), 12, TODAY);

        assertThat(balance.totalEquity()).isEqualByComparingTo("120");
        assertThat(balance.debtRatio()).isEqualByComparingTo("50.00");
        assertThat(DartQuarterly.latestBalance(List.of(oldReport), 12, TODAY)).isNull();   // 219일 전 접수
        assertThat(new DartQuarterly.Balance(d("-10"), d("90"), d("100")).debtRatio()).isNull();
    }

    // ------------------------------------------------------------------ 나중 보고서 기준 (2026-11-12, V77)
    // 반기·3분기 보고서의 3개월 금액으로 '그 앞 시점까지의 누적'을 다시 읽는다. 앞 보고서와 같으면 결과는 종전과 같다.

    private static Statement st(int year, ReportCode code, String fs, String revenue, String operating, String net,
                                String revenueQ, String operatingQ, String netQ) {
        return new Statement(new ReportKey(year, code), fs, d(revenue), d(operating), d(net), d(revenueQ), d(operatingQ), d(netQ));
    }

    @Test
    @DisplayName("실측 앤로보틱스(138360) — 1분기 보고서 값(23.85억·−1.11억)이 아니라 반기보고서 기준(누적 − 3개월)이 1분기다")
    void restatedFirstQuarterFollowsHalfYearReport() {
        // 저장 값(2026-11-12 운영): 1분기 보고서 매출 23.85·영업 −1.11·순이익 56.32 / 반기 누적 167.57·3.76·43.84(둘 다 별도).
        // 반기보고서의 3개월 칸은 아직 받지 않았다 — 공개 수치(2분기 매출 77억·영업이익 0억)를 넣어 재현한다. 순이익 3개월은 모르는 것으로 둔다.
        Statement q1 = st(2026, ReportCode.Q1, "OFS", "23.85", "-1.11", "56.32");
        Statement h1 = st(2026, ReportCode.H1, "OFS", "167.57", "3.76", "43.84", "77.00", "0.00", null);

        List<Quarter> own = DartQuarterly.individualQuarters(List.of(q1, h1));
        assertThat(q(own, "202603").operatingProfit()).as("종전: 1분기 적자").isEqualByComparingTo("-1.11");
        assertThat(q(own, "202606").revenue()).isEqualByComparingTo("143.72");
        assertThat(q(own, "202606").operatingProfit()).as("종전: 2분기 4.87억 흑자 — '흑자전환'으로 읽혔다").isEqualByComparingTo("4.87");

        List<Quarter> latest = DartQuarterly.latestBasisQuarters(List.of(q1, h1));
        assertThat(q(latest, "202603").revenue()).as("167.57 − 77.00").isEqualByComparingTo("90.57");
        assertThat(q(latest, "202603").operatingProfit()).as("1분기가 이미 흑자").isEqualByComparingTo("3.76");
        assertThat(q(latest, "202606").revenue()).isEqualByComparingTo("77.00");
        assertThat(q(latest, "202606").operatingProfit()).isEqualByComparingTo("0.00");
        // 3개월 칸이 없는 항목(순이익)은 앞 보고서 값 그대로
        assertThat(q(latest, "202603").netIncome()).isEqualByComparingTo("56.32");
        assertThat(q(latest, "202606").netIncome()).isEqualByComparingTo("-12.48");

        DartQuarterly.BasisDiff diff = DartQuarterly.basisDiff(own, latest);
        assertThat(diff.changed()).containsExactly("202603", "202606");
        assertThat(diff.added()).isEmpty();
        assertThat(diff.removed()).isEmpty();
    }

    @Test
    @DisplayName("3개월 칸이 앞 보고서와 맞으면(반올림 0.02억 안) 결과는 종전과 똑같다 — 대부분의 회사")
    void consistentThreeMonthChangesNothing() {
        List<Statement> reports = List.of(
                st(2025, ReportCode.Q3, "OFS", "300", "30", "24", "100.01", "10", "8"),   // 300 − 100.01 = 199.99 ≈ 반기 200
                st(2025, ReportCode.FY, "OFS", "420", "45", "36"),
                st(2026, ReportCode.Q1, "OFS", "110", "12", "9"),
                st(2026, ReportCode.H1, "OFS", "230", "26", "20", "120", "14.01", "11"),  // 26 − 14.01 = 11.99 ≈ 1분기 12
                st(2025, ReportCode.H1, "OFS", "200", "20", "16", "105", "11", "9"),
                st(2025, ReportCode.Q1, "OFS", "95", "9", "7"));

        List<Quarter> own = DartQuarterly.individualQuarters(reports);
        List<Quarter> latest = DartQuarterly.latestBasisQuarters(reports);

        assertThat(latest).isEqualTo(own);
        assertThat(DartQuarterly.basisDiff(own, latest).isEmpty()).isTrue();
        assertThat(q(latest, "202512").revenue()).as("4분기 = 연간 − 3분기 누적(사업보고서엔 3개월 칸이 없다)").isEqualByComparingTo("120");
    }

    @Test
    @DisplayName("3개월 칸이 누적과 같은 값이면(3개월 칸에 누적을 넣은 응답) 쓰지 않는다 — 앞 보고서가 0 이 아니라고 한다")
    void threeMonthEqualToCumulativeIsIgnored() {
        Statement q1 = st(2026, ReportCode.Q1, "OFS", "100", "10", "8");
        Statement h1 = st(2026, ReportCode.H1, "OFS", "220", "25", "20", "220", "25", "20");

        assertThat(DartQuarterly.latestBasisQuarters(List.of(q1, h1))).isEqualTo(DartQuarterly.individualQuarters(List.of(q1, h1)));
        // 앞 보고서가 없을 때도 '1분기 0'이라고 지어내지 않는다 — 종전대로 둘 다 모른다
        assertThat(DartQuarterly.latestBasisQuarters(List.of(h1))).isEmpty();
    }

    @Test
    @DisplayName("3개월 매출이 누적보다 크거나 음수면 두 칸의 기준이 다른 것 — 쓰지 않는다")
    void inconsistentThreeMonthIsIgnored() {
        Statement q1 = st(2026, ReportCode.Q1, "OFS", "100", "10", "8");
        Statement bigger = st(2026, ReportCode.H1, "OFS", "220", "25", "20", "300", "15", "12");
        Statement negative = st(2026, ReportCode.H1, "OFS", "220", "25", "20", "-5", "15", "12");

        assertThat(DartQuarterly.latestBasisQuarters(List.of(q1, bigger))).isEqualTo(DartQuarterly.individualQuarters(List.of(q1, bigger)));
        assertThat(DartQuarterly.latestBasisQuarters(List.of(q1, negative))).isEqualTo(DartQuarterly.individualQuarters(List.of(q1, negative)));
    }

    @Test
    @DisplayName("1분기 보고서가 없어도 반기보고서가 말해 준다 — 2분기 = 3개월, 1분기 = 누적 − 3개월(종전엔 둘 다 몰랐다)")
    void halfYearReportAloneGivesBothQuarters() {
        Statement h1 = st(2026, ReportCode.H1, "CFS", "220", "25", "20", "120", "14", "11");

        assertThat(DartQuarterly.individualQuarters(List.of(h1))).isEmpty();
        List<Quarter> latest = DartQuarterly.latestBasisQuarters(List.of(h1));
        assertThat(q(latest, "202603").revenue()).isEqualByComparingTo("100");
        assertThat(q(latest, "202603").operatingProfit()).isEqualByComparingTo("11");
        assertThat(q(latest, "202606").revenue()).isEqualByComparingTo("120");
        assertThat(q(latest, "202606").netIncome()).isEqualByComparingTo("11");
    }

    @Test
    @DisplayName("연중에 연결을 시작한 회사 — 연결 보고서로 앞 분기를 다시 읽지 않는다(범위가 다른 분기가 이웃하면 견줄 수 없다) = 종전과 같다")
    void basisChangeMidYearStaysAsBefore() {
        List<Statement> thirdQuarterConsolidated = List.of(
                st(2026, ReportCode.Q1, "OFS", "100", "10", "8"),
                st(2026, ReportCode.H1, "OFS", "220", "25", "20", "120", "15", "12"),
                st(2026, ReportCode.Q3, "CFS", "500", "60", "45", "200", "22", "17"));    // 연결 반기 누적은 300 — 별도 220 과 다르다
        List<Quarter> latest = DartQuarterly.latestBasisQuarters(thirdQuarterConsolidated);
        assertThat(latest).isEqualTo(DartQuarterly.individualQuarters(thirdQuarterConsolidated));
        assertThat(q(latest, "202609")).as("연결 3분기를 별도 2분기 옆에 두지 않는다").isNull();
        assertThat(q(latest, "202606").revenue()).as("별도 220 − 별도 100").isEqualByComparingTo("120");

        List<Statement> halfYearConsolidated = List.of(
                st(2026, ReportCode.Q1, "OFS", "100", "10", "8"),
                st(2026, ReportCode.H1, "CFS", "300", "38", "28", "170", "22", "17"));    // 연결 기준 1분기는 130 — 별도 100 과 다르다
        List<Quarter> latest2 = DartQuarterly.latestBasisQuarters(halfYearConsolidated);
        assertThat(latest2).isEqualTo(DartQuarterly.individualQuarters(halfYearConsolidated));
        assertThat(q(latest2, "202603").revenue()).as("1분기는 별도 보고서 값 그대로").isEqualByComparingTo("100");
        assertThat(q(latest2, "202606")).isNull();
    }

    @Test
    @DisplayName("3분기보고서가 반기 누적을 다시 적으면 3분기는 그 보고서의 3개월, 2분기는 반기보고서가 말한 값 그대로 — 다른 보고서의 누적끼리 빼지 않는다")
    void thirdQuarterReportRestatingHalfYearKeepsHalfYearReportSecondQuarter() {
        // 독립 검토(2026-11-12)의 반례: 3분기보고서가 중단영업을 재분류해 반기 누적을 220·45 → 150·22 로 다시 적었다(진짜 1분기 70·10, 2분기 80·12).
        // 다시 적은 반기에서 반기보고서 기준 1분기(100·30)를 빼면 2분기가 50·−8 이 된다 — 어느 보고서도 말하지 않은 값이다.
        List<Statement> reports = List.of(
                st(2026, ReportCode.Q1, "OFS", "100", "30", "24"),
                st(2026, ReportCode.H1, "OFS", "220", "45", "36", "120", "15", "12"),
                st(2026, ReportCode.Q3, "OFS", "240", "36", "29", "90", "14", "11"));

        List<Quarter> latest = DartQuarterly.latestBasisQuarters(reports);
        assertThat(q(latest, "202609").revenue()).isEqualByComparingTo("90");
        assertThat(q(latest, "202609").operatingProfit()).isEqualByComparingTo("14");
        assertThat(q(latest, "202606").revenue()).as("반기보고서의 3개월(220 − 100) — 50·−8 을 지어내지 않는다").isEqualByComparingTo("120");
        assertThat(q(latest, "202606").operatingProfit()).isEqualByComparingTo("15");
        assertThat(q(latest, "202603").revenue()).as("1분기는 반기보고서가 말한 대로").isEqualByComparingTo("100");

        DartQuarterly.BasisDiff diff = DartQuarterly.basisDiff(DartQuarterly.individualQuarters(reports), latest);
        assertThat(diff.changed()).as("종전 3분기 = 240 − 220 = 20").containsExactly("202609");
        assertThat(diff.removed()).isEmpty();
    }

    @Test
    @DisplayName("반기보고서가 없으면 3분기보고서로 2분기를 만들지 않는다 — 3분기만 그 보고서의 3개월로 안다")
    void missingHalfYearReportDoesNotInventSecondQuarter() {
        List<Statement> reports = List.of(
                st(2026, ReportCode.Q1, "OFS", "100", "10", "8"),
                st(2026, ReportCode.Q3, "OFS", "330", "30", "24", "130", "12", "9"));

        List<Quarter> latest = DartQuarterly.latestBasisQuarters(reports);
        assertThat(q(latest, "202603").revenue()).isEqualByComparingTo("100");
        assertThat(q(latest, "202606")).isNull();
        assertThat(q(latest, "202609").revenue()).isEqualByComparingTo("130");
    }

    // ------------------------------------------------------------------ 그 보고서가 적은 작년 같은 분기 (2026-12-28, V83)

    /** 비교 칸까지 아는 보고서 — 당기 값은 이 계산에 쓰이지 않는다. */
    private static Statement prior(int year, ReportCode code, String fs, String revenue, String operating, String net,
                                   String operatingQ, String netQ) {
        return new Statement(new ReportKey(year, code), fs, null, null, null, null, null, null,
                new Prior(d(revenue), d(operating), d(net), d(operatingQ), d(netQ)));
    }

    @Test
    @DisplayName("작년 같은 분기 — 1분기는 비교 누적, 반기·3분기는 비교 3개월 칸, 4분기는 비교 연간 − 3분기보고서의 비교 누적")
    void yearAgoComesFromTheReportOfThatQuarter() {
        Map<String, YearAgo> out = DartQuarterly.yearAgoQuarters(List.of(
                prior(2026, ReportCode.Q1, "CFS", "100", "30", "20", null, null),
                prior(2026, ReportCode.H1, "CFS", "220", "70", "50", "41", "29"),
                prior(2026, ReportCode.Q3, "CFS", "360", "120", "90", "61", "44"),
                prior(2026, ReportCode.FY, "CFS", "500", "150", "100", null, null)));

        assertThat(out).containsOnlyKeys("202603", "202606", "202609", "202612");
        assertThat(out.get("202603").operatingProfit()).isEqualByComparingTo("30");
        assertThat(out.get("202606").operatingProfit()).as("70 − 30 = 40 이 아니라 그 보고서가 적은 3개월").isEqualByComparingTo("41");
        assertThat(out.get("202609").operatingProfit()).as("120 − 70 = 50 이 아니라").isEqualByComparingTo("61");
        assertThat(out.get("202609").netIncome()).isEqualByComparingTo("44");
        assertThat(out.get("202612").operatingProfit()).isEqualByComparingTo("30");
        assertThat(out.get("202612").netIncome()).isEqualByComparingTo("10");
    }

    @Test
    @DisplayName("모르면 없다 — 3개월 칸을 안 읽은 반기·3분기, 0 으로 낸 빈칸, 누적을 3개월 칸에 적은 보고서, 앞 보고서와 구분이 다른 4분기")
    void unknownYearAgoIsAbsent() {
        assertThat(DartQuarterly.yearAgoQuarters(null)).isEmpty();
        assertThat(DartQuarterly.yearAgoQuarters(List.of(st(2026, ReportCode.Q3, "CFS", "360", "120", "90")))).isEmpty();
        assertThat(DartQuarterly.yearAgoQuarters(List.of(prior(2026, ReportCode.Q3, "CFS", "360", "120", "90", null, null)))).isEmpty();
        assertThat(DartQuarterly.yearAgoQuarters(List.of(prior(2026, ReportCode.H1, "CFS", "220", "70", "50", "0", "0")))).isEmpty();
        assertThat(DartQuarterly.yearAgoQuarters(List.of(prior(2026, ReportCode.Q3, "CFS", "360", "120", "90", "120", "44")))
                .get("202609")).as("영업이익만 누적이 적혔다").isEqualTo(new YearAgo(null, d("44")));
        assertThat(DartQuarterly.yearAgoQuarters(List.of(
                prior(2026, ReportCode.Q3, "OFS", "360", "120", "90", "40", "30"),
                prior(2026, ReportCode.FY, "CFS", "500", "150", "100", null, null)))).containsOnlyKeys("202609");
    }

    private static DartControllingFinancial filed(int bsnsYear, String code, String revenue, String operating, String net,
                                                  String revenuePrev, String operatingPrev, String netPrev) {
        return DartControllingFinancial.builder().stockCode("003610").bsnsYear(bsnsYear).reprtCode(code).fsDiv("OFS").status("OK")
                .revenue(bd(revenue)).operatingProfit(bd(operating)).totalNetIncome(bd(net))
                .revenuePrev(bd(revenuePrev)).operatingProfitPrev(bd(operatingPrev)).totalNetIncomePrev(bd(netPrev)).build();
    }

    private static BigDecimal bd(String v) {
        return v == null ? null : new BigDecimal(v);
    }

    @Test
    @DisplayName("사업보고서보다 먼저 나온 한 해 실적 → 4분기: 접수일 바로 앞에 끝난 회계연도(9월 결산도), 작년 값이 우리 사업보고서와 같을 때만")
    void fourthQuarterFromAnAnnualAnnouncement() {
        List<DartControllingFinancial> filed = List.of(filed(2025, "11011", "1000", "40", "30", "900", "35", "28"),
                filed(2026, "11014", "800", "30", "20", "760", "28", "22"));
        LocalDate announced = LocalDate.of(2026, 12, 1);
        DartQuarterly.AnnualResult year = new DartQuarterly.AnnualResult("OFS", bd("1100"), bd("25"), bd("35"), bd("1000"), bd("40"), bd("30"));

        DartQuarterly.FourthQuarter q = DartQuarterly.fourthQuarterOf(filed, 9, announced, year);

        assertThat(q.periodEnd()).isEqualTo(LocalDate.of(2026, 9, 30));
        assertThat(q.revenue()).isEqualByComparingTo("300");
        assertThat(q.operatingProfit()).isEqualByComparingTo("-5");
        assertThat(q.netIncome()).isEqualByComparingTo("15");
        assertThat(q.yearAgo().operatingProfit()).isEqualByComparingTo("12");
        assertThat(q.yearAgo().netIncome()).isEqualByComparingTo("8");

        assertThat(DartQuarterly.fourthQuarterOf(filed.subList(0, 1), 9, announced, year)).as("3분기 보고서가 없다").isNull();
        assertThat(DartQuarterly.fourthQuarterOf(filed, 9, LocalDate.of(2026, 9, 30), year)).as("아직 끝나지 않은 해의 것이 아니다").isNull();
        assertThat(DartQuarterly.fourthQuarterOf(filed, 9, announced,
                new DartQuarterly.AnnualResult("OFS", bd("1100"), bd("25"), bd("35"), bd("10"), bd("0.4"), bd("0.3")))).as("단위가 다르다").isNull();
        assertThat(DartQuarterly.fourthQuarterOf(filed, 9, announced,
                new DartQuarterly.AnnualResult("OFS", bd("700"), bd("25"), bd("35"), bd("1000"), bd("40"), bd("30")))).as("4분기 매출이 음수").isNull();
    }

    @Test
    @DisplayName("매출이 없는 회사(은행·보험)의 한 해 실적은 이익으로 맞춰 본다")
    void annualAnnouncementWithoutRevenue() {
        List<DartControllingFinancial> filed = List.of(filed(2025, "11011", null, "40", "30", null, "35", "28"),
                filed(2026, "11014", null, "30", "20", null, "28", "22"));
        DartQuarterly.AnnualResult year = new DartQuarterly.AnnualResult("OFS", bd("5000"), bd("45"), bd("33"), bd("4800"), bd("40"), bd("30"));
        DartQuarterly.FourthQuarter q = DartQuarterly.fourthQuarterOf(filed, 12, LocalDate.of(2027, 2, 10), year);
        assertThat(q.operatingProfit()).isEqualByComparingTo("15");
        assertThat(q.revenue()).as("3분기 누적 매출을 모른다").isNull();
        assertThat(DartQuarterly.sameFigure(null, bd("1"))).isFalse();
        assertThat(DartQuarterly.sameFigure(bd("1"), BigDecimal.ZERO)).isFalse();
    }
}
