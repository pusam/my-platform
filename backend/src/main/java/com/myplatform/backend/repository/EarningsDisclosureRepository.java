package com.myplatform.backend.repository;

import com.myplatform.backend.entity.EarningsDisclosure;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface EarningsDisclosureRepository extends JpaRepository<EarningsDisclosure, Long> {

    Optional<EarningsDisclosure> findByRceptNo(String rceptNo);

    boolean existsByRceptNo(String rceptNo);

    /** 저장된 마지막 접수일(yyyyMMdd) — 없으면 null. */
    @Query("SELECT MAX(e.rceptDt) FROM EarningsDisclosure e")
    String findLatestRceptDt();

    List<EarningsDisclosure> findByRceptDtBetweenOrderByRceptDtDesc(String startDate, String endDate);

    List<EarningsDisclosure> findByCorpNameContainingOrderByRceptDtDesc(String corpName);

    List<EarningsDisclosure> findByStockCodeOrderByRceptDtDesc(String stockCode);

    List<EarningsDisclosure> findByDisclosureTypeOrderByRceptDtDesc(String disclosureType);

    @Query("SELECT e FROM EarningsDisclosure e WHERE e.stockCode IN :stockCodes ORDER BY e.rceptDt DESC")
    List<EarningsDisclosure> findByStockCodeInOrderByRceptDtDesc(@Param("stockCodes") List<String> stockCodes);

    @Query("SELECT e FROM EarningsDisclosure e WHERE e.rceptDt >= :startDate ORDER BY e.rceptDt DESC")
    List<EarningsDisclosure> findRecentDisclosures(@Param("startDate") String startDate);

    /** 정기보고서보다 먼저 나온 실적 공시 두 가지와 '언제 내겠다'는 예고({@code preliminaryresult/}) — 자회사 것은 그 회사의 실적이 아니라 뺀다. 최근 접수부터. */
    @Query("SELECT e FROM EarningsDisclosure e WHERE e.rceptDt >= :startDate "
            + "AND (e.reportNm LIKE '%영업(잠정)실적%' OR e.reportNm LIKE '%손익구조%' OR e.reportNm LIKE '%실적공시예고%') "
            + "AND e.reportNm NOT LIKE '%자회사%' ORDER BY e.rceptNo DESC")
    List<EarningsDisclosure> findPreliminaryResultsSince(@Param("startDate") String startDate);

    /** 그 사이에 처음 낸 실적 공시(예고·정정·자회사 것은 뺀다) — 1년 전 같은 철을 읽을 때 쓴다. 오래된 것부터 = 곧 다가올 날짜부터. */
    @Query("SELECT e FROM EarningsDisclosure e WHERE e.rceptDt BETWEEN :startDate AND :endDate "
            + "AND (e.reportNm LIKE '%영업(잠정)실적%' OR e.reportNm LIKE '%손익구조%') "
            + "AND e.reportNm NOT LIKE '%자회사%' AND e.reportNm NOT LIKE '%정정%' ORDER BY e.rceptNo ASC")
    List<EarningsDisclosure> findFirstResultsBetween(@Param("startDate") String startDate, @Param("endDate") String endDate);

    @Query("SELECT DISTINCT e.corpName FROM EarningsDisclosure e WHERE e.rceptDt >= :startDate ORDER BY e.corpName")
    List<String> findDistinctCorpNamesSince(@Param("startDate") String startDate);
}
