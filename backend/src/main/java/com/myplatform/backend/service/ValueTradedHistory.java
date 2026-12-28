package com.myplatform.backend.service;

import com.myplatform.backend.entity.ValueTradedAverage;
import com.myplatform.backend.repository.ValueTradedAverageRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;

/**
 * 지난 날의 '하루 거래'(20거래일 평균 거래대금) — 저평가 순위 종목만(V82, 2026-12-28). '거래되는 종목만' 보기의 <b>지난 목록</b>을 다시 뽑는 데 쓴다.
 *
 * <p><b>왜</b>: 저평가 목록이 전 종목보다 앞선 성적은 화면 가격으로 살 수 없는 종목에서 나왔다 — 하루 5억 원 이상 거래되는 종목만 고르면 40거래일
 * +3.8% 가 −4.8% 였다(10/13~10/29 시작 12일). 그 말을 하려면 지난 날의 거래대금이 있어야 한다.
 *
 * <p>아침 측정({@link ValueTradedValueService})이 그날 값을 남긴다({@link #record}). 빈칸은 성적을 잴 때 KIS 일봉으로 채우고 저장한다 — 처음 한 번은
 * 300종목 안팎, 그 뒤로는 하루 몇 종목이다. 정의는 {@link LiquidityFloor} 하나다. 표시·지난 성적 전용.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class ValueTradedHistory {

    /** 한 번에 받는 봉은 100개까지다 — 평균을 낼 첫날에서 뒤로 더 받아 두는 달력일(앞쪽 45일과 합쳐 약 92거래일). */
    static final int FORWARD_CALENDAR_DAYS = 90;

    private final ValueTradedAverageRepository repository;
    private final KoreaInvestmentService koreaInvestmentService;
    private final Clock clock;

    /** 호출 사이 쉬는 시간(ms). 테스트는 0. */
    long pauseMillis = ValueTradedValueService.RATE_LIMIT_MS;

    /**
     * @param byDay    날짜 → 보기(시가총액 하한) → 그날 순위에서 하한을 넘는 것으로 <b>확인된</b> 위에서 {@code top} 종목
     * @param complete 끝까지 채웠는가 — false 면 KIS 를 이어서 받지 못해 멈췄다(그 결과로 성적을 내지 않는다)
     */
    public record Picks(Map<LocalDate, Map<Integer, List<String>>> byDay, boolean complete, int calls, int failed) {}

    /** 그날 잰 값을 남긴다. 이미 있는 종목은 다시 쓰지 않는다 — 값이 굳은 날의 평균이라 달라지지 않는다. */
    void record(LocalDate basis, Map<String, BigDecimal> avgEok) {
        Set<String> known = new HashSet<>();
        for (ValueTradedAverage r : repository.findByBasisDateBetween(basis, basis)) known.add(r.getStockCode());
        List<ValueTradedAverage> rows = new ArrayList<>();
        avgEok.forEach((code, avg) -> {
            if (!known.contains(code)) rows.add(row(basis, code, avg));
        });
        save(rows);
    }

    /**
     * 날마다 순위 위에서부터 하한을 넘는 종목 {@code top}개를 찾는다. 재 둔 값이 없으면 일봉을 받아 재고 저장한다(한 종목은 여러 날이어도 한 번만 받는다).
     * 못 받은 종목은 모르는 것이라 넣지 않고 저장하지도 않는다 — 다음 회차가 다시 묻는다.
     */
    Picks picks(NavigableMap<LocalDate, Map<Integer, List<String>>> rankings, double floorEok, int top) throws InterruptedException {
        if (rankings.isEmpty()) return new Picks(Map.of(), true, 0, 0);
        Map<LocalDate, Map<String, BigDecimal>> known = new HashMap<>();
        for (ValueTradedAverage r : repository.findByBasisDateBetween(rankings.firstKey(), rankings.lastKey())) {
            known.computeIfAbsent(r.getBasisDate(), k -> new HashMap<>()).put(r.getStockCode(), r.getAvgEok());
        }
        Bars bars = new Bars(rankings.lastKey());
        List<ValueTradedAverage> fresh = new ArrayList<>();
        Map<LocalDate, Map<Integer, List<String>>> out = new LinkedHashMap<>();
        try {
            for (Map.Entry<LocalDate, Map<Integer, List<String>>> e : rankings.entrySet()) {
                LocalDate day = e.getKey();
                Map<String, BigDecimal> onDay = known.computeIfAbsent(day, k -> new HashMap<>());
                Map<Integer, List<String>> views = new LinkedHashMap<>();
                for (Map.Entry<Integer, List<String>> view : e.getValue().entrySet()) {
                    List<String> chosen = new ArrayList<>();
                    for (String code : view.getValue().stream().limit(ValueTradedValueService.MAX_DEPTH).toList()) {
                        if (chosen.size() >= top) break;
                        if (!onDay.containsKey(code)) {
                            List<KoreaInvestmentService.OhlcvData> own = bars.of(code, day);
                            if (bars.gaveUp()) return new Picks(out, false, bars.calls, bars.failed);
                            if (own.isEmpty()) continue;
                            BigDecimal avg = ValueTradedValueService.average(own, day);
                            onDay.put(code, avg);
                            fresh.add(row(day, code, avg));
                        }
                        if (LiquidityFloor.judge(onDay.get(code), floorEok) == LiquidityFloor.Verdict.PASS) chosen.add(code);
                    }
                    views.put(view.getKey(), List.copyOf(chosen));
                }
                out.put(day, views);
            }
            return new Picks(out, true, bars.calls, bars.failed);
        } finally {
            save(fresh);   // 도중에 멈춰도 잰 만큼은 남긴다 — 다음 회차가 이어서 채운다
        }
    }

    private ValueTradedAverage row(LocalDate basis, String code, BigDecimal avg) {
        return ValueTradedAverage.builder().basisDate(basis).stockCode(code).avgEok(avg).createdAt(LocalDateTime.now(clock)).build();
    }

    private void save(List<ValueTradedAverage> rows) {
        if (rows.isEmpty()) return;
        try {
            repository.saveAll(rows);
        } catch (DataIntegrityViolationException e) {
            // 부팅 뒤 아침 측정과 성적 측정이 겹치면 같은 칸을 둘이 쓴다 — 먼저 쓴 값과 같은 정의라 그대로 두고, 빠진 칸은 다음 회차가 채운다
            log.info("[저평가 거래대금] 지난 날 기록 {}건을 저장하지 못했다(같은 칸을 다른 회차가 먼저 썼다) — 다음 회차가 채운다", rows.size());
        }
    }

    /** 한 회차 동안 받은 일봉 — 종목마다 한 번(창이 모자라면 다시). */
    private final class Bars {
        private final LocalDate last;
        private final Map<String, List<KoreaInvestmentService.OhlcvData>> byCode = new HashMap<>();
        private final Map<String, LocalDate> until = new HashMap<>();
        private int calls, failed, consecutiveFailures;

        private Bars(LocalDate last) {
            this.last = last;
        }

        private boolean gaveUp() {
            return consecutiveFailures >= ValueTradedValueService.ABORT_AFTER_CONSECUTIVE_FAILURES;
        }

        /** 그날의 평균을 낼 봉. 못 받았으면 빈 목록 — 이번 회차에는 같은 종목을 다시 묻지 않는다. */
        private List<KoreaInvestmentService.OhlcvData> of(String code, LocalDate day) throws InterruptedException {
            LocalDate known = until.get(code);
            if (known != null && !known.isBefore(day)) return byCode.get(code);
            LocalDate to = day.plusDays(FORWARD_CALENDAR_DAYS);
            if (to.isAfter(last)) to = last;
            if (calls++ > 0 && pauseMillis > 0) Thread.sleep(pauseMillis);
            List<KoreaInvestmentService.OhlcvData> rows = fetch(code, day.minusDays(ValueTradedValueService.BAR_WINDOW_CALENDAR_DAYS), to);
            if (rows.isEmpty()) {
                failed++;
                consecutiveFailures++;
            } else {
                consecutiveFailures = 0;
            }
            byCode.put(code, rows);
            until.put(code, to);
            return rows;
        }

        private List<KoreaInvestmentService.OhlcvData> fetch(String code, LocalDate from, LocalDate to) {
            try {
                List<KoreaInvestmentService.OhlcvData> rows = koreaInvestmentService.getDailyOhlcvRange(code, from, to);
                return rows == null ? List.of() : rows;
            } catch (Exception e) {
                log.debug("[저평가 거래대금] {} {}~{} 일봉 조회 실패: {}", code, from, to, e.getMessage());
                return List.of();
            }
        }
    }
}
