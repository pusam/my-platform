package com.myplatform.backend.service;

import com.myplatform.backend.dto.RiskAnalysisDto.DartDisclosure;
import com.myplatform.backend.repository.BotTradingPositionRepository;
import com.myplatform.backend.repository.StockWatchlistRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 보유·관심 종목의 실적 공시도 5분 공시 감시가 알린다(2026-12-24).
 *
 * <p>재현(운영): 10/28 SK하이닉스·10/29 삼성전자 잠정실적은 16:30 회차가 수집까지 하고도 알림이 0건이었다. 그 회차의 알림 대상이 '목표가를
 * 적은 관심종목'뿐이라 목표가 없이 등록한 두 종목이 빠졌고(3월에 만든 뒤 한 번도 안 나갔다), '오늘 접수분'만 봐서 저녁에 접수된 분기보고서
 * (11/16 → 11/17 08:00 수집)도 빠졌다. 대상이 맞았더라도 아침 08:40 에 나온 잠정실적을 여덟 시간 뒤에 알리는 회차였다.
 */
class DartDisclosureEarningsAlertTest {

    private static final LocalDate TODAY = LocalDate.now(ZoneId.of("Asia/Seoul"));

    private final DartService dart = mock(DartService.class);
    private final TelegramNotificationService telegram = mock(TelegramNotificationService.class);
    private final RedisCacheService redis = mock(RedisCacheService.class);
    private final DartDisclosureMonitorService monitor = new DartDisclosureMonitorService(
            dart, mock(RealTradeService.class), mock(KoreaInvestmentService.class), telegram, redis,
            mock(SchedulerLockService.class), mock(StockWatchlistRepository.class), mock(BotTradingPositionRepository.class));

    private static DartDisclosure filed(LocalDate received, String seq, String title) {
        String ymd = received.format(DateTimeFormatter.BASIC_ISO_DATE);
        return DartDisclosure.builder().rceptNo(ymd + seq).rceptDt(ymd).corpName("삼성전자").reportNm(title).build();
    }

    private int check(DartDisclosure... filings) {
        when(dart.searchDisclosuresOrNull("005930", "삼성전자")).thenReturn(List.of(filings));
        return monitor.processStock("삼성전자", "005930");
    }

    @Test
    @DisplayName("재현: 관심종목의 잠정실적은 접수되면 브리핑 채널로 한 번 알린다 — 위험 알림이 아니다")
    void preliminaryResultIsAnnounced() {
        DartDisclosure d = filed(TODAY, "800123", "연결재무제표기준영업(잠정)실적(공정공시)              ");

        assertThat(check(d)).isEqualTo(1);

        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(telegram).sendBriefing(message.capture());
        assertThat(message.getValue()).contains("실적 공시", "삼성전자", "잠정실적",
                "연결재무제표기준영업(잠정)실적(공정공시)\n", "rcpNo=" + d.getRceptNo());
        verify(telegram, never()).sendRisk(anyString());
        verify(redis).put(eq("dartSeen"), eq(d.getRceptNo()), eq("1"), eq(Duration.ofDays(10)));   // 한 공시는 한 번
    }

    @Test
    @DisplayName("재현: 저녁에 접수된 분기보고서도 다음 감시가 알린다 — '오늘 접수분'만 보지 않는다")
    void reportFiledYesterdayIsAnnounced() {
        assertThat(check(filed(TODAY.minusDays(1), "000456", "분기보고서 (2026.09)"))).isEqualTo(1);
        verify(telegram).sendBriefing(anyString());
    }

    @Test
    @DisplayName("이름에 '실적'이 들어도 실적이 아닌 공시(증권발행실적보고서·소액공모실적보고서)와 창 밖 옛 공시는 알리지 않는다")
    void notEarnings() {
        assertThat(check(filed(TODAY, "000001", "증권발행실적보고서"), filed(TODAY, "000002", "[기재정정]소액공모실적보고서"),
                filed(TODAY, "000003", "임원ㆍ주요주주특정증권등소유상황보고서"),
                filed(TODAY.minusDays(30), "800004", "연결재무제표기준영업(잠정)실적(공정공시)"))).isZero();
        verify(telegram, never()).sendBriefing(anyString());
        verify(telegram, never()).sendRisk(anyString());
    }

    @Test
    @DisplayName("이미 알린 공시는 다시 알리지 않고, 위험 공시는 종전대로 리스크 채널로 간다")
    void seenAndDangerous() {
        DartDisclosure seen = filed(TODAY, "800777", "영업(잠정)실적(공정공시)");
        when(redis.get("dartSeen", seen.getRceptNo(), String.class)).thenReturn("1");
        DartDisclosure danger = filed(TODAY, "000888", "사업보고서 제출 지연에 따른 상장폐지 사유 발생");
        danger.setDangerous(true);

        assertThat(check(seen, danger)).isEqualTo(1);
        verify(telegram, never()).sendBriefing(anyString());
        verify(telegram).sendRisk(anyString());
    }
}
