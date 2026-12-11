package com.myplatform.backend.service;

import com.myplatform.backend.dto.MarketTimingDto;
import com.myplatform.backend.dto.MarketTimingDto.MarketCondition;
import com.myplatform.backend.entity.MarketDailyStatus;
import com.myplatform.backend.repository.MarketDailyStatusRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 장 마감 시장 상태 알림(16:45). 과열·극심한 공포만 보내서 코스피가 5% 넘게 빠진 날(2026-11-05)에도 폭락 알림이 없었다.
 */
class MarketStatusAlertCrashTest {

    private final TelegramNotificationService telegram = mock(TelegramNotificationService.class);

    private final MarketDailyStatusRepository repo = mock(MarketDailyStatusRepository.class);

    private MarketTimingService serviceWith(MarketCondition condition) {
        return new MarketTimingService(repo, telegram, mock(RedisCacheService.class),
                new MarketCalendarService(), mock(KoreaInvestmentService.class)) {
            @Override
            public MarketTimingDto getCurrentMarketTiming() {
                return MarketTimingDto.builder().overallCondition(condition)
                        .combinedAdr(new BigDecimal("76.0")).diagnosis("진단").build();
            }
        };
    }

    @Test
    @DisplayName("재현: 폭락 상태인데 알림이 나가지 않았다")
    void crashIsExtreme() {
        assertThat(serviceWith(MarketCondition.CRASH).sendMarketStatusAlert(true)).isTrue();
        verify(telegram).sendMarketStatusAlert(any(), any(), any());
    }

    @Test
    @DisplayName("보통 날은 그대로 보내지 않는다")
    void normalStaysQuiet() {
        assertThat(serviceWith(MarketCondition.NORMAL).sendMarketStatusAlert(true)).isFalse();
        verify(telegram, never()).sendMarketStatusAlert(any(), any(), any());
    }

    /** 어느 날에도(늦게 닫는 날 포함) 장 마감 뒤인 시각 — 마감 시각을 '오늘 날짜'로 읽는다. 목 KIS 는 항상 null = 조회 실패. */
    private static final LocalTime AFTER_ANY_CLOSE = LocalTime.of(17, 0, 45);

    private void storedToday(String market, Integer adv, Integer dec) {
        MarketDailyStatus row = new MarketDailyStatus();
        row.setMarketType(market);
        row.setAdvancingCount(adv);
        row.setDecliningCount(dec);
        row.setUnchangedCount(0);
        when(repo.findByMarketTypeAndTradeDate(eq(market), any())).thenReturn(Optional.of(row));
    }

    /** 재현(운영 2026-12-11): 코스피 −5.36% — 16:30 회차가 두 시장을 저장했는데 16:45 재수집이 KIS 시간 초과 한 번으로 실패해 알림이 빠졌다. */
    @Test
    @DisplayName("재현(12/11): 16:45 재수집이 실패해도 16:30 에 받은 오늘 값이 있으면 폭락 알림은 나간다")
    void recollectFailureDoesNotSwallowTheAlert() {
        storedToday("KOSPI", 118, 765);
        storedToday("KOSDAQ", 326, 1351);

        serviceWith(MarketCondition.CRASH).collectAndNotify(AFTER_ANY_CLOSE);

        verify(telegram).sendMarketStatusAlert(any(), any(), any());
    }

    @Test
    @DisplayName("오늘 값이 한 시장이라도 없으면(행 없음·0/0/0) 알림 없이 실패로 드러낸다 — 지난 값으로 오늘을 말하지 않는다")
    void recollectFailureWithoutTodayRowsStillFails() {
        storedToday("KOSPI", 118, 765);
        storedToday("KOSDAQ", 0, 0);

        assertThatThrownBy(() -> serviceWith(MarketCondition.CRASH).collectAndNotify(AFTER_ANY_CLOSE))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("등락 종목 수 조회 실패");
        verify(telegram, never()).sendMarketStatusAlert(any(), any(), any());
    }
}
