package com.myplatform.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.myplatform.backend.dto.WeeklySignalAccuracyDto;
import com.myplatform.backend.entity.SignalOutcome;
import com.myplatform.backend.entity.SignalWeeklyAccuracy;
import com.myplatform.backend.repository.SignalOutcomeRepository;
import com.myplatform.backend.repository.SignalWeeklyAccuracyRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.beans.factory.ObjectProvider;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 주간 예측력 측정 서비스 — 주 경계(Clock)·board 격리 위임·UPSERT·prior 플래그 제외 검증.
 * 집계 정확성은 {@link WeeklyAccuracyAggregatorTest} 담당(순수 함수). 여기선 오케스트레이션만.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SignalWeeklyReportServiceTest {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    @Mock private SignalOutcomeRepository outcomeRepository;
    @Mock private SignalWeeklyAccuracyRepository weeklyRepository;
    @Mock private SchedulerLockService schedulerLockService;
    @Mock private ObjectProvider<TelegramNotificationService> telegramProvider;

    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

    /** 표본 시작일 — 이 클래스의 고정 날짜(6월 말~8월)가 다 들어오게 이르게 둔다. 경계를 보는 테스트만 바꾼다. */
    private String sampleSince = "2026-06-25";

    private SignalWeeklyReportService service(LocalDate today) {
        Clock clock = Clock.fixed(today.atStartOfDay(KST).toInstant(), KST);
        return new SignalWeeklyReportService(outcomeRepository, weeklyRepository,
                schedulerLockService, telegramProvider, objectMapper, clock, null, outcomes(), null);
    }

    /** 진짜 {@link SignalOutcomeService} — 표본 규칙(경계·교정값·보드 격리·최초 1건)이 이 리포트에도 그대로 걸리는지 본다. */
    @SuppressWarnings("unchecked")
    private ObjectProvider<SignalOutcomeService> outcomes() {
        ObjectProvider<SignalSampleBoundary> boundary = org.mockito.Mockito.mock(ObjectProvider.class);
        when(boundary.getIfAvailable()).thenReturn(new SignalSampleBoundary(sampleSince, true));
        ObjectProvider<SignalOutcomeService> provider = org.mockito.Mockito.mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(SignalOutcomeCurrentSampleTest.service(outcomeRepository, boundary));
        return provider;
    }

    private void sample(List<SignalOutcome> rows) {
        when(outcomeRepository.findD3OkSince(any(), any())).thenReturn(rows);
    }

    @BeforeEach
    void setup() {
        lenient().when(telegramProvider.getIfAvailable()).thenReturn(null); // 텔레그램 미설정
        lenient().when(outcomeRepository.findD3OkSince(any(), any())).thenReturn(new ArrayList<>());
        lenient().when(outcomeRepository.findBoardSignalsBetween(any(), any())).thenReturn(new ArrayList<>());
        lenient().when(weeklyRepository.findByWeekStart(any())).thenReturn(java.util.Optional.empty());
        lenient().when(weeklyRepository.findTop12ByOrderByWeekStartDesc()).thenReturn(new ArrayList<>());
    }

    @Test
    @DisplayName("일요일 실행 → weekEnd=직전 완료 주 일요일 (오늘 끝나는 주 아님 — 수~금이 아직 미평가라 월·화만 담기던 P1-C)")
    void weekBoundary_sunday() {
        // 2026-07-05 = 일요일 → 대상 주 = 06-22(월)~06-28(일). 그 주 금요일 시그널까지 목요일(7/2) 저녁에
        // 평가 완료라 온전한 주다. 오늘 끝나는 주(6/29~7/5)를 잡으면 월요일 시그널만 평가돼 있다.
        LocalDate sunday = LocalDate.of(2026, 7, 5);
        assertThat(sunday.getDayOfWeek().getValue()).isEqualTo(7);

        WeeklySignalAccuracyDto dto = service(sunday).generateWeeklyReport("system");

        assertThat(dto.getWeekEnd()).isEqualTo(LocalDate.of(2026, 6, 28));
        assertThat(dto.getWeekStart()).isEqualTo(LocalDate.of(2026, 6, 22)); // 월요일
    }

    @Test
    @DisplayName("수요일 수동 실행 → 직전 일요일 종료 주는 아직 미평가(금요일 시그널이 목요일 저녁 평가) → 한 주 더 뒤로 (A-9)")
    void weekBoundary_midweekGoesBackOneMore() {
        // 2026-07-08 = 수요일. 6/29~7/5 주의 금요일(7/3) 시그널은 7/9(목) 19:45 평가 — 아직 미완이므로
        // 그 주를 집계하면 "월·화 표본만 담긴 스냅샷"이 UPSERT 로 영속화된다(P1-C 의 수동 경로 재현).
        LocalDate wed = LocalDate.of(2026, 7, 8);
        assertThat(wed.getDayOfWeek().getValue()).isEqualTo(3);

        WeeklySignalAccuracyDto dto = service(wed).generateWeeklyReport("manual");

        assertThat(dto.getWeekEnd()).isEqualTo(LocalDate.of(2026, 6, 28));
        assertThat(dto.getWeekStart()).isEqualTo(LocalDate.of(2026, 6, 22));
    }

    @Test
    @DisplayName("재현(2026-12-24): 목요일 18:30 엔 직전 주 금요일 신호가 아직 평가 전이다(교정 평가는 목 19:45) → 한 주 더 뒤로, 금요일부터 그 주")
    void weekBoundary_thursdayGoesBackFridayKeepsLastWeek() {
        LocalDate thu = LocalDate.of(2026, 7, 9);
        assertThat(thu.getDayOfWeek().getValue()).isEqualTo(4);
        assertThat(SignalWeeklyReportService.resolveTargetWeekEnd(thu)).isEqualTo(LocalDate.of(2026, 6, 28));

        WeeklySignalAccuracyDto dto = service(thu.plusDays(1)).generateWeeklyReport("manual");

        assertThat(dto.getWeekEnd()).isEqualTo(LocalDate.of(2026, 7, 5));
        assertThat(dto.getWeekStart()).isEqualTo(LocalDate.of(2026, 6, 29));
    }

    @Test
    @DisplayName("재현(2026-12-24): 표본은 화면·게이트와 같은 것 — 시작일 이전 신호와 옛 평가값은 들어가지 않는다")
    void usesTheCurrentSampleNotTheOldEra() {
        // 12/20 메시지: '누적 575건' 중 340건이 11/20 이전 점수 산식의 신호였고, 값은 19:30 배치 시점 가격(옛 평가)이었다.
        sampleSince = "2026-11-20";
        SignalOutcome oldEra = d3("OLD", LocalDate.of(2026, 8, 3), 16, false, "-9.0");
        SignalOutcome thisWeek = d3("NEW1", LocalDate.of(2026, 12, 15), 16, true, "2.0");
        SignalOutcome earlier = d3("NEW2", LocalDate.of(2026, 12, 1), 16, true, "4.0");
        sample(List.of(oldEra, thisWeek, earlier));

        WeeklySignalAccuracyDto dto = service(LocalDate.of(2026, 12, 27)).generateWeeklyReport("system");

        assertThat(dto.getSampleSince()).isEqualTo(LocalDate.of(2026, 11, 20));
        assertThat(dto.getWeeklyN()).isEqualTo(1);
        assertThat(dto.getCumulativeN()).as("시작일 이전 1건은 빠진다").isEqualTo(2);
        assertThat(supply(dto).getCumulativeHitRate()).as("교정 평가 — 옛 평가는 둘 다 미적중").isEqualByComparingTo("100.00");
        assertThat(supply(dto).getCumulativeAvgAlpha()).isEqualByComparingTo("3.00");
    }

    @Test
    @DisplayName("평가를 못 한 그 주 신호는 세어서 말한다 — 휴장일이 낀 주는 주 후반이 일요일까지 확정되지 않는다")
    void countsSignalsNotEvaluatedYet() {
        sampleSince = "2026-11-20";
        SignalOutcome done = d3("A", LocalDate.of(2026, 12, 23), 12, true, "1.0");
        SignalOutcome pending = d3("B", LocalDate.of(2026, 12, 24), 12, true, "1.0");
        pending.setD3Status(null);
        SignalOutcome promoted = d3("A", LocalDate.of(2026, 12, 23), 12, true, "1.0");   // 같은 날 승격 행 — 신호는 하나다
        promoted.setSignalType("STRONG_BUY");
        promoted.setCreatedAt(LocalDate.of(2026, 12, 23).atTime(14, 0));
        sample(List.of(done));
        when(outcomeRepository.findBoardSignalsBetween(LocalDate.of(2026, 12, 21), LocalDate.of(2026, 12, 27)))
                .thenReturn(List.of(done, pending, promoted));

        WeeklySignalAccuracyDto dto = service(LocalDate.of(2027, 1, 3)).generateWeeklyReport("system");

        assertThat(dto.getWeeklyN()).isEqualTo(1);
        assertThat(dto.getWeeklyNotEvaluatedN()).isEqualTo(1);
        assertThat(service(LocalDate.of(2027, 1, 3)).buildTelegramSummary(dto, List.of(), false))
                .contains("이번 주 1건(평가를 못 한 1건 제외)").contains("누적 1건(2026-11-20~ 현재 점수 산식)");
    }

    @Test
    @DisplayName("표본 시작일이 미정이면 옛 성적으로 채우지 않는다 — 0건이고 문구도 '검증 중'")
    void unsetBoundarySaysVerifying() {
        sampleSince = "";
        sample(strongSupply(10, true, "2.0"));

        WeeklySignalAccuracyDto dto = service(LocalDate.of(2026, 12, 27)).generateWeeklyReport("system");

        assertThat(dto.getSampleSince()).isNull();
        assertThat(dto.getCumulativeN()).isZero();
        assertThat(service(LocalDate.of(2026, 12, 27)).buildTelegramSummary(dto, List.of(), false))
                .contains("검증 중").doesNotContain("카테고리별 적중률");
    }

    @Test
    @DisplayName("재현(2026-12-24): 그 점수대 신호가 하나도 없으면 '적중 0%' 가 아니라 '해당 신호 없음'")
    void noSignalIsNotZeroPercent() {
        sampleSince = "2026-11-20";
        sample(List.of(d3("A", LocalDate.of(2026, 12, 15), 16, true, "2.0")));

        SignalWeeklyReportService svc = service(LocalDate.of(2026, 12, 27));
        String text = svc.buildTelegramSummary(svc.generateWeeklyReport("system"), List.of(), false);

        assertThat(text).contains("• 수급: 적중 100.00%").contains("• 실적: 해당 신호 없음");
        assertThat(text).doesNotContain("적중 0% ").doesNotContain("적중 0.00% / alpha -");
    }

    @Test
    @DisplayName("prior 스트릭 — 대상 주보다 나중(미래) 주 스냅샷은 제외 (A-10)")
    void priorFlags_excludeFutureWeeks() {
        // 일요일 크론(대상 주 6/22)보다 나중 주(6/29) 스냅샷이 수동 트리거로 이미 존재하는 상황
        LocalDate sunday = LocalDate.of(2026, 7, 5);
        SignalWeeklyAccuracy future = snap(LocalDate.of(2026, 6, 29), true);   // 미래 주 — 제외돼야
        SignalWeeklyAccuracy past = snap(LocalDate.of(2026, 6, 15), false);    // 과거 주 — 포함
        when(weeklyRepository.findTop12ByOrderByWeekStartDesc()).thenReturn(List.of(future, past));
        sample(strongSupply(10, false, "-2.0"));

        WeeklySignalAccuracyDto dto = service(sunday).generateWeeklyReport("system");

        // prior 가 [past=false]뿐이면 스트릭은 이번 주 1주째 — future(true)가 섞이면 2주째 경고가 떠버린다
        assertThat(dto.getWarnings()).noneSatisfy(w -> assertThat(w).contains("2주째"));
    }

    @Test
    @DisplayName("board 격리 위임 — STRONG_BUY/BUY 만 집계 입력(AI_*/SURGE 제외)")
    void boardIsolation_delegated() {
        LocalDate sunday = LocalDate.of(2026, 7, 5);
        List<SignalOutcome> weeklyRaw = List.of(
                sig("BUY", 12), sig("STRONG_BUY", 12), sig("AI_BUY", 12), sig("SURGE_HOT", 12));
        sample(weeklyRaw);

        WeeklySignalAccuracyDto dto = service(sunday).generateWeeklyReport("system");

        // 4건 중 board 2건만 weeklyN 에 반영(filterBoardSignals 위임 확인)
        assertThat(dto.getWeeklyN()).isEqualTo(2);
    }

    @Test
    @DisplayName("dedup 위임 — 같은 종목·같은 날 BUY→STRONG_BUY 승격 2행은 1건으로 계상 (P2-F)")
    void sameStockDayUpgrade_countedOnce() {
        LocalDate sunday = LocalDate.of(2026, 7, 5);
        SignalOutcome buy = sig("BUY", 12);
        SignalOutcome upgraded = sig("STRONG_BUY", 12);
        upgraded.setStockCode(buy.getStockCode());   // 같은 종목·같은 날 — 장중 등급 승격 시나리오
        buy.setCreatedAt(java.time.LocalDateTime.of(2026, 6, 26, 11, 30));
        upgraded.setCreatedAt(java.time.LocalDateTime.of(2026, 6, 26, 17, 0));
        sample(List.of(buy, upgraded));

        WeeklySignalAccuracyDto dto = service(sunday).generateWeeklyReport("system");

        assertThat(dto.getWeeklyN()).isEqualTo(1);   // 2행이 아니라 1건(최초 기록)
    }

    @Test
    @DisplayName("UPSERT — 스냅샷 저장 시 week/weeklyN/cumulativeN/generatedBy 세팅")
    void persist_upsert() {
        LocalDate sunday = LocalDate.of(2026, 7, 5);
        sample(List.of(sig("BUY", 12), sig("STRONG_BUY", 12)));

        service(sunday).generateWeeklyReport("manual");

        ArgumentCaptor<SignalWeeklyAccuracy> cap = ArgumentCaptor.forClass(SignalWeeklyAccuracy.class);
        verify(weeklyRepository).save(cap.capture());
        SignalWeeklyAccuracy saved = cap.getValue();
        assertThat(saved.getWeekStart()).isEqualTo(LocalDate.of(2026, 6, 22));
        assertThat(saved.getWeekEnd()).isEqualTo(LocalDate.of(2026, 6, 28));
        assertThat(saved.getWeeklyN()).isEqualTo(2);
        assertThat(saved.getGeneratedBy()).isEqualTo("manual");
        assertThat(saved.getReportJson()).isNotBlank();
    }

    @Test
    @DisplayName("prior 스트릭 플래그 — 재생성 시 같은 weekStart 스냅샷은 제외(중복 카운트 방지)")
    void priorFlags_excludeCurrentWeek() {
        LocalDate sunday = LocalDate.of(2026, 7, 5);
        LocalDate weekStart = LocalDate.of(2026, 6, 22);

        // 누적: 강세수급 10건·alpha 음수 → supplyInverted=true
        sample(strongSupply(10, false, "-2.0"));

        // 이전 스냅샷 2개: 하나는 이번 주 자신(제외돼야), 하나는 지난 주(true)
        SignalWeeklyAccuracy self = snap(weekStart, true);
        SignalWeeklyAccuracy prev = snap(weekStart.minusWeeks(1), true);
        when(weeklyRepository.findTop12ByOrderByWeekStartDesc()).thenReturn(List.of(self, prev));

        WeeklySignalAccuracyDto dto = service(sunday).generateWeeklyReport("system");

        // 자신 제외 → prior=[true](지난 주 1개) + 이번 주 true = 스트릭 2 → 경고
        assertThat(dto.getWarnings()).anySatisfy(w -> assertThat(w).contains("수급 역상관 지속 2주째"));
    }

    // ---- helpers ----

    /** 타입별 서로 다른 종목코드 — 같은 종목·같은 날 중복은 dedupPerStockDay 로 1건이 되므로(P2-F)
     *  "서로 다른 시그널 N건" 픽스처는 종목을 갈라야 한다(중복 시나리오는 전용 테스트에서 명시적으로). */
    private SignalOutcome sig(String type, Integer supply) {
        SignalOutcome s = d3("T-" + type, LocalDate.of(2026, 6, 26), supply, true, "1.0");
        s.setSignalType(type);
        return s;
    }

    /** 교정 D+3 평가가 끝난 BUY 행 — 옛 평가값은 일부러 미적중·−9% 로 둬서 어느 쪽을 읽는지 드러낸다. */
    private static SignalOutcome d3(String code, LocalDate date, Integer supply, boolean hit, String alpha) {
        SignalOutcome s = SignalOutcome.builder()
                .signalType("BUY").stockCode(code).signalDate(date)
                .signalScore(60).priceAtSignal(new BigDecimal("10000")).supplyDemandAtSignal(supply)
                .hit(false).pctChange3d(new BigDecimal("-9.00")).alpha3d(new BigDecimal("-9.0"))
                .evaluatedAt(date.plusDays(5).atTime(19, 30))
                .d3Status("OK").d3Hit(hit).d3PctChange(new BigDecimal(hit ? "1.00" : "-1.00")).d3Alpha(new BigDecimal(alpha))
                .d3EvaluatedAt(date.plusDays(6).atTime(19, 45)).build();
        s.setCreatedAt(date.atTime(11, 30));
        return s;
    }

    private static WeeklySignalAccuracyDto.CategoryTrend supply(WeeklySignalAccuracyDto dto) {
        return dto.getCategoryTrends().stream().filter(t -> "supplyDemand".equals(t.getKey())).findFirst().orElseThrow();
    }

    private List<SignalOutcome> strongSupply(int n, boolean hit, String alpha) {
        List<SignalOutcome> rows = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            rows.add(d3(String.format("S%05d", i), LocalDate.of(2026, 6, 26), 16, hit, alpha));
        }
        return rows;
    }

    private SignalWeeklyAccuracy snap(LocalDate weekStart, boolean supplyInverted) {
        return SignalWeeklyAccuracy.builder()
                .weekStart(weekStart).weekEnd(weekStart.plusDays(6))
                .weeklyN(20).cumulativeN(50).supplyInverted(supplyInverted)
                .generatedBy("system").build();
    }
    // ==================== 놓친 주 따라잡기 (2026-08-28) ====================

    @Test
    @DisplayName("직전 완료 주 스냅샷이 없으면 따라잡아 생성한다 — 일요일 크론을 놓친 경우")
    void catchUpRunsWhenSnapshotMissing() {
        // 실사고 재현: 8/20~24 서버 다운으로 8/23(일) 크론이 통째로 빠졌다.
        // 금요일(8/28)에 따라잡으면 resolveTargetWeekEnd 가 같은 주(8/17~8/23)를 고른다.
        LocalDate friday = LocalDate.of(2026, 8, 28);
        assertThat(friday.getDayOfWeek().getValue()).isEqualTo(5);
        when(schedulerLockService.tryLock(any(), any())).thenReturn(true);
        when(weeklyRepository.findByWeekStart(any())).thenReturn(java.util.Optional.empty());

        service(friday).weeklyReportCatchUp();

        ArgumentCaptor<SignalWeeklyAccuracy> saved = ArgumentCaptor.forClass(SignalWeeklyAccuracy.class);
        verify(weeklyRepository).save(saved.capture());
        assertThat(saved.getValue().getWeekStart()).isEqualTo(LocalDate.of(2026, 8, 17));
        assertThat(saved.getValue().getWeekEnd()).isEqualTo(LocalDate.of(2026, 8, 23));
    }

    @Test
    @DisplayName("스냅샷이 이미 있으면 아무것도 안 한다 — 매일 도는 잡이 매일 시끄러우면 안 된다")
    void catchUpIsSilentWhenSnapshotExists() {
        LocalDate friday = LocalDate.of(2026, 8, 28);
        when(weeklyRepository.findByWeekStart(LocalDate.of(2026, 8, 17)))
                .thenReturn(java.util.Optional.of(new SignalWeeklyAccuracy()));

        service(friday).weeklyReportCatchUp();

        verify(weeklyRepository, org.mockito.Mockito.never()).save(any());
        // 락도 잡지 않는다 — 필요 없는데 잡으면 본 크론과 경합한다
        verify(schedulerLockService, org.mockito.Mockito.never()).tryLock(any(), any());
    }

    @Test
    @DisplayName("⚠ 따라잡기는 '놓친 주'가 아니라 '지금 기준 직전 완료 주'를 채운다 — 과거 구멍은 안 메운다")
    void catchUpFillsCurrentTargetNotTheMissedWeek() {
        // resolveTargetWeekEnd 는 today 기준이라 시간이 지나면 대상 주가 앞으로 이동한다.
        //   8/23(일) 크론이 돌았다면 → 8/16 주를 만들었을 것
        //   8/28(금) 따라잡기는     → 8/23 주를 만든다
        // 즉 8/23 크론을 놓치면 8/16 주는 따라잡기로 복구되지 않는다.
        // 이 테스트는 그 한계를 '고정'한다 — 나중에 gap-fill 을 넣을 때 여기가 바뀌어야 한다.
        assertThat(SignalWeeklyReportService.resolveTargetWeekEnd(LocalDate.of(2026, 8, 23)))
                .isEqualTo(LocalDate.of(2026, 8, 16));
        assertThat(SignalWeeklyReportService.resolveTargetWeekEnd(LocalDate.of(2026, 8, 28)))
                .isEqualTo(LocalDate.of(2026, 8, 23));
    }

    @Test
    @DisplayName("따라잡기와 다음 일요일 크론은 같은 주 — 2일 일찍 돌 뿐이고 UPSERT 라 무해")
    void catchUpMatchesNextSundayCron() {
        // 8/28(금) 따라잡기가 만드는 주 == 8/30(일) 본 크론이 만들 주.
        // 그래서 따라잡기가 '미리 당겨 만든' 값이 일요일에 덮어써져도 같은 값이다.
        assertThat(SignalWeeklyReportService.resolveTargetWeekEnd(LocalDate.of(2026, 8, 28)))
                .isEqualTo(SignalWeeklyReportService.resolveTargetWeekEnd(LocalDate.of(2026, 8, 30)));
    }

    @Test
    @DisplayName("락을 못 잡으면 조용히 물러난다 — 본 크론이 이미 돌고 있는 경우")
    void catchUpBacksOffWhenLocked() {
        LocalDate friday = LocalDate.of(2026, 8, 28);
        when(weeklyRepository.findByWeekStart(any())).thenReturn(java.util.Optional.empty());
        when(schedulerLockService.tryLock(any(), any())).thenReturn(false);

        service(friday).weeklyReportCatchUp();

        verify(weeklyRepository, org.mockito.Mockito.never()).save(any());
    }

    @Test
    @DisplayName("재현(2026-10-19): 정상 운영 목요일엔 돌지 않는다 — 지난 일요일 크론이 만든 주가 있으면, 다음 일요일 차례인 주가 아직 없어도 놓친 게 아니다")
    void catchUpIsSilentOnNormalThursday() {
        // 일요일 크론(8/30)은 8/17~8/23 주를 만든다. 목요일(9/3)부터 '오늘 기준 대상 주'는 8/24~8/30 인데 그 주는 9/6(일) 크론
        // 차례라 아직 없다 — 예전엔 그걸 '놓친 주'로 보고 매주 목요일 18:30 에 경고와 함께 돌아 같은 주 리포트가 목·일 두 번 나갔다.
        LocalDate thursday = LocalDate.of(2026, 9, 3);
        assertThat(thursday.getDayOfWeek().getValue()).isEqualTo(4);
        when(schedulerLockService.tryLock(any(), any())).thenReturn(true);
        when(weeklyRepository.findByWeekStart(LocalDate.of(2026, 8, 17)))
                .thenReturn(java.util.Optional.of(new SignalWeeklyAccuracy()));
        when(weeklyRepository.findByWeekStart(LocalDate.of(2026, 8, 24))).thenReturn(java.util.Optional.empty());

        service(thursday).weeklyReportCatchUp();

        verify(weeklyRepository, org.mockito.Mockito.never()).save(any());
    }

    @Test
    @DisplayName("일요일 크론을 놓쳤으면 월요일에 그 주를 채운다 — 일요일 크론이 만들었을 주와 같다")
    void catchUpOnMondayAfterMissedSunday() {
        LocalDate monday = LocalDate.of(2026, 8, 31);   // 8/30(일) 크론을 놓침 → 그 크론의 주 = 8/17~8/23
        when(schedulerLockService.tryLock(any(), any())).thenReturn(true);
        when(weeklyRepository.findByWeekStart(any())).thenReturn(java.util.Optional.empty());

        service(monday).weeklyReportCatchUp();

        ArgumentCaptor<SignalWeeklyAccuracy> saved = ArgumentCaptor.forClass(SignalWeeklyAccuracy.class);
        verify(weeklyRepository).save(saved.capture());
        assertThat(saved.getValue().getWeekStart()).isEqualTo(LocalDate.of(2026, 8, 17));
    }
}
