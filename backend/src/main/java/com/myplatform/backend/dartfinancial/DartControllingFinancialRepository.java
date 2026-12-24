package com.myplatform.backend.dartfinancial;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.util.List;

public interface DartControllingFinancialRepository extends JpaRepository<DartControllingFinancial, Long> {

    /** 한 종목의 저장된 보고서 전부 — TTM 계산(OK 만 골라 쓴다)과 재조회 판단용. */
    List<DartControllingFinancial> findByStockCode(String stockCode);

    /** 한 종목의 OK 보고서 — 수집기가 PER·PBR 을 만들 때 읽는다. */
    List<DartControllingFinancial> findByStockCodeAndStatus(String stockCode, String status);

    /** 비교 칸을 읽은 행 수 — 0 이면(V71 직후) 부팅 따라잡기가 한 번 돈다. */
    long countByRevenuePrevIsNotNull();

    /**
     * 최근 4분기의 짝이 특이한 종목(§4c.67) — {@code since} 뒤에 낸 분·반기 보고서가 직전 연간과 연결/별도가 다르거나, 직전 연간 매출이 그
     * 보고서의 비교 칸보다 작다. {@link ControllingEarnings#priorPeriod} 가 종전 식과 다르게 답할 수 있는 곳 전부다.
     */
    @Query("select distinct l.stockCode from DartControllingFinancial l, DartControllingFinancial a "
            + "where a.stockCode = l.stockCode and a.bsnsYear = l.bsnsYear - 1 and a.reprtCode = '11011' and a.status = 'OK' "
            + "and l.status = 'OK' and l.reprtCode <> '11011' and l.filedOn >= :since "
            + "and (l.fsDiv <> a.fsDiv or a.revenue < l.revenuePrev)")
    List<String> findCodesWithUnusualPair(@Param("since") LocalDate since);
}
