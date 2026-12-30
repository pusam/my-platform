package com.myplatform.backend.service;

import com.myplatform.backend.repository.EarningsDisclosureRepository;
import com.myplatform.backend.repository.StockWatchlistRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 실적공시 목록을 얼마나 되돌아보고 받는가(2026-12-30).
 *
 * <p>재현(운영): 08:00·16:30 회차마다 석 달 치 전체 공시(1,000쪽쯤)를 처음부터 다시 받아 9분 반이 걸렸다 — 새 공시는 앞쪽 몇 쪽에 다 있는데,
 * 원문 읽기와 목록 회사의 실적 알림이 그 뒤에 이어져 매번 그만큼 늦게 나갔다.
 */
class EarningsDisclosureWindowTest {

    private static final DateTimeFormatter YMD = DateTimeFormatter.BASIC_ISO_DATE;

    private final EarningsDisclosureRepository repository = mock(EarningsDisclosureRepository.class);
    private final RestTemplate rest = mock(RestTemplate.class);

    /** 두 시장을 부를 때의 (시작일, 종료일) 사이 날수. */
    private List<Long> daysAsked() {
        var service = new EarningsDisclosureService(repository, mock(StockWatchlistRepository.class), mock(GeminiService.class));
        ReflectionTestUtils.setField(service, "dartApiKey", "test");
        ReflectionTestUtils.setField(service, "restTemplate", rest);
        when(rest.getForEntity(anyString(), eq(String.class)))
                .thenReturn(ResponseEntity.ok("{\"status\":\"013\",\"message\":\"조회된 데이타가 없습니다.\"}"));

        service.collectEarningsDisclosures();

        ArgumentCaptor<String> urls = ArgumentCaptor.forClass(String.class);
        verify(rest, times(2)).getForEntity(urls.capture(), eq(String.class));
        return urls.getAllValues().stream().map(u -> UriComponentsBuilder.fromUriString(u).build().getQueryParams())
                .map(q -> ChronoUnit.DAYS.between(LocalDate.parse(q.getFirst("bgn_de"), YMD), LocalDate.parse(q.getFirst("end_de"), YMD)))
                .toList();
    }

    @Test
    @DisplayName("재현: 날마다 받는 회차는 최근 14일만 본다")
    void dailyRunLooksBackTwoWeeks() {
        when(repository.findLatestRceptDt()).thenReturn(LocalDate.now().minusDays(1).format(YMD));

        assertThat(daysAsked()).containsExactly(14L, 14L);
    }

    @Test
    @DisplayName("처음이면 석 달을 통째로 받는다")
    void firstRunTakesThreeMonths() {
        when(repository.findLatestRceptDt()).thenReturn(null);

        assertThat(daysAsked()).allMatch(d -> d >= 89 && d <= 92);
    }

    @Test
    @DisplayName("오래 멈춰 있었으면(저장된 마지막 공시가 14일보다 오래됨) 석 달 — 긴 연휴는 14일 안이다")
    void longGapTakesThreeMonths() {
        LocalDate today = LocalDate.of(2027, 2, 10);   // 설 연휴 뒤 첫 거래일
        assertThat(EarningsDisclosureService.firstDay(today, "20270205")).isEqualTo("2027-01-27");
        assertThat(EarningsDisclosureService.firstDay(today, "20270127")).as("경계 — 그날 것부터 다시 받는다").isEqualTo("2027-01-27");
        assertThat(EarningsDisclosureService.firstDay(today, "20270126")).isEqualTo("2026-11-10");
        assertThat(EarningsDisclosureService.firstDay(today, null)).isEqualTo("2026-11-10");
    }
}
