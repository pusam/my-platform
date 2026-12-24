package com.myplatform.backend.scheduler;

import com.myplatform.backend.aspect.ScheduledJobRun;
import com.myplatform.backend.repository.StockFinancialDataRepository;
import com.myplatform.backend.service.AsyncCrawlerService;
import com.myplatform.backend.service.MarketCalendarService;
import com.myplatform.backend.service.SchedulerLockService;
import com.myplatform.backend.service.StockFinancialDataService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;

/**
 * 재무 데이터 자동 수집 스케줄러 (배치)
 *
 * [스케줄]
 * - 매일 08:30 (장 시작 전) - 원버튼 전체 데이터 수집 (4단계)
 * - 매일 15:40 (장 마감 직후) - 원버튼 전체 데이터 수집 (4단계)
 * - 서버 시작 시 데이터 없으면 1회 자동 수집
 *
 * [수집 단계]
 * 1️⃣ 기본 재무 데이터 (KIS API)
 * 2️⃣ 영업이익률 크롤링 (네이버 금융)
 * 3️⃣ 분기별 재무제표 (네이버 금융)
 * 4️⃣ 성장률 계산 (PEG 스크리너용)
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class FinancialDataScheduler {

    private final StockFinancialDataService stockFinancialDataService;
    private final StockFinancialDataRepository stockFinancialDataRepository;
    private final AsyncCrawlerService asyncCrawlerService;
    private final com.myplatform.backend.service.BatchJobMonitorService batchMonitor;
    private final SchedulerLockService schedulerLockService;
    private final MarketCalendarService marketCalendar;
    private final com.myplatform.backend.service.StockFinancialDataCollector stockFinancialDataCollector;
    /** 그날 날짜 판정 — 테스트가 고정한다(수능일 리허설 2026-11-10). */
    private final java.time.Clock clock;

    /**
     * 매일 08:30 자동 수집 (장 시작 전)
     * - 원버튼 전체 데이터 수집 (4단계)
     */
    /**
     * 매일 08:30 자동 수집 (장 시작 전)
     * ★ 비동기 실행 — 스케줄러 스레드 즉시 반환 (16분+ 동기 실행으로 스케줄러 죽는 문제 수정)
     */
    @Scheduled(scheduler = "batchScheduler", cron = "0 30 8 * * MON-FRI", zone = "Asia/Seoul")
    public void collectMorning() {
        if (marketCalendar.isMarketClosed()) {
            log.info("[배치] 08:30 휴장일 — 재무데이터 수집 스킵");
            return;
        }
        // 비동기 작업 trigger 라 lock TTL 짧게 잡고 빠르게 빠짐 — 다음 cron 까지 충분
        if (!schedulerLockService.tryLock("financial-data.morning", Duration.ofMinutes(5))) {
            log.debug("[배치] 08:30 다른 인스턴스에서 비동기 수집 트리거 — 스킵");
            return;
        }
        log.info("=== [배치] 08:30 원버튼 전체 데이터 비동기 수집 시작 ===");
        try {
            asyncCrawlerService.collectAllInOneAsync();
        } catch (Exception e) {
            log.error("[배치] 아침 수집 시작 실패: {}", e.getMessage(), e);
            batchMonitor.alertFailure("재무데이터_아침수집", e.getMessage());
            ScheduledJobRun.markFailed("재무 데이터 수집 시작", e);
        }
    }

    /**
     * 매일 15:38 자동 수집 (장 마감 직후)
     * ★ 비동기 실행
     */
    @Scheduled(scheduler = "batchScheduler", cron = "0 38 15 * * MON-FRI", zone = "Asia/Seoul")
    public void collectAfternoon() {
        if (marketCalendar.isMarketClosed()) {
            log.info("[배치] 15:38 휴장일 — 재무데이터 수집 스킵");
            return;
        }
        // 장이 늦게 닫히는 날(수능일)은 15:38 이 장중이다 — 장중 가격으로 그날 일별 행의 시가총액·PER·PBR 을 다시 만들지 않는다.
        // 그날 행은 08:30 회차 값(직전 거래일 종가 기준)으로 남고, 그날 종가 기준 값은 다음 거래일 08:30 회차가 쓴다(2026-11-10).
        java.time.LocalDate today = java.time.LocalDate.now(clock);
        if (marketCalendar.closesLate(today)) {
            log.info("[배치] 15:38 오늘은 마감이 늦다({}) — 재무데이터 오후 수집 스킵(그날 행은 08:30 값, 다음 거래일 08:30 이 종가 기준으로 쓴다)",
                    marketCalendar.marketCloseOf(today));
            return;
        }
        if (!schedulerLockService.tryLock("financial-data.afternoon", Duration.ofMinutes(5))) {
            log.debug("[배치] 15:38 다른 인스턴스에서 비동기 수집 트리거 — 스킵");
            return;
        }
        log.info("=== [배치] 15:38 원버튼 전체 데이터 비동기 수집 시작 ===");
        try {
            asyncCrawlerService.collectAllInOneAsync();
        } catch (Exception e) {
            log.error("[배치] 오후 수집 시작 실패: {}", e.getMessage(), e);
            batchMonitor.alertFailure("재무데이터_오후수집", e.getMessage());
            ScheduledJobRun.markFailed("재무 데이터 수집 시작", e);
        }
    }

    // 최소 데이터 건수 (이보다 적으면 재수집)
    private static final long MIN_DATA_COUNT = 500;
    // AsyncCrawlerService.collectAllInOneAsync 의 작업 키
    static final String ALL_IN_ONE_TASK = "collect-all-in-one";

    /**
     * 서버 시작 시 데이터가 없으면 1회 자동 수집
     * - @Async로 비동기 실행 (서버 시작 지연 방지)
     * - 데이터가 0건이면 초기 수집 실행
     * - 500건 미만이면 경고 로그만 출력 (수동 수집 권장)
     */
    @EventListener(ApplicationReadyEvent.class)
    @Async
    public void onApplicationReady() {
        log.info("[배치] 서버 시작 - 재무 데이터 확인 중...");

        try {
            long dataCount = stockFinancialDataRepository.count();

            if (dataCount == 0) {
                log.info("[배치] 재무 데이터가 없습니다. 초기 수집을 시작합니다...");
                stockFinancialDataService.collectAllStocksFinancialData();
                log.info("[배치] 초기 재무 데이터 수집 완료");
            } else if (dataCount < MIN_DATA_COUNT) {
                log.warn("[배치] 재무 데이터가 부족합니다 (현재: {}건, 권장: {}건 이상). " +
                         "관리자 페이지에서 수동 수집을 권장합니다.", dataCount, MIN_DATA_COUNT);
            } else {
                log.info("[배치] 재무 데이터 {}건 존재. 스크리너 사용 가능.", dataCount);
            }
            catchUpGrowthRates();
            catchUpBonusIssues();
            catchUpTtmPairs();
        } catch (Exception e) {
            log.error("[배치] 초기 확인 실패: {}", e.getMessage(), e);
        }
    }

    /** 무상증자 일정 — 필드 주입(없으면 따라잡기를 하지 않는다). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.myplatform.backend.service.BonusIssueService bonusIssueService;

    /**
     * 무상증자 일정 따라잡기(2026-12-24) — 일정은 메모리라 재시작하면 비어 있다. 받아 두고, 신주 상장을 기다리는 종목의 오늘 행만 그 주식
     * 수로 다시 계산한다(몇 종목). <b>오늘 행이 이미 있는 종목만</b> 고친다 — 휴장일이나 08:30 전 부팅에서 새 행을 만들지 않고, 비상장
     * 회사 코드도 걸러진다. 올인원 배치가 돌고 있으면 그 회차가 계산하므로 겹치지 않는다.
     */
    void catchUpBonusIssues() {
        if (bonusIssueService == null) return;
        try {
            if (!bonusIssueService.refresh() || asyncCrawlerService.isTaskRunning(ALL_IN_ONE_TASK)) return;
            java.time.LocalDate today = java.time.LocalDate.now(clock);
            for (String code : bonusIssueService.codesAwaitingListing()) {
                stockFinancialDataRepository.findByStockCodeAndReportDate(code, today)
                        .ifPresent(before -> recalculate(before, today, "무상증자 신주 상장 전 종목"));
            }
        } catch (Exception e) {
            log.warn("[배치] 무상증자 일정 따라잡기 실패(다음 수집 회차가 받는다): {}", e.getMessage());
        }
    }

    /** DART 보고서 — 필드 주입(없으면 따라잡기를 하지 않는다). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.myplatform.backend.dartfinancial.DartControllingFinancialRepository dartReports;

    /**
     * 최근 4분기 짝 규칙 따라잡기(2026-12-24, §4c.67) — 배포 전 회차가 옛 규칙으로 적은 오늘 행을 지금 규칙으로 다시 계산한다. 그대로 두면 그 행이
     * 다음 거래일 08:30 '마법의 공식' 알림(그날 수집보다 먼저 읽는다)까지 남는다. 짝이 특이한 종목(수십) 중 <b>값이 실제로 다른 것만</b> 고치므로
     * 한 번 맞춘 뒤의 부팅은 DB 만 읽고 끝난다. 오늘 행이 없으면(휴장일·08:30 전) 만들지 않는다.
     */
    void catchUpTtmPairs() {
        if (dartReports == null) return;
        try {
            if (asyncCrawlerService.isTaskRunning(ALL_IN_ONE_TASK)) return;
            java.time.LocalDate today = java.time.LocalDate.now(clock);
            for (String code : dartReports.findCodesWithUnusualPair(
                    today.minusDays(com.myplatform.backend.dartfinancial.ControllingEarnings.MAX_REPORT_AGE_DAYS))) {
                stockFinancialDataRepository.findByStockCodeAndReportDate(code, today)
                        .filter(stockFinancialDataCollector::incomeOutdated)
                        .ifPresent(before -> recalculate(before, today, "최근 4분기 짝이 바뀐 종목"));
            }
        } catch (Exception e) {
            log.warn("[배치] 최근 4분기 짝 따라잡기 실패(다음 수집 회차가 계산한다): {}", e.getMessage());
        }
    }

    /** 오늘 행 하나를 지금 규칙으로 다시 계산하고 앞뒤 값을 남긴다. */
    private void recalculate(com.myplatform.backend.entity.StockFinancialData before, java.time.LocalDate today, String what) {
        String code = before.getStockCode();
        String old = before.getPer() + "·" + before.getPbr();
        if (!stockFinancialDataService.collectSingleStock(code)) {
            log.warn("[배치] {} {} 다시 계산 실패 — 다음 수집 회차가 계산한다", what, code);
            return;
        }
        stockFinancialDataRepository.findByStockCodeAndReportDate(code, today).ifPresent(after ->
                log.info("[배치] {} {} {} 다시 계산 — PER·PBR {} → {}·{}",
                        what, code, after.getStockName(), old, after.getPer(), after.getPbr()));
    }

    /**
     * 성장률 따라잡기(2026-09-29) — 최신 일별 행에 성장률이 하나도 없으면 2단계만 다시 돈다.
     *
     * <p>올인원 배치는 메모리 안 비동기라 배포·재시작이 1·2단계 사이를 끊으면 그날 성장률이 비었다(9/17·9/21 실측).
     * 읽는 쪽은 비면 전날 값으로 떨어지므로 하루는 버티지만, V62 가 옛 값을 비운 직후엔 전날 값도 없다.
     * 분기 원본(DB)만 읽고 KIS 를 부르지 않아 기동 직후에 돌려도 안전하다.
     * 올인원 배치가 이미 돌고 있으면 그 2단계가 채우므로 겹쳐 돌지 않는다(같은 행을 두 트랜잭션이 덮지 않게).
     */
    void catchUpGrowthRates() {
        try {
            if (asyncCrawlerService.isTaskRunning(ALL_IN_ONE_TASK)) return;
            long measured = stockFinancialDataRepository.countGrowthMeasuredAtLatestDate();
            if (measured > 0) return;
            log.info("[배치] 최신 일별 행에 성장률이 없음 — 성장률 계산을 따라잡는다(분기 원본만, KIS 호출 없음)");
            int updated = stockFinancialDataCollector.calculateAndUpdateGrowthRates();
            log.info("[배치] 성장률 따라잡기 완료 - {}건", updated);
        } catch (Exception e) {
            log.warn("[배치] 성장률 따라잡기 실패(다음 올인원 배치가 채운다): {}", e.getMessage());
        }
    }
}
