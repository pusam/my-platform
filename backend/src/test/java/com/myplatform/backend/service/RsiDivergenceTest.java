package com.myplatform.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.myplatform.backend.service.TechnicalIndicatorService.DivergenceResult;
import com.myplatform.backend.service.TechnicalIndicatorService.DivergenceType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 종목 상세 '트레이딩 지표' 탭의 RSI 다이버전스(2026-12-28).
 *
 * <p>재현: 날마다의 RSI 를 그날까지의 종가 19개로만 계산했다. 같은 화면 위쪽 RSI(전체 종가)와 155종목에서 보통 3.8점, 최대 18.4점 달랐고
 * 판정도 6종목이 뒤집혔다. 신호가 없으면 현재 RSI 를 비워 보냈고, 일봉을 못 받아도 '다이버전스 없음'이라 답했다.
 */
class RsiDivergenceTest {

    private static final ObjectMapper M = new ObjectMapper();
    private static final String CODE = "105630";
    private static final LocalDate TODAY = LocalDate.now(ZoneId.of("Asia/Seoul"));

    private final KoreaInvestmentService kis = mock(KoreaInvestmentService.class);
    private final TechnicalIndicatorService service = new TechnicalIndicatorService(kis);

    /** 오래된 → 최신 등락을 최신 → 오래된 종가로 바꾼다. */
    private static List<BigDecimal> closes(double start, double... moves) {
        List<BigDecimal> out = new ArrayList<>();
        double p = start;
        out.add(BigDecimal.valueOf(p));
        for (double m : moves) { p += m; out.add(BigDecimal.valueOf(p)); }
        Collections.reverse(out);
        return out;
    }

    private static double[] moves(double[]... parts) {
        return java.util.Arrays.stream(parts).flatMapToDouble(java.util.Arrays::stream).toArray();
    }

    private static double[] repeat(int times, double... pattern) {
        double[] out = new double[times * pattern.length];
        for (int i = 0; i < out.length; i++) out[i] = pattern[i % pattern.length];
        return out;
    }

    /** 60일 횡보 → 닷새 급등(고점) → 닷새 조정 → 천천히 올라 고점을 조금 넘는다. */
    private static List<BigDecimal> higherPriceLowerRsi() {
        return closes(10_000, moves(repeat(30, 60, -60), repeat(5, 300), repeat(5, -200), repeat(8, 170, -50), repeat(1, 170)));
    }

    /** KIS 일봉 응답 — 최신이 앞. 맨 앞 봉의 날짜가 {@code first}. */
    private static ObjectNode daily(LocalDate first, List<BigDecimal> closes, long firstVolume) {
        ArrayNode rows = M.createArrayNode();
        for (int i = 0; i < closes.size(); i++) {
            rows.add(M.createObjectNode().put("stck_bsop_date", first.minusDays(i).format(DateTimeFormatter.BASIC_ISO_DATE))
                    .put("stck_clpr", closes.get(i).toPlainString()).put("acml_vol", String.valueOf(i == 0 ? firstVolume : 1000)));
        }
        ObjectNode resp = M.createObjectNode().put("rt_cd", "0");
        resp.set("output2", rows);
        return resp;
    }

    @Test
    @DisplayName("재현: 날마다의 RSI 는 가진 종가 전부로 이어서 계산한다 — 최근 19개로 자르지 않는다")
    void rsiUsesTheWholeHistory() {
        List<BigDecimal> prices = higherPriceLowerRsi();

        List<BigDecimal> series = TechnicalIndicatorService.rsiSeries(prices, 14);

        assertThat(series).hasSameSizeAs(prices);
        for (int i : new int[]{0, 5, 12, 40}) {
            assertThat(series.get(i)).as("%d봉 전", i)
                    .isEqualByComparingTo(service.calculateRSI(prices.subList(i, prices.size()), 14));
        }
        assertThat(series.get(prices.size() - 1)).isNull();   // 그 앞 종가가 14개가 안 되면 모른다
        assertThat(service.detectRsiDivergence(prices, 40).getCurrentRsi())
                .isEqualByComparingTo(service.calculateRSI(prices, 14));
    }

    @Test
    @DisplayName("주가는 앞 고점보다 높은데 RSI 는 낮다 — 사실만 말하고 하락을 예고하지 않는다")
    void bearishIsStatedAsAFact() {
        DivergenceResult r = service.detectRsiDivergence(higherPriceLowerRsi(), 40);

        assertThat(r.getType()).isEqualTo(DivergenceType.BEARISH_REGULAR);
        assertThat(r.getInterpretation()).startsWith("주가는 22거래일 전 고점(11,500원)보다 높은데 RSI 는 ").endsWith("로 낮아졌습니다.");
        assertThat(r.getInterpretation()).doesNotContain("주의", "기대", "감지", "but", "반전", "매도", "매수");
    }

    @Test
    @DisplayName("재현: 다이버전스가 없어도 현재 RSI 는 알려 준다")
    void currentRsiWithoutDivergence() {
        DivergenceResult r = service.detectRsiDivergence(closes(10_000, repeat(40, 60, -60)), 40);

        assertThat(r.getType()).isEqualTo(DivergenceType.NONE);
        assertThat(r.getCurrentRsi()).isNotNull();
        assertThat(r.getInterpretation()).isEqualTo("최근 40거래일 안에서는 다이버전스가 없습니다.");
    }

    @Test
    @DisplayName("재현: 일봉을 못 받았으면 '없음'이 아니라 모른다")
    void failureIsNotNone() {
        when(kis.isConfigured()).thenReturn(true);
        when(kis.getStockDailyChart(eq(CODE), anyInt())).thenReturn(null);

        DivergenceResult r = service.detectRsiDivergenceByStockCode(CODE, 40);

        assertThat(r.getType()).isNull();
        assertThat(r.isValid()).isFalse();
        assertThat(r.getInterpretation()).contains("받지 못했습니다");
    }

    @Test
    @DisplayName("상장한 지 얼마 안 돼 종가가 모자라면 모른다고 말한다")
    void tooFewBars() {
        when(kis.isConfigured()).thenReturn(true);
        ObjectNode short20 = daily(TODAY, closes(10_000, repeat(10, 60, -60)), 1000);
        when(kis.getStockDailyChart(eq(CODE), anyInt())).thenReturn(short20);

        DivergenceResult r = service.detectRsiDivergenceByStockCode(CODE, 40);

        assertThat(r.getType()).isNull();
        assertThat(r.getInterpretation()).contains("21거래일");
    }

    @Test
    @DisplayName("장이 열리기 전의 오늘 자리 봉(거래량 0)은 빼고 계산한다")
    void preOpenBarIsNotABar() {
        when(kis.isConfigured()).thenReturn(true);
        List<BigDecimal> settled = higherPriceLowerRsi();
        List<BigDecimal> withPlaceholder = new ArrayList<>(settled);
        withPlaceholder.add(0, settled.get(0));
        ObjectNode response = daily(TODAY, withPlaceholder, 0);
        when(kis.getStockDailyChart(eq(CODE), anyInt())).thenReturn(response);

        assertThat(service.detectRsiDivergenceByStockCode(CODE, 40).getCurrentRsi())
                .isEqualByComparingTo(service.calculateRSI(settled, 14));
    }
}
