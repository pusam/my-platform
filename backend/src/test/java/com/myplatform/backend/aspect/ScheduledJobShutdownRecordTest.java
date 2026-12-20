package com.myplatform.backend.aspect;

import com.myplatform.backend.entity.BatchJobExecution;
import com.myplatform.backend.repository.BatchJobExecutionRepository;
import com.myplatform.backend.service.BotLeaderElectionService;
import com.myplatform.backend.service.PreemptiveRadarService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.scheduling.annotation.Scheduled;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 서버가 꺼지는 중에 시작한 '간격' 작업의 회차는 배치 기록에 남기지 않는다(2026-12-21).
 *
 * <p>재현(12/19 13:57 배포): 예약 작업 실행기는 '하던 일은 끝내고 꺼진다'({@code SchedulingConfig} 의
 * {@code waitForTasksToCompleteOnShutdown})라 서버가 꺼지기 시작한 뒤에도 새 회차를 시작한다. 10초마다 도는 봇 리더 확인
 * ({@code BotLeaderElectionService.heartbeat})이 그 사이에 한 번 더 돌았는데 스프링은 Redis 연결을 이미 닫은 뒤였고, 그 회차가
 * 'LettuceConnectionFactory has been STOPPED' 로 '실패'가 됐다 — 배포할 때마다 한 줄, 그날 23:30 보고가 '실패 1건'이 된다.
 */
class ScheduledJobShutdownRecordTest {

    @Configuration
    @EnableAspectJAutoProxy(proxyTargetClass = true)
    static class AutoProxy {}

    /** 스프링이 꺼지면서 연결(Redis 등)을 닫는 단계 — 그때도 예약 실행기는 새 회차를 시작한다. */
    static class WhileStopping implements SmartLifecycle {
        private final Runnable nextRun;
        private boolean running;
        int ran;

        WhileStopping(Runnable nextRun) {
            this.nextRun = nextRun;
        }

        @Override
        public void start() {
            running = true;
        }

        @Override
        public void stop() {
            running = false;
            nextRun.run();
            ran++;
        }

        @Override
        public boolean isRunning() {
            return running;
        }
    }

    /** 시각이 정해진 작업 — 지나간 회차는 다시 돌지 않는다. */
    static class DailyJob {
        private RuntimeException failure;

        /** 프록시의 필드가 아니라 진짜 객체의 값을 바꾼다 — 메서드로만 닿는다. */
        public void failWith(RuntimeException failure) {
            this.failure = failure;
        }

        @Scheduled(cron = "0 30 18 * * MON-FRI", zone = "Asia/Seoul")
        public void daily() {
            if (failure != null) throw failure;
        }
    }

    static class Schedules {
        @Scheduled(fixedDelay = 10_000)
        public void fixedDelay() {}

        @Scheduled(fixedDelayString = "${bot.leader-election.heartbeat-ms:10000}")
        public void fixedDelayFromSettings() {}

        @Scheduled(fixedRate = 60_000)
        public void fixedRate() {}

        @Scheduled(fixedRateString = "PT1M", initialDelay = 5_000)
        public void fixedRateFromSettings() {}

        @Scheduled(cron = "0 35 16 * * MON-FRI")
        public void cron() {}

        @Scheduled(cron = "0 30 11 * * MON-FRI")
        @Scheduled(cron = "0 0 14 * * MON-FRI")
        public void twoCrons() {}

        @Scheduled(cron = "0 0 9 * * MON-FRI")
        @Scheduled(fixedDelay = 600_000)
        public void cronAndFixedDelay() {}

        @Scheduled(initialDelay = 240_000)
        public void onceAfterStart() {}

        public void notScheduled() {}
    }

    private BatchJobExecutionRepository repository;
    /** 저장할 때마다 그 순간의 '이름:상태'. */
    private final List<String> saved = new ArrayList<>();
    private BatchJobExecution last;
    /** 서버 컨텍스트에 닿은 '닫힘' 신호가 어느 컨텍스트의 것이었나. */
    private final List<ApplicationContext> closedSignals = new ArrayList<>();
    private AnnotationConfigApplicationContext server;
    private BotLeaderElectionService heartbeat;
    private DailyJob dailyJob;
    private WhileStopping whileStopping;

    @BeforeEach
    void setUp() {
        repository = mock(BatchJobExecutionRepository.class);
        when(repository.save(any(BatchJobExecution.class))).thenAnswer(inv -> {
            last = inv.getArgument(0);
            saved.add(last.getJobName() + ":" + last.getStatus());
            return last;
        });
        // 닫힌 Redis 연결 — 12/19 의 그 예외
        RedisConnectionFactory stoppedRedis = mock(RedisConnectionFactory.class);
        when(stoppedRedis.getConnection()).thenThrow(
                new IllegalStateException("LettuceConnectionFactory has been STOPPED. Use start() to initialize it"));

        server = new AnnotationConfigApplicationContext();
        server.register(AutoProxy.class);
        server.registerBean(BatchJobExecutionRepository.class, () -> repository);
        server.registerBean(ScheduledJobMonitorAspect.class);
        server.registerBean(RedisConnectionFactory.class, () -> stoppedRedis);
        server.registerBean(BotLeaderElectionService.class);
        server.registerBean(DailyJob.class);
        server.registerBean(WhileStopping.class, () -> new WhileStopping(() -> heartbeat.heartbeat()));
        server.addApplicationListener((ApplicationListener<ContextClosedEvent>) e -> closedSignals.add(e.getApplicationContext()));
        server.refresh();
        heartbeat = server.getBean(BotLeaderElectionService.class);
        dailyJob = server.getBean(DailyJob.class);
        whileStopping = server.getBean(WhileStopping.class);
    }

    @AfterEach
    void tearDown() {
        server.close();
    }

    @Test
    @DisplayName("재현: 서버가 꺼지는 중에 시작한 Heartbeat 회차는 '실패'로 남지 않는다 — 기록하지 않는다")
    void heartbeatThatStartsWhileTheServerIsShuttingDownIsNotRecorded() {
        server.close();

        assertThat(whileStopping.ran).as("꺼지는 중에 Heartbeat 가 실제로 한 번 돌았다").isEqualTo(1);
        assertThat(saved).isEmpty();

        heartbeat.heartbeat();      // 연결이 다 닫힌 뒤에 한 번 더 — 실행기가 멈추기 전이면 또 돈다
        assertThat(saved).isEmpty();
    }

    @Test
    @DisplayName("꺼지는 중이 아닐 때 Redis 가 답하지 않으면 그 회차는 그대로 '실패'다 — 진짜 장애를 가리지 않는다")
    void heartbeatFailureWhileTheServerIsUpIsStillRecorded() {
        heartbeat.heartbeat();

        assertThat(saved).containsExactly("Heartbeat:RUNNING", "Heartbeat:FAILED");
        assertThat(last.getErrorMessage()).contains("봇 리더 확인(Redis)").contains("has been STOPPED");
    }

    @Test
    @DisplayName("시각이 정해진 작업(cron)은 꺼지는 중에 시작해도 그대로 기록한다 — 그날 할 일을 못 했으면 '실패'로 보여야 한다")
    void timedJobIsRecordedEvenWhileTheServerIsShuttingDown() {
        server.close();

        dailyJob.daily();
        dailyJob.failWith(new IllegalStateException("HikariDataSource has been closed"));
        assertThatThrownBy(dailyJob::daily).isInstanceOf(IllegalStateException.class);

        assertThat(saved).containsExactly("Daily:RUNNING", "Daily:SUCCESS", "Daily:RUNNING", "Daily:FAILED");
        assertThat(last.getErrorMessage()).isEqualTo("HikariDataSource has been closed");
    }

    @Test
    @DisplayName("다른 컨텍스트(자식)가 닫힌 것은 서버가 꺼지는 것이 아니다 — 간격 작업의 기록이 그 뒤로 끊기지 않는다")
    void closingAChildContextIsNotTheServerShuttingDown() {
        AnnotationConfigApplicationContext child = new AnnotationConfigApplicationContext();
        child.setParent(server);
        child.refresh();
        child.close();
        assertThat(closedSignals).as("자식이 닫힌 신호가 서버 컨텍스트에도 전해졌다").containsExactly(child);

        heartbeat.heartbeat();

        assertThat(saved).containsExactly("Heartbeat:RUNNING", "Heartbeat:FAILED");
    }

    @Test
    @DisplayName("꺼지기 전에 시작한 회차는 간격 작업이어도 그대로 기록한다 — 기록하지 않는 것은 꺼지는 중에 '시작한' 회차뿐이다")
    void runThatStartedBeforeTheShutdownIsRecorded() {
        ApplicationContext context = mock(ApplicationContext.class);
        ScheduledJobMonitorAspect aspect = new ScheduledJobMonitorAspect(repository);
        aspect.setApplicationContext(context);
        Runnable[] work = {() -> {}};
        class Interval {
            @Scheduled(fixedDelay = 1_500_000)
            public void warm() {
                work[0].run();
            }
        }
        AspectJProxyFactory factory = new AspectJProxyFactory(new Interval());
        factory.setProxyTargetClass(true);
        factory.addAspect(aspect);
        Interval job = factory.getProxy();

        work[0] = () -> {
            aspect.onApplicationEvent(new ContextClosedEvent(context));     // 도는 도중에 서버가 꺼지기 시작했다
            ScheduledJobRun.markFailed("복합 신호 워밍 — LettuceConnectionFactory has been STOPPED");
        };
        job.warm();
        assertThat(saved).containsExactly("Warm:RUNNING", "Warm:FAILED");

        saved.clear();
        job.warm();                                                         // 그 뒤에 시작한 회차
        assertThat(saved).isEmpty();
    }

    @Test
    @DisplayName("간격 작업 = fixedDelay·fixedRate 만 있는 작업. cron 이 하나라도 있으면 시각이 정해진 작업이다")
    void intervalJobsAreThoseWithoutACron() throws Exception {
        assertThat(interval(Schedules.class, "fixedDelay")).isTrue();
        assertThat(interval(Schedules.class, "fixedDelayFromSettings")).isTrue();
        assertThat(interval(Schedules.class, "fixedRate")).isTrue();
        assertThat(interval(Schedules.class, "fixedRateFromSettings")).isTrue();

        assertThat(interval(Schedules.class, "cron")).isFalse();
        assertThat(interval(Schedules.class, "twoCrons")).isFalse();
        assertThat(interval(Schedules.class, "cronAndFixedDelay")).isFalse();
        assertThat(interval(Schedules.class, "onceAfterStart")).isFalse();
        assertThat(interval(Schedules.class, "notScheduled")).isFalse();

        // 이 서버의 작업으로: 10초 간격 봇 리더 확인은 간격 작업, 16:35 대량보유 공시 알림은 시각이 정해진 작업
        assertThat(interval(BotLeaderElectionService.class, "heartbeat")).isTrue();
        assertThat(interval(PreemptiveRadarService.class, "scheduledLargeHoldingAlert")).isFalse();
    }

    private static boolean interval(Class<?> type, String methodName) throws Exception {
        Method method = type.getDeclaredMethod(methodName);
        return ScheduledJobMonitorAspect.runsOnInterval(method);
    }
}
