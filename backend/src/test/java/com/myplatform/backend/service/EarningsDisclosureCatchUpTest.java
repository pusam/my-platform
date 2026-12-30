package com.myplatform.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.myplatform.backend.repository.EarningsDisclosureRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 오래 멈춘 뒤 석 달치 실적공시를 받다 끊기면 다음 회차도 석 달을 받는다(2026-12-30 재검토).
 *
 * <p>재현: DART 는 새 공시부터 준다. 첫 쪽만 받고 끊겨도 '저장된 마지막 공시'는 오늘이라, 다음 회차는 다 따라잡은 줄 알고 14일만 받았다 —
 * 멈춰 있던 동안의 실적 공시는 끝내 비었다.
 */
class EarningsDisclosureCatchUpTest {

    private static final DateTimeFormatter DAY = DateTimeFormatter.BASIC_ISO_DATE;

    private final EarningsDisclosureRepository repo = mock(EarningsDisclosureRepository.class);
    private final RestTemplate rest = mock(RestTemplate.class);
    private final List<String> asked = new ArrayList<>();
    private final Map<String, Object> memory = new HashMap<>();
    private String failingPage = "none";

    private EarningsDisclosureService service() {
        RedisCacheService redis = mock(RedisCacheService.class);
        when(redis.get(anyString(), anyString(), eq(String.class))).thenAnswer(i -> memory.get((String) i.getArgument(1)));
        doAnswer(i -> memory.put(i.getArgument(1), i.getArgument(2))).when(redis).put(anyString(), anyString(), any(), any());
        doAnswer(i -> memory.remove((String) i.getArgument(1))).when(redis).evict(anyString(), anyString());
        EarningsDisclosureService service = mock(EarningsDisclosureService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(service, "redisCacheService", redis);
        ReflectionTestUtils.setField(service, "dartApiKey", "k");
        ReflectionTestUtils.setField(service, "earningsRepository", repo);
        ReflectionTestUtils.setField(service, "restTemplate", rest);
        ReflectionTestUtils.setField(service, "objectMapper", new ObjectMapper());
        when(rest.getForEntity(anyString(), eq(String.class))).thenAnswer(i -> {
            String url = i.getArgument(0);
            asked.add(url.replaceAll(".*bgn_de=(\\d{8}).*corp_cls=(.).*page_no=(\\d+).*", "$1 $2$3"));
            if (url.contains(failingPage)) throw new ResourceAccessException("timeout");
            return ResponseEntity.ok("{\"status\":\"000\",\"total_page\":2,\"list\":[]}");
        });
        return service;
    }

    @Test
    @DisplayName("재현: 석 달치를 받다 끊기면 다음 회차도 석 달 — 다 받은 뒤에야 14일")
    void keepsCatchingUpUntilWhole() {
        LocalDate today = LocalDate.now();
        String quarter = today.minusMonths(3).format(DAY), recent = today.minusDays(EarningsDisclosureService.LOOKBACK_DAYS).format(DAY);
        EarningsDisclosureService service = service();
        when(repo.findLatestRceptDt()).thenReturn(today.minusDays(30).format(DAY));
        failingPage = "corp_cls=Y&page_no=2";
        service.collectEarningsDisclosures();
        assertThat(asked).containsExactly(quarter + " Y1", quarter + " Y2", quarter + " K1", quarter + " K2");

        asked.clear();
        failingPage = "none";
        when(repo.findLatestRceptDt()).thenReturn(today.format(DAY));   // 첫 쪽만 받았는데도 '마지막 공시'는 오늘이다
        service = service();                                            // 그 사이 서버가 다시 떴어도 잊지 않는다
        service.collectEarningsDisclosures();
        assertThat(asked).as("끊긴 석 달을 다시").contains(quarter + " Y1", quarter + " Y2").noneMatch(a -> a.startsWith(recent));

        asked.clear();
        service.collectEarningsDisclosures();
        assertThat(asked).as("다 받았으니 14일").allMatch(a -> a.startsWith(recent)).hasSize(4);
    }

    @Test
    @DisplayName("평소 회차(14일)가 끊겨도 다음은 14일이다 — 그 안은 다시 받는다")
    void ordinaryRunStaysShort() {
        LocalDate today = LocalDate.now();
        String recent = today.minusDays(EarningsDisclosureService.LOOKBACK_DAYS).format(DAY);
        EarningsDisclosureService service = service();
        when(repo.findLatestRceptDt()).thenReturn(today.format(DAY));
        failingPage = "corp_cls=K&page_no=1";
        service.collectEarningsDisclosures();
        service.collectEarningsDisclosures();
        assertThat(asked).allMatch(a -> a.startsWith(recent));
        assertThat(memory).isEmpty();
    }
}
