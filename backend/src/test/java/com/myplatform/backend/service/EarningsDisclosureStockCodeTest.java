package com.myplatform.backend.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 실적공시 → 종목 연결. 손으로 적은 회사코드 표 25개 중 13개가 틀렸다(11/5 운영 DART 코드 대조): 삼성SDI 칸의 값이 삼성에스디에스 코드라
 * 삼성SDS 공시 11건이 삼성SDI 로, 삼성전기 칸의 값이 HMM 코드라 HMM 공시 4건이 삼성전기로 붙었고, 저장 행 18,878건 중 18,665건은 종목이 비어
 * 있었다. DART 공시 목록 응답에 종목코드가 이미 온다.
 */
class EarningsDisclosureStockCodeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static JsonNode item(String json) throws Exception {
        return MAPPER.readTree(json);
    }

    @Test
    @DisplayName("재현: 삼성에스디에스 공시가 삼성SDI 로 붙었다 — 응답의 종목코드를 그대로 쓴다")
    void usesStockCodeFromResponse() throws Exception {
        assertThat(EarningsDisclosureService.stockCodeOf(
                item("{\"corp_code\":\"00126186\",\"corp_name\":\"삼성에스디에스\",\"stock_code\":\"018260\"}")))
                .isEqualTo("018260");
        assertThat(EarningsDisclosureService.stockCodeOf(
                item("{\"corp_code\":\"00164645\",\"corp_name\":\"HMM\",\"stock_code\":\"011200\"}")))
                .isEqualTo("011200");
    }

    @Test
    @DisplayName("비상장은 종목코드가 비어 온다 — 지어내지 않는다")
    void blankStockCodeIsNull() throws Exception {
        assertThat(EarningsDisclosureService.stockCodeOf(item("{\"corp_code\":\"00999999\",\"stock_code\":\" \"}"))).isNull();
        assertThat(EarningsDisclosureService.stockCodeOf(item("{\"corp_code\":\"00999999\"}"))).isNull();
    }

    @Test
    @DisplayName("실적 공시 판정 — '발행실적'·'공모실적'(공모 결과 보고)은 실적이 아니다. 제목은 운영 수집 행의 실제 이름")
    void earningsTitles() {
        for (String title : new String[]{"연결재무제표기준영업(잠정)실적(공정공시)              ", "[기재정정]영업(잠정)실적(공정공시)",
                "매출액또는손익구조30%(대규모법인은15%)이상변동", "결산실적공시예고(안내공시)", "영업실적등에대한전망(공정공시)",
                "분기보고서 (2026.09)", "반기보고서 (2026.06)", "[첨부정정]사업보고서 (2025.12)"}) {
            assertThat(EarningsDisclosureService.isEarningsRelated(title)).as(title).isTrue();
        }
        for (String title : new String[]{"증권발행실적보고서", "[기재정정]증권발행실적보고서(합병등)", "소액공모실적보고서",
                "임원ㆍ주요주주특정증권등소유상황보고서", "감사보고서제출", null}) {
            assertThat(EarningsDisclosureService.isEarningsRelated(title)).as(String.valueOf(title)).isFalse();
        }
    }

    @Test
    @DisplayName("알림의 공시 종류 — 모르는 이름은 '실적 관련'으로만")
    void typeLabels() {
        assertThat(EarningsDisclosureService.typeLabel("연결재무제표기준영업(잠정)실적(공정공시)")).isEqualTo("잠정실적");
        assertThat(EarningsDisclosureService.typeLabel("[기재정정]매출액또는손익구조30%(대규모법인은15%)이상변경")).isEqualTo("손익구조 변동");
        assertThat(EarningsDisclosureService.typeLabel("결산실적공시예고(안내공시)")).isEqualTo("실적 발표 예고");
        assertThat(EarningsDisclosureService.typeLabel("연결재무제표기준영업실적등에대한전망(공정공시)")).isEqualTo("실적 전망");
        assertThat(EarningsDisclosureService.typeLabel("분기보고서 (2026.09)")).isEqualTo("분기보고서");
        assertThat(EarningsDisclosureService.typeLabel("반기보고서 (2026.06)")).isEqualTo("반기보고서");
        assertThat(EarningsDisclosureService.typeLabel("사업보고서 (2025.12)")).isEqualTo("사업보고서");
        assertThat(EarningsDisclosureService.typeLabel("사업보고서제출기한연장신고서")).isEqualTo("제출기한 연장 신고");
        assertThat(EarningsDisclosureService.typeLabel("기타경영사항(자율공시) (2026년 연간 경영실적 발표 일정)")).isEqualTo("실적 관련");
    }
}
