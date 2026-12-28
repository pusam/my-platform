package com.myplatform.backend.service;

import com.myplatform.backend.entity.SignalOutcome;
import com.myplatform.backend.repository.SignalOutcomeRepository;
import com.myplatform.backend.repository.StockCatalystRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 강력매수 alpha 경보(리스크 채널)는 교정 D+3 값 · 현재 산식 표본으로 잰다(2026-10-19, 리뷰 에이전트 지적).
 *
 * <p>재현: 경보가 레거시 {@code alpha3d}(평가 배치가 돈 시점의 가격 — 정의가 흔들려 '방향은 맞다'조차 보장 못 하는 참고치)를
 * 표본 경계도 없이 평균내 "추천 산식이 시장 대비 underperform 중"이라고 보냈다. 게이트·화면(교정 D+3 기준)과 부호가 반대일 수 있었다.
 */
class SignalAlphaHealthTest {

    private SignalOutcomeRepository repo;
    private TelegramNotificationService telegram;
    private SignalSampleBoundary boundary;
    private SignalOutcomeService svc;

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider() {
        return mock(ObjectProvider.class);
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> providerOf(T bean) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(bean);
        return p;
    }

    private static SignalOutcome strongBuy(String code, String legacyAlpha, String d3Alpha) {
        return strongBuy(code, legacyAlpha, d3Alpha, 2);
    }

    private static SignalOutcome strongBuy(String code, String legacyAlpha, String d3Alpha, int daysAgo) {
        LocalDate d = LocalDate.now().minusDays(daysAgo);
        SignalOutcome s = SignalOutcome.builder()
                .signalType("STRONG_BUY").stockCode(code).stockName(code).signalDate(d)
                .priceAtSignal(new BigDecimal("10000")).signalScore(80)
                .alpha3d(new BigDecimal(legacyAlpha)).evaluatedAt(d.plusDays(3).atTime(19, 30))
                .d3Status("OK").d3PctChange(new BigDecimal("1.00")).d3Alpha(new BigDecimal(d3Alpha))
                .d3EvaluatedAt(d.plusDays(3).atTime(19, 45))
                .build();
        s.setCreatedAt(d.atTime(11, 30));
        return s;
    }

    @BeforeEach
    void setUp() {
        repo = mock(SignalOutcomeRepository.class);
        telegram = mock(TelegramNotificationService.class);
        boundary = mock(SignalSampleBoundary.class);
        when(boundary.current()).thenReturn(new SignalSampleBoundary.Boundary(
                LocalDate.now().minusDays(30), SignalSampleBoundary.Status.PROVISIONAL));
        svc = new SignalOutcomeService(repo, mock(StockPriceService.class), mock(StockCatalystRepository.class),
                provider(), provider(), provider(), provider(), provider(), provider(),
                providerOf(telegram), provider(), provider(), provider(), provider(), providerOf(boundary));
    }

    @Test
    @DisplayName("재현: 레거시 alpha 가 +여도 교정 D+3 alpha 평균이 −면 경보 — 게이트·화면과 같은 정의")
    void alertUsesCorrectedAlpha() {
        when(repo.averageAlphaSince(any(), any())).thenReturn(new BigDecimal("3.00"));   // 레거시 — 좋아 보인다
        when(repo.findD3OkSince(any(), anyString())).thenReturn(List.of(
                strongBuy("005930", "4.00", "-2.00", 5), strongBuy("000660", "2.00", "-1.00", 6),
                strongBuy("000660", "2.00", "-1.50", 7)));

        svc.checkStrongBuyAlphaHealth();

        verify(telegram).sendRisk(contains("-1.50"));
    }

    @Test
    @DisplayName("재현: 레거시 alpha 가 −여도 교정 값이 +면 경보하지 않는다")
    void noAlertWhenCorrectedPositive() {
        when(repo.averageAlphaSince(any(), any())).thenReturn(new BigDecimal("-3.00"));
        when(repo.findD3OkSince(any(), anyString())).thenReturn(List.of(strongBuy("005930", "-4.00", "1.20", 5),
                strongBuy("000660", "-4.00", "1.20", 6), strongBuy("035420", "-4.00", "1.20", 7)));

        svc.checkStrongBuyAlphaHealth();

        verify(telegram, never()).sendRisk(anyString());
    }

    @Test
    @DisplayName("표본 시작일이 미정이면 경보하지 않는다 — 현재 산식 표본이 없다(화면은 '검증 중')")
    void noAlertWhenBoundaryUnset() {
        when(boundary.current()).thenReturn(SignalSampleBoundary.Boundary.UNSET);
        when(repo.averageAlphaSince(any(), any())).thenReturn(new BigDecimal("-3.00"));

        svc.checkStrongBuyAlphaHealth();

        verify(telegram, never()).sendRisk(anyString());
    }

    @Test
    @DisplayName("재현(12/18): 하루치 1건 -0.21% 로 '산식이 시장보다 못하다'고 보내지 않는다 — 사흘치가 안 되면 판정하지 않는다")
    void oneSignalIsNotASample() {
        when(repo.findD3OkSince(any(), anyString())).thenReturn(List.of(strongBuy("028050", "0.10", "-0.21", 7)));

        svc.checkStrongBuyAlphaHealth();

        verify(telegram, never()).sendRisk(anyString());
    }

    @Test
    @DisplayName("재현(12/24): 최근 7일은 이틀치뿐이라 나쁜 이틀만 보였다 — 두 주를 보면 +라 보내지 않는다")
    void twoBadDaysInsideAGoodFortnight() {
        when(repo.findD3OkSince(any(), anyString())).thenReturn(List.of(
                strongBuy("092870", "0", "-17.59", 7), strongBuy("003670", "0", "-7.12", 6),
                strongBuy("456010", "0", "9.84", 9), strongBuy("218410", "0", "12.84", 10),
                strongBuy("347700", "0", "14.83", 13)));

        svc.checkStrongBuyAlphaHealth();

        verify(telegram, never()).sendRisk(anyString());
    }

    @Test
    @DisplayName("보낼 때는 어느 기록 몇 건·며칠치인지 말한다")
    void messageSaysWhichSignals() {
        LocalDate now = LocalDate.now();
        when(repo.findD3OkSince(any(), anyString())).thenReturn(List.of(
                strongBuy("005930", "0", "-2.00", 5), strongBuy("000660", "0", "-1.00", 5),
                strongBuy("000660", "0", "-3.00", 6), strongBuy("035420", "0", "-2.00", 8)));

        svc.checkStrongBuyAlphaHealth();

        ArgumentCaptor<String> sent = ArgumentCaptor.forClass(String.class);
        verify(telegram).sendRisk(sent.capture());
        assertTrue(sent.getValue().contains("4건(3거래일치)"), sent.getValue());
        assertTrue(sent.getValue().contains(md(now.minusDays(8)) + "~" + md(now.minusDays(5))), sent.getValue());
        assertTrue(sent.getValue().contains("-2.00%p"), sent.getValue());
    }

    @Test
    @DisplayName("같은 상태가 이어지면 이레에 한 번 — 회복했다가 다시 나빠지면 바로")
    void repeatsWeeklyWhileNegative() {
        List<SignalOutcome> bad = List.of(strongBuy("005930", "0", "-2.00", 5), strongBuy("000660", "0", "-1.00", 6),
                strongBuy("035420", "0", "-3.00", 7));
        List<SignalOutcome> good = List.of(strongBuy("005930", "0", "2.00", 5), strongBuy("000660", "0", "1.00", 6),
                strongBuy("035420", "0", "3.00", 7));
        LocalDate d = LocalDate.of(2026, 12, 28);
        when(repo.findD3OkSince(any(), anyString())).thenReturn(bad);

        svc.checkStrongBuyAlphaHealth(d);
        svc.checkStrongBuyAlphaHealth(d.plusDays(1));
        svc.checkStrongBuyAlphaHealth(d.plusDays(6));
        verify(telegram, times(1)).sendRisk(anyString());
        svc.checkStrongBuyAlphaHealth(d.plusDays(7));
        verify(telegram, times(2)).sendRisk(anyString());

        when(repo.findD3OkSince(any(), anyString())).thenReturn(good);
        svc.checkStrongBuyAlphaHealth(d.plusDays(8));
        when(repo.findD3OkSince(any(), anyString())).thenReturn(bad);
        svc.checkStrongBuyAlphaHealth(d.plusDays(9));
        verify(telegram, times(3)).sendRisk(anyString());
    }

    /** 재현(리뷰): 이레 간격을 메모리로만 기억해, 저녁에 배포해 재시작하면 같은 경보가 그날 19:30 에 또 나갔다. */
    @Test
    @DisplayName("재시작해도 이레 간격을 지킨다 — 회복하면 기억을 지운다")
    void repeatIntervalSurvivesRestart() {
        List<SignalOutcome> bad = List.of(strongBuy("005930", "0", "-2.00", 5), strongBuy("000660", "0", "-1.00", 6),
                strongBuy("035420", "0", "-3.00", 7));
        List<SignalOutcome> good = List.of(strongBuy("005930", "0", "2.00", 5), strongBuy("000660", "0", "1.00", 6),
                strongBuy("035420", "0", "3.00", 7));
        java.util.Map<String, Object> redis = new java.util.HashMap<>();
        LocalDate d = LocalDate.of(2026, 12, 28);
        when(repo.findD3OkSince(any(), anyString())).thenReturn(bad);

        restarted(redis).checkStrongBuyAlphaHealth(d);
        restarted(redis).checkStrongBuyAlphaHealth(d.plusDays(1));
        restarted(redis).checkStrongBuyAlphaHealth(d.plusDays(6));
        verify(telegram, times(1)).sendRisk(anyString());
        restarted(redis).checkStrongBuyAlphaHealth(d.plusDays(7));
        verify(telegram, times(2)).sendRisk(anyString());
        when(repo.findD3OkSince(any(), anyString())).thenReturn(good);
        restarted(redis).checkStrongBuyAlphaHealth(d.plusDays(8));
        when(repo.findD3OkSince(any(), anyString())).thenReturn(bad);
        restarted(redis).checkStrongBuyAlphaHealth(d.plusDays(9));
        verify(telegram, times(3)).sendRisk(anyString());
    }

    /** 새로 뜬 서버 — 메모리는 비어 있고 Redis 만 이어진다. */
    private SignalOutcomeService restarted(java.util.Map<String, Object> redis) {
        SignalOutcomeService s = new SignalOutcomeService(repo, mock(StockPriceService.class), mock(StockCatalystRepository.class),
                provider(), provider(), provider(), provider(), provider(), provider(),
                providerOf(telegram), provider(), provider(), provider(), provider(), providerOf(boundary));
        RedisCacheService cache = mock(RedisCacheService.class);
        org.mockito.Mockito.doAnswer(i -> redis.put(i.getArgument(0) + ":" + i.getArgument(1), i.getArgument(2)))
                .when(cache).put(anyString(), anyString(), any(), any());
        org.mockito.Mockito.doAnswer(i -> redis.remove(i.getArgument(0) + ":" + i.getArgument(1)))
                .when(cache).evict(anyString(), anyString());
        org.mockito.Mockito.doAnswer(i -> redis.get(i.getArgument(0) + ":" + i.getArgument(1)))
                .when(cache).get(anyString(), anyString(), org.mockito.ArgumentMatchers.<Class<Object>>any());
        org.springframework.test.util.ReflectionTestUtils.setField(s, "redisCacheService", cache);
        return s;
    }

    private static String md(LocalDate d) {
        return d.format(java.time.format.DateTimeFormatter.ofPattern("MM/dd"));
    }
}
