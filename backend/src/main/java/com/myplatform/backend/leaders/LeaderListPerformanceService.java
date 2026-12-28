package com.myplatform.backend.leaders;

import com.myplatform.backend.listperformance.DailyCloseLoader;
import com.myplatform.backend.listperformance.DailyCloses;
import com.myplatform.backend.listperformance.ListPerformance;
import com.myplatform.backend.listperformance.ListPerformance.DayList;
import com.myplatform.backend.listperformance.ListPerformanceStore;
import com.myplatform.backend.listperformance.ListPerformanceStore.Report;
import com.myplatform.backend.service.MarketCalendarService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/**
 * 👑주도주 목록의 지난 성적(2026-12-28) — 날마다 저장해 둔 목록({@code leader_stock_daily}, 11/18 기준일부터)의 상위 20종목을 다음 거래일
 * 종가에 샀다고 치고 잰다. 견줄 것은 그날 순위에 든 전체(시가총액 1조 원 이상)와 코스피. 정의와 한계는 {@link ListPerformance}.
 *
 * <p>목록에 저장된 종가({@code close_price})는 쓰지 않는다 — 12/24 이전의 금요일 기준 행은 저녁 시세였다. 표시 전용이고 DB 만 읽는다.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class LeaderListPerformanceService {

    static final String KEY = "leaders";
    static final int TOP = LeaderStockService.DEFAULT_LIMIT;
    /** 거슬러 볼 거래일 — 가장 긴 보유 기간(60)에 시작일 120일을 더한 만큼. */
    static final int MAX_LOOKBACK_TRADING_DAYS = 181;

    private final LeaderStockDailyRepository repository;
    private final DailyCloseLoader closeLoader;
    private final ListPerformanceStore store;
    private final MarketCalendarService calendar;
    private final Clock clock;

    /** 가장 최근에 잰 결과. 아직 없으면 null. */
    public Report latest() {
        return store.get(KEY);
    }

    /** 평일 16:37:50 — 15:38 재무 수집(장 마감 뒤 주가)이 끝난 뒤. DB 만 읽는다. */
    @Scheduled(scheduler = "batchScheduler", cron = "50 37 16 * * MON-FRI", zone = "Asia/Seoul")
    public void measureLeaderListPerformance() {
        if (calendar.isMarketClosed(LocalDate.now(clock))) return;
        measure();
    }

    /** 처음 배포한 날·보관이 지워진 뒤에만 잰다. */
    @Scheduled(scheduler = "batchScheduler", initialDelay = 8, timeUnit = TimeUnit.MINUTES)
    public void measureLeaderListPerformanceOnBoot() {
        if (latest() == null) measure();
    }

    private void measure() {
        LocalDate today = LocalDate.now(clock);
        Map<LocalDate, List<String>> ranked = new TreeMap<>();
        for (Object[] r : repository.findRankedCodesSince(calendar.minusTradingDays(today, MAX_LOOKBACK_TRADING_DAYS))) {
            ranked.computeIfAbsent((LocalDate) r[0], k -> new ArrayList<>()).add((String) r[1]);
        }
        if (ranked.isEmpty()) return;
        List<DayList> lists = new ArrayList<>();
        ranked.forEach((day, codes) -> lists.add(new DayList(day, List.copyOf(codes.subList(0, Math.min(TOP, codes.size()))), codes)));
        DailyCloses closes = closeLoader.load(lists.get(0).day(), today);
        if (closes.stocks().isEmpty()) throw new IllegalStateException("지난 종가를 읽지 못했다(" + lists.get(0).day() + "~" + today + ")");
        Report report = new Report(closes.stocks().lastKey(), ListPerformance.HOLDING_DAYS.stream()
                .map(h -> ListPerformance.measure(lists, closes, calendar, h)).toList());
        store.put(KEY, report);
        log.info("[주도주 성적] 상위 {}종목 — {} (자료 {}까지)", TOP, ListPerformance.summary(report.horizons()), report.through());
    }
}
