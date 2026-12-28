package com.myplatform.backend.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DART 위험 공시 키워드 매칭 ({@link DartService#matchDangerKeyword}).
 *
 * <p>2026-07-28 보강 회귀: 관리종목·상장적격성·감사의견 비적정 계열(의견거절/의견한정/부적정)이
 * 키워드에 없어 무페널티 통과하던 구멍 + 기존 제외 패턴(종속회사 등) 유지 확인.
 */
class DartDangerKeywordTest {

    @Test
    @DisplayName("관리종목 지정 공시 → 위험")
    void managedStockDesignation() {
        assertThat(DartService.matchDangerKeyword("관리종목지정")).isEqualTo("관리종목");
        assertThat(DartService.matchDangerKeyword("주권매매거래정지및관리종목지정예고")).isNotNull();
    }

    @Test
    @DisplayName("상장적격성 실질심사 → 위험")
    void listingEligibilityReview() {
        assertThat(DartService.matchDangerKeyword("상장적격성 실질심사 대상 결정")).isEqualTo("상장적격성");
    }

    @Test
    @DisplayName("감사의견 비적정 계열(거절·한정·부적정) 전부 위험")
    void auditOpinions() {
        assertThat(DartService.matchDangerKeyword("감사의견거절")).isNotNull();
        assertThat(DartService.matchDangerKeyword("[기재정정]감사보고서제출(의견한정)")).isEqualTo("의견한정");
        assertThat(DartService.matchDangerKeyword("감사보고서제출(부적정)")).isEqualTo("부적정");
        assertThat(DartService.matchDangerKeyword("조회공시요구(풍문또는보도)에대한답변(의견거절)")).isEqualTo("의견거절");
    }

    @Test
    @DisplayName("기존 키워드 유지: 유상증자·자본잠식·거래정지")
    void legacyKeywords() {
        assertThat(DartService.matchDangerKeyword("유상증자결정")).isEqualTo("유상증자");
        assertThat(DartService.matchDangerKeyword("자본잠식사유발생")).isEqualTo("자본잠식");
        assertThat(DartService.matchDangerKeyword("주권매매거래정지")).isEqualTo("거래정지");
    }

    @Test
    @DisplayName("종속회사/주식담보제공 공시는 제외 패턴 유지")
    void excludePatterns() {
        assertThat(DartService.matchDangerKeyword("종속회사의유상증자결정")).isNull();
        assertThat(DartService.matchDangerKeyword("최대주주변경을수반하는주식담보제공계약체결")).isNull();
    }

    /** 운영 12/28: 슈피겐코리아가 무상증자 발표 날의 거래정지로 '위험 공시'·저평가 점수 −5 였다. */
    @Test
    @DisplayName("재현: 무상증자로 잠깐 멈춘 것은 위험이 아니다 — 병합·감자·풍문으로 멈춘 것은 그대로 위험")
    void haltForBonusIssueIsNotDangerous() {
        assertThat(DartService.matchDangerKeyword("주권매매거래정지              (무상증자)")).isNull();
        assertThat(DartService.matchDangerKeyword("주요사항보고서(무상증자결정)")).isNull();
        assertThat(DartService.matchDangerKeyword("주권매매거래정지 (주식의 병합, 분할 등 전자등록 변경, 말소)")).isEqualTo("거래정지");
        assertThat(DartService.matchDangerKeyword("주권매매거래정지 (풍문 또는 보도 관련)")).isEqualTo("거래정지");
    }

    /** DART 제목에는 '무상감자'도 '유상증자'도 적히지 않는다 — 제일엠앤에스 12/24 '감자결정', 대동기어 6/10 '유무상증자결정'. */
    @Test
    @DisplayName("재현: 감자와 유무상증자는 위험이다 — 실제 제목은 '감자결정'·'유무상증자결정'이라 한 번도 걸리지 않았다")
    void capitalReductionAndMixedOffering() {
        assertThat(DartService.matchDangerKeyword("[기재정정]주요사항보고서(감자결정)")).isEqualTo("감자결정");
        assertThat(DartService.matchDangerKeyword("주요사항보고서(유무상증자결정)")).isEqualTo("유무상증자");
        assertThat(DartService.matchDangerKeyword("주권매매거래정지 (유무상증자)")).isNotNull();
        assertThat(DartService.matchDangerKeyword("감자결정(자회사의 주요경영사항)")).isNull();
        assertThat(DartService.matchDangerKeyword("유무상증자결정(종속회사의주요경영사항)")).isNull();
    }

    @Test
    @DisplayName("평범한 공시·null 은 위험 아님")
    void benignTitles() {
        assertThat(DartService.matchDangerKeyword("분기보고서 (2026.03)")).isNull();
        assertThat(DartService.matchDangerKeyword(null)).isNull();
    }
}
