package com.myplatform.backend.service;

import com.myplatform.backend.entity.BatchJobExecution;
import com.myplatform.backend.repository.BatchJobExecutionRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 배치 실패 알림은 사유에 무슨 글자가 섞여도 도착한다(2026-12-16).
 *
 * <p>재현: 외부 서버가 오류 페이지를 돌려주면 사유가 {@code 502 Bad Gateway: "<html>…"} 가 된다. 이 알림들은 HTML 형식으로 나가고
 * {@code TelegramNotificationService.sendMessage} 에는 평문 재발송이 없어, 텔레그램이 400 으로 거절하면 23:30 보고가 통째로 사라진다 —
 * 실패가 있는 날에만 안 오는 보고가 된다.
 */
class BatchJobMonitorServiceTest {

    private static final String GATEWAY_ERROR =
            "502 Bad Gateway: \"<html><head><title>502 & down</title></head><body></body></html>\"";

    private final BatchJobExecutionRepository repository = mock(BatchJobExecutionRepository.class);
    private final TelegramNotificationService telegram = mock(TelegramNotificationService.class);
    private final BatchJobMonitorService service = new BatchJobMonitorService(repository, telegram);

    private String dailyReportWithFailure(String reason) {
        BatchJobExecution failed = BatchJobExecution.builder().jobName("Scheduled Fetch Gold Price").status("FAILED")
                .startedAt(LocalDateTime.of(2026, 12, 16, 15, 30)).errorMessage(reason).build();
        when(repository.countByStatusAndStartedAtAfter(eq("FAILED"), any())).thenReturn(1L);
        when(repository.findByStatusAndStartedAtAfterOrderByStartedAtDesc(eq("FAILED"), any())).thenReturn(List.of(failed));
        when(repository.findByStatusAndStartedAtAfterOrderByStartedAtDesc(eq("RUNNING"), any())).thenReturn(List.of());
        service.sendDailyHealthCheck();
        return sent();
    }

    private String sent() {
        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(telegram).sendMessage(message.capture());
        return message.getValue();
    }

    /** 우리가 넣은 굵은 글씨 표시 말고는 태그도, 풀리지 않은 & 도 없어야 텔레그램이 받는다. */
    private static void assertTelegramAccepts(String message) {
        assertThat(message.replace("<b>", "").replace("</b>", "")).doesNotContain("<", ">");
        assertThat(message).doesNotContainPattern("&(?!amp;|lt;|gt;)");
    }

    @Test
    @DisplayName("재현: 실패 사유에 오류 페이지가 섞여도 23:30 보고가 도착하고 사유가 읽힌다")
    void dailyReportSurvivesHtmlInTheReason() {
        String message = dailyReportWithFailure(GATEWAY_ERROR);

        assertTelegramAccepts(message);
        assertThat(message).contains("실패: 1건", "Scheduled Fetch Gold Price", "502 Bad Gateway: \"&lt;html&gt;");
    }

    @Test
    @DisplayName("사유는 80자에서 먼저 자르고 바꾼다 — 바꾼 글자(&lt;)의 중간이 잘리지 않는다")
    void reasonIsCutBeforeEscaping() {
        String message = dailyReportWithFailure("x".repeat(79) + "<tail>");

        assertTelegramAccepts(message);
        assertThat(message).contains("x".repeat(79) + "&lt;\n").doesNotContain("tail");
    }

    @Test
    @DisplayName("재무 배치의 즉시 알림도 같다 — 기록에는 원문 사유가 그대로 남는다")
    void immediateAlertSurvivesHtmlInTheReason() {
        service.alertFailure("재무데이터_아침수집", GATEWAY_ERROR);

        String message = sent();
        assertTelegramAccepts(message);
        assertThat(message).contains("재무데이터_아침수집", "502 Bad Gateway: \"&lt;html&gt;");
        ArgumentCaptor<BatchJobExecution> row = ArgumentCaptor.forClass(BatchJobExecution.class);
        verify(repository).save(row.capture());
        assertThat(row.getValue().getErrorMessage()).isEqualTo(GATEWAY_ERROR);
    }
}
