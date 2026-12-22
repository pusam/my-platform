package com.myplatform.backend.service;

import com.myplatform.backend.dto.SectorRotationDto;
import com.myplatform.backend.service.RecommendationService.MarketRegime;
import com.myplatform.backend.service.RecommendationService.StockScore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 시장 국면 기억(hysteresis)은 같은 날 안에서만 쓴다 — 날이 바뀌면 새로 판정하고, 같은 날 재시작은 이어 간다(2026-12-23, 사용자 결정).
 *
 * <p>국면은 '오늘 전 종목 평균 등락률'로 판정하고(+1% 초과 강세·−1% 미만 약세), 임계 근처에서 회차마다 뒤집히지 않게 직전 회차의
 * 판정을 기억한다(강세였으면 −0.5% 까지 강세 유지). 그 기억이 프로세스 메모리 한 칸이라 두 가지가 어긋났다.
 *
 * <p>재현 ①: 기억이 날을 넘어갔다. 운영 12/21 은 평균 +1.72% 로 강세였고, 12/22 는 종일 −0.23~+0.29% 였는데도 '어제 강세였다'는
 * 기억으로 11:30·14:00·17:00 기록 회차까지 전부 강세로 채점했다(전 종목 섹터 +4). 등락률은 날마다 새 기준(전일 종가)에서 다시
 * 재는 값이라, 어제의 판정을 오늘의 흔들림 방지에 쓰면 다른 날의 값을 견주게 된다.
 *
 * <p>재현 ②: 기억이 재시작에 지워졌다. 12/22 17:17 배포로 서버가 다시 뜨자 17:20 평균 −0.27%(강세 기억이 있었다면 유지 구간)가
 * 보합으로 판정돼 상위 후보 점수가 68~74 → 63~68 로 내려갔다 — 배포한 날과 안 한 날의 채점 기준이 달랐다.
 */
class RegimeMemoryTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 21);
    private static final LocalDate NEXT_DAY = LocalDate.of(2026, 12, 22);

    /** Redis 대신 — 재시작을 넘어 남는 저장소. */
    private final Map<String, String> redisStore = new HashMap<>();
    /** Redis 가 꺼진 서버를 흉내 낼 때 false. */
    private boolean redisUp = true;
    private final SectorTradingService sector = mock(SectorTradingService.class);

    // ==================== 재현 ====================

    @Test
    @DisplayName("재현: 어제 강세였어도 오늘은 오늘 값으로 새로 판정한다 — 평균 +0.16% 는 강세가 아니라 보합")
    void bullMemoryDoesNotCrossDays() {
        RecommendationService server = bootedServer(DAY);
        assertThat(judge(server, "1.72")).isEqualTo(MarketRegime.BULL);

        doReturn(NEXT_DAY).when(server).regimeDay();   // 서버는 그대로 떠 있고 날만 바뀌었다

        assertThat(judge(server, "0.16")).isEqualTo(MarketRegime.SIDEWAYS);
        assertThat(judge(server, "-0.23")).isEqualTo(MarketRegime.SIDEWAYS);
        assertThat(judge(server, "0.29")).isEqualTo(MarketRegime.SIDEWAYS);
    }

    @Test
    @DisplayName("재현: 어제 약세였어도 오늘은 새로 판정한다 — 평균 +0.30% 는 약세가 아니라 보합")
    void bearMemoryDoesNotCrossDays() {
        RecommendationService server = bootedServer(DAY);
        assertThat(judge(server, "-3.11")).isEqualTo(MarketRegime.BEAR);

        doReturn(NEXT_DAY).when(server).regimeDay();

        assertThat(judge(server, "0.30")).isEqualTo(MarketRegime.SIDEWAYS);
    }

    @Test
    @DisplayName("재현: 같은 날 재시작해도 그날의 판정을 이어 간다 — 강세 뒤 +0.40% 는 재시작 뒤에도 강세")
    void sameDayRestartKeepsMemory() {
        assertThat(judge(bootedServer(DAY), "1.50")).isEqualTo(MarketRegime.BULL);

        RecommendationService restarted = bootedServer(DAY);   // 배포로 서버가 다시 떴다 — 메모리는 비었다

        assertThat(judge(restarted, "0.40")).isEqualTo(MarketRegime.BULL);
        // 기억은 날짜 키에 남는다 — 날짜가 키에 있어 다음 날엔 읽히지 않는다
        assertThat(redisStore).containsExactly(Map.entry("java:cache:recommendationRegime:2026-12-21", "\"BULL\""));
    }

    @Test
    @DisplayName("재현: 같은 날 재시작해도 약세 판정을 이어 간다 — 약세 뒤 +0.30% 는 재시작 뒤에도 약세")
    void sameDayRestartKeepsBearMemory() {
        assertThat(judge(bootedServer(DAY), "-1.40")).isEqualTo(MarketRegime.BEAR);

        assertThat(judge(bootedServer(DAY), "0.30")).isEqualTo(MarketRegime.BEAR);
    }

    // ==================== 그대로여야 하는 것 ====================

    @Test
    @DisplayName("같은 날 안의 흔들림 방지는 종전 그대로 — 강세는 −0.5% 까지, 약세는 +0.5% 까지 유지")
    void sameDayHysteresisUnchanged() {
        RecommendationService server = bootedServer(DAY);

        assertThat(judge(server, "0.90")).isEqualTo(MarketRegime.SIDEWAYS);
        assertThat(judge(server, "1.20")).isEqualTo(MarketRegime.BULL);
        assertThat(judge(server, "0.40")).isEqualTo(MarketRegime.BULL);
        assertThat(judge(server, "-0.49")).isEqualTo(MarketRegime.BULL);
        assertThat(judge(server, "-0.60")).isEqualTo(MarketRegime.SIDEWAYS);
        assertThat(judge(server, "-1.20")).isEqualTo(MarketRegime.BEAR);
        assertThat(judge(server, "0.49")).isEqualTo(MarketRegime.BEAR);
        assertThat(judge(server, "0.60")).isEqualTo(MarketRegime.SIDEWAYS);
        assertThat(judge(server, "-1.01")).isEqualTo(MarketRegime.BEAR);
        assertThat(judge(server, "1.01")).as("강한 반전은 한 번에").isEqualTo(MarketRegime.BULL);
    }

    @Test
    @DisplayName("다음 날 재시작한 서버도 새로 판정한다 — 어제 날짜에 남긴 기억을 읽지 않는다")
    void restartOnNextDayStartsFresh() {
        assertThat(judge(bootedServer(DAY), "1.72")).isEqualTo(MarketRegime.BULL);

        assertThat(judge(bootedServer(NEXT_DAY), "0.16")).isEqualTo(MarketRegime.SIDEWAYS);
    }

    @Test
    @DisplayName("재시작 뒤 이어받는 것은 그날의 마지막 판정이다 — 강세였다가 보합으로 내려온 날은 보합에서 잇는다")
    void restartContinuesFromLatestJudgment() {
        RecommendationService server = bootedServer(DAY);
        assertThat(judge(server, "1.50")).isEqualTo(MarketRegime.BULL);
        assertThat(judge(server, "-0.80")).isEqualTo(MarketRegime.SIDEWAYS);

        assertThat(judge(bootedServer(DAY), "0.40")).isEqualTo(MarketRegime.SIDEWAYS);
    }

    @Test
    @DisplayName("섹터 값을 못 받은 회차(UNKNOWN)는 기억을 건드리지 않고 남기지도 않는다")
    void unknownLeavesMemoryAlone() {
        RecommendationService server = bootedServer(DAY);
        assertThat(judgeWithoutSectorData(server)).isEqualTo(MarketRegime.UNKNOWN);
        assertThat(redisStore).isEmpty();

        assertThat(judge(server, "1.50")).isEqualTo(MarketRegime.BULL);
        assertThat(judgeWithoutSectorData(server)).isEqualTo(MarketRegime.UNKNOWN);
        assertThat(judge(server, "0.40")).isEqualTo(MarketRegime.BULL);
        assertThat(redisStore).containsValue("\"BULL\"");
    }

    @Test
    @DisplayName("Redis 가 꺼져 있어도 판정은 된다 — 한 프로세스 안에선 그날 기억이 이어지고, 재시작하면 새로 판정(종전 동작)")
    void worksWithoutRedis() {
        redisUp = false;
        RecommendationService server = bootedServer(DAY);

        assertThatCode(() -> judge(server, "1.50")).doesNotThrowAnyException();
        assertThat(judge(server, "0.40")).isEqualTo(MarketRegime.BULL);
        assertThat(judge(bootedServer(DAY), "0.40")).isEqualTo(MarketRegime.SIDEWAYS);
        assertThat(redisStore).isEmpty();
    }

    @Test
    @DisplayName("Redis 에 읽을 수 없는 값이 있으면 기억 없이 새로 판정한다 — 판정 자체가 UNKNOWN 으로 떨어지지 않는다")
    void garbageInRedisIsNoMemory() {
        redisStore.put("java:cache:recommendationRegime:2026-12-21", "\"STRONG\"");
        assertThat(judge(bootedServer(DAY), "0.40")).isEqualTo(MarketRegime.SIDEWAYS);

        redisStore.put("java:cache:recommendationRegime:2026-12-21", "{not json");
        assertThat(judge(bootedServer(DAY), "1.40")).isEqualTo(MarketRegime.BULL);

        redisStore.put("java:cache:recommendationRegime:2026-12-21", "\"UNKNOWN\"");
        assertThat(judge(bootedServer(DAY), "0.40")).isEqualTo(MarketRegime.SIDEWAYS);
    }

    // ==================== 도우미 ====================

    /** 새로 뜬 서버 — 메모리의 국면 기억은 초기값이고, Redis 만 앞 프로세스와 같다. */
    private RecommendationService bootedServer(LocalDate today) {
        RecommendationService service = mock(RecommendationService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(service, "sectorTradingService", sector);
        ReflectionTestUtils.setField(service, "redisCacheService", redisUp ? redis() : new RedisCacheService(null));
        // 목은 필드 초기화를 건너뛴다 — 실제 서버가 뜰 때의 초기값을 넣는다
        ReflectionTestUtils.setField(service, "lastRegime", MarketRegime.SIDEWAYS);
        doReturn(today).when(service).regimeDay();
        return service;
    }

    /** 전 종목 평균 등락률이 avgPct(%) 인 회차의 국면 판정. */
    private MarketRegime judge(RecommendationService server, String avgPct) {
        when(sector.getSectorRotation()).thenReturn(List.of(
                SectorRotationDto.builder().sectorCode("A").rawAvgChangeRate(new BigDecimal(avgPct)).build()));
        return ReflectionTestUtils.invokeMethod(server, "scoreSectorMomentum", new LinkedHashMap<String, StockScore>());
    }

    /** 섹터 값을 하나도 못 받은 회차. */
    private MarketRegime judgeWithoutSectorData(RecommendationService server) {
        when(sector.getSectorRotation()).thenReturn(List.of());
        return ReflectionTestUtils.invokeMethod(server, "scoreSectorMomentum", new LinkedHashMap<String, StockScore>());
    }

    /** 진짜 {@link RedisCacheService} — 직렬화까지 실제 경로로 지난다. 저장소만 맵이다. */
    @SuppressWarnings("unchecked")
    private RedisCacheService redis() {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(template.opsForValue()).thenReturn(ops);
        doAnswer(inv -> redisStore.put(inv.getArgument(0), inv.getArgument(1)))
                .when(ops).set(anyString(), anyString(), any(Duration.class));
        when(ops.get(any())).thenAnswer(inv -> redisStore.get(inv.<String>getArgument(0)));
        return new RedisCacheService(template);
    }
}
