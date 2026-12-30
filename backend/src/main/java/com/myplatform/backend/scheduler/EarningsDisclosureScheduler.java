package com.myplatform.backend.scheduler;

import com.myplatform.backend.aspect.ScheduledJobRun;
import com.myplatform.backend.newcomer.ListResultAlertService;
import com.myplatform.backend.preliminaryresult.PreliminaryResultService;
import com.myplatform.backend.service.EarningsDisclosureService;
import com.myplatform.backend.service.MarketCalendarService;
import com.myplatform.backend.service.SchedulerLockService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * 실적공시 자동 수집 스케줄러
 *
 * [스케줄]
 * - 매일 08:00 (장 시작 전) - DART 실적공시 수집
 * - 매일 16:30 (장 마감 후) - DART 실적공시 수집(알림은 5분 공시 감시 {@code DartDisclosureMonitorService} 가 보낸다)
 * - 두 회차 모두 목록을 받은 뒤 새 잠정실적의 원문을 읽는다({@link PreliminaryResultService} — 카드 표시용), 목록 회사의 새 실적을 알린다
 * - 서버 시작 시 1회 자동 수집(목록이 비었을 때만) · 부팅 11분 뒤 아직 읽지 않은 잠정실적 원문을 마저 읽는다
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class EarningsDisclosureScheduler {

    private static final int BOOT_CATCH_UP_MINUTES = 11;
    /** 부팅 뒤 읽기를 이어 도는 횟수 — 한 번에 {@code MAX_PER_RUN} 건씩. */
    static final int BOOT_ROUNDS = 3;

    private final EarningsDisclosureService earningsService;
    private final PreliminaryResultService preliminaryResults;
    private final ListResultAlertService listResultAlert;
    private final SchedulerLockService schedulerLockService;
    private final MarketCalendarService marketCalendar;

    /**
     * 매일 08:00 - 장 시작 전 실적공시 수집
     */
    @Scheduled(scheduler = "batchScheduler", cron = "0 0 8 * * MON-FRI", zone = "Asia/Seoul")
    public void collectMorning() {
        if (marketCalendar.isMarketClosed()) {
            log.info("[실적공시] 08:00 휴장일 — 수집 스킵");
            return;
        }
        if (!schedulerLockService.tryLock("earnings.morning", Duration.ofMinutes(30))) {
            log.debug("[실적공시] 08:00 다른 인스턴스에서 진행 중 — 스킵");
            return;
        }
        log.info("=== [실적공시] 08:00 자동 수집 시작 ===");
        try {
            int collected = earningsService.collectEarningsDisclosures();
            log.info("=== [실적공시] 08:00 수집 완료: {}건 ===", collected);
            readPreliminaryResults();
        } catch (Exception e) {
            log.error("=== [실적공시] 08:00 수집 실패: {} ===", e.getMessage(), e);
            ScheduledJobRun.markFailed("실적공시 수집", e);
        }
    }

    /**
     * 매일 16:30 - 장 마감 후 실적공시 수집
     */
    @Scheduled(scheduler = "batchScheduler", cron = "0 30 16 * * MON-FRI", zone = "Asia/Seoul")
    public void collectAfternoon() {
        if (marketCalendar.isMarketClosed()) {
            log.info("[실적공시] 16:30 휴장일 — 수집 스킵");
            return;
        }
        if (!schedulerLockService.tryLock("earnings.afternoon", Duration.ofMinutes(30))) {
            log.debug("[실적공시] 16:30 다른 인스턴스에서 진행 중 — 스킵");
            return;
        }
        log.info("=== [실적공시] 16:30 자동 수집 시작 ===");
        try {
            int collected = earningsService.collectEarningsDisclosures();
            log.info("=== [실적공시] 16:30 수집 완료: {}건 ===", collected);
            readPreliminaryResults();
        } catch (Exception e) {
            log.error("=== [실적공시] 16:30 수집 실패: {} ===", e.getMessage(), e);
            ScheduledJobRun.markFailed("실적공시 수집", e);
        }
    }

    /** 새 잠정실적의 원문을 읽는다 — 여기서 실패해도 목록 수집은 끝난 것이다. */
    private void readPreliminaryResults() {
        try {
            preliminaryResults.readNew();
        } catch (Exception e) {
            log.error("[잠정실적] 원문 읽기 실패: {}", e.getMessage(), e);
            ScheduledJobRun.markFailed("잠정실적 읽기", e);
        }
        try {
            listResultAlert.sendNew();
        } catch (Exception e) {
            log.error("[목록 실적] 알림 실패: {}", e.getMessage(), e);
            ScheduledJobRun.markFailed("목록 실적 알림", e);
        }
    }

    /**
     * 부팅 뒤 한 번 — 아직 읽지 않은 잠정실적 원문을 마저 읽는다. 배포는 대개 16:30 회차 뒤라, 이것이 없으면 새 버전이 읽을 것이 다음 거래일
     * 08:00 까지 남아 그날 07:30 브리핑의 '이번 주 실적 발표'가 빈다. 이미 받아 둔 목록의 지난 공시라 휴장일에도 읽는다. 목록을 새로 받거나
     * 알림을 보내지는 않는다.
     */
    @Scheduled(scheduler = "batchScheduler", initialDelay = BOOT_CATCH_UP_MINUTES, timeUnit = TimeUnit.MINUTES)
    public void readPreliminaryResultsOnBoot() {
        try {
            int round = 1;
            while (preliminaryResults.readNew() && round < BOOT_ROUNDS) round++;
        } catch (Exception e) {
            log.error("[잠정실적] 부팅 뒤 읽기 실패: {}", e.getMessage(), e);
            ScheduledJobRun.markFailed("잠정실적 읽기", e);
        }
    }

    /**
     * 서버 시작 시 자동 수집 (데이터 없을 경우)
     */
    @EventListener(ApplicationReadyEvent.class)
    @Async
    public void onStartup() {
        try {
            Thread.sleep(30000); // 30초 후 실행 (다른 초기화 완료 대기)

            if (!earningsService.isAvailable()) {
                log.info("[실적공시] DART API 미설정 - 자동 수집 생략");
                return;
            }

            // 최근 데이터 있는지 확인
            var recent = earningsService.getRecentDisclosures(1);
            if (recent.isEmpty()) {
                log.info("[실적공시] 데이터 없음 - 초기 수집 시작");
                int collected = earningsService.collectEarningsDisclosures();
                log.info("[실적공시] 초기 수집 완료: {}건", collected);
            } else {
                log.info("[실적공시] 기존 데이터 {}건 존재 - 초기 수집 생략", recent.size());
            }
        } catch (Exception e) {
            log.error("[실적공시] 초기 수집 실패: {}", e.getMessage());
        }
    }
}
