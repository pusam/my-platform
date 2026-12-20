package com.myplatform.backend.aspect;

import com.myplatform.backend.entity.BatchJobExecution;
import com.myplatform.backend.repository.BatchJobExecutionRepository;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.annotation.Order;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.annotation.Schedules;
import org.springframework.stereotype.Component;

import java.lang.reflect.Method;
import java.time.LocalDateTime;

/**
 * 예약 작업의 실행 기록(배치 화면·23:30 헬스체크가 읽는다).
 *
 * <p>{@code @Order(0)} — 작업의 트랜잭션({@code @Transactional})보다 바깥에서 돈다(2026-12-17). 순서가 없을 땐 트랜잭션이 바깥이라
 * 작업이 되돌려지면 배치 기록도 같이 되돌려져, 실패한 작업이 '기록 없음'이 됐다. 커밋이 거절된 것도 여기서 실패로 보인다.
 *
 * <p>서버가 꺼지는 중에 시작한 '간격' 작업(fixedDelay·fixedRate)의 회차는 기록하지 않는다(2026-12-21). 예약 실행기는 하던 일을 끝내고
 * 꺼지게 돼 있어({@code SchedulingConfig}) 꺼지기 시작한 뒤에도 새 회차를 시작하는데, 그때는 스프링이 Redis 같은 연결을 이미 닫은
 * 뒤다 — 10초마다 도는 봇 리더 확인이 배포할 때마다 '실패' 한 줄을 남겼다(12/19). 그 회차는 작업의 실패가 아니고, 간격 작업은 서버가
 * 다시 뜨면 그 간격으로 다시 돈다. 시각이 정해진 작업(cron)은 지나간 회차를 다시 돌지 않으니 꺼지는 중에도 그대로 기록한다 —
 * 그날 할 일을 못 했으면 그건 알아야 한다.
 */
@Aspect
@Order(0)
@Component
public class ScheduledJobMonitorAspect implements ApplicationContextAware, ApplicationListener<ContextClosedEvent> {

    private static final Logger log = LoggerFactory.getLogger(ScheduledJobMonitorAspect.class);

    private final BatchJobExecutionRepository repository;

    private volatile ApplicationContext applicationContext;
    /** 이 서버가 꺼지기 시작했다 — 한 번 켜지면 그대로다(프로세스가 끝난다). */
    private volatile boolean shuttingDown;

    public ScheduledJobMonitorAspect(BatchJobExecutionRepository repository) {
        this.repository = repository;
    }

    @Override
    public void setApplicationContext(ApplicationContext applicationContext) {
        this.applicationContext = applicationContext;
    }

    /**
     * 스프링은 연결을 닫기 전에 이 신호부터 보낸다. 이 서버의 컨텍스트가 닫힐 때만 본다 — 자식 컨텍스트가 닫힌 것도 부모에게 전해지는데,
     * 그걸 서버가 꺼지는 것으로 읽으면 그 뒤로 간격 작업의 기록이 영영 끊긴다.
     */
    @Override
    public void onApplicationEvent(ContextClosedEvent event) {
        if (event.getApplicationContext() == applicationContext) {
            shuttingDown = true;
        }
    }

    /**
     * 실행 시각이 둘 이상인 메서드도 잡는다(2026-12-16) — {@code @Scheduled} 를 둘 이상 붙이면 컴파일러가 묶음 {@code @Schedules} 하나로
     * 바꿔 넣어 {@code @annotation(Scheduled)} 에 걸리지 않는다. 장중 추천 스냅샷·주도주 목록·금·은 시세가 그래서 기록에 없었다.
     *
     * <p>실패 = 예외가 나왔거나, 작업이 실패를 잡은 자리에서 {@link ScheduledJobRun#markFailed} 를 불렀다(2026-12-17). 로그만 남기고
     * 끝내면 '성공'으로 적힌다 — {@code ScheduledJobFailureReportTest} 가 그런 자리를 막는다.
     */
    @Around("@annotation(org.springframework.scheduling.annotation.Scheduled)"
            + " || @annotation(org.springframework.scheduling.annotation.Schedules)")
    public Object monitorScheduledJob(ProceedingJoinPoint joinPoint) throws Throwable {
        String methodName = joinPoint.getSignature().getName();
        String className = joinPoint.getTarget().getClass().getSimpleName();

        // 자기 자신(BatchJobCleanupService)의 cleanup은 무한루프 방지를 위해 모니터링 제외
        if ("cleanOldExecutions".equals(methodName) && className.contains("BatchJobCleanup")) {
            return joinPoint.proceed();
        }

        // 고빈도 스케줄러(3~5초 간격)는 DB 부하 방지를 위해 모니터링 제외
        // 스캘핑 매수/매도, 캐시 워머 등
        if (className.contains("AutoTradingBot") || className.contains("MarketCacheWarmer")) {
            return joinPoint.proceed();
        }

        // 헬스체크 자기 자신 제외 (자신을 "행 의심"으로 보고하는 문제 방지)
        if ("sendDailyHealthCheck".equals(methodName)) {
            return joinPoint.proceed();
        }

        // 서버가 꺼지는 중에 시작한 간격 작업의 회차 — 작업은 그대로 돌고 기록만 남기지 않는다(클래스 설명)
        if (shuttingDown && runsOnInterval(scheduledMethod(joinPoint))) {
            return joinPoint.proceed();
        }

        String jobName = toReadableJobName(methodName);
        String jobClass = joinPoint.getTarget().getClass().getName();

        BatchJobExecution execution = BatchJobExecution.builder()
                .jobName(jobName)
                .jobClass(jobClass)
                .startedAt(LocalDateTime.now())
                .status("RUNNING")
                .build();

        BatchJobExecution started;
        try {
            started = repository.save(execution);
        } catch (Exception e) {
            log.warn("배치 모니터링 기록 실패 (시작): {}", e.getMessage());
            return joinPoint.proceed();
        }

        long start = System.currentTimeMillis();
        ScheduledJobRun run = ScheduledJobRun.open();
        try {
            return joinPoint.proceed();
        } catch (Throwable ex) {
            run.add(ScheduledJobRun.describe(ex));
            throw ex;
        } finally {
            started.setFinishedAt(LocalDateTime.now());
            started.setDurationMs(System.currentTimeMillis() - start);
            run.finish(failure -> record(started, failure));
        }
    }

    /** 끝난 회차를 적는다 — {@code failure} 가 null 이면 성공. 기록을 못 남긴 것이 작업의 실패로 보이지 않게 던지지 않는다. */
    private void record(BatchJobExecution execution, String failure) {
        execution.setStatus(failure == null ? "SUCCESS" : "FAILED");
        execution.setErrorMessage(truncate(failure, 2000));
        try {
            repository.save(execution);
        } catch (Exception e) {
            log.warn("배치 모니터링 기록 실패 (끝): {} — {}", execution.getJobName(), e.getMessage());
        }
    }

    private static Method scheduledMethod(ProceedingJoinPoint joinPoint) {
        Method method = ((MethodSignature) joinPoint.getSignature()).getMethod();
        return AopUtils.getMostSpecificMethod(method, joinPoint.getTarget().getClass());
    }

    /**
     * 간격으로만 도는 작업인가 — fixedDelay·fixedRate 가 있고 cron 이 하나도 없다. 값은 읽지 않는다(설정에서 오는 글자일 수 있다).
     * cron 이 섞여 있으면 시각이 정해진 작업으로 보고 기록한다.
     */
    static boolean runsOnInterval(Method method) {
        boolean interval = false;
        for (Scheduled schedule : AnnotatedElementUtils.getMergedRepeatableAnnotations(method, Scheduled.class, Schedules.class)) {
            if (!schedule.cron().isEmpty()) return false;
            interval |= schedule.fixedDelay() >= 0 || !schedule.fixedDelayString().isEmpty()
                    || schedule.fixedRate() >= 0 || !schedule.fixedRateString().isEmpty();
        }
        return interval;
    }

    private String toReadableJobName(String methodName) {
        // camelCase → 읽기 쉬운 이름 (예: updateStockPrices → Update Stock Prices)
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < methodName.length(); i++) {
            char c = methodName.charAt(i);
            if (i == 0) {
                sb.append(Character.toUpperCase(c));
            } else if (Character.isUpperCase(c)) {
                sb.append(' ').append(c);
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private String truncate(String str, int maxLen) {
        if (str == null) return null;
        return str.length() > maxLen ? str.substring(0, maxLen) + "..." : str;
    }
}
