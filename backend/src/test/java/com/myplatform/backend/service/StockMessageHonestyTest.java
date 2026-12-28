package com.myplatform.backend.service;

import com.myplatform.backend.dto.AiStockRecommendationDto;
import com.myplatform.backend.dto.EarningSurpriseDto;
import com.myplatform.backend.dto.ScreenerResultDto;
import com.myplatform.backend.repository.RecommendationSnapshotRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 종목을 소개하는 텔레그램이 빠뜨리던 것(2026-12-24, §4b.9) — 08:30·16:00 과 같은 문제가 나머지 문구에도 있었다.
 *
 * <ul>
 *   <li>07:30 브리핑의 '마법의 공식 TOP 3', 'AI TOP PICK', 월요일 '어닝 서프라이즈'는 최근 위험 공시를 말하지 않았다.</li>
 *   <li>09:00 '오늘 상승 가속 종목'은 꼬리표를 앞에서 셋만 실어 맨 뒤에 붙는 '⚠리스크공시'가 빠졌다.</li>
 *   <li>월요일 '어닝 서프라이즈'는 어느 분기를 무엇과 견준 값인지 적지 않았다 — 분기 실적은 석 달에 한 번 바뀌어 같은 값이 매주 나간다.</li>
 * </ul>
 */
class StockMessageHonestyTest {

    private static final String NOTE = "최근 3개월 위험 공시 6건 — 12/09 기타시장안내";
    private final TelegramNotificationService telegram = mock(TelegramNotificationService.class);
    private final RiskManagementService risk = mock(RiskManagementService.class);
    /** 하루 거래가 적은 종목이면 그 말도 한다(2026-12-28). */
    private static final String THIN = "거래 적음 — 하루 평균 2.03억 원(최근 20거래일)";
    private final ValueTradedValueService traded = mock(ValueTradedValueService.class);

    private String sentMessage() {
        ArgumentCaptor<String> sent = ArgumentCaptor.forClass(String.class);
        verify(telegram).sendMessage(sent.capture());
        return sent.getValue();
    }

    @Test
    @DisplayName("재현: 07:30 브리핑의 마법의 공식 TOP 3 도 위험 공시를 종목 아래에 말한다")
    void briefingMagicFormulaCarriesTheNote() {
        QuantScreenerService screener = mock(QuantScreenerService.class);
        when(screener.getMagicFormulaStocks(3, null)).thenReturn(List.of(
                ScreenerResultDto.builder().stockCode("032580").stockName("피델릭스").per(new BigDecimal("3.4")).roe(new BigDecimal("28.1")).build(),
                ScreenerResultDto.builder().stockCode("036000").stockName("예림당").per(new BigDecimal("5.1")).roe(new BigDecimal("20.0")).build()));
        when(risk.recentRiskNote("032580", "피델릭스")).thenReturn(NOTE);
        MorningBriefingService service = new MorningBriefingService(mock(InvestorTradeService.class), mock(WatchlistService.class),
                mock(MarketTimingService.class), screener, telegram, mock(RecommendationSnapshotRepository.class), mock(StockCatalystService.class));
        ReflectionTestUtils.setField(service, "riskManagementService", risk);
        when(traded.tradingNote("032580")).thenReturn(THIN);
        ReflectionTestUtils.setField(service, "tradedValueService", traded);

        service.sendMorningBriefing();

        assertThat(sentMessage()).contains("1. 피델릭스 (032580) PER 3.4 ROE 28.1%\n⚠️ " + THIN + "\n⚠️ " + NOTE
                + "\n2. 예림당 (036000) PER 5.1 ROE 20.0%\n\n");
    }

    @Test
    @DisplayName("재현: AI TOP PICK 도 위험 공시를 가격 아래에 말한다")
    void aiTopPickCarriesTheNote() {
        AiStockAnalysisService service = mock(AiStockAnalysisService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(service, "telegramService", telegram);
        ReflectionTestUtils.setField(service, "riskManagementService", risk);
        when(risk.recentRiskNote("032580", "피델릭스")).thenReturn(NOTE);

        ReflectionTestUtils.invokeMethod(service, "sendAiRecommendationAlert", AiStockRecommendationDto.builder()
                .stockCode("032580").stockName("피델릭스").type("short").totalScore(92).opinion("매수").aiSummary("요약")
                .currentPrice(new BigDecimal("1234")).buyReasons(List.of("근거")).build());

        assertThat(sentMessage()).contains("1,234원</b>\n⚠️ " + NOTE + "\n🎯 AI 점수");
    }

    @Test
    @DisplayName("재현: 월요일 어닝 서프라이즈는 어느 분기를 직전 분기와 견준 값인지, 위험 공시가 있는지 말한다")
    void earningSurpriseNamesTheQuarter() {
        EarningSurpriseService service = mock(EarningSurpriseService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(service, "telegramService", telegram);
        ReflectionTestUtils.setField(service, "riskManagementService", risk);
        ReflectionTestUtils.setField(service, "tradedValueService", traded);
        when(traded.tradingNote("032580")).thenReturn(THIN);
        when(risk.recentRiskNote(anyString(), anyString())).thenReturn(null);
        when(risk.recentRiskNote("032580", "피델릭스")).thenReturn(NOTE);
        doReturn(List.of(
                EarningSurpriseDto.builder().stockCode("032580").stockName("피델릭스").surpriseType(EarningSurpriseDto.SurpriseType.POSITIVE)
                        .summary("영업이익 45.0% 증가 (100억 → 145억)").revenueChangeRate(new BigDecimal("12.0"))
                        .latestReportDate(LocalDate.of(2026, 9, 30)).previousReportDate(LocalDate.of(2026, 6, 30)).build(),
                EarningSurpriseDto.builder().stockCode("001720").stockName("신영증권").surpriseType(EarningSurpriseDto.SurpriseType.TURNAROUND)
                        .summary("영업이익 적자→흑자 전환! (-3억 → 5억)").build()))
                .when(service).detectEarningSurprises();

        service.sendEarningSurpriseAlert();

        String m = sentMessage();
        assertThat(m).contains("(032580)\n⚠️ " + THIN + "\n⚠️ " + NOTE + "\n   영업이익 45.0% 증가 (100억 → 145억)\n   2026.09 분기 · 직전 분기(2026.06) 대비\n   매출 변화: +12.0%");
        assertThat(m).contains("(001720)\n   영업이익 적자→흑자 전환! (-3억 → 5억)\n\n");   // 분기를 모르면 적지 않는다
    }

    @Test
    @DisplayName("재현: 09:00 상승 가속 알림의 꼬리표 — ⚠ 는 앞에 놓고 자르지 않는다")
    void accelerationTagsKeepTheWarnings() {
        assertThat(RecommendationService.messageTags(List.of("실적급증", "외국인순매수", "정배열", "거래량증가", "⚠리스크공시"), 3))
                .isEqualTo("⚠리스크공시/실적급증/외국인순매수");
        assertThat(RecommendationService.messageTags(List.of("⚠과열", "실적급증", "⚠단기급등", "⚠밴드상단", "⚠리스크공시"), 3))
                .isEqualTo("⚠과열/⚠단기급등/⚠밴드상단/⚠리스크공시");
        assertThat(RecommendationService.messageTags(List.of("실적급증"), 3)).isEqualTo("실적급증");
        assertThat(RecommendationService.messageTags(null, 3)).isEmpty();
    }
}
