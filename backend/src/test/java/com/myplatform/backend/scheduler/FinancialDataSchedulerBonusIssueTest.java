package com.myplatform.backend.scheduler;

import com.myplatform.backend.entity.StockFinancialData;
import com.myplatform.backend.repository.StockFinancialDataRepository;
import com.myplatform.backend.service.AsyncCrawlerService;
import com.myplatform.backend.service.BatchJobMonitorService;
import com.myplatform.backend.service.BonusIssueService;
import com.myplatform.backend.service.MarketCalendarService;
import com.myplatform.backend.service.SchedulerLockService;
import com.myplatform.backend.service.StockFinancialDataCollector;
import com.myplatform.backend.service.StockFinancialDataService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 기동 때 무상증자 일정을 받고, 신주 상장을 기다리는 종목의 오늘 행만 다시 계산한다(2026-12-24) — 일정은 메모리라 재시작하면 비어 있다.
 */
class FinancialDataSchedulerBonusIssueTest {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 24);

    private StockFinancialDataRepository repo;
    private StockFinancialDataService financial;
    private AsyncCrawlerService crawler;
    private BonusIssueService bonus;
    private FinancialDataScheduler scheduler;

    @BeforeEach
    void setUp() {
        repo = mock(StockFinancialDataRepository.class);
        financial = mock(StockFinancialDataService.class);
        crawler = mock(AsyncCrawlerService.class);
        bonus = mock(BonusIssueService.class);
        scheduler = new FinancialDataScheduler(financial, repo, crawler,
                mock(BatchJobMonitorService.class), mock(SchedulerLockService.class), mock(MarketCalendarService.class),
                mock(StockFinancialDataCollector.class),
                Clock.fixed(LocalDateTime.of(2026, 12, 24, 17, 20).atZone(KST).toInstant(), KST));
        scheduler.bonusIssueService = bonus;
        when(repo.count()).thenReturn(120_000L);
        when(repo.countGrowthMeasuredAtLatestDate()).thenReturn(2_100L);
        when(repo.findByStockCodeAndReportDate(anyString(), any())).thenReturn(Optional.empty());
        when(financial.collectSingleStock(anyString())).thenReturn(true);
    }

    private void rowToday(String code) {
        StockFinancialData row = new StockFinancialData();
        row.setStockCode(code);
        when(repo.findByStockCodeAndReportDate(code, TODAY)).thenReturn(Optional.of(row));
    }

    @Test
    @DisplayName("오늘 행이 있는 종목만 다시 계산한다 — 휴장일·08:30 전 부팅과 비상장 회사 코드는 새 행을 만들지 않는다")
    void recollectsOnlyStocksWithTodaysRow() {
        when(bonus.refresh()).thenReturn(true);
        when(bonus.codesAwaitingListing()).thenReturn(List.of("192440", "290740", "999990"));
        rowToday("192440");
        rowToday("290740");

        scheduler.onApplicationReady();

        verify(financial).collectSingleStock("192440");
        verify(financial).collectSingleStock("290740");
        verify(financial, never()).collectSingleStock("999990");
    }

    @Test
    @DisplayName("일정을 못 받았으면 다시 계산하지 않는다")
    void skipsWhenTheScheduleIsUnknown() {
        when(bonus.refresh()).thenReturn(false);
        when(bonus.codesAwaitingListing()).thenReturn(List.of("192440"));
        rowToday("192440");

        scheduler.onApplicationReady();

        verify(financial, never()).collectSingleStock(anyString());
    }

    @Test
    @DisplayName("올인원 배치가 돌고 있으면 겹쳐 계산하지 않는다 — 그 회차가 같은 규칙으로 쓴다")
    void skipsWhileTheBatchRuns() {
        when(crawler.isTaskRunning(FinancialDataScheduler.ALL_IN_ONE_TASK)).thenReturn(true);
        when(bonus.refresh()).thenReturn(true);
        when(bonus.codesAwaitingListing()).thenReturn(List.of("192440"));
        rowToday("192440");

        scheduler.onApplicationReady();

        verify(financial, never()).collectSingleStock(anyString());
    }

    @Test
    @DisplayName("일정 조회가 예외를 던져도 기동을 막지 않는다")
    void failureDoesNotBreakBoot() {
        when(bonus.refresh()).thenThrow(new IllegalStateException("KIS"));

        assertThatCode(() -> scheduler.onApplicationReady()).doesNotThrowAnyException();
    }
}
