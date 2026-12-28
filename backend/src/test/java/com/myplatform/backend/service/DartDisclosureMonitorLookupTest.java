package com.myplatform.backend.service;

import com.myplatform.backend.aspect.ScheduledJobRuns;
import com.myplatform.backend.dto.RiskAnalysisDto.DartDisclosure;
import com.myplatform.backend.entity.StockWatchlist;
import com.myplatform.backend.repository.BotTradingPositionRepository;
import com.myplatform.backend.repository.StockWatchlistRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 보유·관심 종목 중대 공시 감시 — 종목코드로 조회하고, 확인하지 못한 종목은 '알릴 것 없음(0)'과 구분한다(2026-10-03).
 *
 * <p>예전엔 이름만으로 찾아, 이름이 매핑되지 않으면 KOSPI 한정 최근 100건 전체검색으로 흘러 KOSDAQ 보유 종목의 공시가 조용히 빠졌다.
 */
class DartDisclosureMonitorLookupTest {

    private final DartService dart = mock(DartService.class);
    private final TelegramNotificationService telegram = mock(TelegramNotificationService.class);
    private final RedisCacheService redis = mock(RedisCacheService.class);

    private final DartDisclosureMonitorService monitor = new DartDisclosureMonitorService(
            dart, mock(RealTradeService.class), mock(KoreaInvestmentService.class), telegram, redis,
            mock(SchedulerLockService.class), mock(StockWatchlistRepository.class), mock(BotTradingPositionRepository.class),
            mock(com.myplatform.backend.preliminaryresult.PreliminaryResultService.class));

    @Test
    @DisplayName("재현: 코드로 조회한다 — 이름 단독 경로(KOSPI 한정 폴백)를 쓰지 않는다")
    void looksUpByCode() {
        // 접수번호 앞 8자리 = 접수일 — 오늘 접수분이라야 알림 창(최근 7일) 안이다(2026-10-19, DartDisclosureMonitorRecencyTest)
        String today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Seoul")).format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE);
        DartDisclosure d = DartDisclosure.builder().rceptNo(today + "000123").reportNm("상장적격성 실질심사 대상").build();
        d.setDangerous(true);
        when(dart.searchDisclosuresOrNull("086520", "에코프로")).thenReturn(List.of(d));

        int sent = monitor.processStock("에코프로", "086520");

        assertThat(sent).isEqualTo(1);
        verify(telegram).sendRisk(anyString());
        verify(dart, never()).searchDisclosuresByName(anyString());
    }

    @Test
    @DisplayName("공시를 확인하지 못하면 -1(미확인) — 0(새 공시 없음)과 다르다")
    void uncheckedIsMinusOne() {
        when(dart.searchDisclosuresOrNull("123456", "모르는회사")).thenReturn(null);
        assertThat(monitor.processStock("모르는회사", "123456")).isEqualTo(-1);
        verify(telegram, never()).sendRisk(anyString());
    }

    @Test
    @DisplayName("배치 기록: DART 에 없는 종목(ETF)만 못 본 회차는 '성공', DART 가 답하지 않은 회차는 '실패'다(2026-12-17)")
    void batchRecordIgnoresStocksDartDoesNotKnow() throws Exception {
        SchedulerLockService lock = mock(SchedulerLockService.class);
        when(lock.tryLock(anyString(), any())).thenReturn(true);
        StockWatchlistRepository watchlist = mock(StockWatchlistRepository.class);
        DartDisclosureMonitorService m = new DartDisclosureMonitorService(dart, mock(RealTradeService.class),
                mock(KoreaInvestmentService.class), telegram, redis, lock, watchlist, mock(BotTradingPositionRepository.class), mock(com.myplatform.backend.preliminaryresult.PreliminaryResultService.class));
        when(dart.isAvailable()).thenReturn(true);
        when(dart.isCorpCodeLoaded()).thenReturn(true);
        when(dart.getCorpCodeByStockCode("005930")).thenReturn("00126380");
        when(dart.searchDisclosuresOrNull(anyString(), anyString())).thenReturn(null);

        when(watchlist.findByIsActiveTrue()).thenReturn(List.of(watching("069500", "KODEX 200")));
        assertThat(ScheduledJobRuns.failureOf(m::checkIntraday)).isNull();

        when(watchlist.findByIsActiveTrue()).thenReturn(List.of(watching("069500", "KODEX 200"), watching("005930", "삼성전자")));
        assertThat(ScheduledJobRuns.failureOf(m::checkIntraday)).isEqualTo("공시 조회 — 1건 중 1건 실패");
    }

    private static StockWatchlist watching(String code, String name) {
        StockWatchlist w = new StockWatchlist();
        w.setStockCode(code);
        w.setStockName(name);
        return w;
    }
}
