package com.myplatform.backend.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpEntity;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 실전 주문 요청이 KIS 공식 문서(주식주문(현금)[v1_국내주식-001])와 같은가 (§4d.8, 2026-12-24).
 *
 * <ul>
 *   <li>거래 코드는 신TR — 매도 {@code TTTC0011U} · 매수 {@code TTTC0012U}. 문서: "구TR 은 사전고지 없이 막힐 수 있으므로
 *       반드시 신TR 로 변경"(구: 매도 TTTC0801U · 매수 TTTC0802U).</li>
 *   <li>{@code /uapi/hashkey} 를 부르지 않는다 — KIS 공지 2026-11-24 "[긴급] Hashkey API 사용 중단 요청"
 *       (필수가 아니고 검증도 하지 않으며, 주문 장애를 일으킬 수 있다).</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class KoreaInvestmentOrderRequestTest {

    private static final String ORDER_URL = "https://mock.kis/uapi/domestic-stock/v1/trading/order-cash";

    @Mock private RestTemplate restTemplate;
    @Mock private KisApiRateLimiter rateLimiter;

    private KoreaInvestmentService service;

    @BeforeEach
    void setUp() {
        KisTokenManager tokenManager = new KisTokenManager(restTemplate, new ObjectMapper(), null);
        ReflectionTestUtils.setField(tokenManager, "appKey", "k");
        ReflectionTestUtils.setField(tokenManager, "appSecret", "s");
        ReflectionTestUtils.setField(tokenManager, "baseUrl", "https://mock.kis");
        ReflectionTestUtils.setField(tokenManager, "accessToken", "cached-token");
        ReflectionTestUtils.setField(tokenManager, "tokenExpireTime", LocalDateTime.now().plusHours(12));

        service = new KoreaInvestmentService(restTemplate, new ObjectMapper(), rateLimiter, tokenManager);
        when(rateLimiter.execute(any(), any(), anyInt()))
                .thenAnswer(inv -> ((Supplier<?>) inv.getArgument(1)).get());
        ReflectionTestUtils.setField(service, "appKey", "k");
        ReflectionTestUtils.setField(service, "appSecret", "s");
        ReflectionTestUtils.setField(service, "accountPrefix", "12345678");
        ReflectionTestUtils.setField(service, "accountSuffix", "01");
        ReflectionTestUtils.setField(service, "baseUrl", "https://mock.kis");

        when(restTemplate.postForEntity(contains("/uapi/hashkey"), any(), eq(String.class)))
                .thenReturn(ResponseEntity.ok("{\"HASH\":\"abc\"}"));
        when(restTemplate.postForEntity(eq(ORDER_URL), any(), eq(String.class)))
                .thenReturn(ResponseEntity.ok("{\"rt_cd\":\"0\",\"msg1\":\"주문 전송 완료\",\"output\":{\"ODNO\":\"0000117057\"}}"));
    }

    @SuppressWarnings("unchecked")
    private HttpEntity<Map<String, String>> sentOrder() {
        ArgumentCaptor<Object> request = ArgumentCaptor.forClass(Object.class);
        verify(restTemplate, times(1)).postForEntity(eq(ORDER_URL), request.capture(), eq(String.class));
        return (HttpEntity<Map<String, String>>) request.getValue();
    }

    @Test
    @DisplayName("매수는 신TR TTTC0012U 로 나간다 — 구TR 은 예고 없이 막힐 수 있다")
    void buy_usesCurrentTransactionId() {
        JsonNode result = service.buyStock("005930", 3, new BigDecimal("70000"));

        assertThat(result.path("output").path("ODNO").asText()).isEqualTo("0000117057");
        assertThat(sentOrder().getHeaders().getFirst("tr_id")).isEqualTo("TTTC0012U");
    }

    @Test
    @DisplayName("매도는 신TR TTTC0011U 로 나간다")
    void sell_usesCurrentTransactionId() {
        service.sellStock("005930", 3, new BigDecimal("70000"));

        assertThat(sentOrder().getHeaders().getFirst("tr_id")).isEqualTo("TTTC0011U");
    }

    @Test
    @DisplayName("Hashkey API 를 부르지 않고 헤더에도 싣지 않는다 — KIS 가 호출하지 말라고 했다(11/24)")
    void doesNotCallHashkey() {
        service.buyStock("005930", 3, new BigDecimal("70000"));

        verify(restTemplate, never()).postForEntity(contains("hashkey"), any(), eq(String.class));
        assertThat(sentOrder().getHeaders().getFirst("hashkey")).isNull();
    }

    @Test
    @DisplayName("주문 본문은 문서의 필수 칸 그대로 — 거래소 구분은 비우면 KRX 다")
    void bodyKeepsTheDocumentedFields() {
        service.buyStock("005930", 3, new BigDecimal("70000.9"));

        assertThat(sentOrder().getBody()).containsOnly(
                Map.entry("CANO", "12345678"), Map.entry("ACNT_PRDT_CD", "01"), Map.entry("PDNO", "005930"),
                Map.entry("ORD_DVSN", "00"), Map.entry("ORD_QTY", "3"), Map.entry("ORD_UNPR", "70000"));
    }

    @Test
    @DisplayName("주문은 한 번만 보낸다 — 응답이 없어도 다시 보내지 않는다(§4d)")
    void neverResendsAnOrder() {
        when(restTemplate.postForEntity(eq(ORDER_URL), any(), eq(String.class)))
                .thenThrow(new org.springframework.web.client.ResourceAccessException("Read timed out"));

        assertThat(service.sellStock("005930", 3, new BigDecimal("70000"))).isNull();

        verify(restTemplate, times(1)).postForEntity(eq(ORDER_URL), any(), eq(String.class));
    }

    @Test
    @DisplayName("주문 URL 은 하나다 — 다른 주소로 새지 않는다")
    void onlyTheOrderUrlIsCalled() {
        service.sellStock("005930", 1, new BigDecimal("70000"));

        ArgumentCaptor<String> urls = ArgumentCaptor.forClass(String.class);
        verify(restTemplate, times(1)).postForEntity(urls.capture(), any(), eq(String.class));
        assertThat(urls.getAllValues()).containsExactly(ORDER_URL);
        verify(restTemplate, never()).exchange(anyString(), any(), any(), eq(String.class));
    }
}
