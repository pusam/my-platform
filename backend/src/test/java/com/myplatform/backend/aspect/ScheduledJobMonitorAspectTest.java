package com.myplatform.backend.aspect;

import com.myplatform.backend.dto.GoldApiResponse;
import com.myplatform.backend.entity.BatchJobExecution;
import com.myplatform.backend.repository.BatchJobExecutionRepository;
import com.myplatform.backend.repository.GoldPriceRepository;
import com.myplatform.backend.repository.SilverPriceRepository;
import com.myplatform.backend.service.GoldPriceService;
import com.myplatform.backend.service.SilverPriceService;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.AspectJExpressionPointcut;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 배치 모니터는 실행 시각이 둘 이상인 예약 작업도 기록하고, 실패한 실행을 '성공'으로 적지 않는다(2026-12-16).
 *
 * <p>재현: {@code @Scheduled} 를 둘 이상 붙이면 컴파일러가 묶음 {@code @Schedules} 하나로 바꿔 넣는다. 예전 조건은
 * {@code @annotation(Scheduled)} 하나라 그런 메서드를 못 잡았다 — 장중 추천 스냅샷(11:30·14:00·17:00)·주도주 목록·금·은 시세가
 * {@code batch_job_execution} 에 한 줄도 없었고, 실패해도 배치 화면과 23:30 헬스체크의 '실패'에 나오지 않았다.
 * 게다가 이 작업들은 예외를 안에서 삼켜서, 기록만 켜면 실패가 '성공'으로 적힌다.
 */
class ScheduledJobMonitorAspectTest {

    static class Jobs {
        @Scheduled(cron = "0 0 9 * * *")
        public void once() {}

        @Scheduled(cron = "0 0 9 * * *")
        @Scheduled(cron = "0 0 15 * * *")
        public void twice() {}

        @Scheduled(cron = "0 0 9 * * *")
        @Scheduled(cron = "0 0 15 * * *")
        public void twiceButFails() {
            throw new IllegalStateException("목록을 내지 못했다");
        }

        public void notScheduled() {}
    }

    private BatchJobExecutionRepository repository;
    /** 저장할 때마다 그 순간의 '이름:상태' — 같은 객체를 고쳐 다시 저장하므로 나중에 보면 마지막 상태만 남는다. */
    private final List<String> saved = new ArrayList<>();
    private BatchJobExecution last;

    @BeforeEach
    void setUp() {
        repository = mock(BatchJobExecutionRepository.class);
        when(repository.save(any(BatchJobExecution.class))).thenAnswer(inv -> {
            last = inv.getArgument(0);
            saved.add(last.getJobName() + ":" + last.getStatus());
            return last;
        });
    }

    @SuppressWarnings("unchecked")
    private <T> T monitored(T target) {
        AspectJProxyFactory factory = new AspectJProxyFactory(target);
        factory.setProxyTargetClass(true);
        factory.addAspect(new ScheduledJobMonitorAspect(repository));
        return (T) factory.getProxy();
    }

    @Test
    @DisplayName("재현: 실행 시각이 둘인 작업도 시작(RUNNING)·끝(SUCCESS)을 기록한다 — 하나인 작업과 똑같이")
    void recordsJobsWithSeveralRunTimes() {
        Jobs jobs = monitored(new Jobs());

        jobs.once();
        jobs.twice();
        jobs.notScheduled();

        assertThat(saved).containsExactly("Once:RUNNING", "Once:SUCCESS", "Twice:RUNNING", "Twice:SUCCESS");
    }

    @Test
    @DisplayName("재현: 실행 시각이 둘인 작업이 실패하면 사유와 함께 FAILED 로 남고, 예외는 그대로 스케줄러로 올라간다")
    void recordsFailureOfJobsWithSeveralRunTimes() {
        Jobs jobs = monitored(new Jobs());

        assertThatThrownBy(jobs::twiceButFails).isInstanceOf(IllegalStateException.class);

        assertThat(saved).containsExactly("Twice But Fails:RUNNING", "Twice But Fails:FAILED");
        assertThat(last.getErrorMessage()).isEqualTo("목록을 내지 못했다");
    }

    @Test
    @DisplayName("이 서버의 예약 작업은 실행 시각이 몇 개든 전부 기록 대상이다")
    void everyScheduledMethodInTheAppIsMatched() throws Exception {
        AspectJExpressionPointcut pointcut = new AspectJExpressionPointcut();
        pointcut.setExpression(ScheduledJobMonitorAspect.class
                .getMethod("monitorScheduledJob", ProceedingJoinPoint.class).getAnnotation(Around.class).value());

        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(Component.class));
        List<String> severalRunTimes = new ArrayList<>();
        List<String> missed = new ArrayList<>();
        for (BeanDefinition bean : scanner.findCandidateComponents("com.myplatform.backend")) {
            Class<?> type = Class.forName(bean.getBeanClassName(), false, getClass().getClassLoader());
            for (Method method : type.getDeclaredMethods()) {
                int runTimes = method.getAnnotationsByType(Scheduled.class).length;
                if (runTimes == 0) continue;
                String name = type.getSimpleName() + "." + method.getName();
                if (runTimes > 1) severalRunTimes.add(name);
                if (!pointcut.matches(method, type)) missed.add(name);
            }
        }

        // 하루에 여러 번 도는 작업이 실제로 검사에 들어갔는지(목록이 비면 아래 단언은 아무것도 말하지 않는다)
        assertThat(severalRunTimes).contains(
                "RecommendationService.saveIntradaySnapshot", "LeaderStockService.scheduledRefresh",
                "LeaderStockService.catchUpOnStartup", "GoldPriceService.scheduledFetchGoldPrice",
                "SilverPriceService.scheduledFetchSilverPrice");
        assertThat(missed).isEmpty();
    }

    // ==================== 금·은 시세 — 실패를 삼키지 않는다 ====================

    private final RestTemplate restTemplate = mock(RestTemplate.class);
    private final GoldPriceRepository goldRepository = mock(GoldPriceRepository.class);
    private final SilverPriceRepository silverRepository = mock(SilverPriceRepository.class);

    private GoldPriceService gold(String apiKey) {
        GoldPriceService service = new GoldPriceService(restTemplate, goldRepository);
        ReflectionTestUtils.setField(service, "apiUrl", "https://example.test/XAU/KRW");
        ReflectionTestUtils.setField(service, "apiKey", apiKey);
        ReflectionTestUtils.setField(service, "gramPerDon", new BigDecimal("3.75"));
        return service;
    }

    private SilverPriceService silver(String apiKey) {
        SilverPriceService service = new SilverPriceService(restTemplate, silverRepository);
        ReflectionTestUtils.setField(service, "apiUrl", "https://example.test/XAG/KRW");
        ReflectionTestUtils.setField(service, "apiKey", apiKey);
        ReflectionTestUtils.setField(service, "gramPerDon", new BigDecimal("3.75"));
        return service;
    }

    private void apiAnswers(GoldApiResponse body) {
        when(restTemplate.exchange(anyString(), eq(HttpMethod.GET), any(), eq(GoldApiResponse.class)))
                .thenReturn(ResponseEntity.ok(body));
    }

    private void apiTimesOut() {
        when(restTemplate.exchange(anyString(), eq(HttpMethod.GET), any(), eq(GoldApiResponse.class)))
                .thenThrow(new ResourceAccessException("Read timed out"));
    }

    @Test
    @DisplayName("금·은 시세를 받지 못한 회차는 '성공'이 아니라 사유와 함께 FAILED 로 남는다")
    void metalPriceFailureIsRecordedAsFailed() {
        apiTimesOut();

        assertThatThrownBy(() -> monitored(gold("key")).scheduledFetchGoldPrice());
        assertThat(last.getErrorMessage()).contains("금 시세").contains("Read timed out");
        assertThatThrownBy(() -> monitored(silver("key")).scheduledFetchSilverPrice());
        assertThat(last.getErrorMessage()).contains("은 시세").contains("Read timed out");

        assertThat(saved).containsExactly(
                "Scheduled Fetch Gold Price:RUNNING", "Scheduled Fetch Gold Price:FAILED",
                "Scheduled Fetch Silver Price:RUNNING", "Scheduled Fetch Silver Price:FAILED");
    }

    @Test
    @DisplayName("출처가 오류로 답했거나(한도 초과 등) 키가 없어 부르지 못한 회차도 FAILED 다")
    void metalPriceErrorAnswerAndMissingKeyAreFailures() {
        GoldApiResponse quota = new GoldApiResponse();
        quota.setError("Monthly API quota exceeded");
        apiAnswers(quota);

        assertThatThrownBy(() -> gold("key").scheduledFetchGoldPrice()).hasMessageContaining("Monthly API quota exceeded");
        assertThatThrownBy(() -> silver("key").scheduledFetchSilverPrice()).hasMessageContaining("Monthly API quota exceeded");
        assertThatThrownBy(() -> gold(" ").scheduledFetchGoldPrice()).hasMessageContaining("API 키");
        assertThatThrownBy(() -> silver(null).scheduledFetchSilverPrice()).hasMessageContaining("API 키");
    }

    @Test
    @DisplayName("시세를 받으면 SUCCESS 다")
    void metalPriceSuccessIsRecordedAsSuccess() {
        GoldApiResponse ok = new GoldApiResponse();
        ok.setPriceGram24k(new BigDecimal("181985.12"));
        apiAnswers(ok);

        monitored(gold("key")).scheduledFetchGoldPrice();
        monitored(silver("key")).scheduledFetchSilverPrice();

        assertThat(saved).containsExactly(
                "Scheduled Fetch Gold Price:RUNNING", "Scheduled Fetch Gold Price:SUCCESS",
                "Scheduled Fetch Silver Price:RUNNING", "Scheduled Fetch Silver Price:SUCCESS");
    }

    @Test
    @DisplayName("부팅 때 첫 수집과 화면 조회는 실패해도 던지지 않는다 — 시세 하나 때문에 서버가 못 뜨거나 화면이 깨지지 않게")
    void bootAndScreenReadsDoNotThrow() {
        apiTimesOut();
        when(goldRepository.findTopByOrderByFetchedAtDesc()).thenReturn(Optional.empty());
        when(silverRepository.findTopByOrderByFetchedAtDesc()).thenReturn(Optional.empty());

        assertThatCode(() -> {
            GoldPriceService gold = gold("key");
            gold.init();
            assertThat(gold.getGoldPrice()).isNull();
            SilverPriceService silver = silver("key");
            silver.init();
            assertThat(silver.getSilverPrice()).isNull();
        }).doesNotThrowAnyException();
    }
}
