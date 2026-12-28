package com.myplatform.backend.dartfinancial;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 최근 4분기(최신 누적 + 직전 연간 − 전년 동기 누적)에서 <b>빼는 값이 직전 연간과 같은 회사 범위인가</b>(2026-12-24, §4c.67). 숫자는 운영 실측(억원).
 *
 * <p>12/24 08:30 '마법의 공식' 알림 2위가 앤씨앤(영업이익 134억·PER 1.7)이었다 — 실제는 영업적자 13억·순손실 81억. 올해 별도만 내게 된 회사라 최신
 * 보고서의 비교 칸이 작년 <b>연결</b> 누적인데 직전 연간은 별도라, 남의 적자를 빼서 흑자가 됐다.
 */
class TtmPriorPeriodTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 24);

    /** 보고서 한 건 — {매출, 영업이익, 순이익(비지배 포함), 지배주주 순이익} 과 그 보고서의 비교 칸(없으면 null). */
    private static DartControllingFinancial report(int year, String reprt, String fs, String[] now, String[] comparative) {
        String[] c = comparative == null ? new String[4] : comparative;
        return DartControllingFinancial.builder().stockCode("000000").bsnsYear(year).reprtCode(reprt).fsDiv(fs).incomeParsed(true)
                .status(DartControllingFinancial.STATUS_OK).filedOn(LocalDate.of("11011".equals(reprt) ? year + 1 : year, "11011".equals(reprt) ? 3 : 11, 14))
                .revenue(d(now[0])).operatingProfit(d(now[1])).totalNetIncome(d(now[2])).ctrlNetIncome(d(now[3]))
                .revenuePrev(d(c[0])).operatingProfitPrev(d(c[1])).totalNetIncomePrev(d(c[2])).ctrlNetIncomePrev(d(c[3])).build();
    }

    private static BigDecimal d(String v) {
        return v == null ? null : new BigDecimal(v);
    }

    private static String[] of(String... v) {
        return v;
    }

    private static BigDecimal controlling(List<DartControllingFinancial> reports) {
        ControllingEarnings.Ttm t = ControllingEarnings.ttm(
                reports.stream().map(r -> r.toReport(12)).toList(), "12", TODAY);
        return t == null ? null : t.netIncome();
    }

    @Test
    @DisplayName("재현(앤씨앤) — 별도 연간에서 작년 '연결' 누적을 빼지 않는다: 연간 매출 630억 < 비교 칸 754억이고 그때 낸 보고서(475억)와도 다르다")
    void comparativeOfAnotherScopeIsNotSubtracted() {
        List<DartControllingFinancial> reports = List.of(
                report(2025, "11014", "OFS", of("474.76", "-16.32", "-40.85", "-40.85"), null),
                report(2025, "11011", "OFS", of("630.13", "-22.66", "-117.27", "-117.27"), null),
                report(2026, "11014", "OFS", of("468.88", "-6.34", "-4.86", "-4.86"), of("754.15", "-163.28", "-215.79", "-215.79")));

        assertThat(DartQuarterly.ttm(reports, TODAY)).as("영업이익 134.28억은 없는 흑자다 — 모르면 분기 합이 대신한다").isNull();
        assertThat(controlling(reports)).as("지배주주 순이익 93.66억도 없다").isNull();
    }

    @Test
    @DisplayName("전년 보고서가 없으면 — 연간 매출이 비교 칸보다 작은 짝은 같은 범위라고 볼 근거가 없다")
    void impossiblePairWithoutThePriorYearReport() {
        List<DartControllingFinancial> reports = List.of(
                report(2025, "11011", "OFS", of("630.13", "-22.66", "-117.27", "-117.27"), null),
                report(2026, "11014", "OFS", of("468.88", "-6.34", "-4.86", "-4.86"), of("754.15", "-163.28", "-215.79", "-215.79")));

        assertThat(DartQuarterly.ttm(reports, TODAY)).isNull();
        assertThat(controlling(reports)).isNull();
    }

    @Test
    @DisplayName("연간 매출이 비교 칸보다 작아도 그때 낸 보고서와 비교 칸이 같으면 그대로 쓴다 — 우리기술투자(투자회사)는 4분기 영업수익이 실제로 음수다")
    void realNegativeQuarterIsKept() {
        List<DartControllingFinancial> reports = List.of(
                report(2025, "11014", "CFS", of("1960.04", null, "1445.33", "1445.33"), null),
                report(2025, "11011", "CFS", of("1628.67", null, "1105.45", "1105.45"), null),
                report(2026, "11014", "CFS", of("1098.16", null, "721.08", "721.08"), of("1960.04", null, "1445.33", "1445.33")));

        assertThat(DartQuarterly.ttm(reports, TODAY)[2]).isEqualByComparingTo("381.20");
        assertThat(controlling(reports)).isEqualByComparingTo("381.20");
    }

    @Test
    @DisplayName("재현(휴메딕스) — 올해 연결을 시작했어도 비교 칸이 작년 별도 보고서와 같으면 별도 연간과 이어진다: 순이익 253.49억(네이버 253)")
    void firstConsolidatedYearContinuesTheSeparateAnnual() {
        List<DartControllingFinancial> reports = List.of(
                report(2025, "11014", "OFS", of("1240.32", "311.99", "439.77", "439.77"), null),
                report(2025, "11011", "OFS", of("1700.53", "423.29", "517.86", "517.86"), null),
                report(2026, "11014", "CFS", of("1411.67", "305.85", "175.40", null), of("1240.32", "311.99", "439.77", null)));

        BigDecimal[] ttm = DartQuarterly.ttm(reports, TODAY);

        assertThat(ttm[0]).isEqualByComparingTo("1871.88");
        assertThat(ttm[1]).isEqualByComparingTo("417.15");
        assertThat(ttm[2]).as("한 분기 전 값 459.09 로 PER 5.7 이 나가던 것").isEqualByComparingTo("253.49");
        assertThat(controlling(reports)).as("지배주주 계정이 없으면 지배주주 순이익은 모른다").isNull();
    }

    @Test
    @DisplayName("재현(유바이오로직스) — 같은 경우의 지배주주 순이익: 428.53 + 412.64 − 408.50 = 432.67억(네이버 434)")
    void controllingIncomeAcrossTheFirstConsolidation() {
        assertThat(controlling(List.of(
                report(2025, "11014", "OFS", of("1168.60", "470.58", "408.50", "408.50"), null),
                report(2025, "11011", "OFS", of("1491.95", "606.63", "412.64", "412.64"), null),
                report(2026, "11014", "CFS", of("984.42", "326.20", "427.91", "428.53"), of("1168.60", "470.58", "408.50", "408.50")))))
                .isEqualByComparingTo("432.67");
    }

    @Test
    @DisplayName("예림당 — 연결/별도가 바뀐 짝에선 직전 연간과 같은 구분인 작년 보고서의 지배주주 칸을 뺀다(비교 칸의 지배주주 1,347억은 순이익 1,267억과 어긋난다)")
    void subtractsThePriorYearReportItself() {
        assertThat(controlling(List.of(
                report(2025, "11014", "OFS", of("78.25", "-10.49", "1266.60", "1266.60"), null),
                report(2025, "11011", "OFS", of("102.58", "-14.20", "1261.95", "1261.95"), null),
                report(2026, "11014", "CFS", of("128.76", "-4.41", "30.52", "30.38"), of("78.25", "-10.49", "1266.60", "1347.37")))))
                .isEqualByComparingTo("25.73");
    }

    @Test
    @DisplayName("§4c — 연결/별도가 다르고 비교 칸이 작년 보고서와도 다르면(비투엔) 종전대로 모른다 · 작년 보고서가 연간과 다른 구분이어도 모른다")
    void differentScopeStaysUnknown() {
        List<DartControllingFinancial> restated = List.of(
                report(2025, "11014", "OFS", of("108.78", "-47.10", "-64.53", "-64.53"), null),
                report(2025, "11011", "OFS", of("146.32", "-57.14", "-107.39", "-107.39"), null),
                report(2026, "11014", "CFS", of("87.56", "-28.15", "34.92", "36.07"), of("108.73", "-47.15", "-90.89", "-90.52")));
        assertThat(DartQuarterly.ttm(restated, TODAY)).isNull();
        assertThat(controlling(restated)).isNull();

        List<DartControllingFinancial> unproven = List.of(
                report(2025, "11014", "OFS", of("809.54", "120.00", "73.89", "73.89"), null),
                report(2025, "11011", "CFS", of("1178.93", "190.00", "67.99", "67.45"), null),
                report(2026, "11014", "OFS", of("882.06", "133.00", "155.27", "155.27"), of("809.54", "120.00", "73.89", "73.89")));
        assertThat(DartQuarterly.ttm(unproven, TODAY)).isNull();
        assertThat(controlling(unproven)).isNull();
    }

    @Test
    @DisplayName("재분류로 비교 칸이 작년 보고서와 달라도 연간 매출이 더 크면 종전대로 비교 칸을 뺀다 — 공개 실적과 맞는 쪽이 비교 칸이다(12/24 177종목 대조)")
    void reclassifiedComparativeIsStillUsed() {
        List<DartControllingFinancial> reports = List.of(
                report(2025, "11014", "CFS", of("28463.01", "-1075.19", "-1186.14", "-807.59"), null),
                report(2025, "11011", "CFS", of("32357.21", "-1478.54", "-1746.66", "-1193.39"), null),
                report(2026, "11014", "CFS", of("30154.58", "1282.26", "2918.31", "2016.85"), of("23550.95", "-1577.26", "-1186.14", "-807.59")));

        assertThat(DartQuarterly.ttm(reports, TODAY)[0]).as("AK홀딩스").isEqualByComparingTo("38960.84");
        assertThat(DartQuarterly.ttm(reports, TODAY)[1]).isEqualByComparingTo("1380.98");
        assertThat(controlling(reports)).isEqualByComparingTo("1631.05");
    }

    @Test
    @DisplayName("재현(멕아이씨에스) — 비교 칸의 지배주주 순이익만 부호가 뒤집혀 있으면 작년 보고서 값을 뺀다: 26.51 − 25.88 + 29.36 = 29.99억(네이버 31)")
    void flippedSignInTheComparativeControllingColumn() {
        List<DartControllingFinancial> reports = List.of(
                report(2025, "11014", "CFS", of("80.58", "-30.51", "-30.40", "-29.36"), null),
                report(2025, "11011", "CFS", of("112.88", "-27.87", "-27.04", "-25.88"), null),
                report(2026, "11014", "CFS", of("119.68", "12.07", "28.36", "26.51"), of("80.58", "-30.51", "-30.40", "29.36")));

        assertThat(controlling(reports)).as("흑자 회사가 순손실 −28.73억·PER −8.9 로 보였다").isEqualByComparingTo("29.99");
    }

    @Test
    @DisplayName("부호가 다르다고 모두 오기는 아니다 — 작년 보고서도 그렇게 적었거나, 크기가 다르거나, 비교 칸이 전체 순이익과 맞으면 비교 칸 그대로")
    void otherSignDifferencesAreKept() {
        // 지배주주는 흑자·비지배까지 합치면 적자인 회사 — 작년 보고서와 같다
        assertThat(controlling(List.of(
                report(2025, "11014", "CFS", of("100", "5", "-20", "29.36"), null),
                report(2025, "11011", "CFS", of("140", "6", "-25", "35"), null),
                report(2026, "11014", "CFS", of("110", "7", "10", "20"), of("100", "5", "-20", "29.36"))))).isEqualByComparingTo("25.64");
        // 다시 적은 값(크기가 다르다)
        assertThat(controlling(List.of(
                report(2025, "11014", "CFS", of("100", "5", "-20", "-12"), null),
                report(2025, "11011", "CFS", of("140", "6", "-25", "-15"), null),
                report(2026, "11014", "CFS", of("110", "7", "10", "20"), of("100", "5", "-20", "29.36"))))).isEqualByComparingTo("-24.36");
        // 아이톡시 — 뒤집힌 쪽이 작년 보고서다(영업적자 50억에 순이익 +61.77억). 비교 칸은 전체 순이익과 부호가 맞는다
        assertThat(controlling(List.of(
                report(2025, "11014", "OFS", of("94.34", "-50.34", "61.77", "61.77"), null),
                report(2025, "11011", "OFS", of("157.04", "-49.26", "-72.84", "-72.84"), null),
                report(2026, "11014", "OFS", of("11.18", "-13.00", "-10.76", "-10.76"), of("94.34", "-50.34", "-61.77", "-61.77")))))
                .isEqualByComparingTo("-21.83");
    }
}
