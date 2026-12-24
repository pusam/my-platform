package com.myplatform.backend.dartfinancial;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.Collection;

/**
 * DART 기업개황의 결산월(V65, 2026-10-01) — 보고서를 그 회사의 회계연도로 이어 붙이는 데 쓴다({@link #annualCycleMonth}).
 * 결산월은 거의 바뀌지 않아 종목당 한 번 받는다. {@link #fiscalMonth} null = 조회했지만 값이 없었다(재조회 대상).
 */
@Entity
@Table(name = "dart_company")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DartCompany {

    @Id
    @Column(length = 10)
    private String stockCode;

    @Column(nullable = false, length = 8)
    private String corpCode;

    /** 결산월 "01"~"12"(DART acc_mt). */
    @Column(length = 2)
    private String fiscalMonth;

    @Column(nullable = false)
    private LocalDateTime collectedAt;

    /**
     * 보고서를 1년 주기의 회계연도로 이어 붙일 수 있는 결산월(1~12) — 그럴 수 없으면 null(2026-12-24, §4c.69).
     * <ul>
     *   <li>12월 결산은 12, 결산월을 모르면 null(12월로 가정하지 않는다).</li>
     *   <li>리츠는 null — 6개월·3개월마다 결산해 같은 보고서 코드가 다른 기간을 뜻한다. 종목명을 모르면 가려낼 수 없어 역시 null.</li>
     *   <li>그 결산월로 읽었을 때 <b>기간이 끝나기 전에 낸 보고서</b>가 있으면 결산월이 맞지 않는 것이라 null(결산월을 바꾼 회사 등).</li>
     * </ul>
     * null 인 회사는 종전대로 DART 표기 연도만 따라 최신 자본을 읽고, 순이익·분기는 만들지 않는다.
     */
    public static Integer annualCycleMonth(DartCompany company, String stockName, Collection<DartControllingFinancial> reports) {
        if (company == null || company.getFiscalMonth() == null) return null;
        int month = Integer.parseInt(company.getFiscalMonth());
        if (month == 12) return month;
        if (stockName == null || stockName.isBlank() || stockName.contains("리츠")) return null;
        for (DartControllingFinancial r : reports) {
            if (r.getFiledOn() != null && !r.getFiledOn().isAfter(DartQuarterly.periodEnd(r.key(month)))) return null;
        }
        return month;
    }
}
