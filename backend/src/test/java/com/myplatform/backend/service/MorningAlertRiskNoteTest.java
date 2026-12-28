package com.myplatform.backend.service;

import com.myplatform.backend.dto.RiskAnalysisDto.DartDisclosure;
import com.myplatform.backend.entity.StockFinancialData;
import com.myplatform.backend.repository.StockFinancialDataRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 08:30 종목 알림은 최근 위험 공시를 같이 말한다(2026-12-24).
 *
 * <p>재현(12/24 운영): '마법의 공식 유망주!' 1위로 나간 피델릭스(032580)는 회계처리 위반으로 거래가 정지됐다가 12/9 에야 풀린 종목이다.
 * 상장적격성 심사·거래정지 공시가 석 달 안에 여섯 건 있었고 서버도 08:00 에 '위험 공시 발견'이라고 적어 뒀는데, 알림엔 PER·ROE 만 있었다.
 */
class MorningAlertRiskNoteTest {

    private static DartDisclosure filing(String date, String title, boolean dangerous) {
        return DartDisclosure.builder().corpName("피델릭스").reportNm(title).rceptDt(date).isDangerous(dangerous).build();
    }

    /** 피델릭스 공시(접수일·제목 그대로) — DART 제목은 괄호 앞에 빈칸이 길게 들어온다. */
    private static List<DartDisclosure> fidelix() {
        return List.of(
                filing("20261214", "주주명부폐쇄기간또는기준일설정", false),
                filing("20261209", "기타시장안내              (상장적격성 실질심사 대상 제외 결정)", true),
                filing("20261209", "주권매매거래정지해제              (상장적격성 실질심사 대상 제외 결정)", true),
                filing("20261118", "기타시장안내              (상장적격성 실질심사 대상결정 기한 안내)", true));
    }

    @Test
    @DisplayName("재현: 위험 공시가 있으면 건수와 가장 최근 것의 날짜·제목을 말한다")
    void namesTheLatestRiskyFiling() {
        assertThat(RiskManagementService.riskNote(fidelix()))
                .isEqualTo("최근 3개월 위험 공시 3건 — 12/09 기타시장안내 (상장적격성 실질심사 대상 제외 결정)");
    }

    @Test
    @DisplayName("위험 공시가 없으면 아무 말도 붙이지 않고, 조회하지 못했으면 '모른다'고 한다")
    void silentWhenCleanAndHonestWhenUnknown() {
        assertThat(RiskManagementService.riskNote(List.of(filing("20261214", "분기보고서 (2026.09)", false)))).isNull();
        assertThat(RiskManagementService.riskNote(List.of())).isNull();
        assertThat(RiskManagementService.riskNote(null)).isEqualTo(RiskManagementService.RISK_UNKNOWN_NOTE);
    }

    @Test
    @DisplayName("날짜를 모르는 공시가 섞여도 터지지 않는다")
    void missingDate() {
        assertThat(RiskManagementService.riskNote(List.of(filing(null, "유상증자결정", true))))
                .isEqualTo("최근 3개월 위험 공시 1건 — 유상증자결정");
    }

    @Test
    @DisplayName("재현: 마법의 공식 알림에 그 종목의 위험 공시 줄이 실린다 — 목록과 순위는 그대로")
    void magicFormulaAlertCarriesTheNote() {
        StockFinancialDataRepository repo = mock(StockFinancialDataRepository.class);
        when(repo.findForMagicFormula(any())).thenReturn(List.of(StockFinancialData.builder()
                .stockCode("032580").stockName("피델릭스").reportDate(LocalDate.of(2026, 12, 23))
                .per(new BigDecimal("3.40")).roe(new BigDecimal("28.1")).operatingMargin(new BigDecimal("17.2"))
                .marketCap(new BigDecimal("900")).build()));
        StockStatusService status = mock(StockStatusService.class);
        when(status.isActive(anyString())).thenReturn(true);
        TelegramNotificationService telegram = mock(TelegramNotificationService.class);
        RiskManagementService risk = mock(RiskManagementService.class);
        when(risk.recentRiskNote("032580", "피델릭스")).thenReturn("최근 3개월 위험 공시 3건 — 12/09 기타시장안내");
        QuantScreenerService service = new QuantScreenerService(repo, telegram, mock(KoreaInvestmentService.class),
                mock(StockPriceService.class), status, mock(EarningSurpriseService.class));
        ReflectionTestUtils.setField(service, "riskManagementService", risk);
        ValueTradedValueService traded = mock(ValueTradedValueService.class);
        when(traded.tradingNote("032580")).thenReturn("거래 적음 — 하루 평균 2.03억 원(최근 20거래일)");
        ReflectionTestUtils.setField(service, "tradedValueService", traded);

        assertThat(service.sendMagicFormulaAlerts(5)).isEqualTo(1);

        ArgumentCaptor<List<TelegramNotificationService.StockLine>> lines = ArgumentCaptor.captor();
        verify(telegram).sendStockList(anyString(), lines.capture());
        assertThat(lines.getValue()).singleElement().satisfies(l -> {
            assertThat(l.stockName()).isEqualTo("피델릭스");
            assertThat(l.riskNote()).isEqualTo("최근 3개월 위험 공시 3건 — 12/09 기타시장안내");
            assertThat(l.tradingNote()).isEqualTo("거래 적음 — 하루 평균 2.03억 원(최근 20거래일)");
            assertThat(l.detail()).isEqualTo("PER 3.4배 · ROE 28.1% · 영업이익률 17.2%");
        });
    }

    /** 재현(12/23·24): 08:30 에 마법의 공식 5통 + 턴어라운드 2통이 1초 안에 따로 갔다. */
    @Test
    @DisplayName("재현: 마법의 공식 상위 종목은 한 통으로 — 종목마다 한 통씩 보내지 않는다. 없으면 보내지 않는다")
    void oneMessageForTheWholeList() {
        StockFinancialDataRepository repo = mock(StockFinancialDataRepository.class);
        List<StockFinancialData> rows = new java.util.ArrayList<>();
        for (int i = 0; i < 3; i++) {
            rows.add(StockFinancialData.builder().stockCode("00000" + i).stockName("종목" + i).reportDate(LocalDate.of(2026, 12, 23))
                    .per(new BigDecimal(3 + i)).roe(new BigDecimal(28 - i)).operatingMargin(new BigDecimal(17 - i))
                    .marketCap(new BigDecimal("900")).build());
        }
        when(repo.findForMagicFormula(any())).thenReturn(rows);
        StockStatusService status = mock(StockStatusService.class);
        when(status.isActive(anyString())).thenReturn(true);
        TelegramNotificationService telegram = mock(TelegramNotificationService.class);
        QuantScreenerService service = new QuantScreenerService(repo, telegram, mock(KoreaInvestmentService.class),
                mock(StockPriceService.class), status, mock(EarningSurpriseService.class));

        assertThat(service.sendMagicFormulaAlerts(5)).isEqualTo(3);
        ArgumentCaptor<List<TelegramNotificationService.StockLine>> lines = ArgumentCaptor.captor();
        verify(telegram).sendStockList(anyString(), lines.capture());
        assertThat(lines.getValue()).extracting(TelegramNotificationService.StockLine::stockName)
                .containsExactly("종목0", "종목1", "종목2");

        when(repo.findForMagicFormula(any())).thenReturn(List.of());
        assertThat(service.sendMagicFormulaAlerts(5)).isZero();
        verify(telegram).sendStockList(anyString(), any());   // 늘지 않는다 — 빈 목록을 보내지 않는다
    }

    /**
     * 재현(12/24): 08:30 알림의 가격은 직전 거래일 15:38 에 저장한 재무 행의 값인데 '현재가'라고 적었다 — 08:00 부터 넥스트레이드가
     * 열려 있어 그 시각의 현재가와 다르다.
     */
    @Test
    @DisplayName("재현: 가격은 '직전 거래일 시세'라고 적는다 — 아침 8시 반의 현재가가 아니다")
    void priceIsLabelledAsThePreviousSession() {
        TelegramNotificationService telegram = org.mockito.Mockito.spy(new TelegramNotificationService());
        org.mockito.Mockito.doReturn(true).when(telegram).isEnabled();
        org.mockito.Mockito.doNothing().when(telegram).sendSignal(anyString());

        telegram.sendStockList("✨ 마법의 공식 상위 2종목", List.of(
                new TelegramNotificationService.StockLine("피델릭스", "032580", new BigDecimal("1234"),
                        "PER 3.4배 · ROE 28.1% · 영업이익률 17.2%", "최근 3개월 위험 공시 3건 — 12/09 기타시장안내",
                        "거래 적음 — 하루 평균 2.03억 원(최근 20거래일)"),
                new TelegramNotificationService.StockLine("F&F", "383220", null, "적자 → 흑자 전환", null, null)));

        ArgumentCaptor<String> sent = ArgumentCaptor.forClass(String.class);
        verify(telegram).sendSignal(sent.capture());
        assertThat(sent.getValue()).contains("직전 거래일 시세").doesNotContain("현재가");
        assertThat(sent.getValue()).contains("1. <b>피델릭스</b> (032580) 1,234원\n   PER 3.4배 · ROE 28.1% · 영업이익률 17.2%\n"
                + "   ⚠️ 거래 적음 — 하루 평균 2.03억 원(최근 20거래일)\n   ⚠️ 최근 3개월 위험 공시 3건 — 12/09 기타시장안내\n");
        assertThat(sent.getValue()).as("모르는 가격은 '-', 말할 것이 없으면 줄도 없다. 종목명의 & 는 막는다")
                .contains("2. <b>F&amp;F</b> (383220) -\n   적자 → 흑자 전환\n\n");
    }

    @Test
    @DisplayName("알림 글자 — 줄이 있으면 가격 아래 한 줄, 없으면 종전 모양 그대로(빈 줄). 공시 제목의 꺾쇠는 태그가 되지 않는다")
    void lineInTheMessage() {
        assertThat(TelegramNotificationService.riskLine(null)).isEmpty();
        assertThat(TelegramNotificationService.riskLine("공시 <정정>")).isEqualTo("⚠️ 공시 &lt;정정&gt;\n");
    }
}
