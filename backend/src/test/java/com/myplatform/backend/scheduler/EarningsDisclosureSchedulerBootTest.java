package com.myplatform.backend.scheduler;

import com.myplatform.backend.newcomer.ListResultAlertService;
import com.myplatform.backend.preliminaryresult.PreliminaryResultService;
import com.myplatform.backend.service.EarningsDisclosureService;
import com.myplatform.backend.service.MarketCalendarService;
import com.myplatform.backend.service.SchedulerLockService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 배포는 대개 16:30 회차 뒤다 — 새로 읽을 것이 다음 거래일 08시까지 남으면 그날 07:30 브리핑('이번 주 실적 발표')이 빈 채로 나간다.
 * 2026-12-30 저녁 배포가 그럴 참이었다(12/31~1/3 휴장).
 */
class EarningsDisclosureSchedulerBootTest {

    private final EarningsDisclosureService list = mock(EarningsDisclosureService.class);
    private final PreliminaryResultService preliminaryResults = mock(PreliminaryResultService.class);
    private final ListResultAlertService alert = mock(ListResultAlertService.class);
    private final MarketCalendarService calendar = mock(MarketCalendarService.class);
    private final EarningsDisclosureScheduler scheduler =
            new EarningsDisclosureScheduler(list, preliminaryResults, alert, mock(SchedulerLockService.class), calendar);

    @Test
    @DisplayName("재현: 부팅 뒤 읽을 것이 남아 있으면 휴장일이어도 다 읽는다 — 목록을 새로 받거나 알림을 보내지는 않는다")
    void readsEverythingLeftAfterABoot() {
        when(preliminaryResults.readNew()).thenReturn(true, false);

        scheduler.readPreliminaryResultsOnBoot();

        verify(preliminaryResults, times(2)).readNew();
        verifyNoInteractions(list, alert, calendar);
    }

    @Test
    @DisplayName("끝없이 돌지 않는다 — 몇 번 읽고도 남으면 다음 회차 몫이다")
    void stopsAfterAFewRounds() {
        when(preliminaryResults.readNew()).thenReturn(true);

        scheduler.readPreliminaryResultsOnBoot();

        verify(preliminaryResults, times(EarningsDisclosureScheduler.BOOT_ROUNDS)).readNew();
    }

    @Test
    @DisplayName("읽다가 실패해도 예외를 밖으로 던지지 않는다")
    void failureStaysInside() {
        when(preliminaryResults.readNew()).thenThrow(new IllegalStateException("DB"));

        assertThatCode(scheduler::readPreliminaryResultsOnBoot).doesNotThrowAnyException();
        verify(preliminaryResults, times(1)).readNew();
    }
}
