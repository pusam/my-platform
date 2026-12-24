package com.myplatform.backend.controlroom;

import com.myplatform.backend.dto.JudgmentBoardDto;
import com.myplatform.backend.entity.BotConfig;
import com.myplatform.backend.entity.CrewSession;
import com.myplatform.backend.entity.SignalWeeklyAccuracy;
import com.myplatform.backend.entity.VirtualAccount;
import com.myplatform.backend.repository.BotConfigRepository;
import com.myplatform.backend.repository.CrewSessionRepository;
import com.myplatform.backend.repository.RecommendationSnapshotRepository;
import com.myplatform.backend.repository.SignalWeeklyAccuracyRepository;
import com.myplatform.backend.repository.VirtualAccountRepository;
import com.myplatform.backend.repository.VirtualTradeHistoryRepository;
import com.myplatform.backend.service.BatchHeartbeatService;
import com.myplatform.backend.service.DailyLossBreakerService;
import com.myplatform.backend.service.JudgmentBoardService;
import com.myplatform.backend.service.MarketCalendarService;
import com.myplatform.backend.service.RecommendationService;
import com.myplatform.backend.service.TradingSafetyService;
import com.myplatform.backend.service.VolatilityRegimeService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 관제실 좌측 패널 스냅샷 조립 — <b>순수 조회 레이어</b>.
 *
 * <p>여기서 하는 일은 읽기와 산수뿐이다. 봇·게이트·가격 경로·신호 합산 코드는 호출만 하고 건드리지
 * 않는다. 크루(LLM)가 숫자를 새로 만들지 않도록 <b>화면과 프롬프트가 쓸 값을 전부 여기서 확정</b>한다.
 *
 * <p><b>캐시</b>: 문서 파싱 + 종합판단 보드 조립이 매 호출마다 돌면 낭비라 30초 메모리 캐시를 둔다.
 * 크루 가용 상태(진행 중 세션·당일 사용량)만은 캐시하지 않는다 — 동시 1건 가드 표시가 밀리면 안 된다.
 *
 * <p><b>§4c</b>: 못 읽은 블록은 0 이 아니라 {@code dataAvailable=false} 로 내려간다.
 */
@Slf4j
@Service
public class ControlRoomSnapshotService {

    /**
     * 등급 컷 — CLAUDE.md §4 기준(STRONG_BUY 75 / BUY 55). <b>표시 전용이며 산식에 관여하지 않는다.</b>
     * 산식 쪽 값을 바꾸면 여기도 같이 고칠 것(원본은 {@code RecommendationService} private 상수라 참조 불가).
     */
    private static final int STRONG_BUY_CUT = 75;
    private static final int BUY_CUT = 55;

    /**
     * 실전 계좌 id — {@code RealTradeService.REAL_ACCOUNT_ID} 와 같은 값. 원본이 package-private 이고
     * 이미 {@code BotPerformanceService}/{@code TradingDiaryService} 도 각자 들고 있어 같은 관행을 따른다
     * (요청 범위 밖 리팩토링은 하지 않음).
     */
    private static final Long REAL_ACCOUNT_ID = 999999L;

    /** 봇 상태 행 key — 매매 모드(REAL/VIRTUAL) 판별용. */
    private static final String BOT_CONFIG_KEY = "trading_bot";

    private static final Duration CACHE_TTL = Duration.ofSeconds(30);

    private final ControlRoomDocumentLoader documents;
    private final JudgmentBoardService judgmentBoardService;
    private final TradingSafetyService tradingSafetyService;
    private final DailyLossBreakerService dailyLossBreakerService;
    private final VolatilityRegimeService volatilityRegimeService;
    private final BotConfigRepository botConfigRepository;
    private final VirtualTradeHistoryRepository tradeHistoryRepository;
    private final VirtualAccountRepository virtualAccountRepository;
    private final SignalWeeklyAccuracyRepository weeklyRepository;
    private final CrewSessionRepository crewSessionRepository;
    private final RecommendationSnapshotRepository recommendationSnapshotRepository;
    private final com.myplatform.backend.repository.StockFinancialDataRepository financialDataRepository;
    private final com.myplatform.backend.repository.StockQuarterlyFinancialRepository quarterlyRepository;
    private final org.springframework.beans.factory.ObjectProvider<BatchHeartbeatService> heartbeatProvider;
    private final com.myplatform.backend.service.StockStatusService stockStatusService;
    private final com.myplatform.backend.repository.StockCatalystRepository catalystRepository;
    private final com.myplatform.backend.repository.SignalOutcomeRepository signalOutcomeRepository;
    /** 프로세스 기동 시각 — "기동 후 한 번도 성공 못 함"을 고장으로 볼지 판단하는 기준. */
    private final java.time.LocalDateTime bootedAt;
    private final MarketCalendarService marketCalendar;
    private final RecommendationService recommendationService;
    /** 시그널 측정 위생(dedup·공통창)이 이미 그 클래스에 있어 재계산하지 않는다. 미가용=카드 dataAvailable=false. */
    private final org.springframework.beans.factory.ObjectProvider<com.myplatform.backend.service.SignalOutcomeService> signalOutcomeServiceProvider;
    /** 봇 성적 게이트 — 봇 거래 집계가 이미 그 클래스에 있어 재계산하지 않는다. 미가용=카드 dataAvailable=false. */
    private final org.springframework.beans.factory.ObjectProvider<com.myplatform.backend.service.BotPerformanceService> botPerformanceProvider;
    /** 시장 폭 수집 건강(규칙 ⑮) — 미가용이면 그 규칙만 건너뛴다. */
    private final org.springframework.beans.factory.ObjectProvider<com.myplatform.backend.service.MarketTimingService> marketTimingProvider;
    private final CrewProperties crewProperties;
    private final CrewModelAvailability modelAvailability;
    private final Clock clock;

    @Value("${bot.nxt-routing.enabled:false}")
    private boolean nxtRoutingEnabled;

    @Value("${bot.nxt-liquidation.enabled:false}")
    private boolean nxtLiquidationEnabled;

    /**
     * 부팅 기록(V74) — '장중 재시작' 카드. 필드 주입인 이유: 생성자는 여러 작업이 같이 고치는 자리라 충돌을 줄이려고.
     * 없으면(테스트 등) 카드가 dataAvailable=false.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.myplatform.backend.bootlog.ServerBootLogRepository bootLogRepository;

    /**
     * 외부 공개 수치 대조(V76) — 이상 점검 ⑯. 필드 주입인 이유는 위와 같다. 없으면(테스트 등) 그 규칙만 건너뛴다.
     * 관제실은 결과를 읽기만 한다 — 실행은 /api/admin/crosscheck/run(§7 읽기 전용).
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.myplatform.backend.crosscheck.ExternalCrosscheckService crosscheckService;


    private final AtomicReference<Cached> cache = new AtomicReference<>();

    private record Cached(String month, LocalDateTime builtAt, ControlRoomSnapshotDto dto) {}

    public ControlRoomSnapshotService(ControlRoomDocumentLoader documents,
                                      JudgmentBoardService judgmentBoardService,
                                      TradingSafetyService tradingSafetyService,
                                      DailyLossBreakerService dailyLossBreakerService,
                                      VolatilityRegimeService volatilityRegimeService,
                                      BotConfigRepository botConfigRepository,
                                      VirtualTradeHistoryRepository tradeHistoryRepository,
                                      VirtualAccountRepository virtualAccountRepository,
                                      SignalWeeklyAccuracyRepository weeklyRepository,
                                      CrewSessionRepository crewSessionRepository,
                                      RecommendationSnapshotRepository recommendationSnapshotRepository,
                                      com.myplatform.backend.repository.StockFinancialDataRepository financialDataRepository,
                                      com.myplatform.backend.repository.StockQuarterlyFinancialRepository quarterlyRepository,
                                      org.springframework.beans.factory.ObjectProvider<BatchHeartbeatService> heartbeatProvider,
                                      com.myplatform.backend.service.StockStatusService stockStatusService,
                                      com.myplatform.backend.repository.StockCatalystRepository catalystRepository,
                                      com.myplatform.backend.repository.SignalOutcomeRepository signalOutcomeRepository,
                                      org.springframework.beans.factory.ObjectProvider<com.myplatform.backend.service.SignalOutcomeService> signalOutcomeServiceProvider,
                                      org.springframework.beans.factory.ObjectProvider<com.myplatform.backend.service.BotPerformanceService> botPerformanceProvider,
                                      org.springframework.beans.factory.ObjectProvider<com.myplatform.backend.service.MarketTimingService> marketTimingProvider,
                                      MarketCalendarService marketCalendar,
                                      RecommendationService recommendationService,
                                      CrewProperties crewProperties,
                                      CrewModelAvailability modelAvailability,
                                      Clock clock) {
        this.documents = documents;
        this.judgmentBoardService = judgmentBoardService;
        this.tradingSafetyService = tradingSafetyService;
        this.dailyLossBreakerService = dailyLossBreakerService;
        this.volatilityRegimeService = volatilityRegimeService;
        this.botConfigRepository = botConfigRepository;
        this.tradeHistoryRepository = tradeHistoryRepository;
        this.virtualAccountRepository = virtualAccountRepository;
        this.weeklyRepository = weeklyRepository;
        this.crewSessionRepository = crewSessionRepository;
        this.recommendationSnapshotRepository = recommendationSnapshotRepository;
        this.financialDataRepository = financialDataRepository;
        this.quarterlyRepository = quarterlyRepository;
        this.signalOutcomeServiceProvider = signalOutcomeServiceProvider;
        this.botPerformanceProvider = botPerformanceProvider;
        this.marketTimingProvider = marketTimingProvider;
        this.heartbeatProvider = heartbeatProvider;
        this.stockStatusService = stockStatusService;
        this.catalystRepository = catalystRepository;
        this.signalOutcomeRepository = signalOutcomeRepository;
        this.bootedAt = LocalDateTime.now(clock);
        this.marketCalendar = marketCalendar;
        this.recommendationService = recommendationService;
        this.crewProperties = crewProperties;
        this.modelAvailability = modelAvailability;
        this.clock = clock;
    }

    /**
     * 스냅샷 조립.
     *
     * @param month {@code YYYY-MM}. null 이면 이번 달 — 캘린더 표시 범위와 주간 피드백 계산에만 쓰인다
     */
    public ControlRoomSnapshotDto snapshot(String month) {
        LocalDate today = LocalDate.now(clock);
        String targetMonth = normalizeMonth(month, today);

        Cached hit = cache.get();
        ControlRoomSnapshotDto core;
        if (hit != null && hit.month().equals(targetMonth)
                && Duration.between(hit.builtAt(), LocalDateTime.now(clock)).compareTo(CACHE_TTL) < 0) {
            core = hit.dto();
        } else {
            core = build(today, targetMonth);
            cache.set(new Cached(targetMonth, LocalDateTime.now(clock), core));
        }

        // 크루 상태만 항상 새로 — 동시 1건 가드/일일 상한 표시가 캐시로 밀리면 안 된다.
        return new ControlRoomSnapshotDto(core.today(), core.generatedAt(), core.month(),
                core.kpis(), core.calendar(), core.flagged(), core.anomalies(),
                core.invariants(), crewStatus(today));
    }

    /** 크루 프롬프트 주입용 — 캐시된 스냅샷을 그대로 재사용한다(세션 시작 시 새로 계산하지 않음). */
    public ControlRoomSnapshotDto currentForCrew() {
        return snapshot(null);
    }

    // ==================== 조립 ====================

    private ControlRoomSnapshotDto build(LocalDate today, String targetMonth) {
        DecisionCalendarParser.Result decisions =
                DecisionCalendarParser.parse(documents.load(ControlRoomDocumentLoader.SCHEDULE_DECISIONS));
        ControlRoomFlagParser.Result flags =
                ControlRoomFlagParser.parse(documents.load(ControlRoomDocumentLoader.CONTROL_ROOM_FLAGS));
        InvariantParser.Result invariants =
                InvariantParser.parse(documents.load(ControlRoomDocumentLoader.CLAUDE_MD));

        return new ControlRoomSnapshotDto(
                today,
                LocalDateTime.now(clock),
                targetMonth,
                new ControlRoomSnapshotDto.Kpis(
                        candidates(),
                        gates(),
                        lossBreaker(),
                        volRegime(),
                        undecided(decisions),
                        financialInput(),
                        trustGate(),
                        botGate(today),
                        restartWatch(today)),
                calendar(decisions, targetMonth, today),
                flagged(flags, decisions, today),
                anomalies(today),
                new ControlRoomSnapshotDto.Invariants(invariants.dataAvailable(), invariants.invariants()),
                null);   // 크루 상태는 snapshot() 이 붙인다
    }

    // ==================== KPI ====================

    /**
     * 데이터 이상 점검 — 결정적 규칙({@link DataAnomalyRules})을 돌린다.
     *
     * <p>크루는 툴이 없어 스스로 데이터를 뒤질 수 없다(§7). 탐지는 여기서 하고 크루는 결과를 읽는다.
     * 규칙은 전부 <b>실제로 겪은 사고</b>에서 나왔다 — 2026-08-27 누적 오판(96%)처럼
     * "어느 화면에도 안 보였던" 부류를 다음엔 자동으로 잡기 위한 것이다.
     *
     * <p>조회 실패는 {@code dataAvailable=false} — "이상 없음"으로 위장하면 이 점검이
     * 잡으려던 바로 그 실패를 자기가 저지르는 셈이다(§4c).
     */
    private ControlRoomSnapshotDto.Anomalies anomalies(LocalDate today) {
        LocalDateTime now = LocalDateTime.now(clock);
        try {
            List<DataAnomalyRules.Anomaly> found = new ArrayList<>();
            found.add(DataAnomalyRules.cumulativeSkew(
                    quarterlyRepository.countDistinctCumulativeStocks(),
                    quarterlyRepository.countDistinctStocks()));
            found.add(DataAnomalyRules.futureDatedRows(
                    financialDataRepository.countFutureDatedRows()));
            found.add(DataAnomalyRules.staleQuarterlyData(
                    quarterlyRepository.findMaxPeriodEnd().orElse(null), today));

            // 배치 심박 — dead-man switch 결과를 화면으로(2026-08-28). 텔레그램에만 가던 것.
            BatchHeartbeatService heartbeat = heartbeatProvider == null ? null : heartbeatProvider.getIfAvailable();
            if (heartbeat != null) {
                java.time.Instant instantNow = java.time.Instant.now(clock);
                for (BatchHeartbeatService.HeartbeatView hb : heartbeat.currentHeartbeats()) {
                    found.add(DataAnomalyRules.staleBatch(hb.key(), hb.label(), hb.verdict(),
                            hb.lastSuccess(), hb.maxAgeDays(), instantNow));
                }
            }

            // 재무 금액 단위 — 시총(다른 API, 단위 확실)과의 비율 중앙값으로 배수 어긋남을 잡는다.
            found.add(DataAnomalyRules.financialUnitMismatch(
                    financialDataRepository.findMedianRevenueToMarketCap(),
                    (int) financialDataRepository.countUnitSamples()));

            // KRX 종목 목록 노후 — 거래정지·상폐 제외 게이트의 원천(2026-08-31 실사고).
            found.add(DataAnomalyRules.stockStatusStale(
                    stockStatusService.getLastSyncTime(), bootedAt, now));

            // 재료 분류 파이프라인 정지 — 2026-07-01 "7일 연속 100% NONE" 재발 감지.
            {
                List<DataAnomalyRules.CatalystDayStat> days = catalystRepository.findDailyStatsSince(today.minusDays(10)).stream()
                        .map(d -> new DataAnomalyRules.CatalystDayStat(d.getDate(), d.getTotal(), d.getNoneCount()))
                        .toList();
                found.add(DataAnomalyRules.catalystStall(days, today, days.isEmpty() || marketCalendar == null
                        ? 0 : marketCalendar.closedWeekdaysBetween(days.get(0).date(), today)));
            }

            // 대조군 유입 정지 — 시그널은 흐르는데 CONTROL_RANDOM 짝이 0이면 비교창이 영영 안 열린다.
            {
                LocalDate controlSince = today.minusDays(5);
                found.add(DataAnomalyRules.controlInflowStall(
                        signalOutcomeRepository.countBySignalTypeInAndSignalDateGreaterThanEqual(
                                java.util.Set.of("STRONG_BUY", "BUY"), controlSince),
                        signalOutcomeRepository.countBySignalTypeInAndSignalDateGreaterThanEqual(
                                java.util.Set.of(com.myplatform.backend.service.ControlGroupService.CONTROL_SIGNAL_TYPE),
                                controlSince),
                        5));
            }

            // 주간 예측력 스냅샷 시계열 구멍 — 주 1회 크론을 놓치면 그 주가 통째로 빠진다.
            found.add(DataAnomalyRules.weeklySnapshotGap(
                    weeklyRepository.findTop12ByOrderByWeekStartDesc().stream()
                            .map(com.myplatform.backend.entity.SignalWeeklyAccuracy::getWeekStart)
                            .toList()));

            // KIS 호출 실패 — 2026-09-02 실사고 둘(분봉 파라미터 누락·잔고 초당 한도 충돌). 예외 없이 200 으로
            // 실패하는 부류라 rt_cd 집계(KisCallTally, 프로세스 메모리·부팅 이후 오늘분)로만 보인다.
            {
                com.myplatform.backend.service.KisCallTally.Counts mc =
                        com.myplatform.backend.service.KisCallTally.of(com.myplatform.backend.service.KisCallTally.MINUTE_CHART, today);
                found.add(DataAnomalyRules.minuteChartFailureRate(mc.attempts(), mc.failures()));
                com.myplatform.backend.service.KisCallTally.Counts bal =
                        com.myplatform.backend.service.KisCallTally.of(com.myplatform.backend.service.KisCallTally.BALANCE, today);
                found.add(DataAnomalyRules.balanceLookupFailures(bal.attempts(), bal.failures()));
            }

            // 액면변경으로 저장 이력이 현재가와 비교 불가해진 종목(2026-09-11 조일알미늄 5:1 병합).
            // 고장이 아니라 상태 — 봇 진입이 sanity 앵커에서 막히는 이유를 여기서 알 수 있다.
            found.add(DataAnomalyRules.corporateActionHistoryStale(
                    stockStatusService.getSuspectedCorporateActions()));

            // 시장 폭 수집 정지 / ADR 판단 보류(2026-10-02 — 네이버 크롤 사망이 0 으로 3주간 숨어 있었다)
            var timing = marketTimingProvider.getIfAvailable();
            if (timing != null) {
                var health = timing.breadthHealth(today);
                found.add(DataAnomalyRules.marketBreadthStall(health.latestCountedDate(),
                        tradingDaysAfter(health.latestCountedDate(),
                                marketCalendar.lastClosedTradingDay(LocalDateTime.now(clock)), marketCalendar),
                        health.validDays()));
            }

            // 외부 공개 수치 대조(2026-11-11) — 사람이 손으로 하던 네이버 대조를 매 거래일 10:20 에 자동으로.
            if (crosscheckService != null) {
                try {
                    found.addAll(crosscheckAnomalies(crosscheckService, now));
                } catch (Exception e) {
                    // 이 규칙 하나 때문에 다른 규칙까지 '모름'이 되지 않게 — 대신 '대조 기록을 못 읽었다'를 올린다(§4c)
                    log.warn("[관제실] 외부 대조 기록 조회 실패: {}", e.getMessage());
                    found.add(new DataAnomalyRules.Anomaly(DataAnomalyRules.WARNING, "external-crosscheck-unreadable",
                            "외부 공개 수치 대조 기록을 읽지 못했다 — '이상 없음'이 아니다",
                            "external_crosscheck_run/row 조회가 예외로 실패했다. 로그 grep '[관제실] 외부 대조'.", e.getMessage()));
                }
            }

            List<DataAnomalyRules.Anomaly> items = DataAnomalyRules.sortBySeverity(found);
            return new ControlRoomSnapshotDto.Anomalies(true, items, now,
                    items.isEmpty() ? null : items.size() + "건 — 규칙별 detail 에 확인 방법이 있다");
        } catch (Exception e) {
            log.warn("[관제실] 데이터 이상 점검 실패: {}", e.getMessage());
            return new ControlRoomSnapshotDto.Anomalies(false, List.of(), now,
                    "점검이 예외로 실패했다 — '이상 없음'이 아니라 '모름'이다(§4c)");
        }
    }


    /**
     * 재무 입력층 건강 — 최신 일별 스냅샷의 필드 충전율.
     *
     * <p>세 묶음이 서로 다른 KIS 호출에서 오므로 어느 쪽이 죽었는지 갈린다.
     * 2026-08-26 실측이 이 카드의 존재 이유다 — 비율 434/434, 손익계산서 0/434,
     * 재무상태표 0/434 였는데 몇 달 동안 어느 화면에도 안 보였다.
     *
     * <p>조회 실패는 {@code dataAvailable=false} 로 정직하게(§4c) — "0건"으로 위장하면
     * 이 카드가 잡으려던 바로 그 실패를 자기가 저지르는 셈이다.
     */
    private ControlRoomSnapshotDto.FinancialInput financialInput() {
        try {
            List<Object[]> rows = financialDataRepository.findLatestSnapshotFieldCoverage();
            if (rows == null || rows.isEmpty()) {
                return new ControlRoomSnapshotDto.FinancialInput(true, null, 0, 0, 0, 0,
                        "행 없음", financialInputNoteDetail(0, 0, 0, 0));
            }
            Object[] r = rows.get(0);
            LocalDate asOf = toLocalDate(r[0]);
            long total = toLong(r[1]);
            long withRatios = toLong(r[2]);
            long withStatement = toLong(r[3]);
            long withBalance = toLong(r[4]);
            // 이어 쓴 행(V79) — 이어 쓰면 충전율이 정상으로 보이므로 따로 말한다(장애가 숨지 않게)
            long carried = 0;
            LocalDate carriedOldest = null;
            List<Object[]> carriedRows = financialDataRepository.findLatestSnapshotCarried();
            if (carriedRows != null && !carriedRows.isEmpty() && carriedRows.get(0) != null) {
                carried = toLong(carriedRows.get(0)[0]);
                carriedOldest = toLocalDate(carriedRows.get(0)[1]);
            }
            return new ControlRoomSnapshotDto.FinancialInput(true, asOf, total,
                    withRatios, withStatement, withBalance,
                    withCarriedNote(financialInputNote(total, withRatios, withStatement, withBalance), carried, total, carriedOldest),
                    withCarriedDetail(financialInputNoteDetail(total, withRatios, withStatement, withBalance), carried, total, carriedOldest));
        } catch (Exception e) {
            log.warn("[관제실] 재무 입력층 조회 실패: {}", e.getMessage());
            return new ControlRoomSnapshotDto.FinancialInput(false, null, 0, 0, 0, 0,
                    "조회 실패", "재무 입력층 조회가 예외로 실패했다 — '결측 0건'이 아니라 '모름'이다(§4c).");
        }
    }

    /**
     * 이어 쓴 값이 있으면 카드 표면에 덧붙인다 — 정상(0건)이면 그대로(조용하다). 순수 함수.
     *
     * <p>2026-11-12~13: KIS 재무 호출이 전 종목에서 실패했는데 수집은 '성공'으로 끝났다. 이어 쓰기(V79)로 충전율이 다시
     * 정상으로 보이면 장애가 숨는다 — 그래서 이어 쓴 종목 수와 가장 오래된 수집일을 항상 말한다.
     */
    static String withCarriedNote(String note, long carried, long total, LocalDate oldest) {
        if (carried <= 0) return note;
        String carriedNote = "이어 쓴 값 " + carried + "/" + total
                + (oldest != null ? " (" + oldest.getMonthValue() + "/" + oldest.getDayOfMonth() + " 수집분부터)" : "");
        return note == null ? carriedNote : note + " · " + carriedNote;
    }

    /** 이어 쓴 값이 있을 때의 긴 설명 — 무엇을 확인할지까지. 없으면 원래 설명 그대로. */
    static String withCarriedDetail(String detail, long carried, long total, LocalDate oldest) {
        if (carried <= 0) return detail;
        String carriedDetail = "KIS 재무 호출(손익계산서·재무상태표)이 실패해 " + total + "종목 중 " + carried
                + "종목이 직전에 받아 둔 값을 이어 쓰고 있다" + (oldest != null ? "(가장 오래된 값은 " + oldest + " 수집분)" : "")
                + ". 값은 분기 재무제표라 며칠은 같지만 30일 한도가 지나면 다시 비고, 그동안 새 분기 실적이 들어오지 않는다 — "
                + "KIS 장애가 이어지는지 확인하고, 길어지면 대체 출처(DART)를 정할 것.";
        return detail == null || detail.isBlank() ? carriedDetail : detail + " " + carriedDetail;
    }

    /**
     * 카드 표면용 <b>짧은</b> 진단 — 정상이면 null(카드가 조용하다).
     *
     * <p>정상일 때 시끄러우면 사람이 경고를 무시하게 되고, 그러면 다음 사망도 똑같이 지나간다.
     * 긴 설명은 {@link #financialInputNoteDetail} 이 맡고 화면에선 툴팁으로 간다
     * (후보 카드의 note/noteDetail 과 같은 규약).
     */
    static String financialInputNote(long total, long withRatios, long withStatement, long withBalance) {
        if (total <= 0) return "행 없음";
        boolean ratiosDead = withRatios == 0;
        boolean statementDead = withStatement == 0;
        boolean balanceDead = withBalance == 0;

        if (ratiosDead && statementDead && balanceDead) return "KIS 재무 3종 전멸 — 토큰·키 장애 의심";
        if (statementDead && balanceDead) return "손익·재무상태표 0/" + total + " — 응답 필드 불일치 의심";
        if (statementDead) return "손익계산서 0/" + total;
        if (balanceDead) return "재무상태표 0/" + total;
        if (ratiosDead) return "재무비율 0/" + total;

        // 부분 결손도 절반을 넘으면 알린다 — 조용한 퇴화를 놓치지 않기 위해.
        long worst = Math.min(withRatios, Math.min(withStatement, withBalance));
        if (worst * 2 < total) return "충전율 절반 미만 (최저 " + worst + "/" + total + ")";
        return null;
    }

    /**
     * 툴팁·크루 컨텍스트용 <b>긴</b> 진단 — 무엇을 해야 하는지까지 적는다.
     *
     * <p>크루에게는 이 쪽을 준다. 근거가 잘리면 판단이 얕아진다(후보 카드와 같은 이유).
     */
    static String financialInputNoteDetail(long total, long withRatios, long withStatement, long withBalance) {
        if (total <= 0) {
            return "재무 스냅샷 행이 없다 — 수집 배치(08:30/15:38)가 한 번도 안 돌았거나 전면 실패.";
        }
        boolean ratiosDead = withRatios == 0;
        boolean statementDead = withStatement == 0;
        boolean balanceDead = withBalance == 0;

        if (ratiosDead && statementDead && balanceDead) {
            return "KIS 재무 호출 3종(비율·손익계산서·재무상태표)이 전부 값을 못 채웠다 — "
                    + "개별 필드가 아니라 토큰·앱키 수준 장애를 먼저 의심할 것.";
        }
        if (statementDead && balanceDead) {
            return "손익계산서·재무상태표가 0/" + total + " — 매출·영업이익·순이익·자본총계 전멸. "
                    + "비율(per/pbr/roe)은 " + withRatios + "/" + total + " 로 살아 있으므로 "
                    + "API 사망이 아니라 응답 필드명 불일치를 의심할 것(2026-08-26 실제 사례: "
                    + "sale_account/bsop_prti/thtr_ntin 이 응답에 없어 빈 문자열→0 으로 조용히 흘렀다). "
                    + "배치 로그의 [손익계산서 스키마] 줄에 실제 응답 키가 찍힌다.";
        }
        if (statementDead) {
            return "손익계산서가 0/" + total + " — 매출·영업이익·순이익 전멸. "
                    + "earnings 채점과 분기 원본(V55) 적재가 함께 멈춘다.";
        }
        if (balanceDead) {
            return "재무상태표가 0/" + total + " — 자본총계 전멸. ROE 직접계산과 "
                    + "composite 가치 축(scoreValueStability)이 영향을 받는다.";
        }
        if (ratiosDead) {
            return "재무비율이 0/" + total + " — per/pbr/roe 전멸. 저평가 트랙이 통째로 멈춘다.";
        }
        long worst = Math.min(withRatios, Math.min(withStatement, withBalance));
        if (worst * 2 < total) {
            return "세 호출 중 하나가 절반 미만만 채웠다(최저 " + worst + "/" + total + "). "
                    + "전멸이 아니라 조용한 퇴화라 로그로는 잘 안 보인다 — 며칠 추세를 볼 것.";
        }
        return null;
    }

    private static LocalDate toLocalDate(Object v) {
        if (v == null) return null;
        if (v instanceof java.sql.Date d) return d.toLocalDate();
        if (v instanceof LocalDate d) return d;
        return LocalDate.parse(String.valueOf(v));
    }

    private static long toLong(Object v) {
        return v == null ? 0L : ((Number) v).longValue();
    }


    /**
     * "추천을 믿고 사도 되나" 게이트 — 표본·비용·불확실성으로 3단계 판정한다(2026-09-16).
     *
     * <p><b>판정은 {@link TrustGateRules} 단일 출처, 집계는 {@code SignalOutcomeService.trustGate}</b>.
     * 여기서는 부르고 DTO 로 옮기기만 한다 — 화면도 백엔드도 이 숫자를 다시 계산하지 않는다
     * (재무 입력층 카드와 같은 규약: 임계를 두 곳에 두면 언젠가 갈린다).
     *
     * <p>조회 실패는 {@code dataAvailable=false} — "근거 없음"과 구분한다(§4c). 둘을 같은 화면
     * 문구로 덮으면 집계가 죽은 동안에도 카드가 "아직 근거 없음"이라고 <b>단정</b>하게 된다.
     */
    private ControlRoomSnapshotDto.TrustGate trustGate() {
        try {
            var svc = signalOutcomeServiceProvider.getIfAvailable();
            if (svc == null) {
                return unavailableTrustGate("시그널 집계 서비스 미가용");
            }
            // 현재 산식 표본 = 표본 시작일 이후 기록분만(2026-10-01). 시작일은 SignalSampleBoundary 단일 출처 —
            // 화면(오늘 탭·결론 카드·종합판단)과 같은 값이다. 미정이면 현재 판정은 빈 표본(COLLECTING)이고, 그때까지의
            // 평가 행은 전부 '경계 이전(미확정)' 참고치로만 따로 접는다. (시작일이 phase-38 컷오프보다 앞이면 컷오프로 클램프된다.)
            var boundary = svc.sampleBoundary();
            LocalDate today = LocalDate.now(clock);
            LocalDate legacyTo = boundary.isSet() ? boundary.since() : today.plusDays(1);
            var v = boundary.isSet() ? svc.trustGate(boundary.since()) : svc.trustGateBetween(today.plusDays(1), today.plusDays(1));
            ControlRoomSnapshotDto.LegacyReference legacy = null;
            try {
                LocalDate legacyFrom = today.minusDays(TRUST_GATE_WINDOW_DAYS);
                var l = svc.trustGateBetween(legacyFrom, legacyTo);
                if (l.rows() > 0 || l.controlRows() > 0) {
                    legacy = new ControlRoomSnapshotDto.LegacyReference(
                            legacyFrom.isBefore(com.myplatform.backend.service.SignalOutcomeService.PHASE38_CUTOFF)
                                    ? com.myplatform.backend.service.SignalOutcomeService.PHASE38_CUTOFF.toString()
                                    : legacyFrom.toString(),
                            legacyTo.toString(), l.rows(), l.distinctDays(), l.controlRows(),
                            l.costAdjustedReturn(), l.edgeVsControl(), l.state().name());
                }
            } catch (Exception e) {
                log.debug("[관제실] 신뢰 게이트 이전 산식 참고치 집계 실패(현재 표본 판정은 유효): {}", e.getMessage());
            }
            var shape = v.shape();
            return new ControlRoomSnapshotDto.TrustGate(
                    true, v.state().name(), v.rows(), v.distinctDays(), v.controlRows(),
                    v.costAdjustedReturn(), v.edgeVsControl(), v.edgeMarginOfError(),
                    v.edgeExceedsUncertainty(), v.edgeBelowUncertainty(),
                    shape.avgWin(), shape.avgLoss(), shape.worst(), shape.avgMaePct(),
                    v.excludedDays(), v.blockers(), v.headline(),
                    TRUST_GATE_MEASUREMENT_CAVEAT + sampleBoundaryCaveat(boundary, legacy) + v.detail(),
                    boundary.since() == null ? null : boundary.since().toString(), boundary.status().name(), legacy,
                    v.notEvaluatedNote());
        } catch (Exception e) {
            log.warn("[관제실] 신뢰 게이트 집계 실패: {}", e.getMessage());
            return unavailableTrustGate("집계 실패 (" + e.getClass().getSimpleName() + ")");
        }
    }

    /** 봇이 켜져 있는데 이보다 오래 매도가 없으면 "최근 거래 없음"을 단다(달력일). */
    static final int STALE_BOT_TRADE_DAYS = 14;

    static final String BOT_GATE_CAVEAT =
            "봇은 추천 점수를 쓰지 않는다(스윙=외국인·기관 연속 순매수, 스캘핑=체결강도) — '믿고 사도 되나'와 별개 판정이다. "
            + "표본은 현재 모드 계좌의 봇 매도 전체다(모의 = 활성 가상계좌, 계좌를 새로 만들면 표본도 새로 시작한다). ";

    /**
     * "봇을 믿고 맡겨도 되나" 게이트(2026-10-02) — 봇이 실제로 낸 매매 기록으로 3단계 판정.
     *
     * <p><b>판정은 {@link BotGateRules} 단일 출처, 집계는 {@code BotPerformanceService.trustGateSummary}</b>.
     * 여기서는 부르고 DTO 로 옮기기만 한다(추천 게이트와 같은 규약). 조회 실패는 {@code dataAvailable=false}(§4c).
     */
    /** '장중 재시작'이 마지막으로 언제였는지 찾는 창 — '없음' 문구는 이 범위만 말한다(IntradayRestartRules.lastIntradayLine). */
    private static final int RESTART_LOOKBACK_DAYS = 180;

    /**
     * 장중 재시작 카드(2026-11-10) — 부팅 기록과 지금 프로세스의 시작 시각을 대조한다.
     * 판정은 {@link com.myplatform.backend.bootlog.IntradayRestartRules} 단일 출처. 조회 실패는 dataAvailable=false(§4c).
     */
    private ControlRoomSnapshotDto.RestartWatch restartWatch(LocalDate today) {
        com.myplatform.backend.bootlog.IntradayRestartRules.Calendar cal = marketCalendar == null
                ? com.myplatform.backend.bootlog.IntradayRestartRules.Calendar.UNKNOWN
                : new com.myplatform.backend.bootlog.IntradayRestartRules.Calendar(
                        d -> !marketCalendar.isMarketClosed(d), marketCalendar::marketCloseOf);
        String window = com.myplatform.backend.bootlog.IntradayRestartRules.windowLabel(today, cal);
        if (bootLogRepository == null) {
            return new ControlRoomSnapshotDto.RestartWatch(false, null, window, List.of(), null, null, false, null, null,
                    "부팅 기록 없음(구성 안 됨)", "server_boot_log 저장소가 없다 — 재시작 여부를 모른다(없다는 뜻이 아니다).");
        }
        try {
            List<com.myplatform.backend.bootlog.IntradayRestartRules.Boot> boots = bootLogRepository
                    .findByStartedAtGreaterThanEqualOrderByStartedAtAsc(today.minusDays(RESTART_LOOKBACK_DAYS).atStartOfDay())
                    .stream()
                    .map(b -> new com.myplatform.backend.bootlog.IntradayRestartRules.Boot(b.getStartedAt(), b.getHost(), b.getRevision(), b.getReadyAt()))
                    .toList();
            LocalDate since = bootLogRepository.findFirstByOrderByStartedAtAsc()
                    .map(b -> b.getStartedAt().toLocalDate()).orElse(null);
            com.myplatform.backend.bootlog.IntradayRestartRules.Summary s = com.myplatform.backend.bootlog.IntradayRestartRules.summarize(
                    boots,
                    com.myplatform.backend.bootlog.ServerBootRecorder.currentProcessStartedAt(clock.getZone()),
                    today, cal, since, today.minusDays(RESTART_LOOKBACK_DAYS));
            return new ControlRoomSnapshotDto.RestartWatch(true, s.tradingDay(), s.window(),
                    s.todayIntraday().stream().map(com.myplatform.backend.bootlog.IntradayRestartRules.Boot::startedAt).toList(),
                    s.lastIntraday() == null ? null : s.lastIntraday().startedAt(),
                    s.lastBoot() == null ? null : s.lastBoot().startedAt(),
                    s.currentBootRecorded(), s.recordedSince(),
                    com.myplatform.backend.bootlog.IntradayRestartRules.lastIntradayLine(s),
                    com.myplatform.backend.bootlog.IntradayRestartRules.note(s),
                    com.myplatform.backend.bootlog.IntradayRestartRules.noteDetail(s));
        } catch (Exception e) {
            log.warn("[관제실] 부팅 기록 조회 실패: {}", e.toString());
            return new ControlRoomSnapshotDto.RestartWatch(false, null, window, List.of(), null, null, false, null, null,
                    "부팅 기록 조회 실패", "server_boot_log 조회가 예외로 실패했다 — '재시작 없음'이 아니라 '모름'이다(§4c).");
        }
    }

    private ControlRoomSnapshotDto.BotGate botGate(LocalDate today) {
        try {
            var svc = botPerformanceProvider.getIfAvailable();
            if (svc == null) {
                return unavailableBotGate("봇 성과 서비스 미가용");
            }
            var s = svc.trustGateSummary();
            List<ControlRoomSnapshotDto.BotGateLine> lines = s.lines().stream()
                    .map(ControlRoomSnapshotService::toBotGateLine)
                    .toList();
            LocalDate lastTrade = s.lines().isEmpty() ? null : s.lines().get(0).lastTradeDay();
            String note = botGateNote(s.botActive(), s.botStatusChangedAt(), lastTrade, today);
            if (note == null && s.note() != null) note = s.note();
            String detail = BOT_GATE_CAVEAT
                    + (Boolean.FALSE.equals(s.botActive()) ? "봇이 꺼져 있어 아래 성적은 꺼지기 전 기록이다. " : "")
                    + (s.note() != null ? s.note() + ". " : "");
            return new ControlRoomSnapshotDto.BotGate(true, s.currentMode(), s.botActive(),
                    s.botStatusChangedAt() == null ? null : s.botStatusChangedAt().toString(),
                    lines, note, detail);
        } catch (Exception e) {
            log.warn("[관제실] 봇 성적 게이트 집계 실패: {}", e.getMessage());
            return unavailableBotGate("집계 실패 (" + e.getClass().getSimpleName() + ")");
        }
    }

    /**
     * 카드 표면 한 줄 — 봇이 꺼졌거나 오래 거래가 없으면 그 성적이 "지금 봇"이 아니라는 걸 먼저 말한다. 순수 함수(테스트 대상).
     * 정상(켜져 있고 최근 거래 있음)이면 null — 정상일 때 조용한 것이 관제실 카드의 계약이다.
     */
    static String botGateNote(Boolean botActive, LocalDateTime statusChangedAt, LocalDate lastTradeDay, LocalDate today) {
        if (Boolean.FALSE.equals(botActive)) {
            return "봇 꺼짐" + (statusChangedAt == null ? "" : " — " + statusChangedAt.toLocalDate() + "부터")
                    + " · 새 표본이 쌓이지 않는다";
        }
        if (lastTradeDay != null && today != null
                && java.time.temporal.ChronoUnit.DAYS.between(lastTradeDay, today) > STALE_BOT_TRADE_DAYS) {
            return "최근 거래 없음 — 마지막 매도 " + lastTradeDay;
        }
        return null;
    }

    static ControlRoomSnapshotDto.BotGateLine toBotGateLine(
            com.myplatform.backend.service.BotPerformanceService.BotGateLine l) {
        var v = l.verdict();
        if (!l.dataAvailable() || v == null) {
            return new ControlRoomSnapshotDto.BotGateLine(l.mode(), false, null, 0, 0,
                    null, null, false, false, null, null, null, null, null, null, null, null,
                    List.of(), 0, List.of(), l.note(),
                    "봇 성적을 집계하지 못했다. 거래가 없다는 뜻이 아니라 측정 자체가 실패했다는 뜻이다.");
        }
        return new ControlRoomSnapshotDto.BotGateLine(l.mode(), true, v.state().name(),
                v.trades(), v.distinctDays(), v.dailyMeanPct(), v.marginOfError(), v.profitExceedsUncertainty(),
                v.lossBelowUncertainty(), v.winRatePct(), v.avgWinPct(), v.avgLossPct(), v.worstPct(), v.maxDrawdownPct(),
                l.realizedPnlKrw() == null ? null : l.realizedPnlKrw().longValue(),
                l.firstTradeDay() == null ? null : l.firstTradeDay().toString(),
                l.lastTradeDay() == null ? null : l.lastTradeDay().toString(),
                v.strategies(), v.excludedTrades(), v.blockers(),
                l.note() != null ? l.note() + " — " + v.headline() : v.headline(),
                v.detail());
    }

    /** 집계 실패 — 0 이 아니라 "측정 불가"다(§4c). */
    private static ControlRoomSnapshotDto.BotGate unavailableBotGate(String why) {
        return new ControlRoomSnapshotDto.BotGate(false, null, null, null, List.of(), why,
                "봇 성적 게이트를 집계하지 못했다. 거래가 없다는 뜻이 아니라 측정 자체가 실패했다는 뜻이다.");
    }

    /** 외부 대조 ⑯ — 최근 실행을 규칙 입력으로 옮기고, 대조가 돌았어야 하는지(기한)를 달력·시계로 계산해 넘긴다. */
    private List<DataAnomalyRules.Anomaly> crosscheckAnomalies(
            com.myplatform.backend.crosscheck.ExternalCrosscheckService svc, LocalDateTime now) {
        List<DataAnomalyRules.CrosscheckRunStat> stats = svc.recentRuns().stream()
                .map(r -> new DataAnomalyRules.CrosscheckRunStat(r.runDate(), r.targetBarDate(), r.status(), r.planned(),
                        r.closeStatusByCode(), r.diffPctByCode(), r.staleMixedWithMatch(), r.detailed()))
                .toList();
        DataAnomalyRules.CrosscheckDue due = crosscheckDue(now, stats.isEmpty() ? null : stats.get(0).runDate(),
                bootedAt, marketCalendar);
        return DataAnomalyRules.externalCloseCrosscheck(stats, due, svc.isEnabled());
    }

    /**
     * 그 거래일의 외부 대조 기한 — 크론(10:20:40)이 끝났어야 할 시각. 평소 10:30, 늦게 여는 날은 장 시작 + 30분 중 늦은 쪽
     * (2026-11-19 10:00 개장도 10:30 — 크론 창은 장 시작 10분 뒤부터라 10:20:40 은 창 안이다).
     */
    static LocalDateTime crosscheckDueAt(LocalDate day, MarketCalendarService calendar) {
        java.time.LocalTime base = java.time.LocalTime.of(10, 30);
        java.time.LocalTime fromOpen = calendar.marketOpenOf(day).plusMinutes(30);
        return day.atTime(fromOpen.isAfter(base) ? fromOpen : base);
    }

    /**
     * 대조가 돌았어야 하는가 — 실행이 있어야 할 마지막 거래일(오늘 기한이 지났으면 오늘, 아니면 직전 거래일)과, 마지막 실행 뒤 빠진
     * 거래일 수. 실행 기록이 한 번도 없으면 이 프로세스가 뜬 뒤 기한이 지났는지로 본다(배포 직후 첫 실행 전엔 조용히 — 영원히는 아니다).
     */
    static DataAnomalyRules.CrosscheckDue crosscheckDue(LocalDateTime now, LocalDate latestRunDate, LocalDateTime bootedAt,
                                                        MarketCalendarService calendar) {
        LocalDate today = now.toLocalDate();
        LocalDate expected = !calendar.isMarketClosed(today) && !now.isBefore(crosscheckDueAt(today, calendar))
                ? today : calendar.minusTradingDays(today, 1);
        int missed = latestRunDate == null ? 0 : tradingDaysAfter(latestRunDate, expected, calendar);
        boolean firstRunDue = latestRunDate == null && bootedAt != null
                && crosscheckDueAt(expected, calendar).isAfter(bootedAt);
        return new DataAnomalyRules.CrosscheckDue(expected, missed, firstRunDue);
    }

    /** {@code from} 다음 날부터 {@code to} 까지(포함) 거래일 수. from 이 null 이면 큰 값(=모름 → 경고). */
    static int tradingDaysAfter(LocalDate from, LocalDate to, MarketCalendarService calendar) {
        if (from == null) return 99;
        if (to == null || !to.isAfter(from)) return 0;
        int n = 0;
        for (LocalDate d = from.plusDays(1); !d.isAfter(to) && n < 99; d = d.plusDays(1)) {
            if (!calendar.isMarketClosed(d)) n++;
        }
        return n;
    }

    /** 집계 실패 — 0 이 아니라 "측정 불가"다(§4c). */
    private static ControlRoomSnapshotDto.TrustGate unavailableTrustGate(String why) {
        return new ControlRoomSnapshotDto.TrustGate(false, null, 0, 0, 0,
                null, null, null, false, false, null, null, null, null, 0, List.of(), why,
                "신뢰 게이트를 집계하지 못했다. 표본이 없다는 뜻이 아니라 측정 자체가 실패했다는 뜻이다.",
                null, null, null, null);
    }

    /**
     * 툴팁·크루용 표본 경계 설명 — "왜 이 날짜부터인가"와 "이전 성적은 참고일 뿐"을 같이 적는다. 순수 함수(테스트 대상).
     * 이전 성적을 숨기면 "아직 근거가 없다"로 읽히고, 섞으면 옛 산식 성적이 새 산식 성적으로 읽힌다 — 둘 다 아니다.
     * 시작일은 배포일이 아니라 수정이 재무 수집·추천 캐시·스냅샷까지 반영된 뒤의 첫 온전한 거래일이라 기본값이 없다(미정).
     */
    static String sampleBoundaryCaveat(com.myplatform.backend.service.SignalSampleBoundary.Boundary boundary,
                                       ControlRoomSnapshotDto.LegacyReference legacy) {
        StringBuilder sb = new StringBuilder();
        if (boundary == null || !boundary.isSet()) {
            sb.append("현재 산식 표본 시작일 미정 — 추천 입력 수정(9/29~10/1 재무·실적·지배주주 PER·결산월, 10/1 스크리너 미래 행·AI 순위)이 ")
              .append("재무 수집·추천 캐시·스냅샷까지 반영된 뒤 첫 온전한 거래일로 정한다(RECOMMENDATION_SAMPLE_SINCE). ")
              .append("그 전까지 현재 판정은 없다(검증 중). ");
        } else {
            sb.append("표본은 ").append(boundary.since()).append(" 이후 기록분(현재 산식)만")
              .append(boundary.status() == com.myplatform.backend.service.SignalSampleBoundary.Status.CONFIRMED
                      ? "(확정)" : "(잠정 — 첫 추천 반영 확인 전)")
              .append(" — 추천 입력 수정이 수집·캐시·스냅샷까지 반영된 뒤 첫 온전한 거래일. ");
        }
        if (legacy == null) {
            sb.append("경계 이전 평가 행 없음. ");
        } else {
            sb.append(boundary != null && boundary.isSet() ? "이전 산식(" : "경계 미정 구간(")
              .append(legacy.from()).append("~").append(legacy.toExclusive()).append(" 전) ")
              .append(legacy.rows()).append("건/고유 ").append(legacy.distinctDays()).append("일·대조군 ")
              .append(legacy.controlRows()).append("건(9/1 이후 대조군만): 비용차감 ").append(pctText(legacy.costAdjustedReturn()))
              .append(" · 대조군比 ").append(pctText(legacy.edgeVsControl()))
              .append(" — 참고치이며 현재 판정에 섞지 않는다. ");
        }
        sb.append("표본 30건·고유 10일을 채워도 통과가 아니다 — 비용 차감 수익(+)·대조군 우위 > 불확실성·평균 낙폭 한도를 ")
          .append("기존 규칙대로 본다. 비용 0.18% 에 슬리피지는 빠져 있다(낙관 쪽 하한). ");
        return sb.toString();
    }

    private static String pctText(java.math.BigDecimal v) {
        if (v == null) return "미상";
        return (v.signum() > 0 ? "+" : "") + v.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString() + "%";
    }

    /**
     * 신뢰 게이트 집계 창(일). 넉넉히 잡아도 {@code SignalOutcomeService} 가 phase-38 컷오프로
     * 잘라내므로, 이 값은 "컷오프 이후 전부"를 뜻한다.
     */
    private static final int TRUST_GATE_WINDOW_DAYS = 365;

    /**
     * 수익 수치의 출처(2026-09-21 전환) — 게이트는 <b>V59 교정 평가</b>(기록 시점 가격 → 달력이 정한 D+3 의
     * KRX 종가, 창은 D+1~D+3 세 봉)를 읽는다. 2026-09-17~20 은 기존 3일 평가(배치 실행 시점 현재가, 창 상한
     * 없음)를 읽었고 그 구값은 컬럼에 남아 있지만 여기엔 섞이지 않는다. 교정 평가가 OK 가 아닌 행(봉 결측·
     * 거래정지·지수 없음)은 표본에서 빠지므로 행 수가 구 기준보다 적을 수 있다 — 전환일이 표본 경계다.
     */
    static final String TRUST_GATE_MEASUREMENT_CAVEAT =
            "수익·낙폭은 V59 교정 평가(D+3 KRX 종가) 기준, 2026-09-21 전환 — 교정 미평가 행은 표본에서 빠진다. ";

    /**
     * 종합판단 보드(momentum) 후보를 등급별로 센다. 보드 조회 실패는 0 이 아니라 데이터 없음이다.
     *
     * <p><b>0 건일 때 이유를 함께 싣는다.</b> 2026-09-16 전엔 {@code JudgmentBoardService.getBoard} 가
     * 후보 조회 실패도 예외를 삼키고 빈 목록을 돌려줘서 "진짜 0건"·"조회 실패"·"입력 노후로 미채점"이
     * 전부 같은 0 이었다(2026-08-24 실발생 — 서버 4일 다운 뒤 노후 가드가 채점을 거부해 0 이 됐는데
     * 화면엔 "0종목"만 떴다). 지금은 보드가 조회 실패를 예외로 올려 아래 catch 가 {@code dataAvailable=false}
     * 로 받으므로, 이 블록의 0 은 "컷 통과 0건" 아니면 "입력 노후로 미채점"이다 — 그 둘은
     * <b>추천 스냅샷 신선도</b>로 가른다.
     */
    private ControlRoomSnapshotDto.Candidates candidates() {
        try {
            JudgmentBoardDto board = judgmentBoardService.getBoard("momentum");
            List<JudgmentBoardDto.Row> rows = board.getRows() == null ? List.of() : board.getRows();

            int strongBuy = 0;
            int buy = 0;
            int watch = 0;
            for (JudgmentBoardDto.Row row : rows) {
                if (!row.isScored()) {
                    watch++;                                  // 4-cat 미채점 = 등급 판정 불가
                } else if (row.getTotalScore() >= STRONG_BUY_CUT) {
                    strongBuy++;
                } else if (row.getTotalScore() >= BUY_CUT) {
                    buy++;
                } else {
                    watch++;
                }
            }

            LocalDateTime latestSnapshotAt = latestSnapshotAt();
            Boolean stale = snapshotStale(latestSnapshotAt);
            boolean empty = rows.isEmpty();
            // 컷 통과 0건이면 스냅샷을 저장하지 않아 날짜가 밀린다 — 채점이 정상이었으면 입력 노후가 아니다(2026-11-04)
            boolean scored = recommendationService.lastCalculationScoredNormally();
            int liquidityExcluded = scored ? recommendationService.lastCalculationAllBelowLiquidityFloor() : 0;
            Origin origin = candidatesOrigin();
            return new ControlRoomSnapshotDto.Candidates(true, rows.size(), strongBuy, buy, watch,
                    latestSnapshotAt, stale, origin.asOf(), origin.realtime(),
                    emptyReasonShort(empty, stale, latestSnapshotAt, scored, liquidityExcluded),
                    emptyReason(empty, latestSnapshotAt, stale, scored, liquidityExcluded));
        } catch (Exception e) {
            log.warn("[관제실] 종합판단 보드 조회 실패: {}", e.getMessage());
            return new ControlRoomSnapshotDto.Candidates(false, 0, 0, 0, 0, null, null, null, null,
                    "보드 조회 실패", "종합판단 보드 조회가 예외로 실패했다. 0건이 아니라 측정 불가다.");
        }
    }

    /**
     * 카드 표면용 <b>한 줄</b> 사유. 전체 설명은 {@link #emptyReason}(툴팁·크루 컨텍스트)에 있다.
     *
     * <p>1/5 폭 KPI 카드에 §4c 설명 문단을 그대로 넣었더니 텍스트 벽돌이 됐다(2026-08-25 실측).
     * 표면은 "무슨 일이 일어났는지"만, 근거는 툴팁으로 미룬다 — 짧게 줄이되 근거를 없애지는 않는다.
     */
    /** 컷은 넘었지만 거래대금 하한으로 전부 빠진 경우를 따로 말한다(2026-11-11) — liquidityExcluded = 그렇게 빠진 수(0 이면 아님). */
    static String emptyReasonShort(boolean empty, Boolean stale, LocalDateTime latestSnapshotAt, boolean scored,
                                   int liquidityExcluded) {
        if (empty && scored && liquidityExcluded > 0) return "컷 통과 " + liquidityExcluded + "건 모두 거래대금 하한 미달";
        return emptyReasonShort(empty, stale, latestSnapshotAt, scored);
    }

    static String emptyReasonShort(boolean empty, Boolean stale, LocalDateTime latestSnapshotAt, boolean scored) {
        if (!empty) return null;
        if (scored) return "컷 통과 0건(관망)";
        if (Boolean.TRUE.equals(stale)) return "입력 노후 — 가드가 채점 거부";
        if (latestSnapshotAt == null) return "스냅샷 없음 — 미계산과 구분 불가";
        return "컷 통과 0건(관망)";
    }

    /** 후보 수의 출처 — 실시간 계산인지 어제 스냅샷 폴백인지. */
    private record Origin(String asOf, Boolean realtime) {}

    /**
     * 보드 숫자의 출처를 읽는다.
     *
     * <p>{@code getTop5()} 는 캐시가 비었거나 장외면 <b>DB 스냅샷으로 폴백</b>하고 그 사실을
     * {@code realtime=false} 로 알려준다. 화면이 그걸 안 보여주면 "어제 1건"을 "오늘 1건"으로 읽는다 —
     * 2026-08-26 에 실제로 그랬다(09:00 화면 1종목 / 09:30 재계산 0건).
     *
     * <p>보드가 이미 같은 호출을 했으므로 메모리 캐시 hit 이라 비용은 사실상 0이다.
     */
    private Origin candidatesOrigin() {
        try {
            RecommendationService.Top5Response top5 = recommendationService.getTop5();
            return new Origin(top5.getDataTime(), top5.isRealtime());
        } catch (Exception e) {
            log.warn("[관제실] 후보 출처 조회 실패: {}", e.getMessage());
            return new Origin(null, null);
        }
    }

    /** 후보가 0 건일 때의 전체 설명(툴팁·크루 컨텍스트). 0 건이 아니면 null. */
    static String emptyReason(boolean empty, LocalDateTime latestSnapshotAt, Boolean stale, boolean scored,
                              int liquidityExcluded) {
        if (empty && scored && liquidityExcluded > 0) {
            return "후보 0건 — 채점은 정상으로 돌았고 컷(55점)을 넘은 " + liquidityExcluded + "종목이 모두 거래대금 하한(20일 평균) "
                    + "미달로 빠졌다(2026-11-11 도입 — 화면 가격으로 사고팔기 어려운 종목). 입력 노후가 아니다. 컷 통과 0건이면 "
                    + "스냅샷을 저장하지 않아 스냅샷 날짜는 밀려 있을 수 있다.";
        }
        return emptyReason(empty, latestSnapshotAt, stale, scored);
    }

    static String emptyReason(boolean empty, LocalDateTime latestSnapshotAt, Boolean stale, boolean scored) {
        if (!empty) return null;
        if (scored) {
            return "후보 0건 — 채점은 정상으로 돌았고 컷(55점)을 넘은 종목이 없다. 컷 통과 0건이면 스냅샷을 저장하지 않아 "
                    + "스냅샷 날짜는 밀려 있을 수 있다.";
        }
        return emptyReason(empty, latestSnapshotAt, stale);
    }

    static String emptyReason(boolean empty, LocalDateTime latestSnapshotAt, Boolean stale) {
        if (!empty) return null;
        if (Boolean.TRUE.equals(stale)) {
            return "후보 0건 — 추천 스냅샷이 " + latestSnapshotAt.toLocalDate()
                    + " 로 노후. 입력이 노후하면 노후 가드가 채점을 거부하므로 0 으로 보인다(§4c 정상 동작).";
        }
        if (latestSnapshotAt == null) {
            return "후보 0건 — 추천 스냅샷이 아예 없다. '후보 없음'과 '아직 계산 안 됨'을 구분할 수 없다.";
        }
        return "후보 0건 — 보드가 빈 결과를 반환했다. 조회 실패는 보드가 예외로 올리므로(2026-09-16) "
                + "여기 0건은 '컷 통과 0건'이다.";
    }

    private LocalDateTime latestSnapshotAt() {
        try {
            return recommendationSnapshotRepository.findMaxSnapshotAt().orElse(null);
        } catch (Exception e) {
            log.warn("[관제실] 추천 스냅샷 최신 시각 조회 실패: {}", e.getMessage());
            return null;
        }
    }

    /** 최신 스냅샷이 직전 거래일보다 오래됐는가. 판정 불가면 null(false 로 위장하지 않는다). */
    private Boolean snapshotStale(LocalDateTime latestSnapshotAt) {
        if (latestSnapshotAt == null) return null;
        try {
            LocalDate previousTradingDay = marketCalendar.minusTradingDays(LocalDate.now(clock), 1);
            return latestSnapshotAt.toLocalDate().isBefore(previousTradingDay);
        } catch (Exception e) {
            log.warn("[관제실] 직전 거래일 계산 실패: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 봇 게이트 5종.
     *
     * <p><b>이 목록이 게이트의 정의다.</b> 늘리거나 줄이려면 여기만 고친다 — 전부 설정/DB 읽기이며
     * KIS 호출이 없다(관제실 폴링이 외부 API 를 두드리지 않게).
     *
     * <p>state 는 "진입을 막고 있는가" 기준이다: OPEN=허용 / CLOSED=차단 / UNKNOWN=판정 불가.
     * flag OFF 인 NXT 게이트는 <b>의도된 fail-CLOSED</b> 라 CLOSED 로 표시된다(고장이 아님).
     */
    private ControlRoomSnapshotDto.Gates gates() {
        List<ControlRoomSnapshotDto.Gate> items = new ArrayList<>();

        items.add(gate("kill-switch", "킬스위치", () -> {
            boolean killed = tradingSafetyService.isKilled();
            return new String[]{killed ? "CLOSED" : "OPEN",
                    killed ? "발동 상태 — 수동 해제 전까지 매매 차단" : "정상"};
        }));

        items.add(gate("daily-loss-breaker", "일일손실 서킷", () -> {
            boolean tripped = dailyLossBreakerService.isTrippedToday();
            return new String[]{tripped ? "CLOSED" : "OPEN",
                    tripped ? "오늘 발동 — 신규 진입만 차단(청산은 계속)" : "미발동"};
        }));

        items.add(gate("vol-regime", "VKOSPI 변동성 게이트", () -> {
            VolatilityRegimeService.GateMode mode = volatilityRegimeService.gateMode();
            VolatilityRegimeService.VolRegime regime = volatilityRegimeService.currentVolRegime();
            if (mode == VolatilityRegimeService.GateMode.OFF) {
                return new String[]{"OPEN", "mode=OFF (게이트 무효, 봇 동작 불변) · 국면 " + regime};
            }
            if (regime == VolatilityRegimeService.VolRegime.UNKNOWN) {
                return new String[]{"UNKNOWN", "mode=" + mode + " 이나 VKOSPI 미수집 — skip(fail-open)"};
            }
            boolean blocking = mode == VolatilityRegimeService.GateMode.BLOCK
                    && regime == VolatilityRegimeService.VolRegime.HIGH_VOL;
            return new String[]{blocking ? "CLOSED" : "OPEN", "mode=" + mode + " · 국면 " + regime};
        }));

        items.add(gate("nxt-routing", "NXT 주문 라우팅", () -> new String[]{
                nxtRoutingEnabled ? "OPEN" : "CLOSED",
                nxtRoutingEnabled ? "활성" : "flag OFF — 의도된 fail-CLOSED(거래소구분 파라미터 미확정)"}));

        items.add(gate("nxt-liquidation", "NXT 연장장 청산", () -> new String[]{
                nxtLiquidationEnabled ? "OPEN" : "CLOSED",
                nxtLiquidationEnabled ? "활성" : "flag OFF — 정규장 청산만"}));

        int open = (int) items.stream().filter(g -> "OPEN".equals(g.state())).count();
        boolean anyKnown = items.stream().anyMatch(g -> !"UNKNOWN".equals(g.state()));
        return new ControlRoomSnapshotDto.Gates(anyKnown, open, items.size(), items);
    }

    private ControlRoomSnapshotDto.Gate gate(String key, String label, GateProbe probe) {
        try {
            String[] r = probe.read();
            return new ControlRoomSnapshotDto.Gate(key, label, r[0], r[1]);
        } catch (Exception e) {
            log.warn("[관제실] 게이트 조회 실패 {}: {}", key, e.getMessage());
            return new ControlRoomSnapshotDto.Gate(key, label, "UNKNOWN", "조회 실패: " + e.getMessage());
        }
    }

    @FunctionalInterface
    private interface GateProbe {
        String[] read() throws Exception;
    }

    /**
     * 일일 손실 서킷 — 원(KRW) 단위. 자산 대비 % 킬스위치(-3%/-1.5%)와는 <b>별개 장치</b>라 섞지 않는다.
     *
     * <p>당일 실현손익은 브레이커가 쓰는 것과 <b>같은 리포지토리 메서드·같은 인자</b>로 읽는다
     * (계산 중복이 아니라 동일 쿼리 재사용). 봇 코드는 건드리지 않는다.
     */
    private ControlRoomSnapshotDto.LossBreaker lossBreaker() {
        BotConfig config;
        try {
            config = dailyLossBreakerService.getBreakerConfig();
        } catch (Exception e) {
            log.warn("[관제실] 브레이커 설정 조회 실패: {}", e.getMessage());
            return new ControlRoomSnapshotDto.LossBreaker(false, null, null, null, null, null,
                    "브레이커 설정 조회 실패");
        }

        boolean realMode = isRealMode();
        Long pnl = null;
        String note = null;
        try {
            Long accountId = realMode ? REAL_ACCOUNT_ID
                    : virtualAccountRepository.findFirstByIsActiveTrueOrderByIdDesc()
                            .map(VirtualAccount::getId).orElse(null);
            if (!realMode && accountId == null) {
                pnl = 0L;
                note = "활성 가상계좌 없음 — 당일 거래 0";
            } else {
                LocalDateTime start = LocalDate.now(clock).atStartOfDay();
                BigDecimal sum = tradeHistoryRepository.sumRealizedPnlBetween(
                        accountId, start, start.plusDays(1));
                pnl = sum == null ? 0L : sum.longValue();
            }
        } catch (Exception e) {
            // §4c: 조회 실패를 0 원으로 위장하지 않는다 — null 로 두고 화면이 "조회 실패"를 보여준다.
            log.warn("[관제실] 당일 실현손익 조회 실패: {}", e.getMessage());
            note = "당일 실현손익 조회 실패";
        }

        Long limit = config.getDailyLossLimitKrw() == null ? null : config.getDailyLossLimitKrw().longValue();
        Boolean enabled = config.getDailyLossBreakerEnabled() == null || config.getDailyLossBreakerEnabled();
        boolean tripped = safeTrippedToday();

        return new ControlRoomSnapshotDto.LossBreaker(true, pnl, limit, enabled, tripped,
                realMode ? "REAL" : "VIRTUAL", note);
    }

    private boolean safeTrippedToday() {
        try {
            return dailyLossBreakerService.isTrippedToday();
        } catch (Exception e) {
            log.warn("[관제실] 브레이커 발동 여부 조회 실패: {}", e.getMessage());
            return false;
        }
    }

    private boolean isRealMode() {
        try {
            return botConfigRepository.findByConfigKey(BOT_CONFIG_KEY)
                    .map(c -> "REAL".equalsIgnoreCase(c.getTradingMode()))
                    .orElse(false);
        } catch (Exception e) {
            log.warn("[관제실] 봇 매매 모드 조회 실패 — VIRTUAL 로 표시: {}", e.getMessage());
            return false;
        }
    }

    /** VKOSPI 국면. 목업의 "streak Nd" 는 소스가 없어 담지 않는다(§4c). */
    private ControlRoomSnapshotDto.VolRegime volRegime() {
        try {
            VolatilityRegimeService.VolRegime regime = volatilityRegimeService.currentVolRegime();
            VolatilityRegimeService.GateMode mode = volatilityRegimeService.gateMode();
            boolean known = regime != VolatilityRegimeService.VolRegime.UNKNOWN;
            return new ControlRoomSnapshotDto.VolRegime(known, regime.name(), mode.name(),
                    known ? null : "VKOSPI 미수집 — 가짜 NORMAL 로 채우지 않음");
        } catch (Exception e) {
            log.warn("[관제실] 변동성 국면 조회 실패: {}", e.getMessage());
            return new ControlRoomSnapshotDto.VolRegime(false, null, null, "국면 조회 실패");
        }
    }

    private ControlRoomSnapshotDto.Undecided undecided(DecisionCalendarParser.Result decisions) {
        return new ControlRoomSnapshotDto.Undecided(
                decisions.recordTableFound(), decisions.undecidedCount(), decisions.rosterSize());
    }

    // ==================== 캘린더 ====================

    private ControlRoomSnapshotDto.Calendar calendar(DecisionCalendarParser.Result decisions,
                                                     String targetMonth, LocalDate today) {
        List<ControlRoomSnapshotDto.CalendarEntry> entries = decisions.entries().stream()
                .map(e -> new ControlRoomSnapshotDto.CalendarEntry(
                        e.id(), e.title(), e.due(), e.status(), e.decidedOn(), e.result(),
                        e.trigger(), e.kind(), e.isOverdue(today)))
                .sorted(Comparator.comparing(ControlRoomSnapshotDto.CalendarEntry::due))
                .toList();

        List<ControlRoomSnapshotDto.CalendarEntry> overdue =
                entries.stream().filter(ControlRoomSnapshotDto.CalendarEntry::overdue).toList();
        List<ControlRoomSnapshotDto.CalendarEntry> conditionWaiting = entries.stream()
                .filter(e -> e.trigger() != null && !e.trigger().isBlank())
                .toList();

        // D-day = 오늘 이후 가장 가까운 due. 지난 건 OVERDUE 로 따로 세므로 제외한다.
        LocalDate nextDue = entries.stream()
                .map(ControlRoomSnapshotDto.CalendarEntry::due)
                .filter(d -> d != null && !d.isBefore(today))
                .min(Comparator.naturalOrder())
                .orElse(null);
        Integer dDay = nextDue == null ? null : (int) ChronoUnit.DAYS.between(today, nextDue);

        return new ControlRoomSnapshotDto.Calendar(decisions.dataAvailable(), entries, overdue,
                conditionWaiting, weeklyFeedback(YearMonth.parse(targetMonth), today), nextDue, dDay);
    }

    /**
     * 주간 신호 정확도 피드백 — 판정이 아니라 크론({@code 0 0 18 * * SUN})에서 유도한다.
     *
     * <p>§4c: <b>지난 일요일은 실제 리포트 존재 여부로 실행/미실행을 가른다.</b> 안 돌았는데 초록 점을
     * 찍으면 "피드백이 돌고 있다"는 거짓 안심을 준다. 조회 창(최근 12주) 밖이라 알 수 없으면 UNKNOWN.
     */
    private List<ControlRoomSnapshotDto.WeeklyFeedback> weeklyFeedback(YearMonth month, LocalDate today) {
        List<SignalWeeklyAccuracy> rows;
        try {
            rows = weeklyRepository.findTop12ByOrderByWeekStartDesc();
        } catch (Exception e) {
            log.warn("[관제실] 주간 리포트 이력 조회 실패: {}", e.getMessage());
            rows = List.of();
        }

        Set<LocalDate> ranDates = new HashSet<>();
        LocalDate oldestKnown = null;
        for (SignalWeeklyAccuracy row : rows) {
            if (row.getGeneratedAt() == null) continue;
            LocalDate d = row.getGeneratedAt().toLocalDate();
            ranDates.add(d);
            if (oldestKnown == null || d.isBefore(oldestKnown)) oldestKnown = d;
        }
        boolean noReportsAtAll = rows.isEmpty();

        List<ControlRoomSnapshotDto.WeeklyFeedback> result = new ArrayList<>();
        for (LocalDate d = month.atDay(1); !d.isAfter(month.atEndOfMonth()); d = d.plusDays(1)) {
            if (d.getDayOfWeek() != DayOfWeek.SUNDAY) continue;

            String state;
            if (d.isAfter(today)) {
                state = "SCHEDULED";
            } else if (ranDates.contains(d)) {
                state = "RAN";
            } else if (noReportsAtAll || (oldestKnown != null && !d.isBefore(oldestKnown))) {
                state = "MISSED";
            } else {
                state = "UNKNOWN";   // 조회 창 밖 — 미실행으로 단정하지 않는다
            }
            result.add(new ControlRoomSnapshotDto.WeeklyFeedback(d, state));
        }
        return result;
    }

    // ==================== FLAGGED ====================

    /**
     * 파일 플래그 + 시스템 유도 플래그.
     *
     * <p>유도 항목 2종: <b>파싱 오류</b>(조용히 건너뛰지 않기 위해)와 <b>미등록 판정</b>(판정 기록 표엔
     * 있는데 캘린더 YAML 에 없어 화면에서 사라지는 안건). 둘 다 {@code derived=true} 로 표시해
     * 사람이 적은 항목과 구분한다.
     */
    private ControlRoomSnapshotDto.Flagged flagged(ControlRoomFlagParser.Result flags,
                                                   DecisionCalendarParser.Result decisions,
                                                   LocalDate today) {
        List<ControlRoomSnapshotDto.FlagItem> items = new ArrayList<>();

        for (ControlRoomFlagParser.Flag f : flags.flags()) {
            Integer age = f.recordedOn() == null ? null
                    : (int) ChronoUnit.DAYS.between(f.recordedOn(), today);
            items.add(new ControlRoomSnapshotDto.FlagItem(f.id(), f.severity(), f.title(), f.key(),
                    f.body(), f.recordedOn(), age, f.ref(), false));
        }

        if (!decisions.unregisteredTitles().isEmpty()) {
            items.add(new ControlRoomSnapshotDto.FlagItem(
                    "unregistered-decisions",
                    ControlRoomFlagParser.SEVERITY_WARNING,
                    "미등록 판정 " + decisions.unregisteredTitles().size() + "건",
                    "SCHEDULE_DECISIONS.md",
                    "판정 기록 표엔 있는데 캘린더 YAML 블록에 없어 캘린더에 뜨지 않는 안건: "
                            + String.join(", ", decisions.unregisteredTitles()),
                    today, 0, "docs/SCHEDULE_DECISIONS.md 관제실 기계 판독 블록", true));
        }

        List<String> parseErrors = new ArrayList<>(decisions.parseErrors());
        parseErrors.addAll(flags.parseErrors());
        for (String error : parseErrors) {
            items.add(new ControlRoomSnapshotDto.FlagItem(
                    "parse-error", ControlRoomFlagParser.SEVERITY_CRITICAL, error, "파싱",
                    "문서 항목을 읽지 못해 화면에서 누락됐다. 해당 항목을 고치기 전까지 관제실 수치는 불완전하다.",
                    today, 0, null, true));
        }

        long critical = items.stream()
                .filter(f -> ControlRoomFlagParser.SEVERITY_CRITICAL.equals(f.severity()))
                .count();
        // 파일을 못 읽었어도 유도 플래그는 남을 수 있으므로 dataAvailable 은 파일 기준 그대로 전달한다.
        return new ControlRoomSnapshotDto.Flagged(flags.dataAvailable(), items, critical);
    }

    // ==================== 크루 상태 ====================

    private ControlRoomSnapshotDto.CrewStatus crewStatus(LocalDate today) {
        long usedToday;
        boolean running;
        try {
            LocalDateTime start = today.atStartOfDay();
            usedToday = crewSessionRepository.countByStartedAtBetween(start, start.plusDays(1));
            running = crewSessionRepository.countByStatus(CrewSession.Status.RUNNING) > 0;
        } catch (Exception e) {
            log.warn("[관제실] 크루 세션 집계 실패: {}", e.getMessage());
            usedToday = 0;
            running = false;
        }

        Optional<String> blocked = modelAvailability.disabledReason();
        return new ControlRoomSnapshotDto.CrewStatus(
                blocked.isEmpty(),
                blocked.orElse(null),
                crewProperties.getModel(),
                crewProperties.getDailyLimit(),
                usedToday,
                running);
    }

    private static String normalizeMonth(String month, LocalDate today) {
        if (month == null || month.isBlank()) return YearMonth.from(today).toString();
        try {
            return YearMonth.parse(month.trim()).toString();
        } catch (RuntimeException e) {
            return YearMonth.from(today).toString();
        }
    }
}
