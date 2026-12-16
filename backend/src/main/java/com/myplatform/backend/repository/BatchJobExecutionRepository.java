package com.myplatform.backend.repository;

import com.myplatform.backend.entity.BatchJobExecution;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

@Repository
public interface BatchJobExecutionRepository extends JpaRepository<BatchJobExecution, Long> {

    Page<BatchJobExecution> findByOrderByStartedAtDesc(Pageable pageable);

    Page<BatchJobExecution> findByJobNameOrderByStartedAtDesc(String jobName, Pageable pageable);

    @Query("SELECT DISTINCT b.jobName FROM BatchJobExecution b ORDER BY b.jobName")
    List<String> findDistinctJobNames();

    long countByStatusAndStartedAtAfter(String status, LocalDateTime after);

    List<BatchJobExecution> findByStatusAndStartedAtAfterOrderByStartedAtDesc(String status, LocalDateTime after);

    /**
     * 작업별 마지막 성공 시작 시각({@code [클래스, 작업명, 시각]}) — 실패한 작업이 그 뒤 회차에서 돌아왔는지 본다. 성공이 없는 작업은 행이 없다.
     * 작업명만으로 묶지 않는다 — 다른 클래스의 같은 이름(실적공시·재무의 'Collect Morning')이 섞인다.
     */
    @Query("SELECT b.jobClass, b.jobName, MAX(b.startedAt) FROM BatchJobExecution b "
            + "WHERE b.status = 'SUCCESS' AND b.startedAt > :after AND b.jobName IN :jobNames GROUP BY b.jobClass, b.jobName")
    List<Object[]> findLastSuccessStart(@Param("after") LocalDateTime after, @Param("jobNames") Collection<String> jobNames);

    @Modifying
    @Query("DELETE FROM BatchJobExecution b WHERE b.createdAt < :before")
    int deleteByCreatedAtBefore(@Param("before") LocalDateTime before);

    /**
     * {@code before}(지금 프로세스가 뜬 시각) 전에 시작돼 아직 RUNNING 인 행을 {@code FAILED} 로 닫는다 — 재시작으로 끊긴 실행이다
     * ({@code InterruptedBatchRunCloser}). 끝난 시각·소요시간은 모르니 비워 둔다.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Transactional
    @Query("UPDATE BatchJobExecution b SET b.status = 'FAILED', b.errorMessage = :message "
            + "WHERE b.status = 'RUNNING' AND b.startedAt < :before")
    int closeRunningStartedBefore(@Param("before") LocalDateTime before, @Param("message") String message);
}
