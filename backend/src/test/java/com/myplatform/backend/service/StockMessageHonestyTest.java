package com.myplatform.backend.service;

import com.myplatform.backend.dartfinancial.DartCompany;
import com.myplatform.backend.dartfinancial.DartCompanyRepository;
import com.myplatform.backend.dartfinancial.DartControllingFinancial;
import com.myplatform.backend.dartfinancial.DartControllingFinancialRepository;
import com.myplatform.backend.dto.AiStockRecommendationDto;
import com.myplatform.backend.dto.EarningSurpriseDto;
import com.myplatform.backend.dto.ScreenerResultDto;
import com.myplatform.backend.newcomer.ListResultAlertService;
import com.myplatform.backend.repository.RecommendationSnapshotRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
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
    @DisplayName("07:30 브리핑: 오늘 실적을 내겠다고 예고한 목록 회사를 날짜 바로 아래에 — 못 읽어도 브리핑은 나간다")
    void briefingTellsWhoAnnouncesToday() {
        ListResultAlertService expected = mock(ListResultAlertService.class);
        when(expected.expectedResults()).thenReturn("📅 오늘 실적 발표 예정: 삼성전기\n\n").thenThrow(new IllegalStateException("db"));
        MorningBriefingService service = new MorningBriefingService(mock(InvestorTradeService.class), mock(WatchlistService.class),
                mock(MarketTimingService.class), mock(QuantScreenerService.class), telegram, mock(RecommendationSnapshotRepository.class), mock(StockCatalystService.class));
        ReflectionTestUtils.setField(service, "listResults", expected);

        service.sendMorningBriefing();
        assertThat(sentMessage()).contains(")</b>\n\n📅 오늘 실적 발표 예정: 삼성전기\n\n📊 <b>시장 상태</b>");

        clearInvocations(telegram);
        service.sendMorningBriefing();
        assertThat(sentMessage()).contains(")</b>\n\n📊 <b>시장 상태</b>").doesNotContain("실적 발표 예정");
    }

    @Test
    @DisplayName("재현(2026-12-30): 1/4 은 10시에 여는데 07:30 브리핑이 말하지 않았다 — 날짜 바로 아래에 적는다")
    void briefingTellsTheLateOpening() {
        MorningBriefingService service = new MorningBriefingService(mock(InvestorTradeService.class), mock(WatchlistService.class),
                mock(MarketTimingService.class), mock(QuantScreenerService.class), telegram, mock(RecommendationSnapshotRepository.class), mock(StockCatalystService.class)) {
            @Override
            java.time.LocalDateTime now() {
                return LocalDate.of(2027, 1, 4).atTime(7, 30);
            }
        };
        service.marketCalendar = new MarketCalendarService();

        service.sendMorningBriefing();

        assertThat(sentMessage()).startsWith("<b>🌅 모닝 브리핑 (2027-01-04)</b>\n\n⏰ 오늘은 장이 10:00에 엽니다 (평소 09:00)\n\n📊 <b>시장 상태</b>");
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

    /** 월요일 08:00 실적 알림 — '지난번 뒤'의 시작일을 받는다. */
    private EarningSurpriseService earningService(EarningSurpriseDto... found) {
        EarningSurpriseService service = mock(EarningSurpriseService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(service, "telegramService", telegram);
        ReflectionTestUtils.setField(service, "riskManagementService", risk);
        ReflectionTestUtils.setField(service, "tradedValueService", traded);
        when(risk.recentRiskNote(anyString(), anyString())).thenReturn(null);
        doReturn(List.of(found)).when(service).detectEarningSurprises();
        return service;
    }

    private String earningsMessage() {
        ArgumentCaptor<String> sent = ArgumentCaptor.forClass(String.class);
        verify(telegram, atLeastOnce()).deliverBriefing(sent.capture());
        return sent.getValue();
    }

    private static EarningSurpriseDto.EarningSurpriseDtoBuilder earning(String code, String name, String before, String now, String yearAgo) {
        return EarningSurpriseDto.builder().stockCode(code).stockName(name).surpriseType(EarningSurpriseDto.SurpriseType.POSITIVE)
                .previousOperatingProfit(new BigDecimal(before)).latestOperatingProfit(new BigDecimal(now))
                .yearAgoOperatingProfit(yearAgo == null ? null : new BigDecimal(yearAgo)).operatingProfitChangeRate(new BigDecimal("50"))
                .latestReportDate(LocalDate.of(2026, 9, 30)).previousReportDate(LocalDate.of(2026, 6, 30))
                .latestCollectedOn(LocalDate.of(2026, 12, 24));
    }

    @Test
    @DisplayName("재현: 월요일 실적 알림은 어느 분기인지, 작년 같은 분기는 얼마였는지, 위험 공시가 있는지 말한다")
    void earningSurpriseNamesTheQuarter() {
        EarningSurpriseService service = earningService(
                earning("032580", "피델릭스", "100", "145", "120").latestRevenue(new BigDecimal("1200")).revenueChangeRate(new BigDecimal("12.0")).build(),
                earning("003610", "F&F방림", "-9.31", "16.4", null).surpriseType(EarningSurpriseDto.SurpriseType.TURNAROUND).build());
        when(traded.tradingNote("032580")).thenReturn(THIN);
        when(risk.recentRiskNote("032580", "피델릭스")).thenReturn(NOTE);

        service.sendEarningSurpriseAlert(LocalDate.of(2026, 12, 21));

        String m = earningsMessage();
        assertThat(m).startsWith("<b>\uD83C\uDFAF 새 분기 실적 — 이익이 크게 는 종목 2곳</b>\n12/21 뒤에 들어온 실적만 · 이익이 많이 는 순\n");
        assertThat(m).contains("<b>1. 피델릭스</b> (032580)\n⚠️ " + THIN + "\n⚠️ " + NOTE
                + "\n   영업이익 145억 — 직전 분기 100억, 작년 같은 분기 120억\n   매출 1,200억 (직전 분기보다 +12.0%)\n   2026.09 분기\n");
        assertThat(m).contains("<b>2. F&amp;F방림</b> (003610) 흑자 전환\n   영업이익 16.4억 — 직전 분기 -9.31억\n   2026.09 분기\n");
    }

    @Test
    @DisplayName("재현: 큰 회사의 금액은 화면처럼 '83.3조' — '833,338억'은 폰에서 읽을 수 없다")
    void bigCompaniesInTrillions() {
        earningService(earning("000660", "SK하이닉스", "605426.08", "833338.18", "113833.90")
                .latestRevenue(new BigDecimal("1046154.83")).revenueChangeRate(new BigDecimal("31.9")).build())
                .sendEarningSurpriseAlert(LocalDate.of(2026, 12, 21));

        assertThat(earningsMessage()).contains("영업이익 83.3조 — 직전 분기 60.5조, 작년 같은 분기 11.4조\n   매출 105조 (직전 분기보다 +31.9%)");
    }

    /** 재현(운영): 11/30 부터 12/28 까지 다섯 번의 월요일에 같은 10종목이 같은 순서로 나갔다 — 다음 분기 보고서가 나오는 4월까지 그럴 참이었다. */
    @Test
    @DisplayName("재현: 지난 월요일 뒤에 들어온 실적만 — 없으면 보내지 않는다")
    void earningSurpriseSendsOnlyNewResults() {
        EarningSurpriseDto old = earning("192650", "드림텍", "1.05", "135.16", "105.55").latestCollectedOn(LocalDate.of(2026, 11, 17)).build();
        EarningSurpriseDto unknown = earning("006840", "AK홀딩스", "1", "619", "300").latestCollectedOn(null).build();
        LocalDate since = LocalDate.of(2026, 12, 21);

        earningService(old, unknown).sendEarningSurpriseAlert(since);
        verify(telegram, org.mockito.Mockito.never()).deliverBriefing(anyString());

        earningService(old, unknown, earning("018500", "동원금속", "144", "352", "85").latestCollectedOn(since).build()).sendEarningSurpriseAlert(since);
        assertThat(earningsMessage()).contains("동원금속").doesNotContain("드림텍").doesNotContain("AK홀딩스");
    }

    /**
     * 우리가 다시 읽기만 해도 그 분기 행의 저장 시각은 새로 찍힌다 — 12/28 밤 순이익 줄을 못 읽었던 보고서 190건을 다시 읽고, 글자가 든 종목코드의
     * 새 상장사도 그날 처음 받는다. 실적은 11월에 나온 것이다.
     */
    @Test
    @DisplayName("재현: 다시 읽었거나 처음 받은 옛 실적은 '새 실적'이 아니다 — 그 분기 보고서가 언제 접수됐는지로 가른다")
    void earningSurpriseIgnoresResultsFiledLongAgo() {
        LocalDate since = LocalDate.of(2026, 12, 28);
        EarningSurpriseService service = earningService(
                earning("084010", "대한제강", "10", "90", "50").latestCollectedOn(since).build(),       // 11/14 에 낸 3분기보고서
                earning("027580", "상보", "10", "80", "50").latestCollectedOn(since).build(),           // 12/22 에 정정해 다시 냈다
                earning("950110", "SBI핀테크", "10", "70", "50").latestCollectedOn(since).build(),      // 접수일을 모른다
                earning("003610", "방림", "10", "60", "50").latestCollectedOn(since).build());          // 9월 결산 — 12/18 에 낸 사업보고서
        var reports = mock(DartControllingFinancialRepository.class);
        when(reports.findByStockCode("084010")).thenReturn(List.of(
                filing(2026, "11014", LocalDate.of(2026, 11, 14)), filing(2026, "11012", LocalDate.of(2026, 8, 14))));
        when(reports.findByStockCode("027580")).thenReturn(List.of(
                filing(2026, "11014", LocalDate.of(2026, 12, 22)), filing(2026, "11012", LocalDate.of(2026, 8, 14))));
        when(reports.findByStockCode("003610")).thenReturn(List.of(
                filing(2026, "11011", LocalDate.of(2026, 12, 18)), filing(2026, "11014", LocalDate.of(2026, 8, 14))));
        var companies = mock(DartCompanyRepository.class);
        when(companies.findById(anyString())).thenReturn(Optional.of(DartCompany.builder().fiscalMonth("12").build()));
        when(companies.findById("003610")).thenReturn(Optional.of(DartCompany.builder().fiscalMonth("09").build()));
        ReflectionTestUtils.setField(service, "dartReportRepository", reports);
        ReflectionTestUtils.setField(service, "dartCompanyRepository", companies);

        service.sendEarningSurpriseAlert(since);

        assertThat(earningsMessage()).contains("종목 3곳").contains("상보").contains("SBI핀테크").contains("방림").doesNotContain("대한제강");
    }

    private static DartControllingFinancial filing(int bsnsYear, String reprtCode, LocalDate filedOn) {
        return DartControllingFinancial.builder().bsnsYear(bsnsYear).reprtCode(reprtCode).filedOn(filedOn).build();
    }

    @Test
    @DisplayName("재현: 직전 분기 이익이 0 에 가까운 회사(+12,772%)가 맨 위에 서지 않는다 — 늘어난 금액 순, 거래정지 종목은 뺀다")
    void earningSurpriseOrdersByTheIncrease() {
        EarningSurpriseService service = earningService(
                earning("192650", "드림텍", "1.05", "135.16", "105.55").operatingProfitChangeRate(new BigDecimal("12772")).build(),
                earning("000660", "SK하이닉스", "605426", "833338", "113834").operatingProfitChangeRate(new BigDecimal("37")).build(),
                earning("011200", "HMM", "3541", "13946", "2968").build());
        StockStatusService status = mock(StockStatusService.class);
        when(status.isActive(anyString())).thenReturn(true);
        when(status.isActive("011200")).thenReturn(false);
        ReflectionTestUtils.setField(service, "stockStatusService", status);

        service.sendEarningSurpriseAlert(LocalDate.of(2026, 12, 21));

        assertThat(earningsMessage()).contains("종목 2곳").contains("1. SK하이닉스").contains("2. 드림텍").doesNotContain("HMM");
    }

    /** 분기 실적은 기한이 있는 주에 몰려 들어온다 — 그 월요일 한 통을 못 보내면 그 분기가 통째로 빠진다. */
    @Test
    @DisplayName("재현: 텔레그램에 닿지 않은 주의 실적은 다음 월요일이 이어받는다")
    void undeliveredWeekIsCarriedOver() {
        java.util.Map<String, LocalDate> stored = new java.util.HashMap<>();
        RedisCacheService redis = mock(RedisCacheService.class);
        when(redis.get(anyString(), anyString(), eq(LocalDate.class))).thenAnswer(i -> stored.get(i.getArgument(0) + ":" + i.getArgument(1)));
        org.mockito.Mockito.doAnswer(i -> stored.put(i.getArgument(0) + ":" + i.getArgument(1), i.getArgument(2)))
                .when(redis).put(anyString(), anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        EarningSurpriseDto friday = earning("018500", "동원금속", "144", "352", "85").latestCollectedOn(LocalDate.of(2027, 5, 14)).build();

        monday(redis, LocalDate.of(2027, 5, 10), LocalDate.of(2027, 5, 3));               // 새 실적이 없던 월요일
        monday(redis, LocalDate.of(2027, 5, 17), LocalDate.of(2027, 5, 10), friday);      // 보냈지만 닿지 않았다
        when(telegram.deliverBriefing(anyString())).thenReturn(true);
        monday(redis, LocalDate.of(2027, 5, 24), LocalDate.of(2027, 5, 17), friday);
        assertThat(earningsMessage()).contains("5/10 뒤에 들어온 실적만").contains("동원금속");
        monday(redis, LocalDate.of(2027, 5, 31), LocalDate.of(2027, 5, 24), friday);      // 이미 알렸다

        verify(telegram, org.mockito.Mockito.times(2)).deliverBriefing(anyString());
    }

    private void monday(RedisCacheService redis, LocalDate today, LocalDate previous, EarningSurpriseDto... results) {
        EarningSurpriseService service = earningService(results);
        ReflectionTestUtils.setField(service, "redisCacheService", redis);
        ReflectionTestUtils.setField(service, "clock", java.time.Clock.fixed(
                today.atTime(8, 0).atZone(java.time.ZoneId.of("Asia/Seoul")).toInstant(), java.time.ZoneId.of("Asia/Seoul")));
        service.sendEarningSurpriseAlert(previous);
    }

    @Test
    @DisplayName("지난 월요일이 휴장이라 알림이 없었으면 그 전 월요일부터 잇는다")
    void earningAlertWindowSkipsClosedMondays() {
        MarketCalendarService calendar = new MarketCalendarService();
        assertThat(EarningSurpriseService.previousAlertDay(LocalDate.of(2027, 1, 4), calendar)).isEqualTo(LocalDate.of(2026, 12, 28));
        assertThat(calendar.isMarketClosed(LocalDate.of(2026, 10, 5))).isTrue();
        assertThat(EarningSurpriseService.previousAlertDay(LocalDate.of(2026, 10, 12), calendar)).isEqualTo(LocalDate.of(2026, 9, 28));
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
