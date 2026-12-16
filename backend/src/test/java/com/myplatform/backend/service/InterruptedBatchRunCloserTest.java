package com.myplatform.backend.service;

import com.myplatform.backend.entity.BatchJobExecution;
import com.myplatform.backend.repository.BatchJobExecutionRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.data.jpa.autoconfigure.DataJpaRepositoriesAutoConfiguration;
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 배포 재시작에 끊긴 배치 실행이 '실행중'으로 남지 않는다(2026-12-14).
 *
 * <p>실제 사고: 16:30:00 에 시작한 실적공시 잡(평소 약 8분)이 16:36 배포 재시작에 끊겼다. 실행 기록은
 * {@code ScheduledJobMonitorAspect} 가 시작 때 RUNNING 으로 적고 끝날 때 바꾸는데, 프로세스가 죽으면 바꿀 기회가 없다.
 * 그래서 배치 모니터에 '실행중 1'이 계속 보였고, 23:30 헬스체크 텔레그램이 '행(Hang) 의심'이라고 알릴 참이었다.
 *
 * <p>인메모리 H2(MySQL 모드)에서 실제 JPQL UPDATE 를 돌린다(목은 호출만 확인한다).
 */
@SpringBootTest(classes = InterruptedBatchRunCloserTest.JpaOnly.class, webEnvironment = SpringBootTest.WebEnvironment.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:batchrestart;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
        "spring.flyway.enabled=false"
})
@Transactional
class InterruptedBatchRunCloserTest {

    @Configuration
    @ImportAutoConfiguration({DataSourceAutoConfiguration.class, DataSourceTransactionManagerAutoConfiguration.class,
            HibernateJpaAutoConfiguration.class, DataJpaRepositoriesAutoConfiguration.class})
    @EntityScan(basePackageClasses = BatchJobExecution.class)
    @EnableJpaRepositories(basePackageClasses = BatchJobExecutionRepository.class)
    static class JpaOnly {}

    /** 새 프로세스가 뜬 시각(12/14 배포 재시작). */
    private static final LocalDateTime BOOT = LocalDateTime.of(2026, 12, 14, 16, 36, 12);
    private static final LocalDateTime TODAY = LocalDateTime.of(2026, 12, 14, 0, 0);

    @Autowired
    BatchJobExecutionRepository repo;

    private BatchJobExecution save(String name, LocalDateTime startedAt, String status, String error) {
        BatchJobExecution e = BatchJobExecution.builder()
                .jobName(name).jobClass("x." + name.replace(" ", ""))
                .startedAt(startedAt).status(status).errorMessage(error)
                .build();
        if (!"RUNNING".equals(status)) {
            e.setFinishedAt(startedAt.plusMinutes(1));
            e.setDurationMs(60_000L);
        }
        return repo.saveAndFlush(e);
    }

    @Test
    @DisplayName("재시작 전에 시작돼 RUNNING 으로 남은 행만 FAILED '서버 재시작으로 중단'으로 닫는다 — 끝난 시각·소요시간은 모르니 비워 둔다")
    void closesOnlyRunsInterruptedByRestart() {
        BatchJobExecution orphan = save("Collect Afternoon And Notify", LocalDateTime.of(2026, 12, 14, 16, 30, 0), "RUNNING", null);
        BatchJobExecution done = save("Collect Investor Trade Data", LocalDateTime.of(2026, 12, 14, 15, 50, 0), "SUCCESS", null);
        BatchJobExecution failed = save("Collect Short Selling Trade", LocalDateTime.of(2026, 12, 14, 15, 0, 0), "FAILED", "원래 오류");
        BatchJobExecution mine = save("Refresh Sector Snapshot", BOOT.plusSeconds(40), "RUNNING", null);

        int closed = new InterruptedBatchRunCloser(repo).closeRunsStartedBefore(BOOT);

        assertThat(closed).isEqualTo(1);
        BatchJobExecution o = repo.findById(orphan.getId()).orElseThrow();
        assertThat(o.getStatus()).isEqualTo("FAILED");
        assertThat(o.getErrorMessage()).isEqualTo(InterruptedBatchRunCloser.INTERRUPTED_MESSAGE).contains("서버 재시작으로 중단");
        assertThat(o.getFinishedAt()).isNull();
        assertThat(o.getDurationMs()).isNull();

        // 이 프로세스가 시작한 실행은 진짜로 도는 중이다 — 건드리지 않는다.
        assertThat(repo.findById(mine.getId()).orElseThrow().getStatus()).isEqualTo("RUNNING");
        assertThat(repo.findById(done.getId()).orElseThrow().getStatus()).isEqualTo("SUCCESS");
        BatchJobExecution f = repo.findById(failed.getId()).orElseThrow();
        assertThat(f.getStatus()).isEqualTo("FAILED");
        assertThat(f.getErrorMessage()).isEqualTo("원래 오류");

        // 배치 모니터 '실행중'·23:30 헬스체크 '행 의심'이 읽는 수: 진짜 도는 1건만 남는다.
        assertThat(repo.countByStatusAndStartedAtAfter("RUNNING", TODAY)).isEqualTo(1);
        assertThat(repo.countByStatusAndStartedAtAfter("FAILED", TODAY)).isEqualTo(2);
    }

    @Test
    @DisplayName("닫기가 실패해도 부팅은 계속된다 — 예외를 밖으로 던지지 않는다")
    void failureDoesNotStopBoot() {
        BatchJobExecutionRepository broken = mock(BatchJobExecutionRepository.class);
        when(broken.closeRunningStartedBefore(any(), any())).thenThrow(new RuntimeException("DB 연결 실패"));

        InterruptedBatchRunCloser closer = new InterruptedBatchRunCloser(broken);

        assertThatCode(closer::onApplicationReady).doesNotThrowAnyException();
        assertThat(closer.closeRunsStartedBefore(BOOT)).isZero();
    }

    @Test
    @DisplayName("부팅 완료(ApplicationReadyEvent) 때 돈다")
    void runsWhenTheApplicationIsReady() throws Exception {
        EventListener listener = InterruptedBatchRunCloser.class.getMethod("onApplicationReady").getAnnotation(EventListener.class);

        assertThat(listener).isNotNull();
        assertThat(listener.value()).containsExactly(ApplicationReadyEvent.class);
    }

    @Test
    @DisplayName("작업별 마지막 성공 시각 — 오늘 성공한 회차만, 물어본 작업만 돌려준다(23:30 보고의 '그 뒤 회차는 성공', 2026-12-17)")
    void findsTheLastSuccessOfEachAskedJob() {
        save("Collect Intraday Snapshot", TODAY.minusHours(9), "SUCCESS", null);
        save("Collect Intraday Snapshot", TODAY.plusHours(9), "SUCCESS", null);
        save("Collect Intraday Snapshot", TODAY.plusHours(15), "SUCCESS", null);
        save("Collect Intraday Snapshot", TODAY.plusHours(16), "FAILED", "시간 초과");
        save("Collect Short Selling Trade", TODAY.minusHours(5), "SUCCESS", null);
        save("Refresh Sector Snapshot", TODAY.plusHours(10), "SUCCESS", null);

        assertThat(repo.findLastSuccessStart(TODAY, java.util.List.of("Collect Intraday Snapshot", "Collect Short Selling Trade")))
                .containsExactly(new Object[]{"x.CollectIntradaySnapshot", "Collect Intraday Snapshot", TODAY.plusHours(15)});
    }
}
