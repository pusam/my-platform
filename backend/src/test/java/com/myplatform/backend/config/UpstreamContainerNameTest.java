package com.myplatform.backend.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 컨테이너끼리 부르는 주소는 compose 서비스 이름({@code backend})이 아니라 컨테이너 이름({@code myplatform-backend})이다(2026-12-24, §5.17).
 *
 * <p>jewelry-leads 도 같은 도커 네트워크에 붙어 있고 그쪽 서비스 이름도 {@code backend} 라, 그 이름은 주소 두 개로 풀린다. 주식 사이트의
 * API 요청이 번갈아 주얼리 컨테이너로 먼저 가서 거절당한 뒤 다시 왔다(하루 52번, 로그인 갱신 포함).
 */
class UpstreamContainerNameTest {

    private static String read(String... path) throws IOException {
        return Files.readString(Path.of("..", path), StandardCharsets.UTF_8);
    }

    private static Set<String> all(String text, String regex) {
        Set<String> out = new TreeSet<>();
        Matcher m = Pattern.compile(regex, Pattern.MULTILINE).matcher(text);
        while (m.find()) out.add(m.group(1));
        return out;
    }

    private static Set<String> containerNames() throws IOException {
        Set<String> names = all(read("docker-compose.yml"), "^\\s*container_name:\\s*(\\S+)");
        assertThat(names).contains("myplatform-backend", "myplatform-python");
        return names;
    }

    @Test
    @DisplayName("재현: nginx 가 주식 백엔드를 부르는 이름은 컨테이너 이름이다 — 'backend' 는 다른 프로젝트 컨테이너로도 풀린다")
    void nginxCallsBackendByContainerName() throws IOException {
        Set<String> hosts = all(read("nginx", "default.conf"), "^\\s*set \\$\\w+ https?://([^:/;]+)");
        assertThat(hosts).isNotEmpty();
        assertThat(containerNames()).containsAll(hosts);
    }

    @Test
    @DisplayName("재현: python 이 지수를 받으러 부르는 백엔드 주소도 컨테이너 이름이다 — compose 와 코드 기본값 둘 다")
    void pythonCallsBackendByContainerName() throws IOException {
        Set<String> hosts = all(read("docker-compose.yml"), "JAVA_BACKEND_URL=https?://([^:/\\s]+)");
        hosts.addAll(all(read("python-backend", "app", "utils", "index_source.py"), "\"JAVA_BACKEND_URL\", \"https?://([^:/\"]+)"));
        assertThat(hosts).isNotEmpty();
        assertThat(containerNames()).containsAll(hosts);
    }
}
