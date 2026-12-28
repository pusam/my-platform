package com.myplatform.backend.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

/** 텔레그램에 적는 금액 — 화면({@code marketDataLabels.tradedEokText})과 같은 글자. */
class EokTextTest {

    private static String of(String eok) {
        return EokText.of(new BigDecimal(eok));
    }

    @Test
    @DisplayName("큰 회사는 '107.4조' — '1,074,000억'으로 적지 않는다. 작은 회사가 '0억'으로 뭉개지지도 않는다")
    void sameWordingAsTheScreen() {
        assertThat(of("1950000.00")).isEqualTo("195조");
        assertThat(of("1074000")).isEqualTo("107조");
        assertThat(of("833338.18")).isEqualTo("83.3조");
        assertThat(of("121700")).isEqualTo("12.2조");
        assertThat(of("10000")).isEqualTo("1.0조");
        assertThat(of("9999.4")).isEqualTo("9,999억");
        assertThat(of("909.4")).isEqualTo("909억");
        assertThat(of("12.34")).isEqualTo("12.3억");
        assertThat(of("4.96")).isEqualTo("4.96억");
        assertThat(of("5.00")).isEqualTo("5억");
        assertThat(of("0.33")).isEqualTo("3,300만원");
        assertThat(of("0")).isEqualTo("0원");
    }

    @Test
    @DisplayName("손실은 '-'를 앞에")
    void negative() {
        assertThat(of("-208.28")).isEqualTo("-208억");
        assertThat(of("-0.8")).isEqualTo("-8,000만원");
    }
}
