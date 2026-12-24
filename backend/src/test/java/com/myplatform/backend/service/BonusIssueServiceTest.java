package com.myplatform.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.myplatform.backend.repository.StockFinancialDataRepository;
import com.myplatform.backend.repository.StockMasterRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 무상증자 일정 받기(2026-12-24) — 실패와 '일정 없음'을 가리고, 실패하면 직전 일정을 지우지 않는다.
 */
class BonusIssueServiceTest {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 24);
    private static final String SPIGEN = "{\"record_date\":\"20261215\",\"sht_cd\":\"192440\",\"fix_rate\":\"200.00\",\"right_dt\":\"20261214\","
            + "\"list_date\":\"20270106\",\"tot_issue_stk_qty\":\"     6216238\",\"issue_stk_qty\":\"    12027000\",\"stk_kind\":\"01\"}";

    private KoreaInvestmentService kis;
    private BonusIssueService service;
    private final List<LocalDate[]> asked = new ArrayList<>();

    @BeforeEach
    void setUp() {
        kis = mock(KoreaInvestmentService.class);
        service = new BonusIssueService(kis, Clock.fixed(LocalDateTime.of(2026, 12, 24, 8, 30).atZone(KST).toInstant(), KST));
    }

    private static KoreaInvestmentService.KisPage page(String rtCd, String trCont, String... rows) throws Exception {
        return new KoreaInvestmentService.KisPage(new ObjectMapper().readTree(
                "{\"rt_cd\":\"" + rtCd + "\",\"msg1\":\"메시지\",\"output1\":[" + String.join(",", rows) + "]}"), trCont);
    }

    /** 기준일이 조회 구간에 든 줄만 돌려주는 가짜 KIS. */
    private void answerByRecordDate(LocalDate recordDate, String row) {
        when(kis.getBonusIssuePage(any(), any())).thenAnswer(inv -> {
            LocalDate from = inv.getArgument(0);
            LocalDate to = inv.getArgument(1);
            asked.add(new LocalDate[]{from, to});
            return recordDate.isBefore(from) || recordDate.isAfter(to) ? page("0", "", new String[0]) : page("0", "", row);
        });
    }

    @Test
    @DisplayName("75일 전부터 14일 뒤까지를 빈틈·겹침 없이 15일씩 나눠 묻는다 — 한 응답이 100행까지라서")
    void asksTheWholeRangeInWindows() {
        answerByRecordDate(LocalDate.of(2026, 12, 15), SPIGEN);

        assertThat(service.refresh()).isTrue();

        assertThat(asked.get(0)[0]).isEqualTo(TODAY.minusDays(75));
        assertThat(asked.get(asked.size() - 1)[1]).isEqualTo(TODAY.plusDays(14));
        for (int i = 0; i < asked.size(); i++) {
            assertThat(asked.get(i)[0].plusDays(BonusIssueService.WINDOW_DAYS)).isAfter(asked.get(i)[1]);
            if (i > 0) assertThat(asked.get(i)[0]).isEqualTo(asked.get(i - 1)[1].plusDays(1));
        }
        assertThat(service.isLoaded()).isTrue();
        assertThat(service.pendingShares("192440", TODAY, 5_964_230L)).isEqualTo(12_027_000L);
        assertThat(service.codesAwaitingListing()).containsExactly("192440");
    }

    @Test
    @DisplayName("일정이 한 건도 없는 것은 실패가 아니다 — 받은 것으로 친다")
    void emptyScheduleIsLoaded() throws Exception {
        when(kis.getBonusIssuePage(any(), any())).thenReturn(page("0", ""));

        assertThat(service.refresh()).isTrue();
        assertThat(service.isLoaded()).isTrue();
        assertThat(service.codesAwaitingListing()).isEmpty();
    }

    @Test
    @DisplayName("처음부터 실패하면 '아직 모른다' — 없음으로 위장하지 않는다")
    void firstFailureStaysNotLoaded() throws Exception {
        when(kis.getBonusIssuePage(any(), any())).thenReturn(null);
        assertThat(service.refresh()).isFalse();
        assertThat(service.isLoaded()).isFalse();

        when(kis.getBonusIssuePage(any(), any())).thenReturn(page("1", ""));   // HTTP 200 + rt_cd≠0
        assertThat(service.refresh()).isFalse();
        assertThat(service.isLoaded()).isFalse();
    }

    @Test
    @DisplayName("한 구간이라도 실패하면 직전에 받은 일정을 그대로 쓴다 — 반쪽 일정으로 바꾸지 않는다")
    void laterFailureKeepsThePreviousSchedule() throws Exception {
        answerByRecordDate(LocalDate.of(2026, 12, 15), SPIGEN);
        service.refresh();

        KoreaInvestmentService.KisPage empty = page("0", "");
        doReturn(empty, empty, null, null).when(kis).getBonusIssuePage(any(), any());
        assertThat(service.refresh()).isFalse();

        assertThat(service.isLoaded()).isTrue();
        assertThat(service.pendingShares("192440", TODAY, 5_964_230L)).isEqualTo(12_027_000L);
    }

    @Test
    @DisplayName("한 번 끊긴 호출은 한 번 더 부른다")
    void retriesOnce() throws Exception {
        KoreaInvestmentService.KisPage ok = page("0", "");
        when(kis.getBonusIssuePage(any(), any())).thenReturn(null, ok);

        assertThat(service.refresh()).isTrue();
    }

    @Test
    @DisplayName("전 종목 재무 수집은 종목을 돌기 전에 일정을 새로 받는다")
    void collectionRoundRefreshesFirst() {
        StockFinancialDataRepository repo = mock(StockFinancialDataRepository.class);
        StockMasterRepository master = mock(StockMasterRepository.class);
        StockFinancialDataCollector collector = mock(StockFinancialDataCollector.class);
        BonusIssueService bonus = mock(BonusIssueService.class);
        when(repo.findAllStockCodes()).thenReturn(List.of("192440"));
        when(master.findActiveEquityCodes()).thenReturn(List.of("192440"));
        StockFinancialDataService rounds = new StockFinancialDataService(repo, master, collector,
                mock(SseEmitterService.class), mock(StockStatusService.class));
        rounds.bonusIssueService = bonus;

        rounds.collectAllStocksFinancialData();

        InOrder order = inOrder(bonus, collector);
        order.verify(bonus).refresh();
        order.verify(collector).collectStockFinancialDataSimple("192440");
    }

    @Test
    @DisplayName("요청 URL 은 공식 샘플의 4개 그대로 — 빈칸 두 개(CTS·SHT_CD)도 보낸다")
    void urlHasTheFourOfficialParams() {
        String url = KoreaInvestmentService.buildBonusIssueUrl("https://openapi.koreainvestment.com:9443",
                LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 15));

        assertThat(url).startsWith("https://openapi.koreainvestment.com:9443/uapi/domestic-stock/v1/ksdinfo/bonus-issue?");
        assertThat(Arrays.stream(url.substring(url.indexOf('?') + 1).split("&")).toList())
                .containsExactlyInAnyOrder("CTS=", "F_DT=20261201", "T_DT=20261215", "SHT_CD=");
        assertThat(KoreaInvestmentService.TR_KSD_BONUS_ISSUE).isEqualTo("HHKDB669101C0");
    }
}
