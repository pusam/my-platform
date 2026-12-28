package com.myplatform.backend.service;

import com.myplatform.backend.dto.EarningSurpriseDto;
import com.myplatform.backend.service.RecommendationService.StockScore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 실적 꼬리표는 무엇과 견준 % 인지 말한다(2026-12-29). 판정은 직전 분기 대비인데 꼬리표는 '실적급증+264%' 뿐이라, 같은 카드의
 * '7~9월 영업이익 1년 전보다 +24%' 와 나란히 놓이면 어느 쪽이 맞는지 알 수 없었다. 점수는 그대로다.
 */
class RecommendationEarningsTagTest {

    private static EarningSurpriseDto positive(String code, String changeRate) {
        return EarningSurpriseDto.builder().stockCode(code).stockName(code).surpriseType(EarningSurpriseDto.SurpriseType.POSITIVE)
                .operatingProfitChangeRate(new BigDecimal(changeRate)).latestReportDate(LocalDate.now().minusDays(60)).build();
    }

    @Test
    @DisplayName("꼬리표에 '직전 분기'라고 적는다 — 점수(20·16·12·8)는 바뀌지 않는다")
    void tagSaysWhatItIsComparedWith() {
        RecommendationService service = mock(RecommendationService.class, CALLS_REAL_METHODS);
        EarningSurpriseService surprises = mock(EarningSurpriseService.class);
        when(surprises.detectEarningSurprises()).thenReturn(List.of(positive("A", "264.9"), positive("B", "68"), positive("C", "31"), positive("D", "21")));
        ReflectionTestUtils.setField(service, "earningSurpriseService", surprises);
        Map<String, StockScore> scores = new LinkedHashMap<>();

        ReflectionTestUtils.invokeMethod(service, "scoreEarnings", scores);

        assertThat(scores.get("A").tags).containsExactly("실적급증(직전 분기 +264%)");
        assertThat(scores.get("B").tags).containsExactly("실적개선(직전 분기 +68%)");
        assertThat(scores.get("C").tags).containsExactly("실적개선(직전 분기 +31%)");
        assertThat(scores.get("D").tags).containsExactly("실적소폭↑");
        assertThat(scores.values().stream().map(s -> s.earnings)).containsExactly(20, 16, 12, 8);
    }
}
