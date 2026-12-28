package com.myplatform.backend.service;

import com.myplatform.backend.entity.ValueTradedAverage;
import com.myplatform.backend.repository.ValueTradedAverageRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyIterable;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 지난 날의 '하루 거래'(2026-12-28) — '거래되는 종목만' 보기의 지난 목록을 다시 뽑는 데 쓴다.
 */
class ValueTradedHistoryTest {

    private static final LocalDate DAY1 = LocalDate.of(2026, 10, 13);

    private final MarketCalendarService calendar = new MarketCalendarService();
    private final LocalDate day2 = calendar.plusTradingDays(DAY1, 1);
    /** 표에 든 행 — 저장하면 여기 쌓이고 다음 회차가 읽는다. */
    private final List<ValueTradedAverage> table = new ArrayList<>();
    private ValueTradedAverageRepository repository;
    private KoreaInvestmentService kis;
    private ValueTradedHistory history;

    @BeforeEach
    void setUp() {
        repository = mock(ValueTradedAverageRepository.class);
        kis = mock(KoreaInvestmentService.class);
        when(repository.findByBasisDateBetween(any(), any())).thenAnswer(i -> table.stream()
                .filter(r -> !r.getBasisDate().isBefore(i.getArgument(0)) && !r.getBasisDate().isAfter(i.getArgument(1))).toList());
        when(repository.saveAll(anyIterable())).thenAnswer(i -> {
            List<ValueTradedAverage> rows = new ArrayList<>();
            i.<Iterable<ValueTradedAverage>>getArgument(0).forEach(rows::add);
            table.addAll(rows);
            return rows;
        });
        history = history();
    }

    private ValueTradedHistory history() {
        ValueTradedHistory h = new ValueTradedHistory(repository, kis, Clock.system(ZoneId.of("Asia/Seoul")));
        h.pauseMillis = 0;
        return h;
    }

    private void stored(LocalDate day, String code, String avg) {
        table.add(ValueTradedAverage.builder().basisDate(day).stockCode(code).avgEok(avg == null ? null : new BigDecimal(avg)).build());
    }

    /** {@code last} 까지 60거래일의 봉 — {@code day} 까지는 하루 {@code before}억, 그 뒤로는 {@code after}억. */
    private void kisGives(String code, LocalDate last, LocalDate day, double before, double after) {
        BigDecimal price = BigDecimal.valueOf(1000);
        List<KoreaInvestmentService.OhlcvData> bars = new ArrayList<>();
        for (int k = 0; k < 60; k++) {
            LocalDate d = calendar.minusTradingDays(last, k);
            KoreaInvestmentService.OhlcvData b = new KoreaInvestmentService.OhlcvData(price, price, price, price,
                    BigDecimal.valueOf(Math.round((d.isAfter(day) ? after : before) * 100_000)));
            b.setTradeDate(d);
            bars.add(b);
        }
        when(kis.getDailyOhlcvRange(eq(code), any(LocalDate.class), any(LocalDate.class))).thenReturn(bars);
    }

    private static TreeMap<LocalDate, Map<Integer, List<String>>> rankings(Object... dayAndCodes) {
        TreeMap<LocalDate, Map<Integer, List<String>>> out = new TreeMap<>();
        for (int i = 0; i < dayAndCodes.length; i += 2) {
            Map<Integer, List<String>> view = new LinkedHashMap<>();
            view.put(0, List.of(((String) dayAndCodes[i + 1]).split(",")));
            out.put((LocalDate) dayAndCodes[i], view);
        }
        return out;
    }

    @Test
    @DisplayName("재 둔 값이 있으면 KIS 를 부르지 않는다 — 순위 위에서부터 하한을 넘는 종목만, 모르는(null) 종목은 넣지 않는다")
    void usesStoredValues() throws Exception {
        stored(DAY1, "A", "0.33");
        stored(DAY1, "B", "7.5");
        stored(DAY1, "C", null);
        stored(DAY1, "D", "5.0");
        stored(DAY1, "E", "90");

        ValueTradedHistory.Picks picks = history.picks(rankings(DAY1, "A,B,C,D,E"), 5.0, 2);

        assertThat(picks.complete()).isTrue();
        assertThat(picks.byDay().get(DAY1).get(0)).containsExactly("B", "D");
        assertThat(picks.calls()).isZero();
        verify(kis, never()).getDailyOhlcvRange(anyString(), any(), any());
    }

    @Test
    @DisplayName("빈칸은 일봉으로 채우고 저장한다 — 그날까지의 봉만 쓰고, 여러 날에 걸친 종목도 한 번만 받는다")
    void fillsMissingDaysOnce() throws Exception {
        kisGives("A", day2, DAY1, 1.0, 100.0);        // 첫날까지 하루 1억, 둘째 날 하루만 100억 → 첫날 평균 1억, 둘째 날 평균 5.95억

        ValueTradedHistory.Picks picks = history.picks(rankings(DAY1, "A", day2, "A"), 5.0, 10);

        assertThat(picks.byDay().get(DAY1).get(0)).isEmpty();                 // 뒷날의 거래가 첫날 값에 섞이지 않는다
        assertThat(picks.byDay().get(day2).get(0)).containsExactly("A");
        verify(kis, times(1)).getDailyOhlcvRange(anyString(), any(), any());
        assertThat(table).extracting(ValueTradedAverage::getBasisDate).containsExactly(DAY1, day2);
        assertThat(table.get(0).getAvgEok()).isEqualByComparingTo("1.0");
        assertThat(table.get(1).getAvgEok()).isEqualByComparingTo("5.95");

        history().picks(rankings(DAY1, "A", day2, "A"), 5.0, 10);              // 다음 회차는 표에서 읽는다
        verify(kis, times(1)).getDailyOhlcvRange(anyString(), any(), any());
    }

    @Test
    @DisplayName("한 번에 받는 봉은 100개까지다 — 받아 둔 창을 넘는 날은 다시 받는다")
    void asksAgainBeyondTheWindow() throws Exception {
        LocalDate far = calendar.plusTradingDays(DAY1, 90);
        kisGives("A", far, far, 9.0, 9.0);
        history.picks(rankings(DAY1, "A", far, "A"), 5.0, 10);

        verify(kis, times(1)).getDailyOhlcvRange("A", DAY1.minusDays(45), DAY1.plusDays(90));
        verify(kis, times(1)).getDailyOhlcvRange("A", far.minusDays(45), far);   // 마지막 날을 넘겨 묻지 않는다
    }

    @Test
    @DisplayName("못 받은 종목은 모르는 것이다 — 넣지 않고, '모름'으로 저장하지도 않고(다음 회차가 다시 묻는다), 같은 회차에 되풀이해 묻지 않는다")
    void failedFetchIsNotRecorded() throws Exception {
        when(kis.getDailyOhlcvRange(eq("A"), any(), any())).thenThrow(new RuntimeException("Read timed out"));
        kisGives("B", day2, day2, 8.0, 8.0);

        ValueTradedHistory.Picks picks = history.picks(rankings(DAY1, "A,B", day2, "A,B"), 5.0, 10);

        assertThat(picks.complete()).isTrue();
        assertThat(picks.failed()).isEqualTo(1);
        assertThat(picks.byDay().get(day2).get(0)).containsExactly("B");
        assertThat(table).extracting(ValueTradedAverage::getStockCode).containsOnly("B");
        verify(kis, times(1)).getDailyOhlcvRange(eq("A"), any(), any());
    }

    @Test
    @DisplayName("연속으로 못 받으면 멈추고 '다 채우지 못했다'고 답한다 — 그때까지 잰 값은 남긴다")
    void stopsWhenKisIsDown() throws Exception {
        kisGives("OK", DAY1, DAY1, 8.0, 8.0);
        StringBuilder codes = new StringBuilder("OK");
        for (int i = 0; i < 30; i++) codes.append(",X").append(i);

        ValueTradedHistory.Picks picks = history.picks(rankings(DAY1, codes.toString()), 5.0, 10);

        assertThat(picks.complete()).isFalse();
        assertThat(picks.calls()).isEqualTo(1 + ValueTradedValueService.ABORT_AFTER_CONSECUTIVE_FAILURES);
        assertThat(table).extracting(ValueTradedAverage::getStockCode).containsExactly("OK");
    }

    @Test
    @DisplayName("아침 측정이 남기는 값 — 이미 있는 종목은 다시 쓰지 않는다")
    void recordKeepsExistingRows() {
        stored(DAY1, "A", "0.33");
        Map<String, BigDecimal> measured = new LinkedHashMap<>();
        measured.put("A", new BigDecimal("9.9"));
        measured.put("B", new BigDecimal("7.5"));
        measured.put("C", null);
        history.record(DAY1, measured);

        assertThat(table).extracting(ValueTradedAverage::getStockCode).containsExactly("A", "B", "C");
        assertThat(table.get(0).getAvgEok()).isEqualByComparingTo("0.33");
        assertThat(table.get(2).getAvgEok()).isNull();
        assertThat(table.get(1).getCreatedAt()).isNotNull();
    }

    @Test
    @DisplayName("같은 칸을 다른 회차가 먼저 썼으면 잰 결과는 그대로 쓴다")
    void duplicateSaveDoesNotLoseTheResult() throws Exception {
        kisGives("A", DAY1, DAY1, 8.0, 8.0);
        doThrow(new DataIntegrityViolationException("Duplicate entry")).when(repository).saveAll(anyIterable());

        assertThat(history.picks(rankings(DAY1, "A"), 5.0, 10).byDay().get(DAY1).get(0)).containsExactly("A");
    }
}
