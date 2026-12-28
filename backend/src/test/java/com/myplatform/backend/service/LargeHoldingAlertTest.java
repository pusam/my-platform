package com.myplatform.backend.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.myplatform.backend.aspect.ScheduledJobRuns;
import com.myplatform.backend.config.SectorStockConfig;
import com.myplatform.backend.dto.PaperTradingDto.PortfolioItemDto;
import com.myplatform.backend.entity.StockWatchlist;
import com.myplatform.backend.repository.BotTradingPositionRepository;
import com.myplatform.backend.repository.NewsSummaryRepository;
import com.myplatform.backend.repository.StockFinancialDataRepository;
import com.myplatform.backend.repository.StockWatchlistRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 16:35 대량보유(5%+) 공시 알림 — 보유·관심종목에 새로 접수된 대량보유상황보고서만, 공시마다 한 번(2026-12-19).
 *
 * <p>재현: 2026-03-16 부터 DART 공시 목록을 공시유형 {@code E}(기타공시 — 자기주식취득/처분 등)로 물었다. 대량보유상황보고서는
 * 지분공시 {@code D} 의 상세유형 {@code D001} 이라 결과가 늘 0건이었고, 알림은 한 번도 나가지 않았다(배치 기록은 매일 '성공').
 * 유형만 고치면 전 종목 7일치가 날마다 다시 나가므로 대상(보유·관심종목)·기간(직전 회차 뒤)·'보낸 공시' 기억을 함께 건다.
 *
 * <p>가짜 DART 는 실제처럼 답한다 — 대량보유 보고서는 {@code pblntf_ty=D}·{@code pblntf_detail_ty=D001} 로 물었을 때만 준다.
 */
class LargeHoldingAlertTest {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    /** 월요일 — 직전 거래일은 금요일(12/18). */
    private static final LocalDate MONDAY = LocalDate.of(2026, 12, 21);
    private static final String SAMSUNG = "005930";
    private static final String HYNIX = "000660";

    private final ObjectMapper om = new ObjectMapper();
    private final RestTemplate rest = mock(RestTemplate.class);
    private final TelegramNotificationService telegram = TelegramMocks.delivering();
    private final RedisCacheService redis = mock(RedisCacheService.class);
    private final StockWatchlistRepository watchlist = mock(StockWatchlistRepository.class);
    private final RealTradeService realTrade = mock(RealTradeService.class);
    private final KoreaInvestmentService kis = mock(KoreaInvestmentService.class);

    /** Redis 대신 — '보낸 공시'·'끝까지 본 마지막 회차' 기억. */
    private final Map<String, Object> remembered = new HashMap<>();
    /** DART 가 대량보유(D001) 조회에 답할 쪽들. */
    private List<List<ObjectNode>> pages = List.of(List.of());
    /** DART 가 알려줄 전체 쪽 수 — null 이면 {@link #pages} 의 크기. */
    private Integer totalPage;
    /** 000 이 아닌 응답 상태를 흉내 낼 때. */
    private String dartStatus;
    private final List<String> asked = new ArrayList<>();

    @BeforeEach
    void wire() {
        doAnswer(inv -> {
            remembered.put(inv.getArgument(0) + ":" + inv.getArgument(1), inv.getArgument(2));
            return null;
        }).when(redis).put(anyString(), anyString(), any(), any(Duration.class));
        when(redis.get(anyString(), anyString(), eq(String.class)))
                .thenAnswer(inv -> remembered.get(inv.getArgument(0) + ":" + inv.getArgument(1)));
        when(rest.getForEntity(anyString(), eq(String.class))).thenAnswer(inv -> {
            String url = inv.getArgument(0);
            asked.add(url);
            return ResponseEntity.ok(dartAnswer(url));
        });
    }

    // ==================== 재현 ====================

    @Test
    @DisplayName("재현: DART 에 지분공시(D)의 대량보유상황보고서(D001)를 묻는다 — 3월부터 기타공시(E)로 물어 늘 0건이었다")
    void asksDartForLargeHoldingReports() {
        watching(SAMSUNG, "삼성전자");

        radar(MONDAY).scheduledLargeHoldingAlert();

        assertThat(asked).hasSize(1);
        assertThat(asked.get(0)).contains("pblntf_ty=D", "pblntf_detail_ty=D001", "page_count=100")
                .doesNotContain("pblntf_ty=E");
    }

    @Test
    @DisplayName("재현: 관심종목에 오늘 접수된 대량보유 보고서 → 한 번 알린다(누가 냈는지까지)")
    void alertsForWatchedStock() throws Exception {
        watching(SAMSUNG, "삼성전자");
        pages = List.of(List.of(report("삼성전자", SAMSUNG, "주식등의대량보유상황보고서(일반)", "20261221000123", "삼성물산", "20261221")));

        String failure = ScheduledJobRuns.failureOf(radar(MONDAY)::scheduledLargeHoldingAlert);

        assertThat(failure).isNull();
        String message = sentOnce();
        assertThat(message).contains("대량보유", "삼성전자", SAMSUNG, "주식등의대량보유상황보고서(일반)", "삼성물산", "20261221");
        assertThat(remembered).containsKey(DartDisclosureMonitorService.CACHE_SEEN + ":20261221000123");
    }

    @Test
    @DisplayName("보유 종목(KIS 실잔고)도 대상이다")
    void alertsForHeldStock() {
        when(kis.isRealTradingConfigured()).thenReturn(true);
        when(realTrade.tryGetPortfolio()).thenReturn(Optional.of(List.of(
                PortfolioItemDto.builder().stockCode(HYNIX).stockName("SK하이닉스").build())));
        pages = List.of(List.of(report("SK하이닉스", HYNIX, "주식등의대량보유상황보고서(약식)", "20261221000200", "국민연금공단", "20261221")));

        radar(MONDAY).scheduledLargeHoldingAlert();

        assertThat(sentOnce()).contains("SK하이닉스", "국민연금공단");
    }

    // ==================== 대상 ====================

    @Test
    @DisplayName("보유·관심종목이 아닌 회사의 보고서는 보내지 않는다 — 종목코드로 맞춘다(이름이 같아도)")
    void skipsCompaniesNotHeldOrWatched() {
        watching(SAMSUNG, "삼성전자");
        pages = List.of(List.of(
                report("큐로셀", "372320", "주식등의대량보유상황보고서(약식)", "20261221000301", "김찬혁", "20261221"),
                report("삼성전자", "999999", "주식등의대량보유상황보고서(일반)", "20261221000302", "이름만같은회사", "20261221"),
                report("삼성전자", SAMSUNG, "주식등의대량보유상황보고서(일반)", "20261221000303", "삼성물산", "20261221")));

        radar(MONDAY).scheduledLargeHoldingAlert();

        String message = sentOnce();
        assertThat(message).contains("삼성물산").doesNotContain("큐로셀", "이름만같은회사");
        assertThat(remembered.keySet()).filteredOn(k -> k.startsWith(DartDisclosureMonitorService.CACHE_SEEN))
                .containsExactly(DartDisclosureMonitorService.CACHE_SEEN + ":20261221000303");
    }

    @Test
    @DisplayName("대상 종목에 새 보고서가 없으면 조용히 성공한다")
    void nothingNewIsQuietSuccess() throws Exception {
        watching(SAMSUNG, "삼성전자");
        pages = List.of(List.of(report("큐로셀", "372320", "주식등의대량보유상황보고서(약식)", "20261221000301", "김찬혁", "20261221")));

        assertThat(ScheduledJobRuns.failureOf(radar(MONDAY)::scheduledLargeHoldingAlert)).isNull();

        verify(telegram, never()).deliverSignal(anyString());
    }

    @Test
    @DisplayName("보유·관심종목이 하나도 없으면 DART 를 부르지도 않고 성공한다")
    void noTargetsIsQuietSuccess() throws Exception {
        pages = List.of(List.of(report("삼성전자", SAMSUNG, "주식등의대량보유상황보고서(일반)", "20261221000123", "삼성물산", "20261221")));

        assertThat(ScheduledJobRuns.failureOf(radar(MONDAY)::scheduledLargeHoldingAlert)).isNull();

        verifyNoInteractions(rest);
        verify(telegram, never()).deliverSignal(anyString());
        // 대상을 다 읽고도 없었던 날은 '끝까지 본 회차'다 — 나중에 종목을 넣어도 옛 공시를 몰아 보내지 않는다
        assertThat(remembered).containsEntry(lastRunKey(), "20261221");
    }

    @Test
    @DisplayName("잔고를 못 읽은 회차는 '보유 0'이 아니다 — 관심종목만으로 알리고 배치 기록에 남긴다")
    void holdingsReadFailureIsRecorded() throws Exception {
        when(kis.isRealTradingConfigured()).thenReturn(true);
        when(realTrade.tryGetPortfolio()).thenReturn(Optional.empty());
        watching(SAMSUNG, "삼성전자");
        pages = List.of(List.of(report("삼성전자", SAMSUNG, "주식등의대량보유상황보고서(일반)", "20261221000123", "삼성물산", "20261221")));

        String failure = ScheduledJobRuns.failureOf(radar(MONDAY)::scheduledLargeHoldingAlert);

        assertThat(failure).contains("실잔고");
        assertThat(sentOnce()).contains("삼성전자");
        // 보유 종목을 못 본 회차다 — '끝까지 봤다'고 기억하지 않아 다음 회차가 같은 기간을 다시 본다
        assertThat(remembered).doesNotContainKey(lastRunKey());
    }

    @Test
    @DisplayName("임원ㆍ주요주주 소유상황보고서(D002)는 대량보유 보고서가 아니다 — 섞여 와도 보내지 않는다")
    void excludesExecutiveOwnershipReports() {
        watching(SAMSUNG, "삼성전자");
        pages = List.of(List.of(
                report("삼성전자", SAMSUNG, "임원ㆍ주요주주특정증권등소유상황보고서", "20261221000401", "홍길동", "20261221"),
                report("삼성전자", SAMSUNG, "[기재정정]주식등의대량보유상황보고서(약식)", "20261221000402", "국민연금공단", "20261221")));

        radar(MONDAY).scheduledLargeHoldingAlert();

        assertThat(sentOnce()).contains("국민연금공단", "[기재정정]").doesNotContain("홍길동", "임원");
    }

    @Test
    @DisplayName("재현: 다른 지분공시가 섞여 오는 것은 경고가 아니다 — DART 는 D001 로 물어도 지분공시 전체를 준다(평일마다). 건수는 요약 줄에 적는다(2026-12-22)")
    void mixedOwnershipReportsAreNotAWarning() {
        watching(SAMSUNG, "삼성전자");
        pages = List.of(List.of(
                report("삼성전자", SAMSUNG, "임원ㆍ주요주주특정증권등소유상황보고서", "20261221000401", "홍길동", "20261221"),
                report("대한항공", "003490", "임원ㆍ주요주주특정증권등거래계획보고서", "20261221000403", "김철수", "20261221"),
                report("삼성전자", SAMSUNG, "주식등의대량보유상황보고서(일반)", "20261221000123", "삼성물산", "20261221")));

        List<ILoggingEvent> logged = logsOf(() -> radar(MONDAY).scheduledLargeHoldingAlert());

        assertThat(logged).filteredOn(e -> e.getLevel().isGreaterOrEqual(Level.WARN))
                .extracting(ILoggingEvent::getFormattedMessage).isEmpty();
        assertThat(logged).extracting(ILoggingEvent::getFormattedMessage)
                .filteredOn(line -> line.contains("전 종목"))
                .containsExactly("[선점레이더] 대량보유 공시 20261218~20261221 — 전 종목 1건(그 밖의 지분공시 2건은 싣지 않음), "
                        + "대상 1종목의 새 공시 1건 중 1건 알림");
        assertThat(sentOnce()).contains("삼성물산").doesNotContain("홍길동", "김철수");
    }

    @Test
    @DisplayName("섞여 온 것이 없으면 요약 줄은 종전 그대로다")
    void summaryLineWithoutMixedReports() {
        watching(SAMSUNG, "삼성전자");
        pages = List.of(List.of(report("삼성전자", SAMSUNG, "주식등의대량보유상황보고서(일반)", "20261221000123", "삼성물산", "20261221")));

        List<ILoggingEvent> logged = logsOf(() -> radar(MONDAY).scheduledLargeHoldingAlert());

        assertThat(logged).extracting(ILoggingEvent::getFormattedMessage)
                .filteredOn(line -> line.contains("전 종목"))
                .containsExactly("[선점레이더] 대량보유 공시 20261218~20261221 — 전 종목 1건, 대상 1종목의 새 공시 1건 중 1건 알림");
    }

    // ==================== 새 공시만, 한 번만 ====================

    @Test
    @DisplayName("이미 보낸 공시는 다시 보내지 않는다 — 다음 회차에 같은 목록이 와도")
    void doesNotRepeat() throws Exception {
        watching(SAMSUNG, "삼성전자");
        pages = List.of(List.of(report("삼성전자", SAMSUNG, "주식등의대량보유상황보고서(일반)", "20261221000123", "삼성물산", "20261221")));

        radar(MONDAY).scheduledLargeHoldingAlert();
        String second = ScheduledJobRuns.failureOf(radar(MONDAY.plusDays(1))::scheduledLargeHoldingAlert);

        assertThat(second).isNull();
        verify(telegram, times(1)).deliverSignal(anyString());
    }

    @Test
    @DisplayName("재현: 텔레그램에 닿지 않았으면 보낸 것으로 기억하지 않고, 다음 회차가 같은 기간을 다시 본다")
    void undeliveredAlertIsSentAgain() {
        watching(SAMSUNG, "삼성전자");
        pages = List.of(List.of(report("삼성전자", SAMSUNG, "주식등의대량보유상황보고서(일반)", "20261221000123", "삼성물산", "20261221")));
        when(telegram.deliverSignal(anyString())).thenReturn(false, true);

        radar(MONDAY).scheduledLargeHoldingAlert();
        assertThat(remembered).isEmpty();

        radar(MONDAY.plusDays(1)).scheduledLargeHoldingAlert();
        verify(telegram, times(2)).deliverSignal(anyString());
        assertThat(remembered).containsKey(DartDisclosureMonitorService.CACHE_SEEN + ":20261221000123");
    }

    @Test
    @DisplayName("공시 감시가 먼저 보낸 공시(같은 기억)도 다시 보내지 않는다")
    void sharesMemoryWithDisclosureMonitor() {
        watching(SAMSUNG, "삼성전자");
        remembered.put(DartDisclosureMonitorService.CACHE_SEEN + ":20261221000123", "1");
        pages = List.of(List.of(
                report("삼성전자", SAMSUNG, "주식등의대량보유상황보고서(일반)", "20261221000123", "삼성물산", "20261221"),
                report("삼성전자", SAMSUNG, "주식등의대량보유상황보고서(약식)", "20261221000124", "국민연금공단", "20261221")));

        radar(MONDAY).scheduledLargeHoldingAlert();

        assertThat(sentOnce()).contains("국민연금공단").doesNotContain("삼성물산");
    }

    @Test
    @DisplayName("첫 회차는 직전 거래일부터만 본다 — 옛 공시를 몰아 보내지 않는다(주말을 건너 금요일부터)")
    void firstRunLooksBackOneTradingDay() {
        watching(SAMSUNG, "삼성전자");
        pages = List.of(List.of(
                report("삼성전자", SAMSUNG, "주식등의대량보유상황보고서(일반)", "20261218000900", "금요일저녁접수", "20261218"),
                report("삼성전자", SAMSUNG, "주식등의대량보유상황보고서(일반)", "20261210000111", "지난주접수", "20261210")));

        radar(MONDAY).scheduledLargeHoldingAlert();

        assertThat(asked.get(0)).contains("bgn_de=20261218", "end_de=20261221");
        // DART 가 기간 밖 행을 주더라도 보내지 않는다
        assertThat(sentOnce()).contains("금요일저녁접수").doesNotContain("지난주접수");
    }

    @Test
    @DisplayName("휴장일을 건넌다 — 성탄절(금) 다음 월요일은 목요일(12/24)부터")
    void looksBackAcrossHoliday() {
        watching(SAMSUNG, "삼성전자");

        radar(LocalDate.of(2026, 12, 28)).scheduledLargeHoldingAlert();

        assertThat(asked.get(0)).contains("bgn_de=20261224", "end_de=20261228");
    }

    @Test
    @DisplayName("증시만 쉬는 날(연말 폐장일)에도 본다 — DART 는 그날도 공시를 받는다(휴장일 게이트 없음, 종전 그대로)")
    void runsOnExchangeOnlyHoliday() {
        LocalDate yearEnd = LocalDate.of(2026, 12, 31);
        assertThat(new MarketCalendarService().isMarketClosed(yearEnd)).isTrue();
        watching(SAMSUNG, "삼성전자");
        pages = List.of(List.of(report("삼성전자", SAMSUNG, "주식등의대량보유상황보고서(일반)", "20261231000123", "삼성물산", "20261231")));

        radar(yearEnd).scheduledLargeHoldingAlert();

        assertThat(asked.get(0)).contains("bgn_de=20261230", "end_de=20261231");
        assertThat(sentOnce()).contains("삼성물산");
    }

    @Test
    @DisplayName("끝까지 본 마지막 회차가 더 앞이면 거기서부터 — 서버가 꺼졌거나 DART 가 답하지 않은 날의 공시를 놓치지 않는다")
    void catchesUpFromLastCompletedRun() {
        watching(SAMSUNG, "삼성전자");
        remembered.put(lastRunKey(), "20261216");

        radar(MONDAY).scheduledLargeHoldingAlert();

        assertThat(asked.get(0)).contains("bgn_de=20261216");
    }

    @Test
    @DisplayName("그래도 7일을 넘겨 거슬러 가지 않는다 — '보낸 공시' 기억(10일)보다 창이 짧아야 한 번만 나간다")
    void lookBackIsBounded() {
        watching(SAMSUNG, "삼성전자");
        remembered.put(lastRunKey(), "20261101");

        radar(MONDAY).scheduledLargeHoldingAlert();

        assertThat(asked.get(0)).contains("bgn_de=20261214");
        assertThat(DartDisclosureMonitorService.SEEN_TTL).isGreaterThan(Duration.ofDays(PreemptiveRadarService.LARGE_HOLDING_LOOKBACK_MAX_DAYS));
    }

    @Test
    @DisplayName("마지막 회차 기억이 깨졌거나 오늘이면 직전 거래일부터")
    void ignoresBrokenOrRecentLastRun() {
        watching(SAMSUNG, "삼성전자");
        remembered.put(lastRunKey(), "어제");
        radar(MONDAY).scheduledLargeHoldingAlert();
        remembered.put(lastRunKey(), "20261221");
        radar(MONDAY).scheduledLargeHoldingAlert();

        assertThat(asked).hasSize(2).allSatisfy(url -> assertThat(url).contains("bgn_de=20261218"));
    }

    @Test
    @DisplayName("끝까지 본 회차는 날짜를 기억한다 — 보낼 것이 없었어도")
    void remembersCompletedRun() {
        watching(SAMSUNG, "삼성전자");

        radar(MONDAY).scheduledLargeHoldingAlert();

        assertThat(remembered).containsEntry(lastRunKey(), "20261221");
    }

    // ==================== 실패·모름은 '공시 없음'이 아니다 ====================

    @Test
    @DisplayName("DART 가 오류로 답하면 배치 기록에 실패로 남고, 보냄·회차 기억을 남기지 않는다")
    void dartErrorStatusIsFailure() throws Exception {
        watching(SAMSUNG, "삼성전자");
        dartStatus = "020";

        String failure = ScheduledJobRuns.failureOf(radar(MONDAY)::scheduledLargeHoldingAlert);

        assertThat(failure).contains("대량보유 공시", "020");
        verify(telegram, never()).deliverSignal(anyString());
        assertThat(remembered).isEmpty();
    }

    @Test
    @DisplayName("DART 에 닿지 못해도 실패로 남는다 — 다음 회차가 같은 기간을 다시 본다")
    void dartUnreachableIsFailure() throws Exception {
        watching(SAMSUNG, "삼성전자");
        doThrow(new ResourceAccessException("Read timed out")).when(rest).getForEntity(anyString(), eq(String.class));

        String failure = ScheduledJobRuns.failureOf(radar(MONDAY)::scheduledLargeHoldingAlert);

        assertThat(failure).contains("대량보유 공시", "Read timed out");
        verify(telegram, never()).deliverSignal(anyString());
        assertThat(remembered).isEmpty();
    }

    @Test
    @DisplayName("DART 키가 없으면 실패로 남는다")
    void missingKeyIsFailure() throws Exception {
        watching(SAMSUNG, "삼성전자");
        PreemptiveRadarService radar = radar(MONDAY);
        ReflectionTestUtils.setField(radar, "dartApiKey", "");

        assertThat(ScheduledJobRuns.failureOf(radar::scheduledLargeHoldingAlert)).contains("DART 키");
        verifyNoInteractions(rest);
    }

    @Test
    @DisplayName("조회된 자료 없음(013)은 실패가 아니다")
    void noDataStatusIsSuccess() throws Exception {
        watching(SAMSUNG, "삼성전자");
        dartStatus = "013";

        assertThat(ScheduledJobRuns.failureOf(radar(MONDAY)::scheduledLargeHoldingAlert)).isNull();
        assertThat(remembered).containsEntry(lastRunKey(), "20261221");
    }

    // ==================== 여러 쪽 ====================

    @Test
    @DisplayName("목록이 여러 쪽이면 끝까지 읽는다")
    void readsEveryPage() throws Exception {
        watching(SAMSUNG, "삼성전자");
        pages = List.of(
                List.of(report("큐로셀", "372320", "주식등의대량보유상황보고서(약식)", "20261221000301", "김찬혁", "20261221")),
                List.of(report("삼성전자", SAMSUNG, "주식등의대량보유상황보고서(일반)", "20261218000123", "삼성물산", "20261218")));

        assertThat(ScheduledJobRuns.failureOf(radar(MONDAY)::scheduledLargeHoldingAlert)).isNull();

        assertThat(asked).hasSize(2);
        assertThat(asked.get(0)).contains("page_no=1");
        assertThat(asked.get(1)).contains("page_no=2");
        assertThat(sentOnce()).contains("삼성물산");
    }

    @Test
    @DisplayName("쪽 수 상한에 걸리면 읽은 데까지 알리되 실패로 남기고, 회차 기억은 남기지 않는다")
    void pageCapIsRecorded() throws Exception {
        watching(SAMSUNG, "삼성전자");
        pages = List.of(List.of(report("삼성전자", SAMSUNG, "주식등의대량보유상황보고서(일반)", "20261221000123", "삼성물산", "20261221")));
        totalPage = 500;

        String failure = ScheduledJobRuns.failureOf(radar(MONDAY)::scheduledLargeHoldingAlert);

        assertThat(asked).hasSize(PreemptiveRadarService.LARGE_HOLDING_MAX_PAGES);
        assertThat(failure).contains("대량보유 공시", "500쪽");
        assertThat(sentOnce()).contains("삼성물산");
        assertThat(remembered).doesNotContainKey(lastRunKey());
    }

    // ==================== 메시지 ====================

    @Test
    @DisplayName("텔레그램이 통째로 거절하지 않게 — 회사·보고서·제출인 이름의 '<'·'&' 를 바꿔 넣는다")
    void escapesHtml() {
        watching("064960", "S&T모티브");
        pages = List.of(List.of(report("S&T모티브", "064960", "주식등의대량보유상황보고서(일반)", "20261221000501", "A<B> Fund & Co", "20261221")));

        radar(MONDAY).scheduledLargeHoldingAlert();

        assertThat(sentOnce()).contains("S&amp;T모티브", "A&lt;B&gt; Fund &amp; Co").doesNotContain("<B>", "S&T");
    }

    @Test
    @DisplayName("재현: 알림 글에 공시 원문(DART) 링크가 있다 — 다른 공시 알림처럼 눌러서 바로 본다(2026-12-21)")
    void linksToTheFiling() {
        watching(SAMSUNG, "삼성전자");
        pages = List.of(List.of(report("삼성전자", SAMSUNG, "주식등의대량보유상황보고서(일반)", "20261221000123", "삼성물산", "20261221")));

        radar(MONDAY).scheduledLargeHoldingAlert();

        String message = sentOnce();
        assertThat(message).contains("접수: 20261221\n  🔗 https://dart.fss.or.kr/dsaf001/main.do?rcpNo=20261221000123\n");
        // HTML 이 거절돼 평문으로 다시 보낼 때도 주소가 남는다(태그로 감싼 링크는 그때 사라진다)
        assertThat(TelegramNotificationService.stripHtml(message))
                .contains("https://dart.fss.or.kr/dsaf001/main.do?rcpNo=20261221000123");
    }

    @Test
    @DisplayName("접수번호가 숫자가 아니면 링크를 만들지 않는다 — 나머지 글은 그대로 보낸다")
    void noLinkForAMalformedReceiptNumber() {
        watching(SAMSUNG, "삼성전자");
        pages = List.of(List.of(report("삼성전자", SAMSUNG, "주식등의대량보유상황보고서(일반)", "2026<b>&\"x", "삼성물산", "20261221")));

        radar(MONDAY).scheduledLargeHoldingAlert();

        assertThat(sentOnce()).contains("삼성전자", "삼성물산", "접수: 20261221")
                .doesNotContain("dart.fss.or.kr", "rcpNo", "<b>&");
    }

    @Test
    @DisplayName("접수번호가 터무니없이 길면 링크를 싣지 않는다 — 한 건이 한 통(4,096자)을 넘지 않는다")
    void noLinkForAnAbsurdlyLongReceiptNumber() {
        watching(SAMSUNG, "삼성전자");
        pages = List.of(List.of(report("삼성전자", SAMSUNG, "주식등의대량보유상황보고서(일반)", "2026122100".repeat(600), "삼성물산", "20261221")));

        radar(MONDAY).scheduledLargeHoldingAlert();

        String message = sentOnce();
        assertThat(message.length()).isLessThan(4096);
        assertThat(message).contains("삼성전자", "삼성물산").doesNotContain("rcpNo");
    }

    @Test
    @DisplayName("여러 건이어도 한 통(4,096자) 안 — 넘치면 'N건 + 외 M건', 못 실은 것은 다음 회차에 이어서 보낸다")
    void staysUnderTelegramLimit() throws Exception {
        watching(SAMSUNG, "삼성전자");
        List<ObjectNode> many = new ArrayList<>();
        for (int i = 0; i < 80; i++) {
            many.add(report("삼성전자", SAMSUNG, "주식등의대량보유상황보고서(일반)", String.format("20261221%06d", 1000 + i),
                    "제출인-" + i + " 아주 긴 이름의 투자조합 & 특별관계자", "20261221"));
        }
        pages = List.of(many);

        String failure = ScheduledJobRuns.failureOf(radar(MONDAY)::scheduledLargeHoldingAlert);

        assertThat(failure).isNull();
        String first = sentOnce();
        assertThat(first.length()).isLessThan(4096);
        int shown = count(first, "제출인-");
        assertThat(shown).isBetween(1, 79);
        assertThat(count(first, "rcpNo=")).as("실린 건마다 원문 링크 하나").isEqualTo(shown);
        assertThat(first).contains("외 " + (80 - shown) + "건");
        assertThat(remembered.keySet()).filteredOn(k -> k.startsWith(DartDisclosureMonitorService.CACHE_SEEN)).hasSize(shown);
        assertThat(remembered).doesNotContainKey(lastRunKey());   // 남은 것이 있다 — 다음 회차가 같은 기간을 다시 본다

        radar(MONDAY.plusDays(1)).scheduledLargeHoldingAlert();

        ArgumentCaptor<String> sent = ArgumentCaptor.forClass(String.class);
        verify(telegram, times(2)).deliverSignal(sent.capture());
        String second = sent.getAllValues().get(1);
        assertThat(second.length()).isLessThan(4096);
        assertThat(second).contains("제출인-" + shown + " ").doesNotContain("제출인-0 ");
    }

    // ==================== 그 밖 ====================

    @Test
    @DisplayName("종목코드를 모르는 대상은 빠진다 — 이름만으로 공시를 맞추지 않는다")
    void targetsWithoutCodeAreLeftOut() {
        StockWatchlist nameOnly = new StockWatchlist();
        nameOnly.setStockName("삼성전자");
        when(watchlist.findByIsActiveTrue()).thenReturn(List.of(nameOnly, watch(HYNIX, "SK하이닉스")));

        DartDisclosureMonitorService.Targets targets = monitor().targetStocksByCode();

        assertThat(targets.byCode()).containsExactly(Map.entry(HYNIX, "SK하이닉스"));
        assertThat(targets.complete()).isTrue();
    }

    @Test
    @DisplayName("전 종목 목록(레이더 통합 조회용)도 같은 유형으로 묻는다 — 최근 7일")
    void marketWideListUsesSameType() {
        pages = List.of(List.of(
                report("큐로셀", "372320", "주식등의대량보유상황보고서(약식)", "20261221000301", "김찬혁", "20261221"),
                report("삼성전자", SAMSUNG, "주식등의대량보유상황보고서(일반)", "20261221000123", "삼성물산", "20261221")));

        List<PreemptiveRadarService.LargeHoldingDto> all = radar(MONDAY).detectLargeHoldings();

        assertThat(all).extracting(PreemptiveRadarService.LargeHoldingDto::getSubmitter).containsExactly("김찬혁", "삼성물산");
        assertThat(asked.get(0)).contains("pblntf_detail_ty=D001", "bgn_de=20261214", "end_de=20261221");
    }

    // ==================== 도우미 ====================

    private DartDisclosureMonitorService monitor() {
        return new DartDisclosureMonitorService(mock(DartService.class), realTrade, kis, telegram, redis,
                mock(SchedulerLockService.class), watchlist, mock(BotTradingPositionRepository.class),
                mock(com.myplatform.backend.preliminaryresult.PreliminaryResultService.class));
    }

    private PreemptiveRadarService radar(LocalDate today) {
        Clock clock = Clock.fixed(today.atTime(16, 35).atZone(KST).toInstant(), KST);
        PreemptiveRadarService radar = new PreemptiveRadarService(mock(NewsSummaryRepository.class),
                mock(StockFinancialDataRepository.class), mock(EarningSurpriseService.class), mock(StockPriceService.class),
                mock(SectorStockConfig.class), telegram, rest, om, monitor(), redis, new MarketCalendarService(), clock);
        ReflectionTestUtils.setField(radar, "dartApiKey", "test-key");
        return radar;
    }

    private void watching(String code, String name) {
        when(watchlist.findByIsActiveTrue()).thenReturn(List.of(watch(code, name)));
    }

    private static StockWatchlist watch(String code, String name) {
        StockWatchlist w = new StockWatchlist();
        w.setStockCode(code);
        w.setStockName(name);
        return w;
    }

    private static String lastRunKey() {
        return PreemptiveRadarService.CACHE_LARGE_HOLDING_RUN + ":" + PreemptiveRadarService.KEY_LAST_RUN;
    }

    /**
     * 이 테스트의 스레드가 선점 레이더 로거에 남긴 줄만 모은다 — 같은 JVM 에 떠 있는 스프링 컨텍스트도 같은 로거에 쓸 수 있다.
     */
    private static List<ILoggingEvent> logsOf(Runnable run) {
        Logger logger = (Logger) LoggerFactory.getLogger(PreemptiveRadarService.class);
        Thread testThread = Thread.currentThread();
        ListAppender<ILoggingEvent> logs = new ListAppender<>() {
            @Override
            protected void append(ILoggingEvent event) {
                if (Thread.currentThread() == testThread) super.append(event);
            }
        };
        logs.start();
        logger.addAppender(logs);
        try {
            run.run();
        } finally {
            logger.detachAppender(logs);
        }
        return List.copyOf(logs.list);
    }

    /** 알림이 정확히 한 통 나갔다 — 그 글. */
    private String sentOnce() {
        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(telegram, times(1)).deliverSignal(message.capture());
        return message.getValue();
    }

    private static int count(String text, String part) {
        int n = 0;
        for (int at = text.indexOf(part); at >= 0; at = text.indexOf(part, at + part.length())) n++;
        return n;
    }

    private ObjectNode report(String corpName, String stockCode, String reportNm, String rceptNo, String flrNm, String rceptDt) {
        ObjectNode row = om.createObjectNode();
        row.put("corp_code", "00000000");
        row.put("corp_name", corpName);
        row.put("stock_code", stockCode);
        row.put("corp_cls", "Y");
        row.put("report_nm", reportNm);
        row.put("rcept_no", rceptNo);
        row.put("flr_nm", flrNm);
        row.put("rcept_dt", rceptDt);
        row.put("rm", "");
        return row;
    }

    /** 실제 DART 처럼 — 대량보유 보고서는 지분공시 D001 로 물었을 때만 있다. 기타공시(E)에는 자기주식 공시가 있을 뿐이다. */
    private String dartAnswer(String url) {
        if (dartStatus != null) return "{\"status\":\"" + dartStatus + "\",\"message\":\"-\"}";
        if (!url.contains("pblntf_ty=D") || !url.contains("pblntf_detail_ty=D001")) {
            return page(1, 1, List.of(report("삼성전자", SAMSUNG, "주요사항보고서(자기주식취득결정)", "20261221000900", "삼성전자", "20261221")));
        }
        Matcher m = Pattern.compile("page_no=(\\d+)").matcher(url);
        int pageNo = m.find() ? Integer.parseInt(m.group(1)) : 1;
        int total = totalPage != null ? totalPage : pages.size();
        List<ObjectNode> rows = pageNo <= pages.size() ? pages.get(pageNo - 1) : List.of();
        return page(pageNo, total, rows);
    }

    private String page(int pageNo, int total, List<ObjectNode> rows) {
        ObjectNode root = om.createObjectNode();
        root.put("status", "000");
        root.put("message", "정상");
        root.put("page_no", pageNo);
        root.put("page_count", 100);
        root.put("total_count", rows.size());
        root.put("total_page", total);
        ArrayNode list = root.putArray("list");
        rows.forEach(list::add);
        return root.toString();
    }
}
