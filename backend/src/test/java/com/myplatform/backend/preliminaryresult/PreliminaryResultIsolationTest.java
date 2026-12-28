package com.myplatform.backend.preliminaryresult;

import com.myplatform.backend.newcomer.ListResultAlertService;
import com.myplatform.backend.scheduler.EarningsDisclosureScheduler;
import com.myplatform.backend.service.AutoTradingBotService;
import com.myplatform.backend.service.DartDisclosureMonitorService;
import com.myplatform.backend.service.EarningSurpriseService;
import com.myplatform.backend.service.RecentQuarterResultService;
import com.myplatform.backend.service.RecommendationService;
import com.myplatform.backend.service.SignalD3EvaluationService;
import com.myplatform.backend.service.SignalOutcomeService;
import com.myplatform.backend.service.StockPriceService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 잠정실적은 <b>표시 전용</b>이다 — 감사 전 값이고 정정되기도 한다. 목록 카드의 분기 이익 줄({@link RecentQuarterResultService})과 수집을 부르는
 * 스케줄러 말고는 패키지 밖 어떤 클래스도 닿지 않는다는 것을 컴파일된 바이트코드로 확인한다({@code LeaderIsolationTest} 와 같은 방식).
 * 실적 판정·PER·추천·봇·시그널에 쓰려면 먼저 보고서 값과 얼마나 맞는지 재고 사용자가 정한다.
 */
class PreliminaryResultIsolationTest {

    private static final String PACKAGE = "com/myplatform/backend/preliminaryresult/";
    private static final byte[] NEEDLE = "com/myplatform/backend/preliminaryresult".getBytes(StandardCharsets.UTF_8);

    @Test
    @DisplayName("카드의 분기 이익 줄·실적 알림 둘(보유와 관심 종목, 목록 회사)·스케줄러만 잠정실적을 읽는다 — 추천·실적 판정·봇·시그널은 닿지 않는다")
    void onlyDisplayAndTheSchedulerReadIt() throws Exception {
        Set<String> scanned = new TreeSet<>();
        Set<String> readers = new TreeSet<>();
        for (URL root : roots()) {
            scan(root, (name, bytes) -> {
                if (!name.startsWith("com/myplatform/backend/") || name.startsWith(PACKAGE)) return;
                scanned.add(name);
                if (contains(bytes, NEEDLE)) readers.add(name.replaceAll("\\$.*(?=\\.class$)", ""));   // 안쪽 클래스는 바깥 이름으로
            });
        }
        assertThat(scanned).contains(internal(RecommendationService.class), internal(AutoTradingBotService.class),
                internal(SignalOutcomeService.class), internal(SignalD3EvaluationService.class), internal(StockPriceService.class),
                internal(EarningSurpriseService.class));
        assertThat(readers).as("잠정실적을 읽는 바깥 클래스")
                .containsExactlyInAnyOrder(internal(RecentQuarterResultService.class), internal(DartDisclosureMonitorService.class),
                        internal(ListResultAlertService.class), internal(EarningsDisclosureScheduler.class));
    }

    @Test
    @DisplayName("검사 자체가 동작한다 — 패키지 안 클래스에는 이름이 들어 있다")
    void needleIsDetectable() throws Exception {
        try (InputStream in = PreliminaryResultService.class.getResourceAsStream("PreliminaryResultService.class")) {
            assertThat(in).isNotNull();
            assertThat(contains(in.readAllBytes(), NEEDLE)).isTrue();
        }
    }

    private static String internal(Class<?> c) {
        return c.getName().replace('.', '/') + ".class";
    }

    private static Set<URL> roots() {
        Set<URL> out = new LinkedHashSet<>();
        for (Class<?> anchor : List.of(RecommendationService.class, AutoTradingBotService.class, SignalOutcomeService.class,
                PreliminaryResultService.class)) {
            out.add(anchor.getProtectionDomain().getCodeSource().getLocation());
        }
        return out;
    }

    private interface ClassVisitor {
        void visit(String internalName, byte[] bytes) throws IOException;
    }

    private static void scan(URL root, ClassVisitor visitor) throws IOException, URISyntaxException {
        Path path = Path.of(root.toURI());
        if (Files.isDirectory(path)) {
            try (Stream<Path> files = Files.walk(path)) {
                for (Path f : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".class"))::iterator) {
                    visitor.visit(path.relativize(f).toString().replace('\\', '/'), Files.readAllBytes(f));
                }
            }
        } else {
            try (ZipFile zip = new ZipFile(path.toFile())) {
                for (ZipEntry e : java.util.Collections.list(zip.entries())) {
                    if (!e.getName().endsWith(".class")) continue;
                    String name = e.getName().startsWith("BOOT-INF/classes/")
                            ? e.getName().substring("BOOT-INF/classes/".length()) : e.getName();
                    try (InputStream in = zip.getInputStream(e)) {
                        visitor.visit(name, in.readAllBytes());
                    }
                }
            }
        }
    }

    private static boolean contains(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i <= hay.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) continue outer;
            }
            return true;
        }
        return false;
    }
}
