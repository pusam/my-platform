package com.myplatform.backend.service;

import com.myplatform.backend.bootlog.ServerBootRecorder;
import com.myplatform.backend.repository.BatchJobExecutionRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * 재시작으로 끊긴 배치 실행 기록을 부팅 때 닫는다(2026-12-14).
 *
 * <p>왜: 실행 기록({@code batch_job_execution})은 {@code ScheduledJobMonitorAspect} 가 시작 때 RUNNING 으로 적고 끝날 때 바꾼다.
 * 배포 재시작이 잡 도중에 프로세스를 끝내면 바꿀 기회가 없어 RUNNING 이 영영 남는다 — 배치 모니터의 '실행중'이 거짓이 되고
 * 23:30 헬스체크 텔레그램이 '행(Hang) 의심'이라고 알린다(12/14 16:30 실적공시 잡이 16:36 배포 재시작에 끊겼다).
 *
 * <p>무엇을: <b>지금 프로세스가 뜨기 전에 시작된</b> RUNNING 행만 {@code FAILED} + {@link #INTERRUPTED_MESSAGE} 로 닫는다.
 * 그 행은 죽은 프로세스의 것이라 더는 돌 수 없다. 이 프로세스가 시작한 실행(부팅 중 먼저 돈 크론 포함)은 건드리지 않는다 —
 * 23:30 까지 RUNNING 이면 그건 진짜 '행 의심'이다. 끝난 시각·소요시간·결과는 모르니 비워 둔다(§4c).
 * 단일 인스턴스 전제(CLAUDE.md §5) — 여러 대로 늘리면 다른 인스턴스의 실행을 닫는다.
 *
 * <p><b>닫기가 실패해도 부팅은 계속된다</b> — 예외는 WARN 한 줄로 삼킨다({@link ServerBootRecorder} 와 같은 규칙).
 */
@Slf4j
@Component
public class InterruptedBatchRunCloser {

    static final String INTERRUPTED_MESSAGE = "서버 재시작으로 중단됨 — 끝난 시각·결과 모름";

    private final BatchJobExecutionRepository repository;

    public InterruptedBatchRunCloser(BatchJobExecutionRepository repository) {
        this.repository = repository;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        // 실행 기록의 시각은 ScheduledJobMonitorAspect 의 LocalDateTime.now()(시스템 시간대)다 — 같은 시간대로 견준다.
        closeRunsStartedBefore(ServerBootRecorder.currentProcessStartedAt(ZoneId.systemDefault()));
    }

    /** @return 닫은 행 수. 실패는 예외 없이 0. */
    int closeRunsStartedBefore(LocalDateTime processStartedAt) {
        try {
            int closed = repository.closeRunningStartedBefore(processStartedAt, INTERRUPTED_MESSAGE);
            if (closed > 0) {
                log.warn("[배치 모니터] 프로세스 시작({}) 전에 시작돼 '실행중'으로 남은 실행 {}건을 '서버 재시작으로 중단'(FAILED)으로 닫았다",
                        processStartedAt, closed);
            }
            return closed;
        } catch (Exception e) {
            log.warn("[배치 모니터] 재시작으로 끊긴 실행 기록 닫기 실패 — 부팅은 계속한다(배치 모니터에 '실행중'이 남을 수 있다): {}",
                    e.toString());
            return 0;
        }
    }
}
