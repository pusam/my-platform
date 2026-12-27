package com.myplatform.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.myplatform.backend.entity.InvestorIntradaySnapshot;
import com.myplatform.backend.repository.AlertHistoryRepository;
import com.myplatform.backend.repository.InvestorIntradaySnapshotRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 장중 수급 '변화량'은 새로 산 만큼이다 — 주가가 움직여 늘어난 금액이 아니다(2026-12-24).
 *
 * <p>KIS 가집계의 순매수 금액은 '집계된 주수 × 지금 주가'라, 집계가 새로 들어오지 않아도 주가가 오르면 금액이 는다.
 * 그 차이를 '최근 +N억'으로 읽어 12/23 삼성전자 쌍끌이 알림이 14:52·15:32·16:12 에 세 번 나갔다(주수는 14:20 부터 그대로).
 * 운영 23거래일 재현: 알림 985건 중 128건이 이런 것이고, 그 30분 재발송 금지 때문에 진짜 유입 13건이 빠졌다.
 */
class InvestorSurgeNewBuyingTest {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private final ObjectMapper om = new ObjectMapper();
    private final InvestorIntradaySnapshotRepository snapshots = mock(InvestorIntradaySnapshotRepository.class);
    private final KoreaInvestmentService kis = mock(KoreaInvestmentService.class);
    private final TelegramNotificationService telegram = mock(TelegramNotificationService.class);
    private final AlertHistoryRepository history = mock(AlertHistoryRepository.class);

    @SuppressWarnings("unchecked")
    private InvestorSurgeService serviceAt(int hour, int minute) {
        SchedulerLockService lock = mock(SchedulerLockService.class);
        when(lock.tryLock(anyString(), any(Duration.class))).thenReturn(true);
        when(telegram.isEnabled()).thenReturn(true);
        when(snapshots.saveAll(any())).thenAnswer(inv -> inv.getArgument(0));
        when(snapshots.findLatestSnapshotTime(any(), any())).thenReturn(Optional.empty());
        return new InvestorSurgeService(snapshots, history, kis, telegram,
                mock(StockPriceService.class), mock(RedisCacheService.class), lock,
                (ObjectProvider<SignalOutcomeService>) mock(ObjectProvider.class),
                Clock.fixed(LocalDateTime.of(2026, 12, 23, hour, minute).atZone(KST).toInstant(), KST),
                new MarketCalendarService());
    }

    private static InvestorIntradaySnapshot snap(String type, String netEok, String price) {
        return InvestorIntradaySnapshot.builder().stockCode("005930").stockName("삼성전자").investorType(type).rankNum(1)
                .netBuyAmount(new BigDecimal(netEok)).currentPrice(price == null ? null : new BigDecimal(price)).build();
    }

    /** 직전 스냅샷과 이번 KIS 응답(백만원)을 놓는다. */
    private void given(LocalTime prevTime, String type, String code, String prevEok, String prevPrice, String nowMillion, String nowPrice) {
        when(snapshots.findPreviousSnapshotTime(any(), eq(type), any())).thenReturn(Optional.of(prevTime));
        when(snapshots.findBySnapshotDateAndSnapshotTimeAndInvestorTypeOrderByRankNumAsc(any(), eq(prevTime), eq(type)))
                .thenReturn(List.of(snap(type, prevEok, prevPrice)));
        ObjectNode resp = om.createObjectNode();
        resp.put("rt_cd", "0");
        ArrayNode output = resp.putArray("output");
        ObjectNode item = output.addObject();
        item.put("mksc_shrn_iscd", "005930");
        item.put("hts_kor_isnm", "삼성전자");
        item.put("FOREIGN".equals(type) ? "frgn_ntby_tr_pbmn" : "orgn_ntby_tr_pbmn", nowMillion);
        item.put("stck_prpr", nowPrice);
        item.put("prdy_ctrt", "1.01");
        when(kis.getForeignInstitutionTotal(eq(code), anyBoolean(), anyBoolean())).thenReturn(resp);
    }

    @Test
    @DisplayName("주수가 그대로면 변화는 0 — 주가가 올라 금액만 는 것은 새 매수가 아니다(12/23 삼성전자 실제 값)")
    void priceDriftIsNotNewBuying() {
        assertThat(InvestorSurgeService.newBuying(snap("FOREIGN", "2141.30", "180700"), snap("FOREIGN", "2135.37", "180200")))
                .isEqualByComparingTo("0");
        assertThat(InvestorSurgeService.newBuying(snap("FOREIGN", "2138.93", "180500"), snap("FOREIGN", "2157.89", "182100")))
                .isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("새 집계가 들어온 회차는 늘어난 주수만큼을 지금 주가로 — 판 것이면 음수다")
    void newTallyIsMeasuredAtTheCurrentPrice() {
        // 09:40 1,453.31억(184,900원) → 09:50 2,131.19억(184,200원): 금액 차이는 677.88 이지만 주가가 내린 몫 5.50 을 되돌려야 한다
        assertThat(InvestorSurgeService.newBuying(snap("FOREIGN", "2131.19", "184200"), snap("FOREIGN", "1453.31", "184900")))
                .isEqualByComparingTo("683.38");
        assertThat(InvestorSurgeService.newBuying(snap("FOREIGN", "2138.93", "180500"), snap("FOREIGN", "2805.50", "181000")).signum())
                .isNegative();
    }

    @Test
    @DisplayName("가격을 모르면 주가 몫을 떼어 낼 수 없다 — 종전처럼 금액 차이다")
    void unknownPriceFallsBackToTheAmountDifference() {
        assertThat(InvestorSurgeService.newBuying(snap("FOREIGN", "120.00", null), snap("FOREIGN", "100.00", "1000")))
                .isEqualByComparingTo("20.00");
        assertThat(InvestorSurgeService.newBuying(snap("FOREIGN", "120.00", "1000"), snap("FOREIGN", "100.00", "0")))
                .isEqualByComparingTo("20.00");
    }

    @Test
    @DisplayName("집계가 멈춘 저녁에는 주가가 올라도 수급 급증 알림을 보내지 않고, 저장하는 변화량도 0 이다")
    void noAlertWhenOnlyThePriceMoved() {
        InvestorSurgeService service = serviceAt(16, 12);
        given(LocalTime.of(16, 0), "FOREIGN", "1", "2141.30", "180700", "214604", "181100");
        given(LocalTime.of(16, 0), "INSTITUTION", "2", "686.66", "180700", "68818", "181100");

        service.collectIntradaySnapshot();

        verify(telegram, never()).sendSignal(anyString());
        ArgumentCaptor<List<InvestorIntradaySnapshot>> saved = ArgumentCaptor.captor();
        verify(snapshots, org.mockito.Mockito.times(2)).saveAll(saved.capture());
        assertThat(saved.getAllValues()).allSatisfy(rows ->
                assertThat(rows.get(0).getAmountChange()).isEqualByComparingTo("0"));
    }

    @Test
    @DisplayName("새 매수가 들어오면 알린다 — 추천 등급('강력 매수')이 아니라 가집계라고 말하고, 판 쪽은 부호 하나로 적는다")
    void realInflowIsAlertedHonestly() {
        InvestorSurgeService service = serviceAt(11, 2);
        given(LocalTime.of(10, 50), "FOREIGN", "1", "2096.48", "181200", "289514", "181400");
        given(LocalTime.of(10, 50), "INSTITUTION", "2", "253.68", "181200", "24000", "181400");

        service.collectIntradaySnapshot();

        ArgumentCaptor<String> sent = ArgumentCaptor.forClass(String.class);
        verify(telegram).sendSignal(sent.capture());
        assertThat(sent.getValue()).contains("삼성전자", "쌍끌이", "가집계").doesNotContain("강력 매수").doesNotContain("+-");
        assertThat(sent.getValue()).contains("외국인 2,895억 (+796억)").contains("기관 240억 (-14억)");
    }

    @Test
    @DisplayName("한쪽만 산 종목(단독 100억·새 매수 10억 이상) 알림도 가집계라고 말한다")
    void singleInvestorAlertSaysItIsATally() {
        InvestorSurgeService service = serviceAt(14, 22);
        given(LocalTime.of(14, 10), "FOREIGN", "1", "240.00", "100000", "36000", "100000");
        when(snapshots.findPreviousSnapshotTime(any(), eq("INSTITUTION"), any())).thenReturn(Optional.empty());

        service.collectIntradaySnapshot();

        ArgumentCaptor<String> sent = ArgumentCaptor.forClass(String.class);
        verify(telegram).sendSignal(sent.capture());
        assertThat(sent.getValue()).contains("수급 쏠림", "360억", "+120억", "가집계");
    }

    /** 한 회차에 여러 종목 — 직전 스냅샷(억)과 이번 KIS 응답(억)을 종목마다 놓는다. */
    private void givenMany(String type, String code, Object[]... rows) {
        LocalTime prevTime = LocalTime.of(14, 10);
        when(snapshots.findPreviousSnapshotTime(any(), eq(type), any())).thenReturn(Optional.of(prevTime));
        List<InvestorIntradaySnapshot> prev = new java.util.ArrayList<>();
        ObjectNode resp = om.createObjectNode();
        resp.put("rt_cd", "0");
        ArrayNode output = resp.putArray("output");
        for (Object[] r : rows) {
            prev.add(InvestorIntradaySnapshot.builder().stockCode((String) r[0]).stockName((String) r[1]).investorType(type).rankNum(1)
                    .netBuyAmount(new BigDecimal((int) r[2])).currentPrice(new BigDecimal("10000")).build());
            ObjectNode item = output.addObject();
            item.put("mksc_shrn_iscd", (String) r[0]);
            item.put("hts_kor_isnm", (String) r[1]);
            item.put("FOREIGN".equals(type) ? "frgn_ntby_tr_pbmn" : "orgn_ntby_tr_pbmn", String.valueOf((int) r[3] * 100));
            item.put("stck_prpr", "10000");
            item.put("prdy_ctrt", "1.50");
        }
        when(snapshots.findBySnapshotDateAndSnapshotTimeAndInvestorTypeOrderByRankNumAsc(any(), eq(prevTime), eq(type))).thenReturn(prev);
        when(kis.getForeignInstitutionTotal(eq(code), anyBoolean(), anyBoolean())).thenReturn(resp);
    }

    private static Object[] row(String code, String name, int prevEok, int nowEok) {
        return new Object[]{code, name, prevEok, nowEok};
    }

    @Test
    @DisplayName("재현(12/24 14:22): 한 회차에 걸린 종목이 여럿이면 한 통으로 — 종목마다 따로 16통이 한꺼번에 갔다")
    void oneRoundIsOneMessage() {
        InvestorSurgeService service = serviceAt(14, 22);
        givenMany("FOREIGN", "1", row("005380", "현대차", 200, 300), row("383220", "F&F", 20, 40), row("402340", "SK스퀘어", 128, 254));
        givenMany("INSTITUTION", "2", row("005380", "현대차", 100, 112), row("383220", "F&F", 10, 12), row("000660", "SK하이닉스", 300, 900));

        service.collectIntradaySnapshot();

        ArgumentCaptor<String> sent = ArgumentCaptor.forClass(String.class);
        verify(telegram).sendSignal(sent.capture());   // 한 통
        assertThat(sent.getValue()).contains("14:22", "쌍끌이", "2종목", "현대차", "외국인 순매수 100억 이상 1종목", "SK스퀘어",
                "기관 순매수 100억 이상 1종목", "SK하이닉스");
        assertThat(sent.getValue()).as("종목명은 HTML 로 이스케이프 — 한 종목 때문에 전체가 평문으로 떨어지지 않게").contains("F&amp;F").doesNotContain("F&F");
        assertThat(sent.getValue().indexOf("현대차")).as("새로 산 금액이 큰 순").isLessThan(sent.getValue().indexOf("F&amp;F"));
        // 재발송 금지 기록은 종목마다(쌍끌이는 세 키, 단독은 한 키) 종전대로 남는다
        verify(history, org.mockito.Mockito.times(2 * 3 + 2)).save(any());
    }

    @Test
    @DisplayName("30분 안에 알린 종목은 빼고, 남는 종목이 없으면 보내지 않는다")
    void cooldownStillApplies() {
        InvestorSurgeService service = serviceAt(14, 22);
        givenMany("FOREIGN", "1", row("402340", "SK스퀘어", 128, 254), row("005930", "삼성전자", 100, 400));
        when(snapshots.findPreviousSnapshotTime(any(), eq("INSTITUTION"), any())).thenReturn(Optional.empty());
        when(history.existsRecentAlert(eq("402340_FOREIGN"), any())).thenReturn(true);

        service.collectIntradaySnapshot();
        ArgumentCaptor<String> sent = ArgumentCaptor.forClass(String.class);
        verify(telegram).sendSignal(sent.capture());
        assertThat(sent.getValue()).contains("삼성전자").doesNotContain("SK스퀘어");

        when(history.existsRecentAlert(eq("005930_FOREIGN"), any())).thenReturn(true);
        service.collectIntradaySnapshot();
        verify(telegram).sendSignal(anyString());   // 늘지 않는다
    }

    @Test
    @DisplayName("종목이 많으면 앞의 여덟만 자세히, 나머지는 이름과 금액으로 — 말없이 자르지 않는다")
    void longListsNameTheRest() {
        InvestorSurgeService service = serviceAt(14, 22);
        Object[][] rows = new Object[12][];
        for (int i = 0; i < 12; i++) rows[i] = row(String.format("%06d", 100000 + i), "종목" + (char) ('가' + i * 28), 200, 400 - i * 10);
        givenMany("FOREIGN", "1", rows);
        when(snapshots.findPreviousSnapshotTime(any(), eq("INSTITUTION"), any())).thenReturn(Optional.empty());

        service.collectIntradaySnapshot();

        ArgumentCaptor<String> sent = ArgumentCaptor.forClass(String.class);
        verify(telegram).sendSignal(sent.capture());
        for (Object[] r : rows) assertThat(sent.getValue()).contains((String) r[1]);
        assertThat(sent.getValue()).contains("12종목", "외 4종목").hasSizeLessThan(4096);
    }
}
