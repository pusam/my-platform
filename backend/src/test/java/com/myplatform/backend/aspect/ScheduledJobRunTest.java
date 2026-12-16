package com.myplatform.backend.aspect;

import com.myplatform.backend.config.AsyncConfig;
import com.myplatform.backend.entity.BatchJobExecution;
import com.myplatform.backend.repository.BatchJobExecutionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 실패를 잡고 로그만 남기는 예약 작업도 배치 기록에 '실패'로 남는다(2026-12-17).
 *
 * <p>재현: 예약 작업 대부분이 예외를 잡아 로그만 남긴다. 기록은 예외가 나왔는가만 봐서, 외부 출처가 거절했든 저장에 실패했든 배치 화면과
 * 23:30 헬스체크에는 '성공'이었다.
 */
class ScheduledJobRunTest {

    static class Jobs {
        boolean reachedTheEnd;
        Runnable work = () -> {};
        Jobs inner;

        @Scheduled(cron = "0 0 9 * * *")
        public void run() {
            work.run();
            reachedTheEnd = true;
        }

        @Scheduled(cron = "0 0 10 * * *")
        public void outer() {
            inner.run();
        }
    }

    private BatchJobExecutionRepository repository;
    /** 저장할 때마다 그 순간의 '이름:상태:사유'. */
    private final List<String> saved = Collections.synchronizedList(new ArrayList<>());

    @BeforeEach
    void setUp() {
        repository = mock(BatchJobExecutionRepository.class);
        when(repository.save(any(BatchJobExecution.class))).thenAnswer(inv -> {
            BatchJobExecution e = inv.getArgument(0);
            saved.add(e.getJobName() + ":" + e.getStatus() + (e.getErrorMessage() == null ? "" : ":" + e.getErrorMessage()));
            return e;
        });
    }

    private Jobs monitored(Jobs target) {
        AspectJProxyFactory factory = new AspectJProxyFactory(target);
        factory.setProxyTargetClass(true);
        factory.addAspect(new ScheduledJobMonitorAspect(repository));
        return factory.getProxy();
    }

    private Jobs jobThat(Runnable work) {
        Jobs target = new Jobs();
        target.work = work;
        monitored(target).run();
        return target;
    }

    @Test
    @DisplayName("재현: 실패를 잡아 남기면 작업은 끝까지 돌고 기록은 사유와 함께 FAILED 다")
    void reportedFailureIsRecordedWithoutChangingTheFlow() {
        Jobs job = jobThat(() -> {
            try {
                throw new IllegalStateException("Read timed out");
            } catch (Exception e) {
                ScheduledJobRun.markFailed("KOSPI 조회", e);
            }
        });

        assertThat(job.reachedTheEnd).isTrue();
        assertThat(saved).containsExactly("Run:RUNNING", "Run:FAILED:KOSPI 조회 — Read timed out");
    }

    @Test
    @DisplayName("실패가 여럿이면 사유를 모두 적고(같은 사유는 한 번), 많으면 앞의 다섯과 나머지 수만 적는다")
    void severalReasons() {
        jobThat(() -> {
            ScheduledJobRun.markFailed("외국인 수집");
            ScheduledJobRun.markFailed("기관 수집");
            ScheduledJobRun.markFailed("외국인 수집");
        });
        jobThat(() -> {
            for (int i = 1; i <= 7; i++) ScheduledJobRun.markFailed("사유" + i);
        });

        assertThat(saved).containsExactly("Run:RUNNING", "Run:FAILED:외국인 수집 / 기관 수집",
                "Run:RUNNING", "Run:FAILED:사유1 / 사유2 / 사유3 / 사유4 / 사유5 / 외 2건");
    }

    @Test
    @DisplayName("예외로 끝난 회차는 앞서 남긴 사유와 예외를 함께 적는다 — 메시지 없는 예외는 종류라도 적는다")
    void thrownAfterReport() {
        assertThatThrownBy(() -> jobThat(() -> {
            ScheduledJobRun.markFailed("기관 수집");
            throw new IllegalStateException();
        })).isInstanceOf(IllegalStateException.class);

        assertThat(saved).containsExactly("Run:RUNNING", "Run:FAILED:기관 수집 / IllegalStateException");
    }

    @Test
    @DisplayName("몇 개 못 받은 회차는 실패가 아니다 — 절반 넘게 못 받았을 때만 실패다")
    void onlyWhenMostFailed() {
        jobThat(() -> ScheduledJobRun.markFailedIfMost("일봉 수집", 0, 0));
        jobThat(() -> ScheduledJobRun.markFailedIfMost("일봉 수집", 200, 400));
        jobThat(() -> ScheduledJobRun.markFailedIfMost("일봉 수집", 201, 400));

        assertThat(saved).containsExactly("Run:RUNNING", "Run:SUCCESS", "Run:RUNNING", "Run:SUCCESS",
                "Run:RUNNING", "Run:FAILED:일봉 수집 — 400건 중 201건 실패");
    }

    @Test
    @DisplayName("사유에 든 키·토큰은 가린다 — 배치 화면과 텔레그램 보고로 나가는 글이다")
    void secretsAreMasked() {
        jobThat(() -> ScheduledJobRun.markFailed("발송", new IllegalStateException(
                "I/O error on POST request for \"https://api.telegram.org/bot123:ABC/sendMessage\"")));

        assertThat(saved.get(1)).contains("/bot***/").doesNotContain("123:ABC");
    }

    @Test
    @DisplayName("다른 스레드로 넘긴 일이 회차가 끝난 뒤에 실패해도 그 회차의 기록이 FAILED 로 바뀐다")
    void lateFailureCorrectsTheRecord() throws Exception {
        CountDownLatch jobEnded = new CountDownLatch(1);
        AtomicReference<Thread> worker = new AtomicReference<>();
        jobThat(() -> {
            Thread t = new Thread(ScheduledJobRun.carry(() -> {
                await(jobEnded);
                ScheduledJobRun.markFailed("뒤늦은 실패");
            }));
            worker.set(t);
            t.start();
        });
        assertThat(saved).containsExactly("Run:RUNNING", "Run:SUCCESS");

        jobEnded.countDown();
        worker.get().join();

        assertThat(saved).containsExactly("Run:RUNNING", "Run:SUCCESS", "Run:FAILED:뒤늦은 실패");
    }

    @Test
    @DisplayName("예약 작업이 아닌 호출에서는 아무 일도 하지 않고, 끝난 회차가 다음 회차로 새지 않는다")
    void outsideARunNothingHappens() {
        Runnable task = () -> {};
        assertThatCode(() -> ScheduledJobRun.markFailed("화면 조회 실패")).doesNotThrowAnyException();
        assertThat(ScheduledJobRun.carry(task)).isSameAs(task);

        jobThat(() -> ScheduledJobRun.markFailed("실패"));
        ScheduledJobRun.markFailed("회차 밖");
        jobThat(() -> {});

        assertThat(saved).containsExactly("Run:RUNNING", "Run:FAILED:실패", "Run:RUNNING", "Run:SUCCESS");
    }

    @Test
    @DisplayName("예약 작업이 다른 예약 작업을 부르면 안쪽의 실패는 안쪽 기록에만 남는다")
    void nestedRuns() {
        Jobs innerTarget = new Jobs();
        innerTarget.work = () -> ScheduledJobRun.markFailed("안쪽 실패");
        Jobs outerTarget = new Jobs();
        outerTarget.inner = monitored(innerTarget);

        monitored(outerTarget).outer();

        assertThat(saved).containsExactly("Outer:RUNNING", "Run:RUNNING", "Run:FAILED:안쪽 실패", "Outer:SUCCESS");
    }

    @Test
    @DisplayName("끝난 기록을 저장하지 못해도 작업은 성공한 대로 끝난다 — 기록 실패가 작업 실패로 보이지 않는다")
    void recordFailureDoesNotBreakTheJob() {
        when(repository.save(any(BatchJobExecution.class)))
                .thenAnswer(inv -> inv.getArgument(0))
                .thenThrow(new RuntimeException("DB 연결 실패"));

        Jobs target = new Jobs();
        assertThatCode(() -> monitored(target).run()).doesNotThrowAnyException();
        assertThat(target.reachedTheEnd).isTrue();
    }

    @Test
    @DisplayName("재현: 알림 발송 풀에서 실패해도(텔레그램) 알림을 보낸 회차의 기록이 FAILED 로 바뀐다")
    void notificationPoolCarriesTheRun() throws Exception {
        ThreadPoolTaskExecutor pool = (ThreadPoolTaskExecutor) new AsyncConfig().notificationExecutor();
        CountDownLatch jobEnded = new CountDownLatch(1);
        try {
            jobThat(() -> pool.submit(() -> {
                await(jobEnded);
                ScheduledJobRun.markFailed("텔레그램 발송");
            }));
            assertThat(saved).containsExactly("Run:RUNNING", "Run:SUCCESS");
            jobEnded.countDown();
        } finally {
            pool.setWaitForTasksToCompleteOnShutdown(true);
            pool.setAwaitTerminationSeconds(10);
            pool.shutdown();
        }

        assertThat(saved).containsExactly("Run:RUNNING", "Run:SUCCESS", "Run:FAILED:텔레그램 발송");
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
