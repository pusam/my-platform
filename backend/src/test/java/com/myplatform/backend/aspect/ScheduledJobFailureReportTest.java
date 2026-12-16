package com.myplatform.backend.aspect;

import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.CatchTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.ThrowTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.UnaryTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 예약 작업이 실패를 잡고 로그만 남기면 배치 화면에는 '성공'으로 적힌다 — 그런 catch 를 새로 만들지 못하게 막는다(2026-12-17).
 *
 * <p>{@code @Scheduled} 메서드와 그 메서드가 바로 부르는 같은 클래스의 메서드를 본다. catch 는 다시 던지거나,
 * {@link ScheduledJobRun} 에 실패를 남기거나, 실패 수를 세어 {@code markFailedIfMost} 에 넘겨야 한다. 정말 실패가 아닌 자리는
 * {@link #ALLOWED} 에 이유와 함께 넣는다.
 */
class ScheduledJobFailureReportTest {

    /** 실패로 남기지 않아도 되는 catch — '클래스#메서드' → 개수. 개수까지 맞춰 같은 메서드에 새로 생긴 것도 잡는다. */
    private static final Map<String, Integer> ALLOWED = Map.ofEntries(
            // 결과로 돌려주고 예약 메서드가 그걸 보고 던진다
            entry("LeaderStockService#refreshIfMissing", 2),
            entry("GoldPriceService#fetchAndCacheGoldPrice", 1),
            entry("SilverPriceService#fetchAndCacheSilverPrice", 1),
            // 심박 기록 — 못 남기면 '배치 사망감지'가 따로 알린다
            entry("RecommendationService#invalidateMorningCache", 1),
            entry("SignalOutcomeService#beatEvaluationHeartbeat", 1),
            entry("SignalWeeklyReportService#runReportAndBeat", 1),
            entry("BatchHeartbeatService#parseInstant", 1),            // 깨진 심박 값은 '없음'으로 보고 알린다
            // 곁다리 값 하나가 비는 것 — 할 일은 했다
            entry("InvestorSurgeService#collectIntradaySnapshot", 1),  // 화면 캐시 앞당겨 채우기, 캐시 워머가 10분 안에 채운다
            entry("ManualTradeJournalService#fetchKospiPriceQuiet", 1),
            entry("SignalOutcomeService#fetchKospiPriceQuiet", 1),
            entry("SignalOutcomeService#evaluatePendingSignals", 1),   // 로그에 적을 '평가 포기' 건수
            entry("SignalOutcomeService#fillMfeMae", 1));

    /** 배치 기록을 남기지 않는 작업 — {@link ScheduledJobMonitorAspect} 와 같다. */
    private static final Set<String> NOT_RECORDED_CLASSES = Set.of("AutoTradingBotService", "MarketCacheWarmerService");
    private static final Set<String> NOT_RECORDED_METHODS = Set.of("cleanOldExecutions", "sendDailyHealthCheck");

    @Test
    @DisplayName("예약 작업의 catch 는 실패를 배치 기록에 남긴다 — 로그만 남기는 자리는 이유를 적은 목록뿐")
    void everyScheduledJobReportsItsFailures() throws IOException {
        Scan scan = scan(mainSources());

        assertThat(scan.jobs).as("검사가 헛돌지 않게").hasSizeGreaterThan(70)
                .contains("StockAlertScheduler#morningBriefing", "SignalD3EvaluationService#nightly");
        assertThat(scan.silent).as("실패를 로그로만 남기는 catch(클래스#메서드=개수)").isEqualTo(new TreeMap<>(ALLOWED));
    }

    @Test
    @DisplayName("검사 자체가 동작한다 — 삼키는 catch 만 센다")
    void countsOnlySwallowingCatches() {
        Scan scan = scan(List.of(source("Sample", """
                class Sample {
                    @Scheduled(cron = "0 0 9 * * *")
                    void job() {
                        int failed = 0;
                        int unused = 0;
                        try { a(); } catch (Exception e) { log.warn("삼킨다"); }
                        try { b(); } catch (Exception e) { throw new IllegalStateException(e); }
                        try { c(); } catch (Exception e) { ScheduledJobRun.markFailed("수집", e); }
                        try { d(); } catch (Exception e) { report(e); }
                        try { e(); } catch (Exception e) { failed++; }
                        try { f(); } catch (Exception e) { unused++; }
                        ScheduledJobRun.markFailedIfMost("수집", failed, 10);
                    }
                    void a() { try { x(); } catch (Exception e) { } }
                    void x() { try { y(); } catch (Exception e) { } }
                    void report(Exception e) { ScheduledJobRun.markFailed("수집", e); }
                    void notAJob() { try { x(); } catch (Exception e) { } }
                }
                """)));

        assertThat(scan.jobs).containsExactly("Sample#job");
        assertThat(scan.silent).containsExactly(entry("Sample#a", 1), entry("Sample#job", 2));
    }

    /** jobs = 배치 기록이 남는 예약 메서드, silent = 삼키는 catch 수. */
    private record Scan(Set<String> jobs, Map<String, Integer> silent) {}

    private static Scan scan(List<? extends JavaFileObject> sources) {
        Scan result = new Scan(new HashSet<>(), new TreeMap<>());
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        JavacTask task = (JavacTask) compiler.getTask(null, null, d -> {}, null, null, sources);
        try {
            for (CompilationUnitTree unit : task.parse()) {
                for (Tree type : unit.getTypeDecls()) {
                    if (type instanceof ClassTree c) scanClass(c, result);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return result;
    }

    private static void scanClass(ClassTree type, Scan result) {
        String className = type.getSimpleName().toString();
        if (NOT_RECORDED_CLASSES.contains(className)) return;
        List<MethodTree> methods = type.getMembers().stream()
                .filter(MethodTree.class::isInstance).map(MethodTree.class::cast).filter(m -> m.getBody() != null).toList();
        Set<String> reporting = new HashSet<>();
        for (MethodTree m : methods) if (reports(m.getBody(), Set.of())) reporting.add(m.getName().toString());

        Set<MethodTree> toCheck = new HashSet<>();
        for (MethodTree job : methods) {
            String name = job.getName().toString();
            if (NOT_RECORDED_METHODS.contains(name) || !isScheduled(job)) continue;
            result.jobs.add(className + "#" + name);
            toCheck.add(job);
            Set<String> called = calledInSameClass(job);
            for (MethodTree m : methods) if (called.contains(m.getName().toString())) toCheck.add(m);
        }
        for (MethodTree m : toCheck) {
            int silent = silentCatches(m, reporting);
            if (silent > 0) result.silent.merge(className + "#" + m.getName(), silent, Integer::sum);
        }
    }

    private static boolean isScheduled(MethodTree method) {
        return method.getModifiers().getAnnotations().stream().map(AnnotationTree::getAnnotationType)
                .anyMatch(t -> t.toString().equals("Scheduled"));
    }

    private static Set<String> calledInSameClass(MethodTree method) {
        Set<String> names = new HashSet<>();
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitMethodInvocation(MethodInvocationTree call, Void p) {
                if (call.getMethodSelect() instanceof IdentifierTree id) names.add(id.getName().toString());
                return super.visitMethodInvocation(call, p);
            }
        }.scan(method.getBody(), null);
        return names;
    }

    private static int silentCatches(MethodTree method, Set<String> reporting) {
        Set<String> counters = countersHandedToMarkFailed(method);
        List<CatchTree> silent = new ArrayList<>();
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitCatch(CatchTree c, Void p) {
                if (!reports(c.getBlock(), reporting) && !counts(c.getBlock(), counters)) silent.add(c);
                return super.visitCatch(c, p);
            }
        }.scan(method.getBody(), null);
        return silent.size();
    }

    /** 다시 던지거나 실패를 남기는가 — 실패를 남기는 같은 클래스의 메서드를 부르는 것도 된다. */
    private static boolean reports(Tree block, Set<String> reporting) {
        boolean[] found = {false};
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitThrow(ThrowTree t, Void p) {
                found[0] = true;
                return null;
            }

            @Override
            public Void visitMethodInvocation(MethodInvocationTree call, Void p) {
                ExpressionTree select = call.getMethodSelect();
                if (select.toString().startsWith("ScheduledJobRun.")
                        || select instanceof IdentifierTree id && reporting.contains(id.getName().toString())) {
                    found[0] = true;
                }
                return super.visitMethodInvocation(call, p);
            }
        }.scan(block, null);
        return found[0];
    }

    private static Set<String> countersHandedToMarkFailed(MethodTree method) {
        Set<String> names = new HashSet<>();
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitMethodInvocation(MethodInvocationTree call, Void p) {
                if (call.getMethodSelect().toString().equals("ScheduledJobRun.markFailedIfMost")) {
                    names.add(call.getArguments().get(1).toString());
                }
                return super.visitMethodInvocation(call, p);
            }
        }.scan(method.getBody(), null);
        return names;
    }

    private static boolean counts(Tree block, Set<String> counters) {
        boolean[] found = {false};
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitUnary(UnaryTree u, Void p) {
                if (counters.contains(u.getExpression().toString())) found[0] = true;
                return super.visitUnary(u, p);
            }
        }.scan(block, null);
        return found[0];
    }

    private static List<JavaFileObject> mainSources() throws IOException {
        Path root = Stream.of(Path.of("src/main/java"), Path.of("backend/src/main/java")).filter(Files::isDirectory)
                .findFirst().orElseThrow(() -> new IllegalStateException("소스 폴더를 찾지 못했다"));
        List<Path> files = new ArrayList<>();
        try (Stream<Path> all = Files.walk(root)) {
            for (Path p : all.filter(f -> f.toString().endsWith(".java")).toList()) {
                if (Files.readString(p, StandardCharsets.UTF_8).contains("@Scheduled(")) files.add(p);
            }
        }
        try (StandardJavaFileManager fm = ToolProvider.getSystemJavaCompiler()
                .getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            List<JavaFileObject> out = new ArrayList<>();
            fm.getJavaFileObjectsFromPaths(files).forEach(out::add);
            return out;
        }
    }

    private static JavaFileObject source(String className, String code) {
        return new SimpleJavaFileObject(URI.create("string:///" + className + ".java"), JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return code;
            }
        };
    }
}
