package com.myplatform.backend.service;

import com.myplatform.backend.aspect.ScheduledJobRun;
import com.myplatform.backend.entity.StockFinancialData;
import com.myplatform.backend.listperformance.DailyCloseLoader;
import com.myplatform.backend.listperformance.DailyCloses;
import com.myplatform.backend.listperformance.ListPerformance;
import com.myplatform.backend.listperformance.ListPerformance.DayList;
import com.myplatform.backend.listperformance.ListPerformanceStore;
import com.myplatform.backend.listperformance.ListPerformanceStore.Report;
import com.myplatform.backend.repository.StockFinancialDataRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * 💎저평가 목록의 지난 성적(2026-12-28) — 날마다 그날 재무 행에 <b>지금 순위 규칙</b>({@link RecommendationService#valueRankingOf})을 적용해 뽑은
 * 상위 10종목을 다음 거래일 종가에 샀다고 치고 잰다. 정의와 한계는 {@link ListPerformance}.
 *
 * <p>화면의 '실제 성과는 아직 검증 전'이 언제까지나 그대로였다 — '믿고 사도 되나' 게이트는 3거래일 뒤를 재므로 길게 보는 이 목록을 재지 못한다.
 * 날마다 전 종목의 재무 행이 쌓여 있어 따로 기록하지 않아도 지난 날의 목록을 다시 뽑을 수 있다. 위험 공시 감점(그날 공시를 다시 물어야 한다)은
 * 넣지 못한다. 표시 전용이다.
 *
 * <p><b>'거래되는 종목만'도 따로 잰다</b>: 10/13~11/25 시작 26일로 재 보니 순위 그대로는 20거래일 +0.28%(전 종목 −0.58%)로 앞섰지만 하루 5억 원 이상
 * 거래되는 종목만 고르면 −2.93% 로 뒤졌다 — 앞선 만큼은 화면 가격으로 살 수 없는 종목에서 나왔다. 그래서 두 성적을 같이 보인다. 지난 날의
 * 거래대금은 {@link ValueTradedHistory} 가 댄다(빈칸만 KIS 일봉으로 채운다).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ValueListPerformanceService {

    /** 이날부터의 재무 행만 쓴다 — 그 전엔 부채비율이 비어 있었고(9/28~10/7) PER·PBR 의 기준이 바뀌던 때다(§4.10). */
    static final LocalDate SINCE = LocalDate.of(2026, 10, 13);
    /** 거슬러 볼 거래일 — 가장 긴 보유 기간(60)에 시작일 120일을 더한 만큼. 자료가 쌓여도 하루 계산이 끝없이 늘지 않게. */
    static final int MAX_LOOKBACK_TRADING_DAYS = 181;
    static final int TOP = 10;

    private final RecommendationService recommendationService;
    private final StockFinancialDataRepository financialRepository;
    private final DailyCloseLoader closeLoader;
    private final ValueTradedHistory tradedHistory;
    private final LiquidityFloorService liquidityFloorService;
    private final ListPerformanceStore store;
    private final MarketCalendarService calendar;
    private final Clock clock;

    /** 그 보기(시가총액 하한 · 거래되는 종목만)의 지난 성적. 아직 잰 적이 없으면 null. */
    public Report of(int minCapEok, boolean tradable) {
        return store.get(key(minCapEok, tradable));
    }

    private static String key(int minCapEok, boolean tradable) {
        return "value-" + minCapEok + (tradable ? "-tradable" : "");
    }

    /** 평일 16:37:20 — 15:38 재무 수집(장 마감 뒤 주가)이 끝난 뒤. */
    @Scheduled(scheduler = "batchScheduler", cron = "20 37 16 * * MON-FRI", zone = "Asia/Seoul")
    public void measureValueListPerformance() {
        if (calendar.isMarketClosed(LocalDate.now(clock))) return;
        measure();
    }

    /** 처음 배포한 날·보관이 지워진 뒤에만 잰다. */
    @Scheduled(scheduler = "batchScheduler", initialDelay = 7, timeUnit = TimeUnit.MINUTES)
    public void measureValueListPerformanceOnBoot() {
        if (of(0, false) == null || of(0, true) == null) measure();
    }

    private void measure() {
        long t0 = System.currentTimeMillis();
        LocalDate today = LocalDate.now(clock);
        LocalDate oldest = calendar.minusTradingDays(today, MAX_LOOKBACK_TRADING_DAYS);
        LocalDate start = oldest.isAfter(SINCE) ? oldest : SINCE;
        DailyCloses closes = closeLoader.load(calendar.minusTradingDays(start, 10), today);
        if (closes.stocks().isEmpty()) throw new IllegalStateException("지난 종가를 읽지 못했다(" + start + "~" + today + ")");
        LocalDate last = closes.stocks().lastKey();

        Map<Integer, List<DayList>> lists = new LinkedHashMap<>();
        NavigableMap<LocalDate, Map<Integer, List<String>>> rankings = new TreeMap<>();
        for (int cap : RecommendationService.VALUE_MIN_CAP_CHOICES_EOK) lists.put(cap, new ArrayList<>());
        for (LocalDate day : closes.stocks().tailMap(start, true).keySet()) {
            // 가장 짧은 보유 기간의 결과도 아직 없는 날은 순위를 매길 이유가 없다
            if (calendar.plusTradingDays(day, 1 + ListPerformance.HOLDING_DAYS.get(0)).isAfter(last)) break;
            List<StockFinancialData> rows = financialRepository.findDailyRowsOn(day);
            Predicate<String> active = code -> !ListPerformance.looksHalted(closes, calendar, code, day);
            Map<Integer, List<String>> ranked = new LinkedHashMap<>();
            rankings.put(day, ranked);
            lists.forEach((cap, days) -> {
                BigDecimal minCap = cap <= 0 ? null : BigDecimal.valueOf(cap);
                ranked.put(cap, recommendationService.valueRankingOf(rows, minCap, active));
                days.add(new DayList(day, ranked.get(cap).stream().limit(TOP).toList(),
                        rows.stream().filter(f -> f.getStockCode() != null && active.test(f.getStockCode())
                                        && (minCap == null || f.getMarketCap() != null && f.getMarketCap().compareTo(minCap) >= 0))
                                .map(StockFinancialData::getStockCode).toList()));
            });
        }
        lists.forEach((cap, days) -> publish(cap, false, days, closes, last));
        log.info("[저평가 성적] 측정 끝 — {}거래일 자료, {}ms", closes.stocks().size(), System.currentTimeMillis() - t0);
        measureTradable(lists, rankings, closes, last);
    }

    /** '거래되는 종목만' 골랐을 때 — 견줄 것은 위와 같은 전체라 두 성적을 바로 견줄 수 있다. 여기서 실패해도 위의 성적은 남는다. */
    private void measureTradable(Map<Integer, List<DayList>> lists, NavigableMap<LocalDate, Map<Integer, List<String>>> rankings,
                                 DailyCloses closes, LocalDate last) {
        Double floor = liquidityFloorService.floorOrNull();
        if (floor == null) {                       // 하한을 끄면 두 보기가 같은 목록이다
            lists.keySet().forEach(cap -> store.put(key(cap, true), of(cap, false)));
            return;
        }
        long t0 = System.currentTimeMillis();
        ValueTradedHistory.Picks picks;
        try {
            picks = tradedHistory.picks(rankings, floor, TOP);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("[저평가 성적] '거래되는 종목만'은 도중에 중단됐다 — 앞서 잰 값을 그대로 둔다");
            ScheduledJobRun.markFailed("저평가 성적('거래되는 종목만') — 도중에 중단됐다");
            return;
        }
        if (!picks.complete()) {
            log.warn("[저평가 성적] '거래되는 종목만'은 지난 거래대금을 다 받지 못해 재지 못했다(호출 {} · 실패 {}) — 앞서 잰 값을 그대로 두고 다음 회차가 이어서 채운다",
                    picks.calls(), picks.failed());
            ScheduledJobRun.markFailed("저평가 성적('거래되는 종목만') — 일봉을 받지 못했다(호출 " + picks.calls() + " · 실패 " + picks.failed() + ")");
            return;
        }
        lists.forEach((cap, days) -> publish(cap, true, days.stream()
                .map(d -> new DayList(d.day(), picks.byDay().get(d.day()).get(cap), d.peers())).toList(), closes, last));
        log.info("[저평가 성적] '거래되는 종목만' 측정 끝 — 하루 {}억 이상, 일봉 호출 {} · 못 받음 {} ({}초)",
                floor, picks.calls(), picks.failed(), (System.currentTimeMillis() - t0) / 1000);
    }

    private void publish(int minCapEok, boolean tradable, List<DayList> days, DailyCloses closes, LocalDate last) {
        Report report = new Report(last, ListPerformance.HOLDING_DAYS.stream()
                .map(h -> ListPerformance.measure(days, closes, calendar, h)).toList());
        store.put(key(minCapEok, tradable), report);
        log.info("[저평가 성적] 시총 {}억 이상{} — {} (자료 {}까지)", minCapEok, tradable ? " · 거래되는 종목만" : "",
                ListPerformance.summary(report.horizons()), last);
    }
}
