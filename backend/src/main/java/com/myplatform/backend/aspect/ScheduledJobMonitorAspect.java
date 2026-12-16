package com.myplatform.backend.aspect;

import com.myplatform.backend.entity.BatchJobExecution;
import com.myplatform.backend.repository.BatchJobExecutionRepository;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * 예약 작업의 실행 기록(배치 화면·23:30 헬스체크가 읽는다).
 *
 * <p>{@code @Order(0)} — 작업의 트랜잭션({@code @Transactional})보다 바깥에서 돈다(2026-12-17). 순서가 없을 땐 트랜잭션이 바깥이라
 * 작업이 되돌려지면 배치 기록도 같이 되돌려져, 실패한 작업이 '기록 없음'이 됐다. 커밋이 거절된 것도 여기서 실패로 보인다.
 */
@Aspect
@Order(0)
@Component
public class ScheduledJobMonitorAspect {

    private static final Logger log = LoggerFactory.getLogger(ScheduledJobMonitorAspect.class);

    private final BatchJobExecutionRepository repository;

    public ScheduledJobMonitorAspect(BatchJobExecutionRepository repository) {
        this.repository = repository;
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
