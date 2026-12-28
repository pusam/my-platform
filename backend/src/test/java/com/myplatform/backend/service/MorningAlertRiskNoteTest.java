package com.myplatform.backend.service;

import com.myplatform.backend.dto.RiskAnalysisDto.DartDisclosure;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 08:30 종목 알림은 최근 위험 공시를 같이 말한다(2026-12-24).
 *
 * <p>재현(12/24 운영): '마법의 공식 유망주!' 1위로 나간 피델릭스(032580)는 회계처리 위반으로 거래가 정지됐다가 12/9 에야 풀린 종목이다.
 * 상장적격성 심사·거래정지 공시가 석 달 안에 여섯 건 있었고 서버도 08:00 에 '위험 공시 발견'이라고 적어 뒀는데, 알림엔 PER·ROE 만 있었다.
 * 그 줄이 08:30 알림에 실리는지는 {@code NewcomerAlertServiceTest} 가 본다(12/28 부터 새로 든 종목만 보낸다).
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
    @DisplayName("알림 글자 — 줄이 있으면 가격 아래 한 줄, 없으면 종전 모양 그대로(빈 줄). 공시 제목의 꺾쇠는 태그가 되지 않는다")
    void lineInTheMessage() {
        assertThat(TelegramNotificationService.riskLine(null)).isEmpty();
        assertThat(TelegramNotificationService.riskLine("공시 <정정>")).isEqualTo("⚠️ 공시 &lt;정정&gt;\n");
    }
}
