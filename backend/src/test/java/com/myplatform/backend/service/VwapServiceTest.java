package com.myplatform.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.myplatform.backend.dto.TradingIndicatorDto.VwapResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * '당일 VWAP' 은 하루 전체의 평균 체결가다(2026-12-28).
 *
 * <p>재현: KIS 분봉 조회는 한 번에 1분봉 30건만 준다. 그 30건만 더해 '당일 VWAP' 이라 했으니 실제로는 최근 30분 평균이었고,
 * 오전에 싸게 많이 거래되고 오후에 오른 종목은 현재가와 거의 같은 값이 나왔다. 하루 누적 거래대금·거래량은 같은 응답의
 * {@code output1}(공식 샘플 inquire_time_itemchartprice — acml_tr_pbmn·acml_vol)에 이미 있다.
 */
class VwapServiceTest {

    private static final ObjectMapper M = new ObjectMapper();
    private static final String CODE = "105630";

    /** KIS 주식당일분봉조회 응답 — output1 은 하루 누적, output2 는 최근 30분의 1분봉뿐이다. null 이면 칸을 넣지 않는다. */
    private static ObjectNode response(String price, String dayVolume, String dayTradedValue, String recentPrice) {
        ObjectNode day = M.createObjectNode();
        day.put("hts_kor_isnm", "한세실업");
        if (price != null) day.put("stck_prpr", price);
        if (dayVolume != null) day.put("acml_vol", dayVolume);
        if (dayTradedValue != null) day.put("acml_tr_pbmn", dayTradedValue);
        ArrayNode bars = M.createArrayNode();
        for (int i = 0; i < 30; i++) {
            bars.add(M.createObjectNode().put("stck_cntg_hour", String.format("14%02d00", 59 - i))
                    .put("stck_prpr", recentPrice).put("stck_hgpr", recentPrice).put("stck_lwpr", recentPrice)
                    .put("cntg_vol", "100"));
        }
        ObjectNode resp = M.createObjectNode().put("rt_cd", "0");
        resp.set("output1", day);
        resp.set("output2", bars);
        return resp;
    }

    private static VwapResult vwap(ObjectNode response) {
        KoreaInvestmentService kis = mock(KoreaInvestmentService.class);
        when(kis.isConfigured()).thenReturn(true);
        when(kis.getStockMinuteChart(CODE)).thenReturn(response);
        return new VwapService(kis).calculateVwap(CODE);
    }

    @Test
    @DisplayName("재현: 하루 거래대금 ÷ 하루 거래량이다 — 최근 30분 봉의 평균이 아니다")
    void isTheWholeDaysAverage() {
        // 하루 100만 주를 평균 10,500원에 거래했고, 최근 30분은 11,000원에서 움직였다
        VwapResult r = vwap(response("11000", "1000000", "10500000000", "11000"));

        assertThat(r.getVwap()).isEqualByComparingTo("10500");
        assertThat(r.getCurrentPrice()).isEqualByComparingTo("11000");
        assertThat(r.getDeviation()).isEqualByComparingTo("4.76");
        assertThat(r.getStockName()).isEqualTo("한세실업");
    }

    @Test
    @DisplayName("하루 누적이 오지 않으면 모른다 — 30분 봉으로 메우지 않는다")
    void unknownWithoutDayTotals() {
        VwapResult r = vwap(response("11000", null, null, "11000"));

        assertThat(r.getVwap()).isNull();
        assertThat(r.getInterpretation()).contains("받지 못했습니다");
    }

    @Test
    @DisplayName("거래대금 단위가 다르면(백만원 등) 값을 내지 않는다 — 현재가와 견줘 확인한다")
    void refusesAnotherUnit() {
        assertThat(vwap(response("11000", "1000000", "10500", "11000")).getVwap()).isNull();
        assertThat(vwap(response("11000", "1000000", "10500000000000", "11000")).getVwap()).isNull();
    }

    @Test
    @DisplayName("아직 체결이 없으면 없다고 말한다")
    void saysNoTradesYet() {
        VwapResult r = vwap(response("11000", "0", "0", "11000"));

        assertThat(r.getVwap()).isNull();
        assertThat(r.getInterpretation()).contains("체결이 없습니다");
    }

    @Test
    @DisplayName("설명은 사실만 — 기관 매집·추가 상승 같은 추측과 매수·매도 권유를 하지 않는다")
    void statesTheFactOnly() {
        for (String[] c : new String[][]{{"11000", "10500000000"}, {"10550", "10500000000"},
                {"10500", "10500000000"}, {"10400", "10500000000"}, {"10000", "10500000000"}}) {
            String text = vwap(response(c[0], "1000000", c[1], c[0])).getInterpretation();
            assertThat(text).contains("평균 체결가");
            assertThat(text).doesNotContain("기관", "세력", "추정", "기대", "주의", "우위", "매수", "매도");
        }
        assertThat(vwap(response("11000", "1000000", "10500000000", "11000")).getInterpretation()).contains("4.8%", "높습니다");
        assertThat(vwap(response("10000", "1000000", "10500000000", "10000")).getInterpretation()).contains("4.8%", "낮습니다");
    }

    @Test
    @DisplayName("표본이 적다는 말은 장 초반에만 — 장이 끝난 저녁 값은 하루가 다 찬 값이다")
    void earlyOnlyInTheFirstMinutes() {
        assertThat(VwapService.earlySession(LocalTime.of(8, 0))).isTrue();
        assertThat(VwapService.earlySession(LocalTime.of(9, 9))).isTrue();
        assertThat(VwapService.earlySession(LocalTime.of(9, 10))).isFalse();
        assertThat(VwapService.earlySession(LocalTime.of(16, 0))).isFalse();
        assertThat(VwapService.earlySession(LocalTime.of(7, 59))).isFalse();
    }
}
