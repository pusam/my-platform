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

    @SuppressWarnings("unchecked")
    private InvestorSurgeService serviceAt(int hour, int minute) {
        SchedulerLockService lock = mock(SchedulerLockService.class);
        when(lock.tryLock(anyString(), any(Duration.class))).thenReturn(true);
        when(telegram.isEnabled()).thenReturn(true);
        when(snapshots.saveAll(any())).thenAnswer(inv -> inv.getArgument(0));
        when(snapshots.findLatestSnapshotTime(any(), any())).thenReturn(Optional.empty());
        return new InvestorSurgeService(snapshots, mock(AlertHistoryRepository.class), kis, telegram,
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
        assertThat(sent.getValue()).contains("외국인: 2,895억 (+796억)").contains("기관: 240억 (-14억)");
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
}
