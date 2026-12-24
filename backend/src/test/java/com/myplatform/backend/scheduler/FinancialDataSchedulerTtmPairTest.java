package com.myplatform.backend.scheduler;

import com.myplatform.backend.dartfinancial.DartControllingFinancialRepository;
import com.myplatform.backend.entity.StockFinancialData;
import com.myplatform.backend.repository.StockFinancialDataRepository;
import com.myplatform.backend.service.AsyncCrawlerService;
import com.myplatform.backend.service.BatchJobMonitorService;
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
 * 최근 4분기 짝 규칙(§4c.67)을 바꾼 배포 직후 — 옛 규칙으로 적힌 오늘 행만 다시 계산한다(2026-12-24). 08:30 '마법의 공식' 알림은 그날 수집보다
 * 먼저 전날 행을 읽으므로, 그대로 두면 틀린 종목이 다음 거래일 아침에 또 나간다.
 */
class FinancialDataSchedulerTtmPairTest {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 24);

    private StockFinancialDataRepository repo;
    private StockFinancialDataService financial;
    private AsyncCrawlerService crawler;
    private StockFinancialDataCollector collector;
    private DartControllingFinancialRepository dart;
    private FinancialDataScheduler scheduler;

    @BeforeEach
    void setUp() {
        repo = mock(StockFinancialDataRepository.class);
        financial = mock(StockFinancialDataService.class);
        crawler = mock(AsyncCrawlerService.class);
        collector = mock(StockFinancialDataCollector.class);
        dart = mock(DartControllingFinancialRepository.class);
        scheduler = new FinancialDataScheduler(financial, repo, crawler,
                mock(BatchJobMonitorService.class), mock(SchedulerLockService.class), mock(MarketCalendarService.class),
                collector, Clock.fixed(LocalDateTime.of(2026, 12, 24, 17, 20).atZone(KST).toInstant(), KST));
        scheduler.dartReports = dart;
        when(repo.count()).thenReturn(120_000L);
        when(repo.countGrowthMeasuredAtLatestDate()).thenReturn(2_100L);
        when(repo.findByStockCodeAndReportDate(anyString(), any())).thenReturn(Optional.empty());
        when(financial.collectSingleStock(anyString())).thenReturn(true);
        when(dart.findCodesWithUnusualPair(TODAY.minusDays(200))).thenReturn(List.of("092600", "016670", "999990"));
    }

    private void rowToday(String code, boolean outdated) {
        StockFinancialData row = new StockFinancialData();
        row.setStockCode(code);
        when(repo.findByStockCodeAndReportDate(code, TODAY)).thenReturn(Optional.of(row));
        when(collector.incomeOutdated(row)).thenReturn(outdated);
    }

    @Test
    @DisplayName("오늘 행의 값이 지금 규칙과 다른 종목만 — 같은 종목은 그대로 두고, 오늘 행이 없으면 새로 만들지 않는다")
    void recalculatesOnlyOutdatedRows() {
        rowToday("092600", true);
        rowToday("016670", false);

        scheduler.onApplicationReady();

        verify(financial).collectSingleStock("092600");
        verify(financial, never()).collectSingleStock("016670");
        verify(financial, never()).collectSingleStock("999990");
    }

    @Test
    @DisplayName("올인원 배치가 돌고 있으면 겹쳐 계산하지 않는다")
    void skipsWhileTheBatchRuns() {
        when(crawler.isTaskRunning(FinancialDataScheduler.ALL_IN_ONE_TASK)).thenReturn(true);
        rowToday("092600", true);

        scheduler.onApplicationReady();

        verify(financial, never()).collectSingleStock(anyString());
    }

    @Test
    @DisplayName("조회가 예외를 던져도 기동을 막지 않는다")
    void failureDoesNotBreakBoot() {
        when(dart.findCodesWithUnusualPair(any())).thenThrow(new IllegalStateException("DB"));

        assertThatCode(() -> scheduler.onApplicationReady()).doesNotThrowAnyException();
    }
}
