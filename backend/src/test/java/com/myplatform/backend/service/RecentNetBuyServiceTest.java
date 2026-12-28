package com.myplatform.backend.service;

import com.myplatform.backend.controller.RecommendationController;
import com.myplatform.backend.entity.InvestorStockDaily;
import com.myplatform.backend.repository.InvestorStockDailyRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 💎저평가 카드의 '외국인+기관 20일' — 수급 확정치 표에서 읽을 때 더한다(2026-12-28, 표시 전용). */
class RecentNetBuyServiceTest {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final LocalDate LAST = LocalDate.of(2026, 12, 24);           // 12/25 휴장 → 월요일 장중의 마지막 마감일
    private static final LocalDateTime MONDAY_NOON = LocalDateTime.of(2026, 12, 28, 12, 0);

    private final MarketCalendarService calendar = new MarketCalendarService();
    private final InvestorStockDailyRepository repository = mock(InvestorStockDailyRepository.class);

    private RecentNetBuyService service() {
        return new RecentNetBuyService(repository, calendar, Clock.fixed(MONDAY_NOON.atZone(KST).toInstant(), KST));
    }

    private static InvestorStockDaily row(String code, LocalDate date, String foreign, String institution) {
        return InvestorStockDaily.builder().stockCode(code).tradeDate(date)
                .foreignNet(new BigDecimal(foreign)).institutionNet(new BigDecimal(institution)).build();
    }

    @Test
    @DisplayName("표에 있는 마지막 날까지 20거래일을 더한다 — 그보다 앞의 날은 넣지 않고, 표에 없는 종목은 0 이 아니라 없다")
    void sumsTheLastTwentyTradingDays() {
        List<InvestorStockDaily> rows = new ArrayList<>();
        for (int k = 0; k < 24; k++) rows.add(row("105630", calendar.minusTradingDaysInclusive(LAST, k), "0.10", "-0.05"));
        rows.add(row("225590", LAST, "3", "2"));
        when(repository.findByStockCodeInAndTradeDateBetween(anyCollection(), any(), any())).thenReturn(rows);

        RecentNetBuyService.Window w = service().of(List.of("105630", "225590", "005930"));

        assertThat(w.available()).isTrue();
        assertThat(w.windowDays()).isEqualTo(20);
        assertThat(w.through()).isEqualTo(LAST);
        assertThat(w.from()).isEqualTo(calendar.minusTradingDays(LAST, 19));
        assertThat(w.byCode().get("105630").sumEok()).isEqualByComparingTo("1.00");
        assertThat(w.byCode().get("105630").days()).isEqualTo(20);
        assertThat(w.byCode().get("225590").days()).isEqualTo(1);
        assertThat(w.byCode()).doesNotContainKey("005930");
    }

    @Test
    @DisplayName("오늘 저녁 수급이 아직이면 창은 표의 마지막 날에서 끝난다 — 스무 날을 다 채운다")
    void windowEndsAtTheNewestStoredDay() {
        LocalDate stored = calendar.minusTradingDays(LAST, 2);
        List<InvestorStockDaily> rows = new ArrayList<>();
        for (int k = 0; k < 21; k++) rows.add(row("105630", calendar.minusTradingDaysInclusive(stored, k), "1", "0"));
        when(repository.findByStockCodeInAndTradeDateBetween(anyCollection(), any(), any())).thenReturn(rows);

        RecentNetBuyService.Window w = service().of(List.of("105630"));

        assertThat(w.through()).isEqualTo(stored);
        assertThat(w.byCode().get("105630").days()).isEqualTo(20);
    }

    @Test
    @DisplayName("표를 못 읽으면 '없음'이 아니라 조회 실패(available=false) · 종목이 없으면 부르지 않는다")
    void failureIsNotEmpty() {
        assertThat(service().of(List.of()).available()).isTrue();
        verifyNoInteractions(repository);

        when(repository.findByStockCodeInAndTradeDateBetween(anyCollection(), any(), any())).thenThrow(new IllegalStateException("db"));
        RecentNetBuyService.Window w = service().of(List.of("105630"));
        assertThat(w.available()).isFalse();
        assertThat(w.byCode()).isEmpty();
        assertThat(w.through()).isNull();
    }

    @Test
    @DisplayName("저평가 목록 응답에 그 목록 종목들의 순매수를 싣는다 — 점수·순서는 그대로")
    void valueListResponseCarriesTheNetBuy() {
        when(repository.findByStockCodeInAndTradeDateBetween(anyCollection(), any(), any()))
                .thenReturn(List.of(row("105630", LAST, "0.20", "0.13")));
        RecommendationService recommendations = mock(RecommendationService.class);
        when(recommendations.getValueTop10View(0, false)).thenReturn(new RecommendationService.Top5Response(
                List.of(RecommendationService.RecommendationDto.builder().stockCode("105630").build(),
                        RecommendationService.RecommendationDto.builder().stockCode("225590").build()), "10:00 기준", true, Map.of()));
        RecommendationController controller = new RecommendationController(recommendations, mock(JudgmentBoardService.class),
                mock(ValueListPerformanceService.class), service(), mock(ValueDividendService.class), mock(com.myplatform.backend.service.RecentQuarterResultService.class));

        Map<?, ?> body = (Map<?, ?>) controller.getValueTop10(0, false).getBody();

        RecentNetBuyService.Window w = (RecentNetBuyService.Window) body.get("netBuy");
        assertThat(w.byCode()).containsOnlyKeys("105630");
        assertThat(w.byCode().get("105630").sumEok()).isEqualByComparingTo("0.33");
    }
}
