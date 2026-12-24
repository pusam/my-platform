package com.myplatform.backend.dartfinancial;

import com.myplatform.backend.dartfinancial.ControllingEarnings.Report;
import com.myplatform.backend.dartfinancial.ControllingEarnings.ReportCode;
import com.myplatform.backend.dartfinancial.ControllingEarnings.ReportKey;
import com.myplatform.backend.dartfinancial.ControllingEarnings.Ttm;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 결산월이 12월이 아닌 회사의 보고서 달력(2026-12-24, §4c.69). DART 표기 연도는 '기간이 끝난 해'라, 한 회계연도의 보고서가 두 표기 연도에
 * 걸친다 — 접수일은 전부 2026-12-24 운영에 저장돼 있던 실제 값이다.
 */
class FiscalCalendarTest {

    private static ReportKey key(int bsnsYear, ReportCode code, int fiscalMonth) {
        return ReportKey.ofDart(bsnsYear, code, fiscalMonth);
    }

    @Test
    @DisplayName("3월 결산(신영증권) — 2026 반기는 9월까지, 직전 연간은 '2026 사업보고서'(3월 결산)다")
    void marchFiscalYear() {
        ReportKey half = key(2026, ReportCode.H1, 3);   // 접수 2026-11-09
        assertThat(half.periodEnd()).isEqualTo(YearMonth.of(2026, 9));
        assertThat(half.dueDate()).isEqualTo(LocalDate.of(2026, 11, 14));
        assertThat(half.bsnsYear()).isEqualTo(2026);
        assertThat(half.priorAnnual()).isEqualTo(key(2026, ReportCode.FY, 3));
        assertThat(half.priorAnnual().periodEnd()).isEqualTo(YearMonth.of(2026, 3));
        assertThat(half.priorYear()).isEqualTo(key(2025, ReportCode.H1, 3));
        assertThat(key(2026, ReportCode.Q3, 3).periodEnd()).as("2026 3분기는 12월까지").isEqualTo(YearMonth.of(2026, 12));
        assertThat(key(2025, ReportCode.FY, 3).periodEnd()).as("접수 2025-08-29").isEqualTo(YearMonth.of(2025, 3));
    }

    @Test
    @DisplayName("6·9·11월 결산 — 세원정공 3분기(5/15 접수)는 3월까지, 방림 반기(5/15)는 3월까지, 현대약품 3분기(10/15)는 8월까지")
    void otherFiscalYears() {
        assertThat(key(2026, ReportCode.Q3, 6).periodEnd()).isEqualTo(YearMonth.of(2026, 3));
        assertThat(key(2026, ReportCode.Q3, 6).priorAnnual()).isEqualTo(key(2025, ReportCode.FY, 6));
        assertThat(key(2025, ReportCode.Q1, 6).periodEnd()).isEqualTo(YearMonth.of(2025, 9));
        assertThat(key(2026, ReportCode.H1, 9).periodEnd()).isEqualTo(YearMonth.of(2026, 3));
        assertThat(key(2025, ReportCode.Q1, 9).periodEnd()).as("12월까지의 1분기는 표기가 한 해 앞이다").isEqualTo(YearMonth.of(2025, 12));
        assertThat(key(2026, ReportCode.Q3, 11).periodEnd()).isEqualTo(YearMonth.of(2026, 8));
    }

    @Test
    @DisplayName("어느 결산월이든 표기 연도 → 키 → 표기 연도가 되돌아온다")
    void roundTrip() {
        for (int month = 1; month <= 12; month++) {
            for (ReportCode code : ReportCode.values()) {
                assertThat(key(2026, code, month).bsnsYear()).isEqualTo(2026);
            }
        }
        assertThat(key(2026, ReportCode.H1, 12)).as("12월 결산은 종전 그대로").isEqualTo(new ReportKey(2026, ReportCode.H1));
    }

    @Test
    @DisplayName("조회 계획 — 12/24 의 3월 결산은 9월 반기부터 거꾸로, 12월까지의 3분기는 아직 기한 전이다")
    void candidatesFollowTheCompanyCalendar() {
        assertThat(ControllingEarnings.candidates(LocalDate.of(2026, 12, 24), 9, 3)).containsExactly(
                key(2026, ReportCode.H1, 3), key(2026, ReportCode.Q1, 3), key(2026, ReportCode.FY, 3),
                key(2025, ReportCode.Q3, 3), key(2025, ReportCode.H1, 3), key(2025, ReportCode.Q1, 3), key(2025, ReportCode.FY, 3),
                key(2024, ReportCode.Q3, 3), key(2024, ReportCode.H1, 3));
    }

    @Test
    @DisplayName("동원모빌리티(3월 결산) 최근 4분기 지배주주 순이익 = 139.22 + 390 − 54.71 = 474.51억(네이버 475억) — 12월 표기로 읽으면 296억이었다")
    void trailingFourQuarters() {
        Report q1 = report(key(2026, ReportCode.Q1, 3), "139.22", "54.71", LocalDate.of(2026, 8, 14));
        Report annual = report(key(2026, ReportCode.FY, 3), "390.00", "211.64", LocalDate.of(2026, 6, 18));
        Report yearBefore = report(key(2025, ReportCode.FY, 3), "211.64", "182.81", LocalDate.of(2025, 6, 18));

        Ttm t = ControllingEarnings.ttm(List.of(yearBefore, annual, q1), "03", LocalDate.of(2026, 9, 30));

        assertThat(t.netIncome()).isEqualByComparingTo("474.51");
        assertThat(ControllingEarnings.ttm(List.of(yearBefore, q1), "03", LocalDate.of(2026, 9, 30)).netIncome())
                .as("2026년 3월 결산 보고서가 없으면 모른다 — 2025년 3월 것과 짝짓지 않는다").isNull();
    }

    private static Report report(ReportKey key, String netIncome, String previous, LocalDate filedOn) {
        return new Report(key, "CFS", new BigDecimal(netIncome), new BigDecimal(previous), new BigDecimal("1947.90"), filedOn);
    }

    @Test
    @DisplayName("1년 주기로 이어 붙일 수 있는 회사만 — 리츠·결산월을 모르는 회사·종목명을 모르는 회사는 아니다")
    void annualCycleOnly() {
        assertThat(DartCompany.annualCycleMonth(company("12"), null, List.of())).isEqualTo(12);
        assertThat(DartCompany.annualCycleMonth(company("03"), "신영증권", List.of())).isEqualTo(3);
        assertThat(DartCompany.annualCycleMonth(company("12"), "메리츠금융지주", List.of())).isEqualTo(12);
        assertThat(DartCompany.annualCycleMonth(company("08"), "이지스밸류플러스리츠", List.of())).isNull();
        assertThat(DartCompany.annualCycleMonth(company("03"), null, List.of())).isNull();
        assertThat(DartCompany.annualCycleMonth(company(null), "신영증권", List.of())).isNull();
        assertThat(DartCompany.annualCycleMonth(null, "신영증권", List.of())).isNull();
    }

    @Test
    @DisplayName("기간이 끝나기 전에 낸 보고서가 있으면 결산월이 맞지 않는 것이다 — 6월 결산이라면 12월까지일 반기보고서를 5/15 에 냈다")
    void reportFiledBeforeItsPeriodEnded() {
        DartControllingFinancial half = DartControllingFinancial.builder().bsnsYear(2026).reprtCode("11012")
                .status(DartControllingFinancial.STATUS_OK).filedOn(LocalDate.of(2026, 5, 15)).build();

        assertThat(DartCompany.annualCycleMonth(company("06"), "아무개", List.of(half))).isNull();
        assertThat(DartCompany.annualCycleMonth(company("09"), "방림", List.of(half))).as("9월 결산이면 3월까지의 반기라 맞다").isEqualTo(9);
    }

    private static DartCompany company(String fiscalMonth) {
        return DartCompany.builder().stockCode("000000").corpCode("00000000").fiscalMonth(fiscalMonth)
                .collectedAt(LocalDateTime.of(2026, 12, 24, 21, 30)).build();
    }
}
