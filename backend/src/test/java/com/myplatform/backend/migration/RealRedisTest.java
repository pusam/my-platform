package com.myplatform.backend.migration;

import com.myplatform.backend.config.RedisCacheConfig;
import com.myplatform.backend.service.RedisCacheService;
import com.myplatform.backend.service.SchedulerLockService;
import com.myplatform.jwtredis.config.RedisConfig;
import com.myplatform.jwtredis.service.RedisTokenService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 진짜 Redis 에 붙어 우리가 쓰는 명령이 그대로 도는지(2026-12-30). 다른 시험은 Redis 를 목으로 바꾼다 — 드라이버(Lettuce)가 6 에서 7 로 바뀌는
 * 판올림에서 로그인·스케줄러 잠금·캐시가 깨져도 배포한 뒤에야 알게 된다. 연결은 운영과 같은 자동 설정과 비밀번호로 한다(docker-compose.yml).
 */
@Tag("migration")
@Testcontainers
class RealRedisTest {

    private static final String PASSWORD = "test-only";

    @Container
    @SuppressWarnings("resource")
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withCommand("redis-server", "--requirepass", PASSWORD).withExposedPorts(6379);

    record Seen(String code, LocalDate day) {
    }

    private void withRedis(java.util.function.Consumer<org.springframework.context.ApplicationContext> check) {
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(DataRedisAutoConfiguration.class))
                .withUserConfiguration(RedisConfig.class, RedisCacheConfig.class)
                .withPropertyValues("cache.redis.enabled=true", "spring.data.redis.host=" + REDIS.getHost(),
                        "spring.data.redis.port=" + REDIS.getMappedPort(6379), "spring.data.redis.password=" + PASSWORD)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    check.accept(context);
                });
    }

    @Test
    @DisplayName("스케줄러 잠금은 한 번만 잡히고, 풀거나 시간이 지나면 다시 잡힌다")
    void schedulerLock() {
        withRedis(context -> {
            SchedulerLockService lock = new SchedulerLockService(context.getBean("cacheRedisTemplate", StringRedisTemplate.class));
            assertThat(lock.tryLock("job", Duration.ofMinutes(5))).isTrue();
            assertThat(lock.tryLock("job", Duration.ofMinutes(5))).isFalse();
            lock.release("job");
            assertThat(lock.tryLock("job", Duration.ofMillis(200))).isTrue();
            // 한 번만 재지 않는다 — 도커 가상머신의 시계가 뒤로 맞춰지면 0.2초 잠금도 그만큼 더 남는다(2026-12-30 에 한 번 실패)
            boolean again = false;
            for (int i = 0; i < 100 && !again; i++) {
                pause(100);
                again = lock.tryLock("job", Duration.ofMinutes(5));
            }
            assertThat(again).as("시간이 지난 잠금").isTrue();
        });
    }

    @Test
    @DisplayName("캐시는 넣은 그대로 나오고, 한 이름의 것만 통째로 지워진다")
    void cache() {
        withRedis(context -> {
            RedisCacheService cache = new RedisCacheService(context.getBean("cacheRedisTemplate", StringRedisTemplate.class));
            Seen samsung = new Seen("005930", LocalDate.of(2027, 1, 4));
            cache.put("a", "한글 키", samsung, Duration.ofMinutes(5));
            cache.put("a", "2", samsung, Duration.ofMinutes(5));
            cache.put("b", "1", List.of("삼성전자"), Duration.ofMinutes(5));
            assertThat(cache.get("a", "한글 키", Seen.class)).isEqualTo(samsung);
            assertThat(cache.get("a", "없음", Seen.class)).isNull();
            cache.evictAll("a");
            assertThat(cache.get("a", "한글 키", Seen.class)).isNull();
            assertThat(cache.get("b", "1", List.class)).isEqualTo(List.of("삼성전자"));
        });
    }

    @Test
    @DisplayName("로그인 토큰은 기기마다 따로 남고, 계정을 잠그면 모두 사라진다")
    void loginTokens() {
        withRedis(context -> {
            @SuppressWarnings("unchecked")
            RedisTokenService tokens = new RedisTokenService(context.getBean("redisTemplate", org.springframework.data.redis.core.RedisTemplate.class));
            tokens.saveRefreshToken("user", "phone", "t1", 60_000);
            tokens.saveRefreshToken("user", "pc", "t2", 60_000);
            tokens.savePreviousRefreshToken("user", "pc", "t0", 60_000);
            assertThat(tokens.getRefreshToken("user", "phone")).isEqualTo("t1");
            tokens.deleteRefreshToken("user", "phone");
            assertThat(tokens.getRefreshToken("user", "phone")).isNull();
            assertThat(tokens.getRefreshToken("user", "pc")).as("다른 기기는 그대로").isEqualTo("t2");
            assertThat(tokens.getPreviousRefreshToken("user", "pc")).isEqualTo("t0");
            tokens.deleteAllRefreshTokens("user");
            assertThat(tokens.getRefreshToken("user", "pc")).isNull();
            assertThat(tokens.getPreviousRefreshToken("user", "pc")).isNull();
        });
    }

    private static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
