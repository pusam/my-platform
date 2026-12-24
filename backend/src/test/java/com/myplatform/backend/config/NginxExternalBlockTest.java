package com.myplatform.backend.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 밖에서 부를 일이 없는 주소는 nginx 가 백엔드로 넘기지 않는다 (2026-11-10).
 *
 * <p>진단 API({@code /api/diagnostics})와 python API({@code /api/v2})는 로그인 없이 응답하는 주소다.
 * 화면은 둘 다 쓰지 않는다 — 진단은 서버 안에서 {@code localhost:8080} 으로 보고, python 은 백엔드가
 * 도커 내부망({@code python-backend:8000})으로 부른다. 그래서 밖에서 오는 요청은 nginx 에서 403 으로 끝낸다.
 *
 * <p>nginx 는 가장 긴 접두 location 을 고르므로 이 블록들이 일반 {@code /api/} 프록시보다 먼저 맞는다.
 * 실제 동작은 배포 때 서버의 {@code nginx -t} 와 배포 뒤 바깥 호출로 확인한다 — 이 테스트는 설정에서
 * 블록이 빠지거나 다시 프록시로 바뀌는 것을 막는다.
 */
class NginxExternalBlockTest {

    private static String httpsServer;

    @BeforeAll
    static void load() throws IOException {
        String conf = Files.readString(Path.of("..", "nginx", "default.conf"), StandardCharsets.UTF_8);
        int https = conf.indexOf("listen 443");
        assertThat(https).as("443 server 블록을 찾지 못했다").isPositive();
        httpsServer = conf.substring(https);
    }

    @Test
    @DisplayName("재현: 진단 API 는 밖에서 403 이다 — 백엔드로 넘기지 않는다")
    void diagnosticsIsBlockedAtTheEdge() {
        String body = locationBody("/api/diagnostics");
        assertThat(body).as("location /api/diagnostics 블록").isNotNull();
        assertThat(body).contains("return 403;").doesNotContain("proxy_pass");
    }

    @Test
    @DisplayName("재현: python API(/api/v2)는 밖에서 403 이다 — python 으로 넘기지 않는다")
    void pythonApiIsBlockedAtTheEdge() {
        String body = locationBody("/api/v2");
        assertThat(body).as("location /api/v2 블록").isNotNull();
        assertThat(body).contains("return 403;").doesNotContain("proxy_pass");
    }

    @Test
    @DisplayName("밖에서 python 으로 가는 프록시가 어디에도 남아 있지 않다")
    void nothingProxiesToPythonFromOutside() {
        assertThat(httpsServer).doesNotContain("python-backend:8000");
    }

    @Test
    @DisplayName("일반 API 는 그대로 백엔드로 간다")
    void generalApiIsStillProxied() {
        String body = locationBody("/api/");
        assertThat(body).as("location /api/ 블록").isNotNull();
        assertThat(body).contains("proxy_pass $upstream_backend;");
    }

    /**
     * 백엔드로 넘기는 location 은 전부 {@code X-Real-IP} 를 nginx 가 본 주소로 덮어쓴다 (2026-11-10).
     * 백엔드의 '서버 안 요청' 판정({@code InternalCaller})이 이 헤더가 없을 때만 내부로 본다 — 새 프록시 location 에서
     * 이 줄이 빠지면 밖의 요청이 nginx 컨테이너(사설) 주소로 보여 서버 안으로 판정된다.
     */
    @Test
    @DisplayName("백엔드로 넘기는 location 마다 proxy_set_header X-Real-IP $remote_addr 가 있다")
    void everyProxiedLocationSetsRealIp() {
        Matcher m = Pattern.compile("(?m)^ *location\\b([^{]*)[{]").matcher(httpsServer);
        int proxied = 0;
        while (m.find()) {
            String body = blockBody(m.end());
            if (body == null || !body.contains("proxy_pass")) {
                continue;
            }
            proxied++;
            assertThat(body).as("location" + m.group(1).stripTrailing() + " 블록")
                    .containsPattern("proxy_set_header +X-Real-IP +\\$remote_addr *;");
        }
        // SSE·로그인·회원가입·일반 API — 하나도 못 찾으면 위 검사가 헛통과한다
        assertThat(proxied).as("백엔드로 넘기는 location 수").isGreaterThanOrEqualTo(4);
        assertThat(httpsServer).as("백엔드 프록시 대상").contains("proxy_pass $upstream_backend;");
    }

    /**
     * 로그인 없이 부를 수 있는 주소는 짧은 글자만 받는다(2026-12-24) — 예전엔 파일 올리기 한도(300M)가 그대로 걸려 있었다.
     * 새 공개 주소가 이 규칙 밖에 생기면 실패한다({@link ApiAccessPolicyTest#PUBLIC} 이 단일 출처).
     */
    @Test
    @DisplayName("재현: 로그인 없이 부를 수 있는 주소는 본문이 64KB 를 넘으면 백엔드로 보내지 않는다 — 파일 올리기 한도는 그대로")
    void publicEndpointsAcceptOnlySmallBodies() {
        int checked = 0;
        for (String endpoint : ApiAccessPolicyTest.PUBLIC) {
            if (!endpoint.startsWith("POST ")) continue;
            checked++;
            assertThat(matchedLocation(endpoint.substring(5))).as(endpoint)
                    .contains("client_max_body_size 64k;").contains("proxy_pass $upstream_backend;");
        }
        assertThat(checked).as("공개 POST 주소 수").isGreaterThanOrEqualTo(10);
        assertThat(matchedLocation("/api/files/upload")).as("파일 올리기는 서버 기본 한도(300M)")
                .contains("proxy_pass $upstream_backend;").doesNotContain("client_max_body_size");
        assertThat(httpsServer).contains("client_max_body_size 300M;");
    }

    /** nginx 가 고르는 location 의 본문 — '=' 일치 → 적힌 순서의 정규식 → 가장 긴 접두. */
    private static String matchedLocation(String uri) {
        Matcher m = Pattern.compile("(?m)^ *location +(?:(=|~[*]?|\\^~) +)?(\\S+) *[{]").matcher(httpsServer);
        String regex = null, prefix = null;
        int prefixLength = -1;
        while (m.find()) {
            String modifier = m.group(1), target = m.group(2);
            if ("=".equals(modifier)) {
                if (target.equals(uri)) return blockBody(m.end());
            } else if (modifier != null && modifier.startsWith("~")) {
                if (regex == null && Pattern.compile(target).matcher(uri).find()) regex = blockBody(m.end());
            } else if (uri.startsWith(target) && target.length() > prefixLength) {
                prefixLength = target.length();
                prefix = blockBody(m.end());
            }
        }
        return regex != null ? regex : prefix;
    }

    /** 여는 중괄호 바로 뒤 위치부터 짝이 맞는 닫는 중괄호까지의 본문. 짝이 안 맞으면 null. */
    private static String blockBody(int start) {
        int depth = 1;
        int i = start;
        while (i < httpsServer.length() && depth > 0) {
            char c = httpsServer.charAt(i++);
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
            }
        }
        return depth == 0 ? httpsServer.substring(start, i - 1) : null;
    }

    /** {@code location <prefix> { ... }} 의 본문. 수식어(=, ~, ^~)가 붙은 블록은 보지 않는다. 없으면 null. */
    private static String locationBody(String prefix) {
        Matcher m = Pattern.compile("(?m)^ *location +" + Pattern.quote(prefix) + " *[{]").matcher(httpsServer);
        if (!m.find()) {
            return null;
        }
        int depth = 1;
        int i = m.end();
        while (i < httpsServer.length() && depth > 0) {
            char c = httpsServer.charAt(i++);
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
            }
        }
        return depth == 0 ? httpsServer.substring(m.end(), i - 1) : null;
    }
}
