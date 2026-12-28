package com.myplatform.backend.service;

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
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * 💎저평가 목록의 지난 성적(2026-12-28) — 날마다 그날 재무 행에 <b>지금 순위 규칙</b>({@link RecommendationService#valueRankingOf})을 적용해 뽑은
 * 상위 10종목을 다음 거래일 종가에 샀다고 치고 잰다. 정의와 한계는 {@link ListPerformance}.
 *
 * <p>화면의 '실제 성과는 아직 검증 전'이 언제까지나 그대로였다 — '믿고 사도 되나' 게이트는 3거래일 뒤를 재므로 길게 보는 이 목록을 재지 못한다.
 * 날마다 전 종목의 재무 행이 쌓여 있어 따로 기록하지 않아도 지난 날의 목록을 다시 뽑을 수 있다. 위험 공시 감점(그날 공시를 다시 물어야 한다)과
 * '거래되는 종목만' 보기(지난 거래대금 기록이 없다)는 넣지 못한다. 표시 전용이고 DB 만 읽는다.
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
    private final ListPerformanceStore store;
    private final MarketCalendarService calendar;
    private final Clock clock;

    /** 그 보기(시가총액 하한)의 지난 성적. 아직 잰 적이 없으면 null. */
    public Report of(int minCapEok) {
        return store.get(key(minCapEok));
    }

    private static String key(int minCapEok) {
        return "value-" + minCapEok;
    }

    /** 평일 16:37:20 — 15:38 재무 수집(장 마감 뒤 주가)이 끝난 뒤. DB 만 읽는다. */
    @Scheduled(scheduler = "batchScheduler", cron = "20 37 16 * * MON-FRI", zone = "Asia/Seoul")
    public void measureValueListPerformance() {
        if (calendar.isMarketClosed(LocalDate.now(clock))) return;
        measure();
    }

    /** 처음 배포한 날·보관이 지워진 뒤에만 잰다. */
    @Scheduled(scheduler = "batchScheduler", initialDelay = 7, timeUnit = TimeUnit.MINUTES)
    public void measureValueListPerformanceOnBoot() {
        if (of(0) == null) measure();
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
        for (int cap : RecommendationService.VALUE_MIN_CAP_CHOICES_EOK) lists.put(cap, new ArrayList<>());
        for (LocalDate day : closes.stocks().tailMap(start, true).keySet()) {
            // 가장 짧은 보유 기간의 결과도 아직 없는 날은 순위를 매길 이유가 없다
            if (calendar.plusTradingDays(day, 1 + ListPerformance.HOLDING_DAYS.get(0)).isAfter(last)) break;
            List<StockFinancialData> rows = financialRepository.findDailyRowsOn(day);
            Predicate<String> active = code -> !ListPerformance.looksHalted(closes, calendar, code, day);
            lists.forEach((cap, days) -> {
                BigDecimal minCap = cap <= 0 ? null : BigDecimal.valueOf(cap);
                days.add(new DayList(day,
                        recommendationService.valueRankingOf(rows, minCap, active).stream().limit(TOP).toList(),
                        rows.stream().filter(f -> f.getStockCode() != null && active.test(f.getStockCode())
                                        && (minCap == null || f.getMarketCap() != null && f.getMarketCap().compareTo(minCap) >= 0))
                                .map(StockFinancialData::getStockCode).toList()));
            });
        }
        lists.forEach((cap, days) -> {
            Report report = new Report(last, ListPerformance.HOLDING_DAYS.stream()
                    .map(h -> ListPerformance.measure(days, closes, calendar, h)).toList());
            store.put(key(cap), report);
            log.info("[저평가 성적] 시총 {}억 이상 — {} (자료 {}까지)", cap, ListPerformance.summary(report.horizons()), last);
        });
        log.info("[저평가 성적] 측정 끝 — {}거래일 자료, {}ms", closes.stocks().size(), System.currentTimeMillis() - t0);
    }
}
