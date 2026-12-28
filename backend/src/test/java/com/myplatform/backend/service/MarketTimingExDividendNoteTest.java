package com.myplatform.backend.service;

import com.myplatform.backend.dto.MarketTimingDto;
import com.myplatform.backend.entity.MarketDailyStatus;
import com.myplatform.backend.repository.MarketDailyStatusRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 연말 배당락일의 하락을 '급락'이라고만 말하지 않는다(2026-12-28).
 *
 * <p>거래소는 현금배당만큼 기준가격을 내리지 않아서, 배당락일의 지수·종목 등락률엔 배당만큼 내린 몫이 그대로 섞인다. 2026년은 삼성전자의
 * 결산배당이 주가의 3%를 넘어(전망) 12/29 하루는 그 몫이 크다. 시장 한 줄·모닝브리핑·시장 상태 알림이 같은 문장({@code diagnosis})을 쓴다.
 */
class MarketTimingExDividendNoteTest {

    private static final LocalDate LAST_CUM_DAY = LocalDate.of(2026, 12, 28);
    private static final LocalDate EX_DAY = LocalDate.of(2026, 12, 29);
    private static final LocalDate LAST_TRADING_DAY = LocalDate.of(2026, 12, 30);

    private final MarketDailyStatusRepository repo = mock(MarketDailyStatusRepository.class);
    private LocalDateTime now;
    private String kospiChange = "-1.10";

    private final MarketTimingService service = new MarketTimingService(repo, mock(TelegramNotificationService.class),
            mock(RedisCacheService.class), new MarketCalendarService(), mock(KoreaInvestmentService.class)) {
        @Override
        BigDecimal[] crawlIndexInfo(String marketType) {
            return null;
        }

        @Override
        BigDecimal[] fetchIndexFromNaverApi(String marketType) {
            return new BigDecimal[]{new BigDecimal("4100.00"), new BigDecimal(kospiChange), new BigDecimal("1000")};
        }

        @Override
        LocalDateTime now() {
            return now;
        }
    };

    @BeforeEach
    void setUp() {
        when(repo.findLatestAll()).thenReturn(List.of(row("KOSPI", LAST_CUM_DAY), row("KOSDAQ", LAST_CUM_DAY)));
        when(repo.findByMarketTypeAndTradeDateBetweenOrderByTradeDateDesc(any(), any(), any()))
                .thenAnswer(inv -> List.of(row(inv.getArgument(0), LAST_CUM_DAY)));
    }

    private static MarketDailyStatus row(String market, LocalDate date) {
        return MarketDailyStatus.builder()
                .marketType(market).tradeDate(date)
                .advancingCount(400).decliningCount(480).unchangedCount(40).totalCount(920)
                .indexClose(new BigDecimal("4150.00")).indexChangeRate(new BigDecimal("-0.20"))
                .build();
    }

    private String diagnosisAt(LocalDateTime at) {
        now = at;
        MarketTimingDto dto = service.getCurrentMarketTiming();
        return dto.getDiagnosis();
    }

    @Test
    @DisplayName("재현: 배당락일 장중 −2.6% — '당일 급락' 뒤에 배당만큼 내린 몫이 섞여 있다고 말한다")
    void exDividendDayInSession() {
        kospiChange = "-2.60";
        assertThat(diagnosisAt(EX_DAY.atTime(10, 0)))
                .contains("당일 급락").contains("오늘은 연말 배당락일").contains("배당만큼 내린 몫");
    }

    @Test
    @DisplayName("배당락일 장 전 — 배당만큼 낮게 시작하는 종목이 많다고 미리 말한다(07:30 브리핑)")
    void exDividendDayBeforeTheOpen() {
        assertThat(diagnosisAt(EX_DAY.atTime(7, 30))).contains("오늘은 연말 배당락일").contains("낮게 시작");
    }

    @Test
    @DisplayName("전날 — 오늘까지 사야 받는다고 말하고, 거래가 끝난 20시 뒤엔 말하지 않는다")
    void lastDayToBuyForTheDividend() {
        assertThat(diagnosisAt(LAST_CUM_DAY.atTime(7, 30))).contains("오늘까지 사야 12월 말 기준 결산배당");
        assertThat(diagnosisAt(LAST_CUM_DAY.atTime(20, 0))).doesNotContain("배당");
    }

    @Test
    @DisplayName("다음 날 장 전엔 지수가 아직 배당락일 값이다 — 그 날짜로 말하고, 장이 열리면 뺀다")
    void nextMorningStillShowsTheExDividendSession() {
        assertThat(diagnosisAt(LAST_TRADING_DAY.atTime(7, 30))).contains("12/29은 연말 배당락일").doesNotContain("오늘은 연말 배당락일");
        assertThat(diagnosisAt(LAST_TRADING_DAY.atTime(10, 0))).doesNotContain("배당");
    }

    @Test
    @DisplayName("다른 날엔 배당 이야기를 하지 않는다")
    void otherDaysSayNothing() {
        assertThat(diagnosisAt(LocalDate.of(2026, 12, 24).atTime(10, 0))).doesNotContain("배당");
        assertThat(diagnosisAt(LocalDate.of(2027, 1, 4).atTime(11, 0))).doesNotContain("배당");
    }
}
