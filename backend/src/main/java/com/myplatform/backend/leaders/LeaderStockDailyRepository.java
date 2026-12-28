package com.myplatform.backend.leaders;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/** 주도주 목록 저장소 — {@link LeaderStockService} 만 쓴다. */
public interface LeaderStockDailyRepository extends JpaRepository<LeaderStockDaily, Long> {

    /** 가장 새 기준일. 행이 없으면 null. */
    @Query("SELECT MAX(l.basisDate) FROM LeaderStockDaily l")
    LocalDate findLatestBasisDate();

    /** 그 기준일 목록을 만든 시각. 목록이 없으면 null. */
    @Query("SELECT MAX(l.createdAt) FROM LeaderStockDaily l WHERE l.basisDate = :basisDate")
    LocalDateTime findMadeAt(@Param("basisDate") LocalDate basisDate);

    long countByBasisDate(LocalDate basisDate);

    /** 지난 목록들 — {@code [기준일, 종목코드]}, 기준일·순위 순(2026-12-28, 지난 성적을 잴 때만). */
    @Query("SELECT l.basisDate, l.stockCode FROM LeaderStockDaily l WHERE l.basisDate >= :since ORDER BY l.basisDate, l.rankOrder")
    List<Object[]> findRankedCodesSince(@Param("since") LocalDate since);

    List<LeaderStockDaily> findByBasisDateOrderByRankOrderAsc(LocalDate basisDate, Pageable pageable);

    /** 그 기준일 행을 통째로 지운다 — 곧바로 SQL 로 나간다(같은 트랜잭션의 새 행이 유니크 키에 걸리지 않게). */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("DELETE FROM LeaderStockDaily l WHERE l.basisDate = :basisDate")
    int deleteAllOfBasisDate(@Param("basisDate") LocalDate basisDate);
}
