package com.myplatform.backend.preliminaryresult;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Set;

public interface PreliminaryResultRepository extends JpaRepository<PreliminaryResult, String> {

    @Query("select p.rceptNo from PreliminaryResult p where p.announcedOn >= :since")
    Set<String> findRceptNosSince(@Param("since") LocalDate since);

    List<PreliminaryResult> findByStockCodeInAndStatusAndPeriodEndGreaterThanEqual(Collection<String> stockCodes, String status, LocalDate since);

    List<PreliminaryResult> findByStockCodeInAndStatusAndAnnouncedOnGreaterThanEqual(Collection<String> stockCodes, String status, LocalDate since);

    List<PreliminaryResult> findByStockCodeInAndStatusInAndPeriodEndBetween(Collection<String> stockCodes, Collection<String> statuses,
                                                                            LocalDate from, LocalDate to);
}
