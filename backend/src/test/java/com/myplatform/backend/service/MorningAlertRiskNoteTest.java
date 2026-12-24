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
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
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

        assertThat(service.sendMagicFormulaAlerts(5)).isEqualTo(1);

        ArgumentCaptor<String> note = ArgumentCaptor.forClass(String.class);
        verify(telegram).sendMagicFormulaAlert(eq("피델릭스"), eq("032580"), anyInt(), any(), any(), any(), any(), note.capture());
        assertThat(note.getValue()).isEqualTo("최근 3개월 위험 공시 3건 — 12/09 기타시장안내");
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

        telegram.sendMagicFormulaAlert("피델릭스", "032580", 1, new BigDecimal("3.4"), new BigDecimal("28.1"),
                new BigDecimal("17.2"), new BigDecimal("1234"), "최근 3개월 위험 공시 3건 — 12/09 기타시장안내");
        telegram.sendTurnaroundAlert("LG전자", "066570", "LOSS_TO_PROFIT", null, new BigDecimal("98700"), null);

        ArgumentCaptor<String> sent = ArgumentCaptor.forClass(String.class);
        verify(telegram, org.mockito.Mockito.times(2)).sendSignal(sent.capture());
        assertThat(sent.getAllValues()).allSatisfy(m -> assertThat(m).contains("직전 거래일 시세: <b>").doesNotContain("현재가"));
        assertThat(sent.getAllValues().get(0)).contains("1,234원</b>\n⚠️ 최근 3개월 위험 공시 3건 — 12/09 기타시장안내\n\n📈");
        assertThat(sent.getAllValues().get(1)).contains("98,700원</b>\n\n💡");
    }

    @Test
    @DisplayName("알림 글자 — 줄이 있으면 가격 아래 한 줄, 없으면 종전 모양 그대로(빈 줄). 공시 제목의 꺾쇠는 태그가 되지 않는다")
    void lineInTheMessage() {
        assertThat(TelegramNotificationService.riskLine(null)).isEmpty();
        assertThat(TelegramNotificationService.riskLine("공시 <정정>")).isEqualTo("⚠️ 공시 &lt;정정&gt;\n");
    }
}
