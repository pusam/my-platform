package com.myplatform.backend.listperformance;

import com.myplatform.backend.listperformance.ListPerformance.DayList;
import com.myplatform.backend.listperformance.ListPerformance.Horizon;
import com.myplatform.backend.service.MarketCalendarService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/** '이 목록대로 샀다면'의 정의(2026-12-28) — 언제 사고 언제 판 것으로 치는지, 무엇을 빼는지. */
class ListPerformanceTest {

    private static final LocalDate DAY1 = LocalDate.of(2026, 10, 13);

    private final MarketCalendarService calendar = new MarketCalendarService();
    private final TreeMap<LocalDate, Map<String, Double>> stocks = new TreeMap<>();
    private final Map<LocalDate, Double> kospi = new HashMap<>();

    private LocalDate day(int tradingDaysAfterFirst) {
        return calendar.plusTradingDays(DAY1, tradingDaysAfterFirst);
    }

    /** 첫날부터 {@code days} 거래일 동안의 종가 — 하루에 {@code pctPerDay}% 씩 오른다. */
    private void prices(String code, double start, double pctPerDay, int days) {
        double p = start;
        for (int i = 0; i < days; i++) {
            stocks.computeIfAbsent(day(i), k -> new HashMap<>()).put(code, p);
            kospi.putIfAbsent(day(i), 1000.0);
            p *= 1 + pctPerDay / 100;
        }
    }

    private Horizon horizon(List<DayList> lists, int holdingDays) {
        return ListPerformance.measure(lists, new DailyCloses(stocks, kospi), calendar, holdingDays);
    }

    @Test
    @DisplayName("목록이 나온 다음 거래일 종가에 사서 20거래일 뒤 종가에 판다 — 목록이 나온 날의 등락은 넣지 않는다")
    void buysAtTheNextClose() {
        prices("A", 100, 0, 30);
        prices("B", 100, 0, 30);
        stocks.get(DAY1).put("A", 50.0);                       // 목록이 나온 날 50 → 다음 날 100. 그날 밤 목록을 본 사람은 이 상승을 못 산다
        stocks.get(day(21)).put("A", 110.0);                   // 산 날(1)에서 20거래일 뒤
        Horizon h = horizon(List.of(new DayList(DAY1, List.of("A"), List.of("A", "B"))), 20);

        assertThat(h.startDays()).isEqualTo(1);
        assertThat(h.listPct()).isEqualByComparingTo("10.00");
        assertThat(h.peerPct()).isEqualByComparingTo("5.00");      // A +10, B 0
        assertThat(h.kospiPct()).isEqualByComparingTo("0.00");
        assertThat(h.aheadDays()).isEqualTo(1);
        assertThat(h.firstDay()).isEqualTo(DAY1);
        assertThat(h.lastDay()).isEqualTo(DAY1);
    }

    @Test
    @DisplayName("산 날이나 판 날의 값이 없으면 그 시작일을 뺀다 — 옆 날의 값으로 대신하지 않는다")
    void missingDayIsSkippedNotShifted() {
        prices("A", 100, 1, 30);
        stocks.remove(day(21));                                 // 첫날 목록의 판 날
        Horizon h = horizon(List.of(new DayList(DAY1, List.of("A"), List.of("A")), new DayList(day(1), List.of("A"), List.of("A"))), 20);

        assertThat(h.startDays()).isEqualTo(1);
        assertThat(h.firstDay()).isEqualTo(day(1));

        kospi.remove(day(22));                                  // 둘째 목록의 판 날 지수 — 견줄 것이 없으면 그 날도 뺀다
        assertThat(horizon(List.of(new DayList(day(1), List.of("A"), List.of("A"))), 20).startDays()).isZero();
    }

    @Test
    @DisplayName("하루 ±30%로 설명되지 않는 값(액면변경·권리락)이 든 구간의 종목은 뺀다 — 빈 날이 끼면 그만큼 넓게 본다")
    void dropsCorporateActionWindows() {
        prices("SPLIT", 100, 0, 30);
        prices("LIMIT", 100, 0, 30);
        prices("B", 100, 0, 30);
        for (int i = 10; i < 30; i++) stocks.get(day(i)).put("SPLIT", 20.0);        // 5:1 액면분할
        stocks.remove(day(5));                                                      // 하루 빈 뒤
        for (int i = 6; i < 30; i++) stocks.get(day(i)).put("LIMIT", 165.0);        // 이틀 연속 상한가(+65%) — 실제 등락
        Horizon h = horizon(List.of(new DayList(DAY1, List.of("SPLIT", "LIMIT", "B"), List.of("SPLIT", "LIMIT", "B"))), 20);

        assertThat(h.listPct()).isEqualByComparingTo("32.50");                      // LIMIT +65, B 0 — SPLIT(−80)은 빠졌다
    }

    @Test
    @DisplayName("목록 종목의 절반 넘게 값을 모르면 그 시작일을 뺀다")
    void needsMostOfThePicks() {
        prices("A", 100, 0, 30);
        List<String> picks = List.of("A", "X", "Y");                                 // X·Y 는 값이 없다
        assertThat(horizon(List.of(new DayList(DAY1, picks, List.of("A"))), 20).startDays()).isZero();
        assertThat(horizon(List.of(new DayList(DAY1, List.of("A", "A2", "X"), List.of("A"))), 20).startDays()).isZero();
        prices("A2", 100, 0, 30);
        assertThat(horizon(List.of(new DayList(DAY1, List.of("A", "A2", "X"), List.of("A"))), 20).startDays()).isEqualTo(1);
    }

    @Test
    @DisplayName("시작일마다 같은 무게로 평균하고, 기간이 겹치지 않는 시험이 몇 번인지 센다")
    void averagesStartDaysAndCountsSeparateTests() {
        prices("UP", 100, 1, 60);
        prices("FLAT", 100, 0, 60);
        List<DayList> lists = new ArrayList<>();
        for (int i = 0; i < 25; i++) lists.add(new DayList(day(i), List.of(i % 5 == 0 ? "FLAT" : "UP"), List.of("UP", "FLAT")));
        Horizon h = horizon(lists, 20);

        assertThat(h.startDays()).isEqualTo(25);
        assertThat(h.aheadDays()).isEqualTo(20);                    // FLAT 을 고른 5일은 평균에 뒤졌다
        double up = (Math.pow(1.01, 20) - 1) * 100;
        assertThat(h.listPct().doubleValue()).isCloseTo(up * 20 / 25, org.assertj.core.data.Offset.offset(0.01));
        assertThat(h.separateTests()).isEqualTo(2);                 // 25일이 있어도 겹치지 않게 고르면 첫날과 20거래일 뒤, 두 번뿐
    }

    @Test
    @DisplayName("아직 결과가 없으면 값은 모름이고, 첫 결과가 나오는 날을 말한다")
    void saysWhenTheFirstResultArrives() {
        prices("A", 100, 0, 30);
        Horizon h = horizon(List.of(new DayList(DAY1, List.of("A"), List.of("A")), new DayList(day(1), List.of("A"), List.of("A"))), 60);

        assertThat(h.startDays()).isZero();
        assertThat(h.listPct()).isNull();
        assertThat(h.peerPct()).isNull();
        assertThat(h.kospiPct()).isNull();
        assertThat(h.firstResultDay()).isEqualTo(day(61));
        assertThat(horizon(List.of(), 60).firstResultDay()).isNull();
    }

    @Test
    @DisplayName("열흘 내내 값이 그대로면 거래정지로 본다 — 지난 날의 정지 기록은 남아 있지 않다")
    void halted() {
        prices("HALT", 5000, 0, 12);
        prices("MOVE", 100, 0.5, 12);
        prices("NEW", 100, 0, 3);
        DailyCloses closes = new DailyCloses(stocks, kospi);

        assertThat(ListPerformance.looksHalted(closes, calendar, "HALT", day(11))).isTrue();
        assertThat(ListPerformance.looksHalted(closes, calendar, "MOVE", day(11))).isFalse();
        assertThat(ListPerformance.looksHalted(closes, calendar, "HALT", day(3))).isFalse();     // 나흘 값으로는 모른다
        assertThat(ListPerformance.looksHalted(closes, calendar, "NONE", day(11))).isFalse();
    }
}
