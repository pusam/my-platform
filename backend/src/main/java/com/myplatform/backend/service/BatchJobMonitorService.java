package com.myplatform.backend.service;

import com.myplatform.backend.dto.BatchJobExecutionDto;
import com.myplatform.backend.dto.BatchJobSummaryDto;
import com.myplatform.backend.entity.BatchJobExecution;
import com.myplatform.backend.repository.BatchJobExecutionRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@Slf4j
public class BatchJobMonitorService {

    private final BatchJobExecutionRepository repository;
    private final TelegramNotificationService telegramService;

    public BatchJobMonitorService(BatchJobExecutionRepository repository,
                                   TelegramNotificationService telegramService) {
        this.repository = repository;
        this.telegramService = telegramService;
    }

    public Page<BatchJobExecutionDto> getRecentExecutions(String jobName, int page, int size) {
        Pageable pageable = PageRequest.of(page, size);

        if (jobName != null && !jobName.isBlank()) {
            return repository.findByJobNameOrderByStartedAtDesc(jobName, pageable)
                    .map(BatchJobExecutionDto::fromEntity);
        }
        return repository.findByOrderByStartedAtDesc(pageable)
                .map(BatchJobExecutionDto::fromEntity);
    }

    public BatchJobSummaryDto getSummary() {
        LocalDateTime todayStart = LocalDate.now().atStartOfDay();
        List<String> jobNames = repository.findDistinctJobNames();

        long successToday = repository.countByStatusAndStartedAtAfter("SUCCESS", todayStart);
        long failedToday = repository.countByStatusAndStartedAtAfter("FAILED", todayStart);
        long runningNow = repository.countByStatusAndStartedAtAfter("RUNNING", todayStart);
        long totalToday = successToday + failedToday + runningNow;

        return BatchJobSummaryDto.builder()
                .totalToday(totalToday)
                .successToday(successToday)
                .failedToday(failedToday)
                .runningNow(runningNow)
                .jobNames(jobNames)
                .build();
    }

    public List<String> getJobNames() {
        return repository.findDistinctJobNames();
    }

    /**
     * 일일 스케줄러 헬스체크 — 매일 23:30 텔레그램 발송
     * 오늘 실행된 전체 배치 작업의 성공/실패 요약 + 실패 작업 상세
     */
    @Scheduled(scheduler = "batchScheduler", cron = "0 30 23 * * MON-FRI", zone = "Asia/Seoul")
    public void sendDailyHealthCheck() {
        LocalDateTime todayStart = LocalDate.now().atStartOfDay();
        String today = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd"));

        long successCount = repository.countByStatusAndStartedAtAfter("SUCCESS", todayStart);
        long failedCount = repository.countByStatusAndStartedAtAfter("FAILED", todayStart);
        long runningCount = repository.countByStatusAndStartedAtAfter("RUNNING", todayStart);
        long totalCount = successCount + failedCount + runningCount;

        // 실패 작업 상세 목록
        List<BatchJobExecution> failedJobs =
                repository.findByStatusAndStartedAtAfterOrderByStartedAtDesc("FAILED", todayStart);

        // RUNNING 상태가 23:30까지 남아있으면 행(hang) 의심
        List<BatchJobExecution> stuckJobs =
                repository.findByStatusAndStartedAtAfterOrderByStartedAtDesc("RUNNING", todayStart);

        String statusEmoji = (failedCount == 0 && stuckJobs.isEmpty()) ? "✅" : "⚠️";

        StringBuilder sb = new StringBuilder();
        sb.append(String.format("<b>%s 일일 스케줄러 헬스체크</b>\n\n", statusEmoji));
        sb.append(String.format("📅 %s\n\n", today));
        sb.append(String.format("📊 <b>실행 요약</b>\n"));
        sb.append(String.format("  • 전체: %d건\n", totalCount));
        sb.append(String.format("  • 성공: %d건\n", successCount));
        sb.append(String.format("  • 실패: %d건\n", failedCount));

        if (runningCount > 0) {
            sb.append(String.format("  • 실행중(행 의심): %d건\n", runningCount));
        }

        if (!failedJobs.isEmpty()) {
            appendFailures(sb, failedJobs, todayStart);
        }

        if (!stuckJobs.isEmpty()) {
            sb.append(String.format("\n⏳ <b>행(Hang) 의심 (%d건)</b>\n", stuckJobs.size()));
            for (BatchJobExecution job : stuckJobs) {
                String time = job.getStartedAt().format(DateTimeFormatter.ofPattern("HH:mm"));
                sb.append(String.format("  • <b>%s</b> (%s부터 실행중)\n", job.getJobName(), time));
            }
        }

        if (failedJobs.isEmpty() && stuckJobs.isEmpty()) {
            sb.append("\n🎉 모든 스케줄러가 정상 작동했습니다!");
        }

        sb.append("\n\n━━━━━━━━━━━━━━━━\n🤖 MyPlatform 헬스체크");

        telegramService.sendMessage(sb.toString());
        log.info("일일 헬스체크 알림 발송 - 전체: {}, 성공: {}, 실패: {}", totalCount, successCount, failedCount);
    }

    /** 실패 목록을 여기까지만 쓴다 — 텔레그램 한 통은 4,096자, 넘으면 보고가 통째로 거절된다. */
    private static final int FAILURE_LIST_MAX_CHARS = 3_200;

    /**
     * 실패한 작업 — 작업마다 한 줄(몇 번·언제·마지막 사유). 자주 도는 작업이 잠깐 막히면 같은 실패가 여러 건이라 묶어서 적고,
     * 마지막 실패 뒤의 회차가 성공했으면 그렇게 말한다(2026-12-17). 아직 성공하지 못한 작업이 먼저 온다.
     */
    private void appendFailures(StringBuilder sb, List<BatchJobExecution> failedJobs, LocalDateTime todayStart) {
        Map<String, List<BatchJobExecution>> byJob = failedJobs.stream()      // 최신순 그대로 — 묶음의 첫 행이 마지막 실패다
                .collect(Collectors.groupingBy(job -> jobKey(job.getJobClass(), job.getJobName()), LinkedHashMap::new, Collectors.toList()));
        Map<String, LocalDateTime> lastSuccess = new HashMap<>();
        Set<String> names = failedJobs.stream().map(BatchJobExecution::getJobName).collect(Collectors.toSet());
        for (Object[] row : repository.findLastSuccessStart(todayStart, names)) {
            lastSuccess.put(jobKey(row[0], row[1]), (LocalDateTime) row[2]);
        }
        List<List<BatchJobExecution>> jobs = new ArrayList<>();
        List<List<BatchJobExecution>> recovered = new ArrayList<>();
        byJob.forEach((job, runs) -> {
            LocalDateTime success = lastSuccess.get(job);
            (success != null && success.isAfter(runs.get(0).getStartedAt()) ? recovered : jobs).add(runs);
        });
        int stillFailing = jobs.size();
        jobs.addAll(recovered);

        DateTimeFormatter hhmm = DateTimeFormatter.ofPattern("HH:mm");
        sb.append(String.format("\n🚨 <b>실패 작업 (%d개)</b>\n", jobs.size()));
        for (int i = 0; i < jobs.size(); i++) {
            if (sb.length() > FAILURE_LIST_MAX_CHARS) {
                sb.append(String.format("  • 외 %d개 — 배치 화면에서 확인\n", jobs.size() - i));
                break;
            }
            BatchJobExecution latest = jobs.get(i).get(0);
            int times = jobs.get(i).size();
            String when = latest.getStartedAt().format(hhmm);
            if (times > 1) when = jobs.get(i).get(times - 1).getStartedAt().format(hhmm) + "~" + when + " · " + times + "번";
            if (i >= stillFailing) when += " · 그 뒤 회차는 성공";
            String errorSnippet = latest.getErrorMessage() != null
                    ? latest.getErrorMessage().substring(0, Math.min(80, latest.getErrorMessage().length()))
                    : "에러 메시지 없음";
            // 사유에 '<'·'&' 가 섞이면(외부 서버의 오류 페이지) 텔레그램이 보고를 통째로 거절한다 — 자른 뒤에 바꾼다(2026-12-16)
            sb.append(String.format("  • <b>%s</b> (%s)\n    → %s\n", latest.getJobName(), when,
                    TelegramNotificationService.escapeHtml(errorSnippet)));
        }
    }

    /** 같은 작업인가 — 이름만 보면 다른 클래스의 같은 이름(실적공시·재무의 'Collect Morning')이 한 작업으로 섞인다. */
    private static String jobKey(Object jobClass, Object jobName) {
        return jobClass + "#" + jobName;
    }

    /**
     * 스케줄러 실패 즉시 알림 (중요 배치에서 호출)
     * @param jobName 배치 이름
     * @param error 에러 메시지
     */
    public void alertFailure(String jobName, String error) {
        try {
            String msg = String.format("🚨 <b>배치 실패</b>\n• %s\n• %s\n• %s",
                    jobName, TelegramNotificationService.escapeHtml(error.length() > 100 ? error.substring(0, 100) : error),
                    LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss")));
            telegramService.sendMessage(msg);

            // DB 기록
            BatchJobExecution exec = new BatchJobExecution();
            exec.setJobName(jobName);
            exec.setJobClass(jobName);
            exec.setStartedAt(LocalDateTime.now());
            exec.setFinishedAt(LocalDateTime.now());
            exec.setDurationMs(0L);
            exec.setStatus("FAILED");
            exec.setErrorMessage(error.length() > 500 ? error.substring(0, 500) : error);
            repository.save(exec);
        } catch (Exception e) {
            log.error("[배치알림] 실패 알림 발송 오류: {}", e.getMessage());
        }
    }

    /**
     * 스케줄러 성공 기록 (선택적)
     */
    public void recordSuccess(String jobName, long durationMs) {
        try {
            BatchJobExecution exec = new BatchJobExecution();
            exec.setJobName(jobName);
            exec.setJobClass(jobName);
            exec.setStartedAt(LocalDateTime.now().minusNanos(durationMs * 1_000_000));
            exec.setFinishedAt(LocalDateTime.now());
            exec.setDurationMs(durationMs);
            exec.setStatus("SUCCESS");
            repository.save(exec);
        } catch (Exception e) {
            log.debug("[배치기록] 성공 기록 오류: {}", e.getMessage());
        }
    }
}
