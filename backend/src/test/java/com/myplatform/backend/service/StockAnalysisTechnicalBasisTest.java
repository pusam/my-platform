package com.myplatform.backend.service;

import com.myplatform.backend.dto.StockDiagnosisDto;
import com.myplatform.backend.repository.InvestorDailyTradeRepository;
import com.myplatform.backend.repository.StockFinancialDataRepository;
import com.myplatform.backend.repository.StockPriceHistoryRepository;
import com.myplatform.backend.repository.StockPriceRepository;
import com.myplatform.backend.util.ChartNarrativeBuilder;
import com.myplatform.backend.util.PullbackEntryCalculator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 종목 상세 '20일선'·'RSI' 칸의 기준 — 지표가 쓴 마지막 확정 종가의 날짜를 함께 준다(2026-10-07, 결정 대기 ⓑ → '추천 방향').
 *
 * <p>재현(10/7 운영): 같은 종목의 20일선 이격이 요약 칸 +4.5%·차트 해설 +5.3%·AI 근거 '5% 이상'으로 갈렸다 — 요약 칸은 저장된 확정
 * 봉(직전 거래일 종가), 차트 해설·AI 는 오늘 시세 기준이라 셋 다 맞는 값인데 기준을 말하지 않았다. 게다가 요약 칸의 계산은 저장 봉이
 * 모자란 종목이면 KIS 응답을 바로 써서 <b>오늘 형성 봉</b>(장중 시세)까지 넣었다 — 저장은 이미 확정 봉만 하는데 계산은 아니었다.
 */
class StockAnalysisTechnicalBasisTest {

    @Test
    @DisplayName("재현: 저장 봉이 모자라 KIS 응답을 쓸 때도 마감 전 봉은 계산에서 빼고, 그 기준 날짜(마지막 확정 종가일)를 준다")
    void kisPathUsesSettledBarsAndReportsBasisDate() {
        MarketCalendarService calendar = new MarketCalendarService();
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Seoul"));
        LocalDate lastSettled = SignalD3EvaluationService.lastSettledTradingDay(
                java.time.LocalDateTime.now(ZoneId.of("Asia/Seoul")), calendar);

        // 최신순: 마감 전 봉(내일 날짜 — 어떤 시각에도 아직 마감 전, 종가 999,999) + 확정 봉 30개(종가 전부 100)
        List<KoreaInvestmentService.OhlcvData> bars = new ArrayList<>();
        bars.add(new KoreaInvestmentService.OhlcvData(bd(999999), bd(999999), bd(999999), bd(999999), bd(1000), today.plusDays(1)));
        LocalDate d = lastSettled;
        for (int i = 0; i < 30; i++) {
            bars.add(new KoreaInvestmentService.OhlcvData(bd(100), bd(100), bd(100), bd(100), bd(1000), d));
            d = calendar.minusTradingDays(d, 1);
        }
        KoreaInvestmentService kis = mock(KoreaInvestmentService.class);
        when(kis.getDailyOhlcv(eq("006400"), any(Integer.class))).thenReturn(bars);
        StockPriceHistoryRepository history = mock(StockPriceHistoryRepository.class);
        when(history.findByStockCodeOrderByTradeDateDesc(anyString(), any())).thenReturn(List.of());   // 저장 봉 없음 → KIS 경로
        when(history.findByStockCodeAndTradeDate(anyString(), any())).thenReturn(Optional.empty());
        StockPriceRepository prices = mock(StockPriceRepository.class);
        when(prices.findTopByStockCodeOrderByFetchedAtDesc(anyString())).thenReturn(Optional.empty());

        StockAnalysisService svc = new StockAnalysisService(mock(StockFinancialDataRepository.class),
                mock(InvestorDailyTradeRepository.class), history, prices, new TechnicalIndicatorService(kis), kis, calendar);

        StockDiagnosisDto.TechnicalAnalysisDto t = ReflectionTestUtils.invokeMethod(svc, "analyzeTechnical", "006400");

        assertThat(t).isNotNull();
        assertThat(t.getBasisDate()).isEqualTo(lastSettled);
        assertThat(t.getDisparity20()).as("확정 종가 100 만으로 — 999,999 형성 봉이 들어가면 이격이 수천 %").isEqualByComparingTo("0");
    }

    /** 저장된 봉 — 마지막 봉이 {@code last}, 종가 평균 {@code close}. */
    private static List<com.myplatform.backend.entity.StockPriceHistory> stored(MarketCalendarService calendar, LocalDate last, long close) {
        List<com.myplatform.backend.entity.StockPriceHistory> rows = new ArrayList<>();
        LocalDate d = last;
        for (int i = 0; i < 80; i++) {
            com.myplatform.backend.entity.StockPriceHistory h = new com.myplatform.backend.entity.StockPriceHistory();
            h.setStockCode("006400");
            h.setTradeDate(d);
            BigDecimal p = bd(close + (i % 2 == 0 ? 2 : -2));   // 값이 다 같으면 밴드 폭이 0 이라 계산하지 않는다
            h.setOpenPrice(p); h.setHighPrice(p); h.setLowPrice(p); h.setClosePrice(p); h.setVolume(bd(1000));
            rows.add(h);
            d = calendar.minusTradingDays(d, 1);
        }
        return rows;
    }

    private StockDiagnosisDto.TechnicalAnalysisDto analyze(MarketCalendarService calendar, List<com.myplatform.backend.entity.StockPriceHistory> stored,
                                                           List<KoreaInvestmentService.OhlcvData> fromKis) {
        KoreaInvestmentService kis = mock(KoreaInvestmentService.class);
        when(kis.getDailyOhlcv(eq("006400"), any(Integer.class))).thenReturn(fromKis);
        StockPriceHistoryRepository history = mock(StockPriceHistoryRepository.class);
        when(history.findByStockCodeOrderByTradeDateDesc(anyString(), any())).thenReturn(stored);
        when(history.findByStockCodeAndTradeDate(anyString(), any())).thenReturn(Optional.empty());
        StockPriceRepository prices = mock(StockPriceRepository.class);
        when(prices.findTopByStockCodeOrderByFetchedAtDesc(anyString())).thenReturn(Optional.empty());
        StockAnalysisService svc = new StockAnalysisService(mock(StockFinancialDataRepository.class),
                mock(InvestorDailyTradeRepository.class), history, prices, new TechnicalIndicatorService(kis), kis, calendar);
        return ReflectionTestUtils.invokeMethod(svc, "analyzeTechnical", "006400");
    }

    @Test
    @DisplayName("재현: 저장 봉이 달력으로 나흘 안이면 '최신'이라 했다 — 후보가 아닌 종목은 봉이 매일 오지 않아 하루 이틀 전 종가로 계산됐다")
    void staleStoredBarsAreRefetched() {
        MarketCalendarService calendar = new MarketCalendarService();
        LocalDate lastTradingDay = calendar.minusTradingDays(LocalDate.now(), 1);
        List<KoreaInvestmentService.OhlcvData> fresh = new ArrayList<>();
        LocalDate d = lastTradingDay;
        for (int i = 0; i < 80; i++) {
            BigDecimal p = bd(200 + (i % 2 == 0 ? 2 : -2));
            fresh.add(new KoreaInvestmentService.OhlcvData(p, p, p, p, bd(1000), d));
            d = calendar.minusTradingDays(d, 1);
        }

        StockDiagnosisDto.TechnicalAnalysisDto t = analyze(calendar, stored(calendar, calendar.minusTradingDays(lastTradingDay, 1), 100), fresh);

        assertThat(t.getBasisDate()).isEqualTo(lastTradingDay);
        assertThat(t.getMiddleBand()).isEqualByComparingTo("200");
    }

    @Test
    @DisplayName("직전 거래일 봉이 있으면 저장된 봉으로 — KIS 를 부르지 않는다")
    void freshStoredBarsAreUsedAsIs() {
        MarketCalendarService calendar = new MarketCalendarService();
        LocalDate lastTradingDay = calendar.minusTradingDays(LocalDate.now(), 1);

        StockDiagnosisDto.TechnicalAnalysisDto t = analyze(calendar, stored(calendar, lastTradingDay, 100), null);

        assertThat(t.getBasisDate()).isEqualTo(lastTradingDay);
        assertThat(t.getMiddleBand()).isEqualByComparingTo("100");
    }

    @Test
    @DisplayName("다시 받지 못하면 저장된 봉으로 계산하고 그 날짜를 말한다 — '데이터 부족 (0/20)'이라 하지 않는다")
    void fallsBackToStoredBarsWhenKisFails() {
        MarketCalendarService calendar = new MarketCalendarService();
        LocalDate older = calendar.minusTradingDays(LocalDate.now(), 2);

        StockDiagnosisDto.TechnicalAnalysisDto t = analyze(calendar, stored(calendar, older, 100), null);

        assertThat(t.getBasisDate()).isEqualTo(older);
        assertThat(t.getMiddleBand()).isEqualByComparingTo("100");
    }

    @Test
    @DisplayName("재현(12/30): 새 봉을 못 받자 6월 봉으로 계산해 '강력 매수 95'가 나왔다 — 5거래일 넘게 묵은 봉으로는 말하지 않는다")
    void doesNotJudgeOnMonthsOldBars() {
        MarketCalendarService calendar = new MarketCalendarService();
        LocalDate lastTradingDay = calendar.minusTradingDays(LocalDate.now(), 1);

        LocalDate tooOld = calendar.minusTradingDays(lastTradingDay, 6);
        StockDiagnosisDto.TechnicalAnalysisDto stale = analyze(calendar, stored(calendar, tooOld, 100), null);
        assertThat(stale.getMiddleBand()).isNull();
        assertThat(stale.getBuySignalStrength()).isNull();
        assertThat(stale.getScore()).isEqualTo(50);
        assertThat(stale.getAssessment()).contains("최근 봉 없음", tooOld.toString());

        LocalDate edge = calendar.minusTradingDays(lastTradingDay, 5);
        assertThat(analyze(calendar, stored(calendar, edge, 100), null).getMiddleBand()).isEqualByComparingTo("100");
    }

    @Test
    @DisplayName("재현(12/30): 연휴 앞 저녁에 받은 봉을 나흘 동안 '종가'라 한다 — 굳었는지를 날짜와 함께 준다")
    void saysWhetherTheBarIsFinal() {
        MarketCalendarService calendar = new MarketCalendarService();
        LocalDate day = LocalDate.of(2026, 12, 30);   // 다음 거래일은 1/4(월)
        assertThat(SignalD3EvaluationService.isBarFinal(day, day.atTime(21, 0), calendar)).isFalse();
        assertThat(SignalD3EvaluationService.isBarFinal(day, LocalDate.of(2027, 1, 4).atTime(7, 59), calendar)).isFalse();
        assertThat(SignalD3EvaluationService.isBarFinal(day, LocalDate.of(2027, 1, 4).atTime(8, 0), calendar)).isTrue();
        assertThat(SignalD3EvaluationService.isBarFinal(null, day.atStartOfDay(), calendar)).isNull();

        LocalDate older = calendar.minusTradingDays(LocalDate.now(), 3);
        assertThat(analyze(calendar, stored(calendar, older, 100), List.of()).getBasisFinal()).as("사흘 전 봉은 굳었다").isTrue();
    }

    @Test
    @DisplayName("차트 해설의 이격 문장은 오늘 시세 기준이라고 말한다")
    void narrativeSaysTodayBasis() {
        ChartNarrativeBuilder.Narrative n = ChartNarrativeBuilder.build(
                new PullbackEntryCalculator.Metrics(0.5, 3, 2, null), null, 5.3);
        String text = String.join(" ", n.sections().stream().flatMap(s -> s.lines().stream()).toList());
        assertThat(text).contains("20일선 대비 +5.3% 이격입니다(오늘 시세 기준).");
    }

    private static BigDecimal bd(long v) {
        return BigDecimal.valueOf(v);
    }
}
