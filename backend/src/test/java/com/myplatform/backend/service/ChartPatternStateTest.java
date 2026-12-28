package com.myplatform.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.myplatform.backend.dto.ChartPatternDto;
import com.myplatform.backend.repository.StockPriceRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 차트 패턴은 <b>지금 가격</b>으로 다시 본다(2026-12-28).
 *
 * <p>운영 일봉 450종목(12/24): 더블탑 72건 중 18건은 주가가 이미 두 고점 위인데 '하락 신호'였고(대한전선 두 고점 2,035 → 지금 2,245),
 * 상승 삼각형 19건 중 11건은 아래 선이 깨졌는데 '상승 신호'였다. 더블바텀 68건 중 25건은 넥라인을 이미 넘었는데 '넘으면'이라 했다.
 */
class ChartPatternStateTest {

    private static final LocalDate LAST = LocalDate.of(2026, 12, 24);

    /** 꺾이는 점(봉 번호, 가격)을 직선으로 이은 일봉 — 마지막 점이 지금 가격이다. 고가·저가는 종가 ±spread. */
    private static List<ChartPatternDto> detect(double spread, int[]... turns) throws Exception {
        List<String> rows = new ArrayList<>();
        int last = turns[turns.length - 1][0];
        for (int t = 0; t + 1 < turns.length; t++) {
            int from = turns[t][0], to = turns[t + 1][0];
            for (int i = from; i < to || (to == last && i == last); i++) {
                double p = turns[t][1] + (turns[t + 1][1] - turns[t][1]) * (double) (i - from) / (to - from);
                double s = spread * (i > last - 12 ? 0.4 : 1);   // 최근 봉의 폭은 좁게 — 삼각수렴의 '좁아짐' 조건
                rows.add(0, String.format("{\"stck_bsop_date\":\"%s\",\"stck_oprc\":\"%.2f\",\"stck_hgpr\":\"%.2f\",\"stck_lwpr\":\"%.2f\",\"stck_clpr\":\"%.2f\",\"acml_vol\":\"1000\"}",
                        LAST.minusDays(last - i).format(DateTimeFormatter.BASIC_ISO_DATE), p, p + s, p - s, p));
            }
        }
        KoreaInvestmentService kis = mock(KoreaInvestmentService.class);
        when(kis.getDailyPrices(anyString(), anyInt()))
                .thenReturn(new ObjectMapper().readTree("{\"output2\":[" + String.join(",", rows) + "]}"));
        return new ChartPatternService(kis, mock(StockPriceRepository.class), mock(StockMasterService.class)).detectPatterns("001230");
    }

    private static Optional<ChartPatternDto> of(List<ChartPatternDto> patterns, String type) {
        return patterns.stream().filter(p -> type.equals(p.getType())).findFirst();
    }

    @Test
    @DisplayName("재현: 두 고점을 이미 넘어선 종목은 더블탑(하락 신호)이 아니다")
    void doubleTopBrokenUpward() throws Exception {
        assertThat(of(detect(5, new int[][]{{0, 1000}, {20, 2000}, {32, 1700}, {45, 2010}, {52, 1900}, {62, 2245}}), "DOUBLE_TOP")).isEmpty();
    }

    @Test
    @DisplayName("더블탑 — 넥라인 가격을 말하고, 이미 내려왔으면 그렇게 말한다")
    void doubleTopSaysWhereTheNecklineIs() throws Exception {
        int[][] shape = {{0, 1000}, {20, 2000}, {32, 1700}, {45, 2010}, {60, 1800}};
        ChartPatternDto waiting = of(detect(5, shape), "DOUBLE_TOP").orElseThrow();
        assertThat(waiting.getSignal()).isEqualTo("BEARISH");
        assertThat(waiting.getDescription()).contains("1,695원 아래로 내려가면");

        shape[4] = new int[]{60, 1650};
        assertThat(of(detect(5, shape), "DOUBLE_TOP").orElseThrow().getDescription()).contains("1,695원 아래로 이미 내려왔습니다");
    }

    @Test
    @DisplayName("재현: 두 저점이 깨진 종목은 더블바텀(상승 신호)이 아니고, 넥라인을 넘었으면 '이미 넘었다'")
    void doubleBottom() throws Exception {
        int[][] shape = {{0, 2000}, {20, 1000}, {32, 1300}, {45, 1010}, {52, 1100}, {62, 930}};
        assertThat(of(detect(5, shape), "DOUBLE_BOTTOM")).isEmpty();

        shape[5] = new int[]{62, 1200};
        assertThat(of(detect(5, shape), "DOUBLE_BOTTOM").orElseThrow().getDescription()).contains("1,305원을 넘으면");
        shape[5] = new int[]{62, 1400};
        assertThat(of(detect(5, shape), "DOUBLE_BOTTOM").orElseThrow().getDescription()).contains("1,305원을 이미 넘었습니다");
    }

    @Test
    @DisplayName("헤드앤숄더는 오른쪽 어깨를 넘어서면, 역헤드앤숄더는 오른쪽 어깨 아래로 내려가면 끝난 모양이다")
    void headAndShoulders() throws Exception {
        int[][] top = {{0, 1500}, {12, 2000}, {20, 1800}, {30, 2300}, {40, 1810}, {50, 2010}, {62, 1900}};
        assertThat(of(detect(5, top), "HEAD_AND_SHOULDERS").orElseThrow().getDescription()).contains("1,795원 아래로 내려가면");
        top[6] = new int[]{62, 1810};
        int[] low = {57, 1950};
        assertThat(of(detect(5, new int[][]{top[0], top[1], top[2], top[3], top[4], top[5], low, {62, 2050}}), "HEAD_AND_SHOULDERS")).isEmpty();

        int[][] bottom = {{0, 1500}, {12, 1000}, {20, 1200}, {30, 800}, {40, 1210}, {50, 1010}, {62, 1100}};
        assertThat(of(detect(5, bottom), "INVERSE_HEAD_AND_SHOULDERS").orElseThrow().getDescription()).contains("1,215원을 넘으면");
        assertThat(of(detect(5, new int[][]{bottom[0], bottom[1], bottom[2], bottom[3], bottom[4], bottom[5], {57, 1050}, {62, 950}}),
                "INVERSE_HEAD_AND_SHOULDERS")).isEmpty();
    }

    @Test
    @DisplayName("재현: 아래 선이 깨진 상승 삼각형·위 선을 넘은 하락 삼각형·벗어난 대칭 삼각형은 보이지 않는다")
    void trianglesAlreadyLeft() throws Exception {
        int[][] rising = {{0, 1500}, {30, 1600}, {38, 2000}, {46, 1750}, {54, 2000}, {62, 1850}, {68, 1950}};
        assertThat(of(detect(10, rising), "TRIANGLE_ASCENDING").orElseThrow().getDescription()).contains("2,010원을 넘으면");
        rising[5] = new int[]{62, 1850};
        assertThat(of(detect(10, new int[][]{rising[0], rising[1], rising[2], rising[3], rising[4], {62, 1850}, {68, 1900}, {74, 1700}}),
                "TRIANGLE_ASCENDING")).isEmpty();

        int[][] falling = {{0, 2500}, {30, 2400}, {38, 2000}, {46, 2250}, {54, 2000}, {62, 2150}, {68, 2050}};
        assertThat(of(detect(10, falling), "TRIANGLE_DESCENDING").orElseThrow().getDescription()).contains("1,990원 아래로 내려가면");
        assertThat(of(detect(10, new int[][]{falling[0], falling[1], falling[2], falling[3], falling[4], {62, 2150}, {68, 2100}, {74, 2300}}),
                "TRIANGLE_DESCENDING")).isEmpty();

        int[][] narrowing = {{0, 2500}, {30, 2400}, {38, 1800}, {46, 2250}, {54, 1900}, {62, 2100}, {68, 2020}};
        assertThat(of(detect(10, narrowing), "TRIANGLE_SYMMETRIC")).isPresent();
        narrowing[6] = new int[]{68, 1850};
        assertThat(of(detect(10, narrowing), "TRIANGLE_SYMMETRIC")).isEmpty();
    }

    @Test
    @DisplayName("컵앤핸들 — 두 고점을 이미 넘었으면 '넘으면'이라 하지 않는다")
    void cupAndHandle() throws Exception {
        int[][] cup = {{0, 1500}, {15, 2000}, {28, 1700}, {42, 1990}, {50, 1930}, {58, 1960}};
        assertThat(of(detect(5, cup), "CUP_AND_HANDLE").orElseThrow().getDescription()).contains("2,005원을 넘으면");
        cup[5] = new int[]{58, 2100};
        assertThat(of(detect(5, cup), "CUP_AND_HANDLE").orElseThrow().getDescription()).contains("2,005원을 이미 넘었습니다");
    }

    @Test
    @DisplayName("재현: 일봉을 못 받았으면 '패턴 없음'이 아니라 실패다 — 30분 동안 '없음'으로 남지도 않는다")
    void lookupFailureIsNotAnEmptyAnswer() {
        KoreaInvestmentService kis = mock(KoreaInvestmentService.class);   // 실패하면 null 을 준다
        ChartPatternService service = new ChartPatternService(kis, mock(StockPriceRepository.class), mock(StockMasterService.class));

        assertThatThrownBy(() -> service.detectPatterns("001230")).hasMessageContaining("일봉");
        assertThatThrownBy(() -> service.detectSupportResistance("001230")).hasMessageContaining("일봉");
        assertThatThrownBy(() -> service.computeVolumeProfile("001230")).hasMessageContaining("일봉");
    }
}
