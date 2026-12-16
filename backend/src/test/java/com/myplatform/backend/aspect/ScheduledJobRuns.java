package com.myplatform.backend.aspect;

import java.util.concurrent.atomic.AtomicReference;

/** 테스트 도우미 — 배치 기록에 무엇이 적힐지 본다. */
public final class ScheduledJobRuns {

    private ScheduledJobRuns() {}

    /** {@code job} 을 예약 작업의 한 회차로 돌리고, 배치 기록에 적힐 실패 사유를 돌려준다(성공이면 null). */
    public static String failureOf(Job job) throws Exception {
        ScheduledJobRun run = ScheduledJobRun.open();
        AtomicReference<String> failure = new AtomicReference<>();
        try {
            job.run();
        } finally {
            run.finish(failure::set);
        }
        return failure.get();
    }

    @FunctionalInterface
    public interface Job {
        void run() throws Exception;
    }
}
