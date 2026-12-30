package com.myplatform.backend.config;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.error.ErrorMvcAutoConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 운영 설정({@code application-prod.yml})의 {@code server.*} 가 진짜 Tomcat 에서 듣는지(2026-12-30). 설정은 이름이 바뀌면 아무 말 없이 무시된다 —
 * 오류 화면 설정 다섯 개가 Spring Boot 4.0 부터 그랬다. 프록시 주소 설정이 그렇게 죽으면 밖에서 온 모든 요청이 nginx 주소로 보여
 * 접속 제한({@link RateLimitFilter})이 모두를 한 사람으로 센다.
 */
@SpringBootTest(classes = ProdServerSettingsTest.Echo.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("prod")
class ProdServerSettingsTest {

    @RestController
    @ImportAutoConfiguration({TomcatServletWebServerAutoConfiguration.class, DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class, ErrorMvcAutoConfiguration.class})
    static class Echo {
        @GetMapping("/echo")
        String echo(HttpServletRequest request) {
            return request.getRemoteAddr() + " " + request.isSecure();
        }

        @GetMapping("/boom")
        String boom() {
            throw new IllegalStateException("db-password-in-message");
        }
    }

    @LocalServerPort
    private int port;

    @Test
    @DisplayName("nginx 가 붙인 주소·https 를 그대로 믿는다 — 접속 제한과 보안 쿠키가 여기에 기댄다")
    void trustsTheProxyInFront() throws IOException {
        assertThat(get("/echo", true)).isEqualTo("200 203.0.113.7 true");
        assertThat(get("/echo", false)).isEqualTo("200 127.0.0.1 false");
    }

    @Test
    @DisplayName("오류 응답엔 예외 이름·메시지·스택이 없다")
    void errorBodyTellsNothing() throws IOException {
        assertThat(get("/boom", false)).startsWith("500 ").doesNotContain("db-password", "IllegalState", "at com.myplatform");
    }

    private String get(String path, boolean throughProxy) throws IOException {
        HttpURLConnection c = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + path).toURL().openConnection();
        if (throughProxy) {
            c.setRequestProperty("X-Forwarded-For", "203.0.113.7");
            c.setRequestProperty("X-Forwarded-Proto", "https");
        }
        try (InputStream in = c.getResponseCode() < 400 ? c.getInputStream() : c.getErrorStream()) {
            return c.getResponseCode() + " " + (in == null ? "" : new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }
}
