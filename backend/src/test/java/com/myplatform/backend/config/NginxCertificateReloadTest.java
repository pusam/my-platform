package com.myplatform.backend.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 갱신된 인증서는 nginx 가 다시 읽어야 쓰인다(2026-12-24, §5.18).
 *
 * <p>certbot 은 만료 30일 전에 파일을 갱신하지만 nginx 를 다시 읽히는 것은 배포(재생성)와 두 달에 한 번 도는 서버 크론뿐이었다 — 그 사이 배포가
 * 없으면 파일은 새것인데 만료된 인증서를 내준다. 주식 사이트만이 아니라 같은 nginx 를 쓰는 사이트 전부가 해당된다.
 */
class NginxCertificateReloadTest {

    @SuppressWarnings("unchecked")
    private static Map<String, Object> nginxService() throws IOException {
        String compose = Files.readString(Path.of("..", "docker-compose.yml"), StandardCharsets.UTF_8);
        Map<String, Object> root = new Yaml().load(compose);
        return (Map<String, Object>) ((Map<String, Object>) root.get("services")).get("nginx");
    }

    @Test
    @DisplayName("재현: nginx 는 스스로 주기적으로 reload 한다 — 인증서 갱신이 배포나 서버 크론을 기다리지 않는다")
    void nginxReloadsItself() throws IOException {
        Object command = nginxService().get("command");
        assertThat(command).as("nginx 서비스의 command").isInstanceOf(List.class);
        String script = String.join(" ", ((List<?>) command).stream().map(String::valueOf).toList());
        assertThat(script).containsPattern("while sleep \\d+h; do nginx -s reload; done");
        // exec 여야 nginx 가 1번 프로세스로 남아 종료 신호를 받는다(아니면 멈출 때마다 10초 뒤 강제 종료).
        assertThat(script).endsWith("& exec nginx -g 'daemon off;'");
    }
}
