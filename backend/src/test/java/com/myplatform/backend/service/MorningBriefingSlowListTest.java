package com.myplatform.backend.service;

import com.myplatform.backend.newcomer.ListResultAlertService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 07:30 브리핑의 '이번 주 실적 발표' 줄은 60초까지만 기다린다(2026-12-30 재검토).
 *
 * <p>재현: 그 줄은 저평가 목록을 새로 만들고, 목록은 종목마다 DART 위험 공시를 하나씩 묻는다(최대 30건 · 건당 15초). DART 가 응답하지 않는
 * 아침이면 브리핑 전체가 7분까지 늦는다.
 */
class MorningBriefingSlowListTest {

    private final ListResultAlertService lists = mock(ListResultAlertService.class);
    private final MorningBriefingService service = mock(MorningBriefingService.class, CALLS_REAL_METHODS);

    private String appended() {
        ReflectionTestUtils.setField(service, "listResults", lists);
        StringBuilder sb = new StringBuilder();
        ReflectionTestUtils.invokeMethod(service, "appendExpectedResults", sb);
        return sb.toString();
    }

    @Test
    @DisplayName("재현: 목록이 늦으면 그 줄 없이 보낸다 — 브리핑을 붙잡지 않는다")
    void slowListDoesNotHoldTheBriefing() {
        CountDownLatch released = new CountDownLatch(1);
        when(lists.expectedResults()).thenAnswer(i -> {
            released.await(10, TimeUnit.SECONDS);
            return "늦은 줄";
        });
        ReflectionTestUtils.setField(service, "expectedResultsWait", Duration.ofMillis(100));

        long from = System.nanoTime();
        assertThat(appended()).isEmpty();
        assertThat(Duration.ofNanos(System.nanoTime() - from)).isLessThan(Duration.ofSeconds(5));
        released.countDown();
    }

    @Test
    @DisplayName("제때 오면 그대로 붙이고, 실패하면 그 줄만 빠진다")
    void onTimeOrFailed() {
        ReflectionTestUtils.setField(service, "expectedResultsWait", Duration.ofSeconds(5));
        when(lists.expectedResults()).thenReturn("\n이번 주 실적 발표");
        assertThat(appended()).isEqualTo("\n이번 주 실적 발표");
        when(lists.expectedResults()).thenThrow(new IllegalStateException("db"));
        assertThat(appended()).isEmpty();
    }
}
