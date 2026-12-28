package com.myplatform.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.myplatform.backend.dto.StockPriceDto;
import com.myplatform.backend.repository.StockPriceRepository;
import com.myplatform.backend.util.DayTradedValue;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 시세의 누적 거래대금은 KIS 실측값이다(2026-12-28).
 *
 * <p>재현: 'KIS 는 거래대금을 직접 주지 않는다'는 주석과 함께 현재가 × 거래량으로 만들고 있었다 — 공식 샘플(inquire_price)의
 * {@code acml_tr_pbmn}(누적 거래 대금)이 같은 응답에 온다. 12/28 오전 저장 시세 3,603건이 전부 추정값이었다. 추정은 하루치를 통째로
 * 지금 가격으로 다시 매기므로, 두 시점의 차(섹터 5분·30분 거래대금)는 거래가 아니라 가격 변화가 만든다.
 */
class StockPriceTradedValueTest {

    private static final String CODE = "005930";
    private final ObjectMapper om = new ObjectMapper();

    private StockPriceDto quote(String price, String volume, String tradedValue) {
        KoreaInvestmentService kis = mock(KoreaInvestmentService.class);
        StockPriceRepository repo = mock(StockPriceRepository.class);
        when(repo.findTopByStockCodeOrderByFetchedAtDesc(CODE)).thenReturn(Optional.empty());
        ObjectNode out = om.createObjectNode().put("stck_prpr", price).put("stck_oprc", price).put("stck_hgpr", price)
                .put("stck_lwpr", price).put("acml_vol", volume).put("prdy_vrss", "0").put("prdy_ctrt", "0");
        if (tradedValue != null) out.put("acml_tr_pbmn", tradedValue);
        ObjectNode resp = om.createObjectNode().put("rt_cd", "0");
        resp.set("output", out);
        when(kis.getStockPrice(CODE)).thenReturn(resp);
        StockPriceService service = new StockPriceService(mock(RestTemplate.class), repo, om, kis,
                mock(StockMasterService.class), new SimpleMeterRegistry());
        return (StockPriceDto) ReflectionTestUtils.invokeMethod(service, "fetchFromKoreaInvestment", CODE);
    }

    @Test
    @DisplayName("재현: KIS 가 준 누적 거래대금을 쓴다 — 현재가 × 거래량으로 다시 만들지 않는다")
    void usesTheMeasuredValue() {
        // 100만 주를 평균 10,500원에 거래하고 지금은 11,000원
        assertThat(quote("11000", "1000000", "10500000000").getAccumulatedTradingValue()).isEqualByComparingTo("10500000000");
    }

    @Test
    @DisplayName("값이 없거나 단위가 다르면 종전 추정(현재가 × 거래량)으로 물러난다")
    void fallsBackToTheEstimate() {
        assertThat(quote("11000", "1000000", null).getAccumulatedTradingValue()).isEqualByComparingTo("11000000000");
        assertThat(quote("11000", "1000000", "0").getAccumulatedTradingValue()).isEqualByComparingTo("11000000000");
        assertThat(quote("11000", "1000000", "10500").getAccumulatedTradingValue()).isEqualByComparingTo("11000000000");
    }

    @Test
    @DisplayName("거래가 없으면 만들지 않는다")
    void nothingWithoutTrades() {
        assertThat(quote("11000", "0", "0").getAccumulatedTradingValue()).isNull();
    }

    @Test
    @DisplayName("평균 체결가 — 두 값이 다 있고 현재가와 견줄 만할 때만")
    void averagePrice() {
        BigDecimal million = new BigDecimal("1000000");
        assertThat(DayTradedValue.averagePrice(new BigDecimal("10500000000"), million, new BigDecimal("11000"))).isEqualByComparingTo("10500");
        // 상장 첫날·정리매매는 하루에 몇 배씩 움직인다 — 진짜 값을 버리지 않는다
        assertThat(DayTradedValue.averagePrice(new BigDecimal("10500000000"), million, new BigDecimal("2500"))).isEqualByComparingTo("10500");
        assertThat(DayTradedValue.averagePrice(new BigDecimal("10500000"), million, new BigDecimal("11000"))).isNull();
        assertThat(DayTradedValue.averagePrice(null, million, new BigDecimal("11000"))).isNull();
        assertThat(DayTradedValue.averagePrice(new BigDecimal("1"), BigDecimal.ZERO, new BigDecimal("11000"))).isNull();
        assertThat(DayTradedValue.averagePrice(new BigDecimal("10500000000"), million, null)).isNull();
    }
}
