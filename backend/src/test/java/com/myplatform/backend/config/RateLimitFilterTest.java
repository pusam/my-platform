package com.myplatform.backend.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 요청 횟수 제한은 '누가 보냈나'를 nginx 가 붙인 주소({@code X-Real-IP})로 센다 (2026-12-10).
 *
 * <p>재현: 필터가 {@code X-Forwarded-For} 의 마지막 값을 셌다. 운영은 {@code forward-headers-strategy: native} 라
 * Tomcat 이 nginx 가 덧붙인 마지막 값(진짜 주소)을 떼어 연결 주소로 옮기고, 헤더에는 <b>보낸 쪽이 적어 넣은 값만</b> 남긴다.
 * 그래서 요청마다 다른 값을 적어 보내면 요청마다 새 칸이 생겨 제한이 걸리지 않았다.
 */
class RateLimitFilterTest {

    private static int send(RateLimitFilter filter, String path, String realIp, String remoteAddr, String forwardedFor)
            throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", path);
        req.setRemoteAddr(remoteAddr);
        if (realIp != null) req.addHeader("X-Real-IP", realIp);
        if (forwardedFor != null) req.addHeader("X-Forwarded-For", forwardedFor);
        MockHttpServletResponse res = new MockHttpServletResponse();
        filter.doFilter(req, res, new MockFilterChain());
        return res.getStatus();
    }

    @Test
    @DisplayName("같은 주소에서 X-Forwarded-For 만 바꿔 보내도 같은 칸으로 센다 — 11번째부터 429")
    void forwardedForCannotOpenANewBucket() throws Exception {
        RateLimitFilter filter = new RateLimitFilter();
        int rejected = 0;
        for (int i = 0; i < 12; i++) {
            // 운영에서 필터가 보는 모습: 연결 주소·X-Real-IP 는 진짜 주소, X-Forwarded-For 는 보낸 쪽이 적은 값
            int status = send(filter, "/api/password/reset/confirm", "203.0.113.7", "203.0.113.7", "198.51.100." + i);
            if (status == 429) rejected++;
        }
        assertThat(rejected).isEqualTo(2); // /api/password/** 는 분당 10회
    }

    @Test
    @DisplayName("X-Forwarded-For 에 남의 주소를 적어도 그 사람의 칸을 채우지 못한다")
    void forwardedForCannotFillSomeoneElsesBucket() throws Exception {
        RateLimitFilter filter = new RateLimitFilter();
        for (int i = 0; i < 12; i++) {
            send(filter, "/api/password/reset/confirm", "203.0.113.7", "203.0.113.7", "192.0.2.55");
        }
        // 192.0.2.55 가 직접 보낸 첫 요청은 통과해야 한다
        assertThat(send(filter, "/api/password/reset/confirm", "192.0.2.55", "192.0.2.55", null)).isEqualTo(200);
    }

    @Test
    @DisplayName("주소가 다르면 칸도 다르다")
    void differentClientsHaveDifferentBuckets() throws Exception {
        RateLimitFilter filter = new RateLimitFilter();
        for (int i = 0; i < 10; i++) {
            assertThat(send(filter, "/api/password/reset/verify", "203.0.113.7", "203.0.113.7", null)).isEqualTo(200);
        }
        assertThat(send(filter, "/api/password/reset/verify", "203.0.113.7", "203.0.113.7", null)).isEqualTo(429);
        assertThat(send(filter, "/api/password/reset/verify", "203.0.113.8", "203.0.113.8", null)).isEqualTo(200);
    }

    @Test
    @DisplayName("nginx 를 거치지 않은 요청(X-Real-IP 없음)은 연결 주소로 센다 — 헤더만으로는 칸을 바꾸지 못한다")
    void withoutRealIpTheConnectionAddressIsUsed() throws Exception {
        RateLimitFilter filter = new RateLimitFilter();
        int rejected = 0;
        for (int i = 0; i < 12; i++) {
            if (send(filter, "/api/password/reset/verify", null, "172.18.0.9", "198.51.100." + i) == 429) rejected++;
        }
        assertThat(rejected).isEqualTo(2);
    }

    @Test
    @DisplayName("거절 응답은 429 + Retry-After")
    void rejectionShape() throws Exception {
        RateLimitFilter filter = new RateLimitFilter();
        MockHttpServletResponse last = null;
        for (int i = 0; i < 6; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/auth/login");
            req.setRemoteAddr("203.0.113.9");
            req.addHeader("X-Real-IP", "203.0.113.9");
            last = new MockHttpServletResponse();
            filter.doFilter(req, last, new MockFilterChain());
        }
        assertThat(last.getStatus()).isEqualTo(429); // 로그인은 분당 5회
        assertThat(last.getHeader("Retry-After")).isEqualTo("60");
    }
}
