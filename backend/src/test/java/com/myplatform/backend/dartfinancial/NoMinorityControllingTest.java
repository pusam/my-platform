package com.myplatform.backend.dartfinancial;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 비지배지분이 없는 회사의 지배주주 순이익은 당기순이익이다(2026-12-28, §4c.70). 숫자는 운영에 저장된 DART 보고서 그대로(억원).
 *
 * <p>한세실업은 3분기보고서의 '지배기업 소유주 귀속 순이익' 계정에 총포괄이익(환율 이득 포함) 236억을 달아 냈다 — 순이익은 97억이다.
 * 최근 4분기가 161억이 아니라 299억이 되어 PER 이 19.4 가 아니라 10.4 로 보였다. 자본에 비지배지분이 한 번도 없었으면 둘은 같을 수밖에 없다.
 */
class NoMinorityControllingTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 28);

    /** 연결 보고서 한 건 — 지배주주 순이익·그 비교 칸·당기순이익·그 비교 칸·지배지분 자본·자본총계. */
    private static DartControllingFinancial report(int year, String reprt, String ctrl, String ctrlPrev, String total, String totalPrev,
                                                   String ctrlEquity, String equity) {
        boolean annual = "11011".equals(reprt);
        int month = switch (reprt) { case "11013" -> 5; case "11012" -> 8; case "11014" -> 11; default -> 3; };
        return DartControllingFinancial.builder().stockCode("000000").bsnsYear(year).reprtCode(reprt).fsDiv("CFS").incomeParsed(true)
                .status(DartControllingFinancial.STATUS_OK).filedOn(LocalDate.of(annual ? year + 1 : year, month, 14))
                .revenue(new BigDecimal(annual ? "400" : "300")).revenuePrev(new BigDecimal("300"))
                .ctrlNetIncome(d(ctrl)).ctrlNetIncomePrev(d(ctrlPrev)).totalNetIncome(d(total)).totalNetIncomePrev(d(totalPrev))
                .ctrlEquity(d(ctrlEquity)).totalEquity(d(equity)).build();
    }

    private static BigDecimal d(String v) {
        return v == null ? null : new BigDecimal(v);
    }

    private static BigDecimal controlling(DartControllingFinancial... reports) {
        ControllingEarnings.Ttm t = ControllingEarnings.ttm(List.of(reports).stream().map(r -> r.toReport(12)).toList(), "12", TODAY);
        return t == null ? null : t.netIncome();
    }

    @Test
    @DisplayName("재현(한세실업) — 최신 보고서가 총포괄이익을 지배주주 순이익 칸에 달았다: 299.21억이 아니라 160.59억")
    void comprehensiveIncomeTaggedAsControllingProfit() {
        assertThat(controlling(
                report(2024, "11011", "580.37", "1120.35", "583.82", "1120.35", "7096.66", "7096.66"),
                report(2025, "11014", "509.36", "758.38", "509.36", "761.84", "7230.57", "7230.57"),
                report(2025, "11011", "572.55", "580.37", "572.55", "583.82", "7347.25", "7347.25"),
                report(2026, "11013", "-37.45", "94.40", "-37.45", "94.40", "7218.41", "7218.41"),
                report(2026, "11012", "93.97", "313.63", "93.97", "313.63", "7367.19", "7367.19"),
                report(2026, "11014", "236.02", "509.36", "97.40", "509.36", "7077.25", "7077.25")))
                .isEqualByComparingTo("160.59");
    }

    @Test
    @DisplayName("재현(파인디앤씨) — 비교 칸도 같은 까닭으로 틀린다: −327.83억이 아니라 −213.34억")
    void comparativeCellIsTheTotalToo() {
        assertThat(controlling(
                report(2024, "11011", "-25.78", "-101.55", "-25.78", "-101.55", "355.31", "355.31"),
                report(2025, "11014", "-58.13", "9.14", "-58.13", "9.14", "404.68", "404.68"),
                report(2025, "11011", "-221.67", "-25.78", "-221.67", "-25.78", "520.27", "520.27"),
                report(2026, "11012", "-22.30", "-13.39", "-22.30", "-13.39", "474.73", "474.73"),
                report(2026, "11014", "-69.20", "36.96", "-49.80", "-58.13", "545.41", "545.41")))
                .isEqualByComparingTo("-213.34");
    }

    /** 재현(리뷰): 비지배지분이 없는 회사는 비교 칸의 당기순이익을 쓰는데, 그 칸만 부호를 거꾸로 적으면 최근 4분기가 그 두 배만큼 틀린다. */
    @Test
    @DisplayName("비교 칸의 당기순이익만 부호가 거꾸로면 지배주주 칸을 쓴다 — 작년 보고서와 같은 쪽이다")
    void flippedTotalInTheComparativeCell() {
        assertThat(controlling(
                report(2024, "11011", "40.00", "35.00", "40.00", "35.00", "500.00", "500.00"),
                report(2025, "11014", "-29.36", "20.00", "-29.36", "20.00", "480.00", "480.00"),
                report(2025, "11011", "-20.00", "40.00", "-20.00", "40.00", "490.00", "490.00"),
                report(2026, "11014", "10.00", "-29.36", "10.00", "29.36", "500.00", "500.00")))
                .as("10 − 20 − (−29.36)").isEqualByComparingTo("19.36");
        assertThat(controlling(
                report(2024, "11011", "40.00", "35.00", "40.00", "35.00", "500.00", "500.00"),
                report(2025, "11014", "29.36", "20.00", "29.36", "20.00", "480.00", "480.00"),
                report(2025, "11011", "-20.00", "40.00", "-20.00", "40.00", "490.00", "490.00"),
                report(2026, "11014", "10.00", "-29.36", "10.00", "-29.36", "500.00", "500.00")))
                .as("두 칸이 같은 말을 하면(작년 보고서가 틀렸던 회사) 그대로 쓴다").isEqualByComparingTo("19.36");
    }

    @Test
    @DisplayName("올해 안에 비지배지분이 있던 회사(디티씨)는 적힌 값을 쓴다 — 기말에 지분을 다 사들였어도 그 전까지의 몫은 실제로 다르다")
    void minorityThatLeftDuringTheYearIsReal() {
        assertThat(controlling(
                report(2024, "11011", "21.69", "36.52", "21.69", "36.52", "1621.52", "1621.52"),
                report(2025, "11014", "31.67", "26.17", "-3.67", "26.17", "1653.67", "2489.81"),
                report(2025, "11011", "37.73", "21.69", "-14.17", "21.69", "1661.09", "2487.72"),
                report(2026, "11012", "29.69", "13.01", "41.42", "-21.24", "1695.97", "2552.73"),
                report(2026, "11014", "56.76", "31.67", "24.06", "-3.67", "1715.33", "1715.33")))
                .as("56.76 + 37.73 − 31.67").isEqualByComparingTo("62.82");
    }

    @Test
    @DisplayName("연초(직전 사업보고서)의 자본을 모르면 적힌 값을 쓴다 — 비지배지분이 없었다고 볼 근거가 없다")
    void unknownStartOfYearKeepsTheWrittenValue() {
        assertThat(controlling(
                report(2025, "11011", "572.55", "580.37", "572.55", "583.82", "7347.25", null),
                report(2026, "11014", "236.02", "509.36", "97.40", "509.36", "7077.25", "7077.25")))
                .as("236.02 + 572.55 − 509.36").isEqualByComparingTo("299.21");
    }

    @Test
    @DisplayName("지배주주 계정이 아예 없는 회사(S-Oil)도 비지배지분이 없으면 안다 — 이름으로 짐작하는 것이 아니다")
    void missingAccountIsKnownWhenThereIsNoMinority() {
        assertThat(controlling(
                report(2024, "11011", null, null, "-1930.42", "9488.48", "86956.47", "86956.47"),
                report(2025, "11014", null, null, "-481.34", "-613.22", "86460.15", "86460.15"),
                report(2025, "11011", null, null, "1769.52", "-1930.42", "88874.01", "88874.01"),
                report(2026, "11014", null, null, "26711.71", "-481.34", "114237.49", "114237.49")))
                .isEqualByComparingTo("28962.57");
        assertThat(controlling(
                report(2024, "11011", null, null, "-1930.42", "9488.48", "86000.00", "86956.47"),
                report(2025, "11014", null, null, "-481.34", "-613.22", "86000.00", "86460.15"),
                report(2025, "11011", null, null, "1769.52", "-1930.42", "88000.00", "88874.01"),
                report(2026, "11014", null, null, "26711.71", "-481.34", "114000.00", "114237.49")))
                .as("비지배지분이 있으면 지배주주 몫은 여전히 모른다").isNull();
    }
}
