package com.myplatform.backend.listperformance;

import com.myplatform.backend.listperformance.ListPerformance.Horizon;
import com.myplatform.backend.listperformance.ListPerformanceStore.Report;
import com.myplatform.backend.service.RedisCacheService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ListPerformanceStoreTest {

    @Test
    @DisplayName("재시작 뒤에도 Redis 에 적은 글에서 그대로 되읽는다 — 아직 결과가 없는 기간(값 모름)까지")
    @SuppressWarnings("unchecked")
    void survivesTheRealRedisFormat() {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(template.opsForValue()).thenReturn(ops);
        Report original = new Report(LocalDate.of(2026, 12, 28), List.of(
                new Horizon(20, 26, 15, 2, new BigDecimal("0.28"), new BigDecimal("-0.58"), new BigDecimal("-4.97"),
                        LocalDate.of(2026, 10, 13), LocalDate.of(2026, 11, 25), LocalDate.of(2026, 11, 11)),
                new Horizon(60, 0, 0, 0, null, null, null, null, null, LocalDate.of(2027, 1, 11))));
        new ListPerformanceStore(new RedisCacheService(template)).put("value-0", original);
        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(ops).set(anyString(), json.capture(), any(Duration.class));
        when(ops.get(anyString())).thenReturn(json.getValue());

        assertThat(new ListPerformanceStore(new RedisCacheService(template)).get("value-0")).isEqualTo(original);
    }

    @Test
    @DisplayName("잰 적이 없으면 null")
    void unknownListIsNull() {
        assertThat(new ListPerformanceStore(mock(RedisCacheService.class)).get("value-0")).isNull();
    }
}
