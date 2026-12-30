package com.myplatform.backend.service;

import com.myplatform.backend.dto.MarketTimingDto;
import com.myplatform.backend.repository.RecommendationSnapshotRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 모닝 브리핑의 시장 상태는 언제 집계인가(2026-12-30, 2/5 아침을 사본에서 미리 띄워 보다가 찾음).
 *
 * <p>재현: 시장 등락 집계가 밀려도(16:30 수집 실패·서버가 꺼져 있던 날) 브리핑은 'ADR 109.4 · 시장이 정상 범위입니다'라고만 했다 — 화면엔 같은
 * 값에 '오래됨' 배지가 붙는데 텔레그램엔 없었다.
 */
class MorningBriefingStaleMarketTest {

    private final MarketTimingService timing = mock(MarketTimingService.class);
    private final MorningBriefingService service = new MorningBriefingService(mock(InvestorTradeService.class), mock(WatchlistService.class),
            timing, mock(QuantScreenerService.class), mock(TelegramNotificationService.class),
            mock(RecommendationSnapshotRepository.class), mock(StockCatalystService.class));

    private String section(BigDecimal adr, Boolean stale) {
        when(timing.getCurrentMarketTiming()).thenReturn(MarketTimingDto.builder().analysisDate(LocalDate.of(2026, 12, 29))
                .combinedAdr(adr).overallCondition(MarketTimingDto.MarketCondition.NORMAL)
                .diagnosis("시장이 정상 범위입니다.").dataStale(stale).build());
        StringBuilder sb = new StringBuilder();
        service.appendMarketStatus(sb);
        return sb.toString();
    }

    @Test
    @DisplayName("재현: 집계가 밀렸으면 어느 날까지의 것인지 말한다 — 묵은 ADR 을 오늘 아침의 상태로 읽지 않게")
    void staleBreadthIsLabelled() {
        assertThat(section(new BigDecimal("109.4"), true)).contains("ADR: 109.4")
                .contains("⚠ 최신 집계가 아닙니다 — 12/29까지의 등락 집계입니다(수집 정체 의심)");
        assertThat(section(null, true)).contains("ADR 판단 보류").contains("⚠ 최신 집계가 아닙니다 — 12/29까지");
    }

    @Test
    @DisplayName("제때 받은 집계엔 붙이지 않는다")
    void freshBreadthHasNoWarning() {
        assertThat(section(new BigDecimal("109.4"), false)).contains("ADR: 109.4").doesNotContain("⚠");
        assertThat(section(new BigDecimal("109.4"), null)).doesNotContain("⚠");
    }
}
