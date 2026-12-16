package com.myplatform.backend.aspect;

import com.myplatform.backend.util.SecretRedaction;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * 지금 돌고 있는 예약 작업의 한 회차 — 예외를 던지지 않고도 '이 회차는 실패했다'를 배치 기록에 남긴다(2026-12-17).
 *
 * <p>배치 기록({@link ScheduledJobMonitorAspect})은 예외가 나왔는가로만 성공·실패를 갈랐는데, 예약 작업 대부분은 실패를 잡아 로그만
 * 남긴다 — 남은 단계를 계속하거나, 앞에서 한 일을 트랜잭션과 함께 되돌리지 않으려고. 그래서 못 한 회차가 '성공'으로 적혔다.
 * 실패를 잡는 자리에서 {@link #markFailed} 를 부르면 작업의 흐름은 그대로 두고 기록만 '실패'가 된다.
 *
 * <ul>
 * <li>예약 작업이 아닌 호출(부팅·화면·수동)에서는 아무 일도 하지 않는다 — 여러 곳에서 부르는 안쪽 메서드에서 그냥 불러도 된다.</li>
 * <li>다른 스레드로 넘기는 일은 {@link #carry} 로 감싼다. 회차가 끝난 뒤에 알게 된 실패(텔레그램 발송)도 그 회차의 기록을 고친다.</li>
 * <li>실패 = 그 회차가 할 일을 못 했다(출처가 거절, 결과를 저장·발송하지 못함). 종목 몇 개를 못 받은 것은 실패가 아니고, 절반 넘게
 *     못 했으면 실패다. 할 일이 없던 회차(휴장일·후보 0건)는 성공이다 — 매일 나오는 '실패'는 아무도 안 본다.</li>
 * </ul>
 */
public final class ScheduledJobRun {

    /** 사유를 이만큼만 적는다 — 화면 한 칸과 23:30 보고에 들어가는 글이다. */
    static final int MAX_REASONS = 5;

    private static final ThreadLocal<ScheduledJobRun> CURRENT = new ThreadLocal<>();

    /** 예약 작업이 다른 예약 작업을 부른 경우의 바깥 회차 — 안쪽의 실패는 안쪽 기록에만 남는다. */
    private final ScheduledJobRun outer;
    private final Set<String> reasons = new LinkedHashSet<>();
    private Consumer<String> record;

    private ScheduledJobRun(ScheduledJobRun outer) {
        this.outer = outer;
    }

    /** 이 회차가 할 일을 하지 못했다고 남긴다. 흐름은 바꾸지 않는다. */
    public static void markFailed(String reason) {
        ScheduledJobRun run = CURRENT.get();
        if (run != null) run.add(reason);
    }

    /** {@code what} 을 하다 {@code cause} 로 실패했다고 남긴다. */
    public static void markFailed(String what, Throwable cause) {
        markFailed(what + " — " + describe(cause));
    }

    /** {@code total} 개 중 절반 넘게 실패했을 때만 남긴다 — 몇 개 못 받은 회차까지 '실패'로 적지 않는다. */
    public static void markFailedIfMost(String what, int failed, int total) {
        if (failed > 0 && failed * 2 > total) markFailed(what + " — " + total + "건 중 " + failed + "건 실패");
    }

    /** 다른 스레드에서 돌 일이 이 회차의 일부임을 이어 준다. 회차 밖에서 부르면 {@code task} 그대로다. */
    public static Runnable carry(Runnable task) {
        ScheduledJobRun run = CURRENT.get();
        if (run == null) return task;
        return () -> {
            ScheduledJobRun before = CURRENT.get();
            CURRENT.set(run);
            try {
                task.run();
            } finally {
                restore(before);
            }
        };
    }

    static ScheduledJobRun open() {
        ScheduledJobRun run = new ScheduledJobRun(CURRENT.get());
        CURRENT.set(run);
        return run;
    }

    /**
     * 회차를 닫고 결과를 적는다 — {@code record} 는 실패 사유(성공이면 null)로 지금 한 번, 뒤늦은 실패가 올 때마다 다시 불린다.
     * 같은 잠금 안이라 뒤늦은 '실패'를 '성공'이 덮지 못한다.
     */
    void finish(Consumer<String> record) {
        restore(outer);
        synchronized (this) {
            this.record = record;
            record.accept(failure());
        }
    }

    synchronized void add(String reason) {
        if (!reasons.add(SecretRedaction.redact(reason)) || record == null) return;
        record.accept(failure());
    }

    /** 메시지가 없는 예외는 종류라도 남긴다. */
    static String describe(Throwable cause) {
        if (cause == null) return "원인 모름";
        String message = cause.getMessage();
        return message == null || message.isBlank() ? cause.getClass().getSimpleName() : message;
    }

    private String failure() {
        if (reasons.isEmpty()) return null;
        String shown = reasons.stream().limit(MAX_REASONS).collect(Collectors.joining(" / "));
        return reasons.size() > MAX_REASONS ? shown + " / 외 " + (reasons.size() - MAX_REASONS) + "건" : shown;
    }

    private static void restore(ScheduledJobRun before) {
        if (before == null) CURRENT.remove();
        else CURRENT.set(before);
    }
}
