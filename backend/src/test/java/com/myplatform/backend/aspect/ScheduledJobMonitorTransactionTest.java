package com.myplatform.backend.aspect;

import com.myplatform.backend.entity.BatchJobExecution;
import com.myplatform.backend.repository.BatchJobExecutionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration;
import org.springframework.boot.data.jpa.autoconfigure.DataJpaRepositoriesAutoConfiguration;
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.transaction.autoconfigure.TransactionAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 배치 기록은 작업의 트랜잭션 밖에서 남긴다(2026-12-17).
 *
 * <p>재현: {@code ScheduledJobMonitorAspect} 에 순서가 없어 트랜잭션이 바깥, 배치 기록이 안쪽이었다. {@code @Transactional} 이 붙은
 * 예약 작업(추천 급등 알림·시그널 평가·수동 저널 평가·스냅샷 정리·ADR 수집 등)이 실패하면 작업과 함께 <b>배치 기록까지 되돌려져</b>
 * 그날 그 작업은 '실패'도 '성공'도 아닌 '기록 없음'이 됐다 — 배치 화면에서는 안 돈 것과 구분되지 않는다.
 *
 * <p>목으로는 되돌려지는 것을 볼 수 없어 인메모리 H2(MySQL 모드)와 실제 프록시로 확인한다.
 */
@SpringBootTest(classes = ScheduledJobMonitorTransactionTest.JobsWithTransactions.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:batchtx;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
        "spring.flyway.enabled=false"
})
class ScheduledJobMonitorTransactionTest {

    /** 작업이 부르는 다른 서비스 — 같은 트랜잭션에 참여해서, 여기서 던지면 작업이 잡아도 커밋이 거절된다. */
    static class Step {
        @Transactional
        public void fails() {
            throw new IllegalStateException("저장 실패");
        }
    }

    static class Jobs {
        private final Step step;
        private final BatchJobExecutionRepository repository;
        private List<String> seenWhileRunning = List.of();

        Jobs(Step step, BatchJobExecutionRepository repository) {
            this.step = step;
            this.repository = repository;
        }

        @Scheduled(cron = "0 0 9 * * *")
        @Transactional
        public void throwsInside() {
            throw new IllegalStateException("수집 실패");
        }

        @Scheduled(cron = "0 0 9 * * *")
        @Transactional
        public void swallowsAFailedStep() {
            try {
                step.fails();
            } catch (Exception ignored) {
                // 작업은 계속한다 — 그러나 트랜잭션은 이미 되돌리기로 표시됐다
            }
        }

        @Scheduled(cron = "0 0 9 * * *")
        @Transactional
        public void succeeds() {
            seenWhileRunning = new OtherConnection(repository).statuses();
        }

        /** 메서드로 읽는다 — 프록시의 필드는 비어 있다. */
        public List<String> seenWhileRunning() {
            return seenWhileRunning;
        }
    }

    /** 다른 연결에서 본 값 — 작업이 도는 동안 배치 화면이 보는 것과 같다. */
    record OtherConnection(BatchJobExecutionRepository repository) {
        List<String> statuses() {
            List<String> out = new ArrayList<>();
            Thread t = new Thread(() -> repository.findAll().forEach(e -> out.add(e.getStatus())));
            t.start();
            try {
                t.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return out;
        }
    }

    @Configuration
    @ImportAutoConfiguration({DataSourceAutoConfiguration.class, DataSourceTransactionManagerAutoConfiguration.class,
            HibernateJpaAutoConfiguration.class, DataJpaRepositoriesAutoConfiguration.class,
            TransactionAutoConfiguration.class, AopAutoConfiguration.class})
    @EntityScan(basePackageClasses = BatchJobExecution.class)
    @EnableJpaRepositories(basePackageClasses = BatchJobExecutionRepository.class)
    @Import(ScheduledJobMonitorAspect.class)
    static class JobsWithTransactions {
        @Bean
        Step step() {
            return new Step();
        }

        @Bean
        Jobs jobs(Step step, BatchJobExecutionRepository repository) {
            return new Jobs(step, repository);
        }
    }

    @Autowired
    Jobs jobs;
    @Autowired
    BatchJobExecutionRepository repository;

    @BeforeEach
    void clear() {
        repository.deleteAll();
    }

    private BatchJobExecution only() {
        assertThat(repository.findAll()).as("배치 기록 한 줄").hasSize(1);
        return repository.findAll().get(0);
    }

    @Test
    @DisplayName("재현: 트랜잭션 안에서 도는 작업이 예외로 끝나면 FAILED 한 줄이 남는다 — 작업과 함께 되돌려지지 않는다")
    void failedTransactionalJobLeavesARecord() {
        assertThatThrownBy(() -> jobs.throwsInside()).isInstanceOf(IllegalStateException.class);

        BatchJobExecution row = only();
        assertThat(row.getJobName()).isEqualTo("Throws Inside");
        assertThat(row.getStatus()).isEqualTo("FAILED");
        assertThat(row.getErrorMessage()).isEqualTo("수집 실패");
    }

    @Test
    @DisplayName("재현: 실패를 잡고 끝까지 갔어도 커밋이 거절되면(되돌려지면) 성공이 아니라 FAILED 다")
    void rejectedCommitIsAFailure() {
        assertThatThrownBy(() -> jobs.swallowsAFailedStep()).isInstanceOf(UnexpectedRollbackException.class);

        assertThat(only().getStatus()).isEqualTo("FAILED");
    }

    @Test
    @DisplayName("재현: 도는 동안 '실행중'이 다른 연결에서도 보인다 — 트랜잭션이 끝날 때까지 숨지 않는다")
    void runningIsVisibleWhileTheJobRuns() {
        jobs.succeeds();

        assertThat(jobs.seenWhileRunning()).containsExactly("RUNNING");
        assertThat(only().getStatus()).isEqualTo("SUCCESS");
    }
}
