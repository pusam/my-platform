package com.myplatform.backend.service;

import com.myplatform.backend.dto.StockPriceDto;
import com.myplatform.backend.repository.UserRepository;
import com.myplatform.backend.service.RecommendationService.RecommendationDto;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 매수 후보 가격 도달 알림(5분 주기)은 종목·임계마다 하루 한 번이다 — 서버가 재시작해도(2026-12-22).
 *
 * <p>재현 ①: '오늘 보낸 임계' 기억이 프로세스 메모리에만 있어, 배포로 서버가 다시 뜨면 그날 이미 보낸 알림이 다음 회차에 전부 다시
 * 나갔다. 운영 12/21 17:18 재시작 뒤 17:20 에 다섯 통(바이넥스 −3%·와이즈넛 +10%·삼성생명 +5% 등 — 모두 그날 아침·낮에 보낸 것),
 * 12/22 17:17 재시작 뒤에도 아침에 보낸 두 통이 다시 나갔다.
 *
 * <p>재현 ②: 한 번에 +10% 에 닿은 종목은 '+10% 도달' 다음 회차(5분 뒤)에 '+5% 도달'이 또 나갔다 — 가장 높은 임계만 기억해서다
 * (운영 12/21 09:05 와이즈넛 +10% → 09:10 +5%, 15:15 케이씨에스 +10% → 15:20 +5%).
 */
class RecommendationPriceAlertDedupTest {

    private static final String CODE = "232830";
    private static final String NAME = "아이티센피엔에스";
    private static final LocalDate DAY = LocalDate.of(2026, 12, 22);

    /** Redis 대신 — 재시작을 넘어 남는 저장소. */
    private final Map<String, String> redisStore = new HashMap<>();
    /** Redis 가 꺼진 서버를 흉내 낼 때 false. */
    private boolean redisUp = true;
    private final TelegramNotificationService telegram = mock(TelegramNotificationService.class);
    private final StockPriceService prices = mock(StockPriceService.class);

    // ==================== 재현 ====================

    @Test
    @DisplayName("재현: 재시작 뒤 첫 회차가 오늘 이미 보낸 알림을 다시 보내지 않는다")
    void doesNotRepeatAfterRestart() {
        rate(CODE, "6.2");
        bootedServer().checkRecommendationPriceTargets();
        assertThat(sent()).hasSize(1);
        assertThat(sent().get(0)).contains("전일 대비 +5% 도달", NAME, CODE);

        bootedServer().checkRecommendationPriceTargets();   // 배포로 서버가 다시 떴다 — 메모리는 비었다

        assertThat(sent()).hasSize(1);
        // 기억은 '날짜:종목코드' 키에 남는다 — 날짜가 키에 있어 다음 날엔 읽히지 않는다
        assertThat(redisStore).containsExactly(Map.entry("java:cache:recommendationPriceAlerted:2026-12-22:232830", "[5.0]"));
    }

    @Test
    @DisplayName("재현: 한 번에 +10% 에 닿았으면 '+10%' 한 통뿐이다 — 다음 회차에 '+5%' 가 뒤따라 나가지 않는다")
    void higherThresholdCoversLowerOnes() {
        RecommendationService server = bootedServer();
        rate(CODE, "12.4");
        server.checkRecommendationPriceTargets();
        assertThat(sent()).hasSize(1);
        assertThat(sent().get(0)).contains("전일 대비 +10% 도달");

        server.checkRecommendationPriceTargets();            // 5분 뒤 — 여전히 +12%
        rate(CODE, "6.0");
        server.checkRecommendationPriceTargets();            // +6% 로 내려왔다

        assertThat(sent()).hasSize(1);
    }

    @Test
    @DisplayName("재현: 한 번에 −5% 에 닿았으면 '−5%' 한 통뿐이다 — '−3%' 가 뒤따라 나가지 않는다")
    void lowerThresholdCoversHigherOnes() {
        RecommendationService server = bootedServer();
        rate(CODE, "-6.1");
        server.checkRecommendationPriceTargets();
        assertThat(sent()).hasSize(1);
        assertThat(sent().get(0)).contains("전일 대비 -5% 도달");

        server.checkRecommendationPriceTargets();
        rate(CODE, "-3.4");
        server.checkRecommendationPriceTargets();

        assertThat(sent()).hasSize(1);
    }

    // ==================== 그대로여야 하는 것 ====================

    @Test
    @DisplayName("재시작 너머로도 '+10% 를 보냈으면 +5% 는 안 보낸다'가 이어진다")
    void coveredThresholdsSurviveRestart() {
        rate(CODE, "12.4");
        bootedServer().checkRecommendationPriceTargets();
        assertThat(sent()).hasSize(1);

        rate(CODE, "6.0");
        bootedServer().checkRecommendationPriceTargets();

        assertThat(sent()).hasSize(1);
        assertThat(redisStore).containsValue("[5.0,10.0]");
    }

    @Test
    @DisplayName("단계가 오르면 종전대로 한 통 더 — +5% 뒤 +10%, −3% 뒤 −5% (재시작을 사이에 두어도)")
    void escalationStillAlerts() {
        rate(CODE, "5.5");
        bootedServer().checkRecommendationPriceTargets();
        rate(CODE, "10.2");
        RecommendationService afterRestart = bootedServer();
        afterRestart.checkRecommendationPriceTargets();
        afterRestart.checkRecommendationPriceTargets();

        assertThat(sent()).hasSize(2);
        assertThat(sent().get(0)).contains("전일 대비 +5% 도달");
        assertThat(sent().get(1)).contains("전일 대비 +10% 도달");

        rate(CODE, "-3.2");
        afterRestart.checkRecommendationPriceTargets();
        rate(CODE, "-5.4");
        afterRestart.checkRecommendationPriceTargets();
        afterRestart.checkRecommendationPriceTargets();

        assertThat(sent()).hasSize(4);
        assertThat(sent().get(2)).contains("전일 대비 -3% 도달");
        assertThat(sent().get(3)).contains("전일 대비 -5% 도달");
    }

    @Test
    @DisplayName("다음 날엔 다시 보낸다 — 어제의 기억이 오늘 알림을 막지 않는다(같은 프로세스든 재시작 뒤든)")
    void nextDayAlertsAgain() {
        RecommendationService server = bootedServer();
        rate(CODE, "6.2");
        server.checkRecommendationPriceTargets();
        assertThat(sent()).hasSize(1);

        doReturn(DAY.plusDays(1)).when(server).priceAlertDay();
        server.checkRecommendationPriceTargets();
        assertThat(sent()).hasSize(2);

        RecommendationService restarted = bootedServer();
        doReturn(DAY.plusDays(2)).when(restarted).priceAlertDay();
        restarted.checkRecommendationPriceTargets();
        assertThat(sent()).hasSize(3);
    }

    @Test
    @DisplayName("Redis 가 꺼져 있어도 알림은 나가고 한 프로세스 안에선 한 번이다 — 기억이 없다고 막지 않는다(종전 동작)")
    void worksWithoutRedis() {
        redisUp = false;
        RecommendationService server = bootedServer();
        rate(CODE, "6.2");

        assertThatCode(server::checkRecommendationPriceTargets).doesNotThrowAnyException();
        server.checkRecommendationPriceTargets();

        assertThat(sent()).hasSize(1);
        assertThat(redisStore).isEmpty();
    }

    @Test
    @DisplayName("임계에 닿지 않은 후보는 아무것도 남기지 않는다")
    void nothingBelowThreshold() {
        rate(CODE, "4.9");
        bootedServer().checkRecommendationPriceTargets();
        rate(CODE, "-2.9");
        bootedServer().checkRecommendationPriceTargets();

        assertThat(sent()).isEmpty();
        assertThat(redisStore).isEmpty();
    }

    // ==================== 도우미 ====================

    /** 새로 뜬 서버 — 메모리의 '오늘 보낸 임계'는 비어 있고, Redis 만 앞 프로세스와 같다. */
    private RecommendationService bootedServer() {
        RecommendationService service = mock(RecommendationService.class, CALLS_REAL_METHODS);
        MarketCalendarService calendar = mock(MarketCalendarService.class);
        when(calendar.isMarketClosed()).thenReturn(false);
        UserRepository users = mock(UserRepository.class);
        when(users.findByRole(anyString())).thenReturn(List.of());
        ReflectionTestUtils.setField(service, "marketCalendar", calendar);
        ReflectionTestUtils.setField(service, "stockPriceService", prices);
        ReflectionTestUtils.setField(service, "telegramService", telegram);
        ReflectionTestUtils.setField(service, "userRepository", users);
        ReflectionTestUtils.setField(service, "notificationService", mock(NotificationService.class));
        ReflectionTestUtils.setField(service, "priceAlertedToday", new ConcurrentHashMap<>());
        ReflectionTestUtils.setField(service, "redisCacheService", redisUp ? redis() : new RedisCacheService(null));
        doReturn(DAY).when(service).priceAlertDay();
        doReturn(new RecommendationService.Top5Response(
                List.of(RecommendationDto.builder().stockCode(CODE).stockName(NAME).totalScore(74).build()),
                "15:00 기준", true, Map.of())).when(service).getTop5();
        return service;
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

    private void rate(String code, String changeRate) {
        StockPriceDto live = new StockPriceDto();
        live.setChangeRate(new BigDecimal(changeRate));
        live.setCurrentPrice(new BigDecimal("12340"));
        when(prices.getStockPrices(anyList())).thenReturn(Map.of(code, live));
    }

    /** 지금까지 시그널 채널로 나간 글 — 차례대로. */
    private List<String> sent() {
        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(telegram, atLeast(0)).sendSignal(message.capture());
        return message.getAllValues();
    }
}
