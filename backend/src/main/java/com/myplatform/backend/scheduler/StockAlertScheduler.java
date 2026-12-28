package com.myplatform.backend.scheduler;

import com.myplatform.backend.aspect.ScheduledJobRun;
import com.myplatform.backend.service.CompositeAlertService;
import com.myplatform.backend.service.EarningSurpriseService;
import com.myplatform.backend.service.MarketCalendarService;
import com.myplatform.backend.service.MarketTimingService;
import com.myplatform.backend.service.MorningBriefingService;
import com.myplatform.backend.service.QuantScreenerService;
import com.myplatform.backend.service.SchedulerLockService;
import com.myplatform.backend.service.ShortSellingService;
import com.myplatform.backend.service.WatchlistService;
import com.myplatform.backend.shortselling.ShortSellingTradeService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDate;

/**
 * 주식 알림 스케줄러
 * - 시장 상태 알림
 * - 마법의 공식/턴어라운드 종목 알림
 * - 관심종목 목표가 알림 (장중 5분 간격)
 *
 * [활성화 방법]
 * application.yml에 다음 설정 추가:
 * alert:
 *   scheduler:
 *     enabled: true
 *
 * [실행 시간 (한국 시간 기준)]
 * - 장중 5분 간격 (09:00~15:30): 관심종목 목표가 알림
 * - 장 마감 후 (16:45): 시장 상태 알림
 * - 모닝 브리핑 (07:30): 전일 시장 요약 텔레그램 발송
 * - 아침 (08:30): 마법의 공식, 턴어라운드 (장 시작 전 체크)
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class StockAlertScheduler {

    private final CompositeAlertService compositeAlertService;
    private final EarningSurpriseService earningSurpriseService;
    private final MarketTimingService marketTimingService;
    private final MorningBriefingService morningBriefingService;
    private final QuantScreenerService quantScreenerService;
    private final ShortSellingService shortSellingService;
    private final ShortSellingTradeService shortSellingTradeService;
    private final WatchlistService watchlistService;
    private final SchedulerLockService schedulerLockService;
    private final MarketCalendarService marketCalendar;

    @Value("${alert.scheduler.enabled:false}")
    private boolean schedulerEnabled;

    /**
     * 복합 조건 알림(10분)만 따로 — 기본 <b>false</b>. 2026-09-04 마스터를 처음 켠 날 첫 tick 에 36건, 다음 tick 12건이
     * 시그널 채널로 나갔다(16분 65통). 한 번도 돈 적이 없어 임계가 보정된 적이 없고, 60분 쿨다운은 같은 종목의 반복만
     * 막는다. 임계를 실측으로 다시 잡기 전엔 끈다({@code StockAlertSchedulerCompositeGateTest}).
     */
    @Value("${alert.composite.enabled:false}")
    private boolean compositeAlertEnabled;

    /**
     * 꺼져 있으면 부팅 때 한 번 WARN — 이 클래스의 8개 크론이 전부 {@code return} 하는데 스킵 로그가 DEBUG 라
     * prod 에선 아무 흔적이 없다. 그래서 2026-01-29 게이트 도입 후 2026-09-04 까지 모닝브리핑 등이 한 번도
     * 안 돌았는데 아무도 몰랐다(§4c 침묵 금지). 켜져 있으면 조용하다.
     */
    @jakarta.annotation.PostConstruct
    void warnIfDisabled() {
        if (!schedulerEnabled) {
            log.warn("[알림스케줄러] alert.scheduler.enabled=false — 모닝브리핑(07:30)·장전/장마감 알림·관심종목/종합 알림·"
                    + "어닝서프라이즈·공매도 크론 8개가 전부 스킵된다. 의도가 아니면 ALERT_SCHEDULER_ENABLED=true (compose)");
        } else if (!compositeAlertEnabled) {
            log.info("[알림스케줄러] 복합 조건 알림(10분)은 비활성(의도) — 2026-09-04 첫 tick 36건 스팸, 임계 재보정 전. "
                    + "켜려면 ALERT_COMPOSITE_ENABLED=true");
        }
    }

    /**
     * 모닝 브리핑 (평일 07:30)
     * - 장 시작 전 전일 시장 요약 텔레그램 발송
     * - 시장 상태, 외국인/기관 연속매수, 관심종목, 마법의 공식 정보
     */
    @Scheduled(scheduler = "batchScheduler", cron = "0 30 7 * * MON-FRI", zone = "Asia/Seoul")
    public void morningBriefing() {
        if (!schedulerEnabled) return;
        if (marketCalendar.isMarketClosed()) { log.debug("[모닝브리핑] 휴장일 — 스킵"); return; }
        if (!schedulerLockService.tryLock("alert.morning-briefing", Duration.ofMinutes(15))) {
            log.debug("모닝 브리핑 다른 인스턴스에서 발송 중 — 스킵");
            return;
        }
        try {
            morningBriefingService.sendMorningBriefing();
        } catch (Exception e) {
            log.error("모닝 브리핑 발송 실패: {}", e.getMessage(), e);
            ScheduledJobRun.markFailed("모닝 브리핑", e);
        }
    }

    /**
     * 장 마감 후 알림 (평일 16:45)
     * - 16:00 투자자 데이터 수집, 16:30 ADR 수집이 완료된 후 실행
     * - 시장 상태 알림 (과열/공포/폭락일 때만)
     * - 초 필드 45 — 2026-10-02 부터 등락 수를 KIS 에서 다시 받으므로 :00 을 피한다(§4b). 16:30 수집이 실패했으면 여기서 한 번 더 받는다.
     */
    @Scheduled(scheduler = "batchScheduler", cron = "45 45 16 * * MON-FRI", zone = "Asia/Seoul")
    public void afterMarketCloseAlert() {
        if (!schedulerEnabled) {
            log.debug("스케줄러 비활성화 상태");
            return;
        }
        if (marketCalendar.isMarketClosed()) { log.debug("[장마감알림] 휴장일 — 스킵"); return; }
        if (!schedulerLockService.tryLock("alert.after-close", Duration.ofMinutes(15))) {
            log.debug("장 마감 후 알림 다른 인스턴스에서 진행 중 — 스킵");
            return;
        }

        log.info("=== 장 마감 후 알림 시작 ===");

        try {
            // 1. 시장 데이터 수집 및 상태 알림
            marketTimingService.collectAndNotify();

            log.info("=== 장 마감 후 알림 완료 ===");

        } catch (Exception e) {
            log.error("장 마감 후 알림 실패: {}", e.getMessage(), e);
            ScheduledJobRun.markFailed("장 마감 후 시장 지표 수집·알림", e);
        }
    }

    /**
     * 아침 알림 (평일 08:30)
     * - 마법의 공식 Top 5 종목
     * - 턴어라운드 종목
     */
    @Scheduled(scheduler = "batchScheduler", cron = "0 30 8 * * MON-FRI", zone = "Asia/Seoul")
    public void morningAlert() {
        if (!schedulerEnabled) {
            log.debug("스케줄러 비활성화 상태");
            return;
        }
        if (marketCalendar.isMarketClosed()) { log.debug("[아침알림] 휴장일 — 스킵"); return; }
        if (!schedulerLockService.tryLock("alert.morning", Duration.ofMinutes(15))) {
            log.debug("아침 알림 다른 인스턴스에서 진행 중 — 스킵");
            return;
        }

        log.info("=== 아침 알림 시작 (08:30) ===");

        try {
            // 1. 마법의 공식 Top 5 알림
            quantScreenerService.sendMagicFormulaAlerts(5);

            // 2. 턴어라운드 Top 2 알림
            quantScreenerService.sendTurnaroundAlerts(2);

            log.info("=== 아침 알림 완료 ===");

        } catch (Exception e) {
            log.error("아침 알림 실패: {}", e.getMessage(), e);
            ScheduledJobRun.markFailed("아침 알림", e);
        }
    }

    /**
     * 관심종목 목표가 알림 (장중 5분 간격)
     * - 09:00~15:30 사이 5분마다 실행
     */
    // 초 필드 30 — :00 엔 잔고 모니터(급락 2분·공시 5분)와 워머가 같은 초에 KIS 를 부른다. 2026-09-04 이 크론이 처음
    // 살아난 날 10:30:00 에 관심종목 시세 1건이 잔고 조회(CRITICAL)를 EGW00215 로 밀어냈다(전날 하루 0건).
    // KIS 를 부르는 크론은 :00 을 피한다(CLAUDE.md §4b). 5분 주기·행동은 불변, 30초 늦게 돌 뿐.
    @Scheduled(scheduler = "batchScheduler", cron = "30 */5 9-15 * * MON-FRI", zone = "Asia/Seoul")
    public void checkWatchlistAlerts() {
        if (!schedulerEnabled) {
            log.debug("스케줄러 비활성화 상태");
            return;
        }
        if (marketCalendar.isMarketClosed()) { log.debug("[관심종목알림] 휴장일 — 스킵"); return; }
        // 5분 cron — TTL 4분 이면 다음 cron 까지 락 풀림
        if (!schedulerLockService.tryLock("alert.watchlist", Duration.ofMinutes(4))) {
            log.debug("관심종목 알림 다른 인스턴스에서 진행 중 — 스킵");
            return;
        }

        try {
            watchlistService.checkWatchlistAlerts();
        } catch (Exception e) {
            log.error("관심종목 알림 체크 실패: {}", e.getMessage(), e);
            ScheduledJobRun.markFailed("관심종목 알림 확인", e);
        }
    }

    /**
     * 복합 조건 알림 (장중 10분 간격)
     * - 09:00~15:50 사이 10분마다 실행
     * - 여러 조건 동시 충족 종목 감지
     */
    @Scheduled(scheduler = "batchScheduler", cron = "0 */10 9-15 * * MON-FRI", zone = "Asia/Seoul")
    public void checkCompositeAlerts() {
        if (!schedulerEnabled) return;
        if (!compositeAlertEnabled) return;   // 의도된 OFF — 부팅 INFO 1회로 알린다(warnIfDisabled)
        if (marketCalendar.isMarketClosed()) { log.debug("[복합알림] 휴장일 — 스킵"); return; }
        if (!schedulerLockService.tryLock("alert.composite", Duration.ofMinutes(8))) {
            log.debug("복합 조건 알림 다른 인스턴스에서 진행 중 — 스킵");
            return;
        }
        try {
            compositeAlertService.checkCompositeSignals();
        } catch (Exception e) {
            log.error("복합 조건 알림 체크 실패: {}", e.getMessage(), e);
            ScheduledJobRun.markFailed("복합 조건 알림 확인", e);
        }
    }

    /**
     * 새 분기 실적 알림 (매주 월요일 08:00) — 지난번 뒤에 들어온 실적 중 이익이 크게 는 종목만. 새 실적이 없는 주는 보내지 않는다.
     */
    @Scheduled(scheduler = "batchScheduler", cron = "0 0 8 * * MON", zone = "Asia/Seoul")
    public void checkEarningSurprises() {
        if (!schedulerEnabled) return;
        if (marketCalendar.isMarketClosed()) { log.debug("[어닝서프라이즈] 휴장일 — 스킵"); return; }
        if (!schedulerLockService.tryLock("alert.earning-surprise", Duration.ofMinutes(30))) {
            log.debug("어닝 서프라이즈 알림 다른 인스턴스에서 진행 중 — 스킵");
            return;
        }
        try {
            log.info("=== 어닝 서프라이즈 주간 알림 시작 ===");
            earningSurpriseService.sendEarningSurpriseAlert(
                    EarningSurpriseService.previousAlertDay(LocalDate.now(), marketCalendar));
            log.info("=== 어닝 서프라이즈 주간 알림 완료 ===");
        } catch (Exception e) {
            log.error("어닝 서프라이즈 알림 실패: {}", e.getMessage(), e);
            ScheduledJobRun.markFailed("어닝 서프라이즈 알림", e);
        }
    }

    /**
     * 공매도 <b>거래 비중</b> 수집 (평일 18:30, 장 마감 후) — KIS 공매도 상위종목(국내주식-133).
     *
     * <p>2026-10-02 에 잔고(KRX·네이버, 둘 다 死)에서 바꿨다 — KIS 에는 잔고 API 가 없다. 표시 전용(시장 탭 공매도 화면).
     * 초 필드는 :00 을 피한다(KIS 를 부르는 크론 — 잔고 모니터·워머가 :00 에 몰려 EGW00215, §4b).
     */
    @Scheduled(scheduler = "batchScheduler", cron = "40 30 18 * * MON-FRI", zone = "Asia/Seoul")
    // 메서드 이름이 배치 모니터의 잡 이름이 된다 — 예전 이름(collectShortSellingBalance)은 잔고 수집으로 읽혔다(2026-10-02)
    public void collectShortSellingTrade() {
        if (!schedulerEnabled) return;
        if (marketCalendar.isMarketClosed()) { log.debug("[공매도수집] 휴장일 — 스킵"); return; }
        if (!schedulerLockService.tryLock("alert.short-collect", Duration.ofMinutes(20))) {
            log.debug("공매도 거래 비중 수집 다른 인스턴스에서 진행 중 — 스킵");
            return;
        }
        try {
            ShortSellingTradeService.CollectionStatus status = shortSellingTradeService.collect();
            log.info("=== 공매도 거래 비중 수집 (18:30) — {} ===", status.message());
            if (!status.ok()) ScheduledJobRun.markFailed("공매도 거래 비중 — " + status.message());
        } catch (Exception e) {
            log.error("공매도 거래 비중 수집 실패: {}", e.getMessage(), e);
            ScheduledJobRun.markFailed("공매도 거래 비중 수집", e);
        }
    }

    /**
     * 공매도 <b>잔고</b> 경보 발송 (평일 19:00) — 잔고 비율 5% 이상 종목 텔레그램 알림.
     *
     * <p>⚠ 잔고 출처가 없어(2026-10-02) 잔고 표가 비어 있으면 "데이터 없음 — 알림 생략"으로 끝난다. 거래 비중으로
     * 바꾸지 않은 것은 의도다(사용자 결정 "표시만") — 거래 비중용 기준은 검증된 적이 없다.
     */
    @Scheduled(scheduler = "batchScheduler", cron = "0 0 19 * * MON-FRI", zone = "Asia/Seoul")
    public void checkShortSellingAlert() {
        if (!schedulerEnabled) return;
        if (marketCalendar.isMarketClosed()) { log.debug("[공매도경보] 휴장일 — 스킵"); return; }
        if (!schedulerLockService.tryLock("alert.short-notify", Duration.ofMinutes(15))) {
            log.debug("공매도 경보 발송 다른 인스턴스에서 진행 중 — 스킵");
            return;
        }
        try {
            log.info("=== 공매도 경보 발송 시작 (19:00) ===");
            shortSellingService.sendHighShortSellingAlert();
            log.info("=== 공매도 경보 발송 완료 ===");
        } catch (Exception e) {
            log.error("공매도 경보 발송 실패: {}", e.getMessage(), e);
            ScheduledJobRun.markFailed("공매도 경보", e);
        }
    }

    /**
     * 수동 알림 트리거 (테스트/관리자용)
     */
    public void triggerAllAlerts() {
        log.info("수동 알림 트리거 시작");
        afterMarketCloseAlert();
        morningAlert();
        log.info("수동 알림 트리거 완료");
    }
}
