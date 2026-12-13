package com.myplatform.backend.controlroom;

import com.myplatform.backend.service.StockStatusService;
import org.springframework.scheduling.support.CronExpression;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 데이터 이상 판정 규칙 — 순수 함수. <b>전부 실제로 겪은 사고에서 나온 기준</b>이다.
 *
 * <h3>왜 AI 가 아니라 규칙인가</h3>
 * 관제실 크루는 <b>툴이 하나도 없다</b>(§7). DB·파일·API 어디에도 못 닿으므로
 * "이상한 데이터를 찾아와라"를 시킬 수 없고, 시켜서도 안 된다 —
 * "틀려도 아무 일이 안 일어난다"가 그 화면의 존재 이유다.
 *
 * <p>그래서 역할을 나눈다: <b>탐지는 결정적 규칙이 하고, 크루는 그 결과를 읽고 우선순위를 논한다.</b>
 * 2026-08-26 에 만든 '재무 입력층' KPI 가 그 첫 사례였고 하루 만에 실제 장애를 잡았다.
 * 이 클래스는 그 패턴을 사고별로 확장한 것이다.
 *
 * <h3>규칙의 계약</h3>
 * <ul>
 *   <li><b>정상이면 아무것도 내지 않는다.</b> 정상에서 시끄러우면 사람이 무시하게 되고,
 *       그러면 다음 사고도 똑같이 지나간다.</li>
 *   <li>조회 실패는 "이상 없음"이 아니다 — 호출부가 {@code dataAvailable=false} 로 구분한다(§4c).</li>
 *   <li>각 규칙은 <b>무엇을 확인하라</b>까지 문장에 담는다. "이상함"만 알리면 다음 사람이 또 헤맨다.</li>
 * </ul>
 */
public final class DataAnomalyRules {

    private DataAnomalyRules() {}

    /**
     * @param severity  {@code critical} | {@code warning} | {@code info} — FLAGGED 와 같은 어휘
     * @param title     한 줄 요약(카드 표면)
     * @param detail    무엇을 확인해야 하는지까지(툴팁·크루 컨텍스트)
     * @param evidence  판정 근거 수치 — 사람이 재확인할 수 있게 원자료를 남긴다
     */
    public record Anomaly(String severity, String key, String title, String detail, String evidence) {}

    public static final String CRITICAL = "critical";
    public static final String WARNING = "warning";
    public static final String INFO = "info";

    // ==================== ① 분기 누적 판정 쏠림 ====================

    /** 누적 판정 비율이 이 값 미만이면 쏠림으로 본다. KRX 상장사 분기 데이터는 대부분 누적이다. */
    static final double CUMULATIVE_EXPECTED_MIN_SHARE = 0.5;

    /** 쏠림 판정에 필요한 최소 종목 수 — 표본이 적으면 비율이 요동친다. */
    static final long CUMULATIVE_MIN_STOCKS = 100;

    /**
     * 분기 데이터의 누적(YTD) 판정이 한쪽으로 쏠렸는지 — <b>2026-08-27 사고 그대로</b>.
     *
     * <p>그날 2,523/2,618종목(96%)이 {@code cumulative=0} 으로 저장됐는데 실제로는 전부 누적이었다.
     * 판정 휴리스틱이 최신 3개만 보다 회계연도 경계에 걸린 것이다. 파급은 TTM 2배 부풀림과
     * 서프라이즈 변화율 오염이었고, <b>어느 화면에도 안 보였다.</b>
     *
     * <p>KRX 상장사의 KIS 분기 손익계산서는 대부분 누적이므로, 누적 비율이 절반을 밑돌면
     * 판정 로직을 의심해야 한다. 반대로 100% 누적도 정상이 아닐 수 있으나(개별 보고 기업이 0),
     * 그건 이 규칙의 범위 밖이다 — 실제로 겪은 방향만 잡는다.
     */
    public static Anomaly cumulativeSkew(long cumulativeStocks, long totalStocks) {
        if (totalStocks < CUMULATIVE_MIN_STOCKS) return null;
        double share = (double) cumulativeStocks / totalStocks;
        if (share >= CUMULATIVE_EXPECTED_MIN_SHARE) return null;

        long pct = Math.round(share * 100);
        return new Anomaly(CRITICAL, "quarterly-cumulative-skew",
                "분기 누적 판정이 " + pct + "% — 판정 로직 의심",
                "KIS 분기 손익계산서는 대부분 누적(YTD)이라 절반을 밑돌면 판정이 틀렸을 가능성이 높다. "
                        + "2026-08-27 에 96%가 오판돼 TTM 이 2.09배 부풀고 서프라이즈 변화율이 오염된 적이 있다"
                        + "(휴리스틱이 최신 3개만 보다 회계연도 경계에 걸림). "
                        + "확인 — 한 종목의 분기 매출을 시기순으로 뽑아 회계연도 안에서 단조 증가하는지 볼 것. "
                        + "그렇다면 누적인데 개별로 판정된 것이다.",
                cumulativeStocks + "/" + totalStocks + "종목이 누적으로 판정됨");
    }

    // ==================== ② 미래 날짜 행 ====================

    /**
     * 기준일이 미래인 재무 행 — 2026-08-26 실측 342행(연간 12-31 행).
     *
     * <p>어닝 서프라이즈는 인접분기 가드가 막아 무해하지만, <b>"최신 행"을 집는 소비자가
     * 새로 생기면</b> 미래 연간 행을 오늘 값으로 쓰게 된다. 조용히 틀리는 부류라 눈에 띄게 남긴다.
     */
    public static Anomaly futureDatedRows(long futureRows) {
        if (futureRows <= 0) return null;
        return new Anomaly(INFO, "future-dated-financial-rows",
                "기준일이 미래인 재무 행 " + futureRows + "건",
                "report_date 가 오늘 이후인 행이다(연간 12-31 행으로 보인다). 어닝 서프라이즈는 "
                        + "120일 인접분기 가드가 막아 현재는 무해하나, '최신 행'을 집는 소비자를 새로 붙이면 "
                        + "미래 값을 오늘 값으로 쓰게 된다. 새 쿼리를 쓸 때 report_date <= 오늘 조건을 확인할 것.",
                futureRows + "행");
    }

    // ==================== ③ 분기 데이터 노후 ====================

    /** 분기 말일이 이보다 오래되면 수집 정체로 본다. 분기 공시는 기말 + 45일 내외. */
    static final int QUARTER_STALE_DAYS = 200;

    /**
     * 분기 원본의 최신 회계기간이 너무 오래됐는지 — 수집이 멈춰도 테이블엔 옛 행이 남아
     * "데이터 있음"처럼 보이는 것을 잡는다.
     *
     * <p>{@code maxPeriodEnd} 가 null 이면 <b>행 자체가 없다는 뜻</b>이라 노후가 아니라 부재다 —
     * 다른 규칙(커버리지)이 다룰 일이므로 여기선 판정하지 않는다.
     */
    public static Anomaly staleQuarterlyData(LocalDate maxPeriodEnd, LocalDate today) {
        if (maxPeriodEnd == null || today == null) return null;
        long days = java.time.temporal.ChronoUnit.DAYS.between(maxPeriodEnd, today);
        if (days <= QUARTER_STALE_DAYS) return null;
        return new Anomaly(WARNING, "quarterly-data-stale",
                "분기 원본 최신 기간이 " + days + "일 전 (" + maxPeriodEnd + ")",
                "분기 공시는 기말 + 45일 내외라 " + QUARTER_STALE_DAYS + "일을 넘으면 수집이 멈춘 것이다. "
                        + "테이블에 옛 행이 남아 '데이터 있음'처럼 보이므로 커버리지 숫자만으론 안 드러난다. "
                        + "확인 — 배치 로그의 [분기재무] 적재 줄과 lastCollectedAt 을 볼 것.",
                maxPeriodEnd + " (" + days + "일 경과)");
    }

    // ==================== ④ 수집 배치 정체 ====================

    /** 마지막 수집이 이 시간을 넘으면 배치 정체로 본다(하루 2회 배치 기준 여유값). */
    static final long COLLECT_STALE_HOURS = 36;

    /**
     * 마지막 수집 시각이 너무 오래됐는지 — 회계 기간과 무관하게 <b>배치 자체의 생사</b>를 본다.
     *
     * <p>{@code staleQuarterlyData} 와 짝이다. 저쪽은 "데이터가 옛것", 이쪽은 "배치가 안 돈다" —
     * 분기 사이엔 새 회계기간이 없어 저쪽이 안 울려도 배치는 멈춰 있을 수 있다.
     */
    public static Anomaly staleCollection(java.time.LocalDateTime lastCollectedAt,
                                          java.time.LocalDateTime now) {
        if (lastCollectedAt == null || now == null) return null;
        long hours = java.time.temporal.ChronoUnit.HOURS.between(lastCollectedAt, now);
        if (hours <= COLLECT_STALE_HOURS) return null;
        return new Anomaly(WARNING, "quarterly-collection-stale",
                "분기 재무 수집이 " + hours + "시간째 멈춤",
                "재무 배치는 평일 08:30 / 15:38 이라 " + COLLECT_STALE_HOURS + "시간을 넘으면 정체다"
                        + "(연휴면 정상일 수 있다). 회계기간 노후와 별개 신호 — 분기 사이엔 새 기간이 없어도 "
                        + "배치는 돌아야 한다. 확인 — docker compose logs backend | grep 재무수집.",
                lastCollectedAt + " (" + hours + "시간 경과)");
    }

    // ==================== ⑤ 배치 심박 ====================

    /**
     * 크론이 죽었는지 — dead-man switch 결과를 <b>화면으로</b> 옮긴다(2026-08-28).
     *
     * <p><b>왜 필요한가</b>: 심박 판정은 이미 있었지만 <b>텔레그램으로만</b> 갔다.
     * 2026-08-28 주간 리포트 경보가 4일 연속 왔는데 원인(8/23 일요일 크론 미실행)을 알아내려면
     * 코드·로그·DB 를 뒤져야 했다 — 관제실에 있었으면 한눈에 끝났을 일이다.
     * "알림은 오는데 화면엔 없다"가 이 규칙이 없앤 상태다.
     *
     * <p>{@code MISSING}(콜드스타트)과 {@code UNKNOWN}(Redis 조회 실패)은 <b>이상이 아니다</b> —
     * 전자는 아직 한 번도 안 돈 것이고 후자는 감시 시스템 자신의 장애다. 배치 사망으로 위장하지 않는다(§4c).
     *
     * @param verdict     {@code OK} | {@code STALE} | {@code MISSING} | {@code UNKNOWN}
     * @param lastSuccess null 가능(MISSING/UNKNOWN)
     */
    public static Anomaly staleBatch(String jobKey, String label, String verdict,
                                     java.time.Instant lastSuccess, long maxAgeDays,
                                     java.time.Instant now) {
        if (!"STALE".equals(verdict)) return null;

        String elapsed = (lastSuccess != null && now != null)
                ? String.format("%.1f일 경과", java.time.Duration.between(lastSuccess, now).toHours() / 24.0)
                : "경과 불명";
        return new Anomaly(CRITICAL, "batch-stale-" + jobKey,
                label + " 심박이 끊겼다 (" + elapsed + ")",
                "마지막 성공 이후 임계(" + maxAgeDays + "일)를 넘겼다. 에러 알림이 없었다는 것은 성공의 근거가 아니다"
                        + "(크론 스레드가 죽으면 실패 알림조차 안 난다). "
                        + "⚠ 주 1회 잡은 한 번만 놓쳐도 임계를 넘고 다음 주기까지 매일 경보가 반복된다 — "
                        + "2026-08-28 주간 리포트가 그랬다(8/20~24 서버 다운으로 8/23 일요일 실행 소실). "
                        + "확인 — docker compose logs backend | grep 해당 배치명.",
                (lastSuccess != null ? "마지막 성공 " + lastSuccess + " · " : "") + elapsed
                        + " (임계 " + maxAgeDays + "일)");
    }

    // ==================== ⑥ 주간 스냅샷 구멍 ====================

    /**
     * 주간 예측력 스냅샷 시계열에 <b>빠진 주</b>가 있는지 — 2026-08-28 실사고.
     *
     * <p>주간 리포트는 주 1회 크론이라 그 시각에 서버가 죽으면 그 주가 통째로 빠진다.
     * 따라잡기({@code weeklyReportCatchUp})는 <b>"지금 기준 직전 완료 주"</b>만 채우므로
     * 이미 생긴 과거 구멍은 메우지 못한다 — 그래서 <b>보이게 만든다.</b>
     *
     * <p>구멍이 있으면 12주 추세(findTop12)가 실제보다 짧은 기간을 보게 되고,
     * 주차 비교가 인접 주가 아닌 것을 인접으로 읽는다.
     *
     * @param weekStartsDesc 스냅샷 weekStart 목록(최신순). 7일 간격이 아니면 구멍이다
     */
    public static Anomaly weeklySnapshotGap(List<java.time.LocalDate> weekStartsDesc) {
        if (weekStartsDesc == null || weekStartsDesc.size() < 2) return null;

        List<java.time.LocalDate> missing = new ArrayList<>();
        for (int i = 0; i < weekStartsDesc.size() - 1; i++) {
            java.time.LocalDate newer = weekStartsDesc.get(i);
            java.time.LocalDate older = weekStartsDesc.get(i + 1);
            if (newer == null || older == null) continue;
            long days = java.time.temporal.ChronoUnit.DAYS.between(older, newer);
            // 7일이 정상. 14·21일이면 그 사이 주가 빠진 것이다.
            for (long d = 7; d < days; d += 7) missing.add(older.plusDays(d));
        }
        if (missing.isEmpty()) return null;

        return new Anomaly(WARNING, "weekly-snapshot-gap",
                "주간 예측력 스냅샷에 " + missing.size() + "주 구멍",
                "주 1회 크론이 그 시각에 못 돌면 그 주가 통째로 빠진다. 따라잡기는 '지금 기준 직전 완료 주'만 "
                        + "채우므로 이미 생긴 과거 구멍은 안 메워진다. 12주 추세를 볼 때 실제보다 짧은 기간을 "
                        + "보게 되고, 주차 비교가 인접하지 않은 주를 인접으로 읽는다. "
                        + "메우려면 generateWeeklyReport 에 대상 주를 넘길 수 있어야 하는데 그때 cumulative 를 "
                        + "'그 주 시점'으로 할지 '오늘 시점'으로 할지가 측정 의미를 바꾼다 — 산식 판단이다.",
                "빠진 주 시작일: " + missing.stream().map(String::valueOf)
                        .collect(java.util.stream.Collectors.joining(", ")));
    }

    // ==================== ⑦ 재무 금액 단위 ====================

    /** 매출/시총 비율 중앙값이 이 값보다 작으면 단위가 어긋난 것으로 본다. */
    static final double UNIT_RATIO_MIN = 0.02;

    /** 판정에 필요한 최소 표본 — 적으면 중앙값이 요동친다. */
    static final int UNIT_MIN_SAMPLES = 100;

    /**
     * 재무 금액 단위가 어긋났는지 — <b>매출/시총 비율의 중앙값</b>으로 본다(2026-08-28).
     *
     * <p><b>왜 이 방법인가</b>: 시가총액은 <b>다른 API</b>에서 오고 원 단위가 확실하다.
     * 매출과 시총의 비율은 업종마다 0.1~5 로 흩어지지만, <b>100배 어긋나면 중앙값이
     * 0.001 대로 내려간다</b> — 업종 분산으로는 절대 나올 수 없는 값이라 오탐이 없다.
     * 종목 하나로는 못 잡지만 2,000종목 중앙값이면 확실하다.
     *
     * <p><b>실제 사고</b>: 2026-08-28 실측에서 SK하이닉스 2019 매출이 DB 에 2,699 인데
     * 실제는 26.99조(269,907억)였다. 수집기가 "백만원 → 억원"이라며 /100 을 하는데
     * KIS 손익계산서 원본이 이미 억원이었다.
     *
     * <p>⚠ <b>고칠 때 한쪽만 고치면 안 된다</b> — ROE 는 {@code netIncome / totalEquity} 라
     * 둘 다 100배 작으면 <b>비율은 우연히 맞다</b>. 손익계산서만 고치면 ROE 가 100배 틀어진다.
     * 이 규칙은 "어긋났다"까지만 말하고 어느 쪽을 고칠지는 사람이 정한다.
     *
     * @param medianRevenueToMarketCap 매출 TTM ÷ 시가총액 의 중앙값(같은 단위 가정)
     * @param samples                  집계에 쓴 종목 수
     */
    public static Anomaly financialUnitMismatch(Double medianRevenueToMarketCap, int samples) {
        if (medianRevenueToMarketCap == null || samples < UNIT_MIN_SAMPLES) return null;
        if (medianRevenueToMarketCap >= UNIT_RATIO_MIN) return null;

        return new Anomaly(WARNING, "financial-unit-mismatch",
                String.format("매출/시총 중앙값 %.4f — 재무 금액 단위 어긋남 의심", medianRevenueToMarketCap),
                "시가총액은 다른 API 에서 오고 단위가 확실하다. 매출/시총 비율은 업종마다 0.1~5 로 "
                        + "흩어지지만 중앙값이 " + UNIT_RATIO_MIN + " 아래로 내려가는 것은 업종 분산으로 "
                        + "설명되지 않는다 — 재무 금액이 배수만큼 작게 저장된 것이다. "
                        + "2026-08-28 실측: SK하이닉스 2019 매출이 DB 2,699 vs 실제 269,907억(100배). "
                        + "원인 후보는 수집기의 '백만원 → 억원' /100 인데 KIS 원본이 이미 억원인 경우다. "
                        + "⚠ 고칠 때 손익계산서만 고치면 ROE(=순이익/자본총계)가 100배 틀어진다 — "
                        + "두 API 의 단위를 [손익계산서 RAW]·[재무상태표] 로그로 각각 확인한 뒤 함께 고칠 것.",
                String.format("중앙값 %.4f (표본 %d종목, 임계 %.2f)",
                        medianRevenueToMarketCap, samples, UNIT_RATIO_MIN));
    }

    // ==================== ⑧ KRX 종목상태 동기화 ====================

    /** 마지막 동기화가 이보다 오래면 게이트가 옛 목록으로 도는 것으로 본다(StockStatusService 와 동일). */
    static final long STOCK_STATUS_STALE_HOURS = 48;

    /** 동기화가 예정된 시각 — 실제 크론({@link StockStatusService#SYNC_CRON}, 평일 08:30)을 그대로 읽는다. */
    private static final CronExpression STOCK_STATUS_SYNC_SCHEDULE = CronExpression.parse(StockStatusService.SYNC_CRON);

    /** 예정 실행이 끝날 여유 — 실행은 보통 2초인데, 그 사이에 판정하면 성공해도 잠깐 빨갛게 보인다. */
    private static final java.time.Duration STOCK_STATUS_SYNC_GRACE = java.time.Duration.ofMinutes(10);

    /** {@code since} 뒤에 예정된 동기화가 (여유까지) 지났는가 — 아니면 아직 다시 시도할 기회가 없었다. */
    private static boolean missedScheduledSync(java.time.LocalDateTime since, java.time.LocalDateTime now) {
        java.time.LocalDateTime next = STOCK_STATUS_SYNC_SCHEDULE.next(since);
        return next != null && !now.isBefore(next.plus(STOCK_STATUS_SYNC_GRACE));
    }

    /**
     * 거래정지/상폐 제외 게이트의 원천이 노후인지 — <b>2026-08-31 실사고</b>.
     *
     * <p>KRX OTP 획득이 양쪽 시장 다 실패해 종목 목록이 0건이었다. 설계상 기존 목록은
     * 유지되지만(전면 fail-open 방지), <b>거래정지·상폐 종목이 추천·발굴·봇 유니버스에
     * 옛 목록 기준으로 남는다.</b>
     *
     * <p><b>왜 화면에 필요한가</b>: 이 판정은 이미 있었지만 <b>텔레그램으로만</b> 갔다.
     * 주간 리포트(8/28)와 완전히 같은 구조다 — "알림은 오는데 화면엔 없다".
     *
     * <p>⚠ {@code lastSyncTime} 은 <b>메모리(volatile)</b> 라 재기동마다 리셋된다.
     * 배포가 잦으면 "부팅 후 성공 0회"가 계속 나와 <b>언제부터 깨졌는지 알 수 없다</b> —
     * 그래서 detail 에 "재기동 이력을 같이 볼 것"을 적는다.
     *
     * <p><b>시간만으로는 울리지 않는다(2026-12-14)</b>: 동기화는 평일 08:30 만 돈다. 시간만 보던 판정은
     * 주말마다 울렸다 — 금요일 동기화 뒤 일요일이면 48시간이 넘는데 다음 실행은 월요일 08:30 이다.
     * 그래서 그 뒤 <b>예정된 실행을 놓쳤을 때만</b> 노후로 본다. 실제 실패(월요일 08:30 실패 등)는 종전대로 울린다.
     *
     * @param lastSyncTime null = 이 프로세스에서 한 번도 성공 못 함(고장일 수도, 아직 크론 전일 수도)
     * @param bootedAt     프로세스 기동 시각 — null 이면 "한 번도 성공"의 의미를 판정하지 않는다
     */
    public static Anomaly stockStatusStale(java.time.LocalDateTime lastSyncTime,
                                           java.time.LocalDateTime bootedAt,
                                           java.time.LocalDateTime now) {
        if (now == null) return null;

        if (lastSyncTime == null) {
            // 기동 직후면 아직 08:30 크론을 못 만난 것일 수 있다 — 고장으로 단정하지 않는다(§4c).
            // 24시간이 지났어도 그 사이 예정된 08:30 이 없었으면(주말) 마찬가지다.
            if (bootedAt == null || java.time.Duration.between(bootedAt, now).toHours() < 24
                    || !missedScheduledSync(bootedAt, now)) return null;
            return new Anomaly(CRITICAL, "stock-status-never-synced",
                    "상장종목 목록 동기화가 기동 후 한 번도 성공하지 못했다",
                    "거래정지·상폐 제외 게이트(추천·발굴·봇)가 옛 목록으로 돌고 있다. "
                            + "동기화는 부팅 직후 1회 + 평일 08:30 이며 소스는 KIS 종목마스터 파일(2026-08-31 교체 — KRX 경로는 死). "
                            + "확인 — docker compose logs backend | grep 종목상태 에서 실패 사유를 볼 것(기대 수집량 KOSPI 2,110/KOSDAQ 1,824)"
                            + "(2026-08-31 부터 status/본문/예외를 WARN 으로 남긴다). "
                            + "⚠ lastSyncTime 은 메모리라 재기동마다 리셋된다 — 배포가 잦았으면 "
                            + "'한 번도'가 실제 고장 기간을 뜻하지 않을 수 있다.",
                    "기동 " + bootedAt + " 이후 성공 0회");
        }

        long hours = java.time.Duration.between(lastSyncTime, now).toHours();
        // 시간만 보면 주말마다 운다 — 그 뒤 예정된 동기화를 놓쳤을 때만 노후로 본다.
        if (hours <= STOCK_STATUS_STALE_HOURS || !missedScheduledSync(lastSyncTime, now)) return null;
        return new Anomaly(CRITICAL, "stock-status-stale",
                "상장종목 목록이 " + hours + "시간째 갱신되지 않았다",
                "거래정지·상폐 제외 게이트가 " + hours + "시간 전 목록으로 돌고 있다. "
                        + "그 사이 정지·상폐된 종목이 추천·발굴·봇 유니버스에 그대로 남는다. "
                        + "확인 — docker compose logs backend | grep 종목상태 의 실패 사유.",
                "마지막 성공 " + lastSyncTime + " (" + hours + "시간 경과)");
    }

    /**
     * 규칙 전부를 한 번에 — null(정상)은 빼고 <b>심각도 순</b>으로 돌려준다.
     *
     * <p>화면과 크루 컨텍스트가 같은 순서를 보게 하려는 것이다. 컨텍스트 상한에 걸려 잘릴 때
     * 중요한 것이 남아야 한다(FLAGGED 와 같은 원칙).
     */
    // ==================== ⑨ 재료(catalyst) 파이프라인 정지 ====================

    /** 유입 정지 판정 임계(달력일) — 주말+공휴일 연휴(3일)를 정상으로 흡수하는 여유값. */
    static final long CATALYST_STALE_DAYS = 4;
    /** 전-NONE 판정에 참여하려면 그날 최소 이만큼 분류가 있어야 한다(소표본 잡음 제거). */
    static final long CATALYST_MIN_ROWS = 5;
    /** 이 비율 이상이 연속되면 분류가 죽은 것으로 본다. 건강 실측(2026-08-31) 최대 50% — 여유 큼. */
    static final double CATALYST_NONE_RATIO = 0.9;

    /** 하루치 재료 분류 집계 — date 는 catalyst_date, noneCount 는 type=NONE 행 수. */
    public record CatalystDayStat(LocalDate date, long total, long noneCount) {}

    /**
     * 재료 분류 파이프라인이 죽었는지 — 실사고 2026-07-01(7일 연속 100% NONE) 재발 감지.
     *
     * <p>그 사고는 세 원인(네이버 키 배선·URL 이중 인코딩·소스다운을 NONE 으로 캐시)이 겹쳐
     * <b>모든 분류가 NONE</b> 이 됐는데, 행은 매일 쌓여서 "데이터 있음"처럼 보였다 — 커버리지
     * 숫자로는 안 드러나는 부류다. 두 가지 죽음의 모양을 본다:
     *
     * <ul>
     *   <li><b>전-NONE 정지</b>: 최근 유효일({@code total ≥ 5}) 2일 이상이 전부 NONE ≥ 90% —
     *       건강 기준선(prod 실측 19~50%)과 겹칠 수 없는 값이다. 하루만으로는 안 울린다
     *       (진짜 뉴스 없는 날이 있을 수 있다).</li>
     *   <li><b>유입 정지</b>: 최신 catalyst_date 가 4일보다 오래 — 분류 실패는 캐시하지 않는
     *       설계(§4b)라 Gemini/네이버가 죽으면 행 자체가 안 쌓인다. 주말+공휴일 3일은 정상.</li>
     * </ul>
     *
     * <p>목록이 비어 있으면 null — 콜드스타트(부트스트랩)를 사망으로 위장하지 않는다(§4c).
     *
     * @param recentDesc 최근 일별 집계, 날짜 내림차순
     */
    public static Anomaly catalystStall(List<CatalystDayStat> recentDesc, LocalDate today) {
        if (recentDesc == null || recentDesc.isEmpty() || today == null) return null;

        LocalDate latest = recentDesc.get(0).date();
        long silentDays = java.time.temporal.ChronoUnit.DAYS.between(latest, today);
        if (silentDays > CATALYST_STALE_DAYS) {
            return new Anomaly(WARNING, "catalyst-inflow-stale",
                    "재료 분류 유입이 " + silentDays + "일째 없음 (최신 " + latest + ")",
                    "분류 실패는 캐시하지 않는 설계(§4b)라 네이버/Gemini 가 죽으면 행 자체가 안 쌓인다. "
                            + "주말+공휴일 연휴는 " + CATALYST_STALE_DAYS + "일까지 정상. "
                            + "확인 — docker compose logs backend | grep -E \"재료|Gemini|Naver\" 로 "
                            + "429/circuit open/키 미배선 여부를 볼 것(2026-07-01 장애의 세 원인 참조).",
                    "최신 catalyst_date=" + latest + " (" + silentDays + "일 경과)");
        }

        List<CatalystDayStat> valid = recentDesc.stream()
                .filter(d -> d.total() >= CATALYST_MIN_ROWS)
                .limit(3)
                .toList();
        if (valid.size() < 2) return null;   // 유효일 부족 — 판단 보류(침묵), 사망 단정 금지

        boolean allNone = valid.stream()
                .allMatch(d -> (double) d.noneCount() / d.total() >= CATALYST_NONE_RATIO);
        if (!allNone) return null;

        String days = valid.stream()
                .map(d -> d.date() + " " + d.noneCount() + "/" + d.total())
                .reduce((a, b) -> a + ", " + b).orElse("");
        return new Anomaly(WARNING, "catalyst-all-none",
                "재료 분류가 " + valid.size() + "일 연속 사실상 전부 NONE",
                "건강 기준선은 NONE 19~50%(2026-08-31 실측) — 90% 이상이 이틀 넘게 이어지는 건 "
                        + "분류가 죽고 껍데기 행만 쌓이는 상태다(2026-07-01 7일 장애의 모양). "
                        + "행이 매일 쌓여서 커버리지로는 안 드러난다. "
                        + "확인 — 네이버 키 배선(recreate 필요 여부)·URL 인코딩(%25 이중 인코딩)·"
                        + "소스다운 시 NONE 캐시 여부(§4b 함정 3종)를 순서대로 볼 것.",
                days);
    }

    // ==================== ⑩ 대조군 유입 정지 ====================

    /** 이 창 안에 보드 시그널이 이만큼 있는데 대조군이 0이면 짝 생성이 죽은 것이다. */
    static final long CONTROL_MIN_SIGNALS = 5;

    /**
     * 대조군(CONTROL_RANDOM) 유입이 죽었는지 — 시그널은 흐르는데 짝이 안 생기는 상태.
     *
     * <p><b>왜 지금 필요한가(2026-08-31)</b>: R2 대칭화로 대조군 시세 게이트가 캐시 전용으로
     * 엄격해졌다 — 유입이 <b>줄어드는 것</b>은 예상된 정상이지만, <b>0</b> 은 짝 생성 자체가
     * 죽은 것이다(전 시도 캐시 미스·enabled=false·경합 등). 대조군이 죽은 채 시그널만 쌓이면
     * 비교 가능 창이 영영 안 열리고 첫 판정(9월 하순 예정)이 조용히 미뤄진다 — base rate 없는
     * 적중률은 해석 불가라는 것이 대조군의 존재 이유였다.
     *
     * <p>보드 시그널이 {@value #CONTROL_MIN_SIGNALS}건 미만이면 판단 보류(연휴·조용한 장 =
     * 시그널이 없으면 대조군도 없는 게 정상 — §4c 사망 위장 금지).
     *
     * @param boardSignals 최근 창의 STRONG_BUY/BUY 행 수
     * @param controlRows  같은 창의 CONTROL_RANDOM 행 수
     * @param windowDays   창 크기(달력일) — 메시지 표기용
     */
    public static Anomaly controlInflowStall(long boardSignals, long controlRows, int windowDays) {
        if (boardSignals < CONTROL_MIN_SIGNALS) return null;
        if (controlRows > 0) return null;
        return new Anomaly(WARNING, "control-inflow-stall",
                "대조군 유입 정지 — 최근 " + windowDays + "일 보드 시그널 " + boardSignals
                        + "건인데 CONTROL_RANDOM 0건",
                "시그널마다 대조군 짝을 만드는 경로가 죽었다. R2 대칭화(2026-08-31)로 시세 게이트가 "
                        + "캐시 전용이라 유입 감소는 정상이지만 0 은 다르다. "
                        + "확인 — ① signal-outcome.control-group.enabled ② 로그 grep 대조군 "
                        + "(전 시도 캐시 미스면 \"N회 시도에도 사용 가능한 종목 없음\") ③ 유니버스 갱신 로그. "
                        + "대조군 없이는 첫 판정(9월 하순 예정)이 조용히 밀린다.",
                windowDays + "일 창: 시그널 " + boardSignals + " vs 대조군 0");
    }

    // ==================== ⑮ 시장 폭(상승·하락 종목 수) 수집 정지 ====================
    /** 거래일 기준 이만큼 밀리면 경고 — 1일은 정상일 수 있다(15:40~16:30 사이엔 오늘 값이 아직 없다). */
    static final int BREADTH_STALE_TRADING_DAYS = 2;

    /**
     * 시장 폭 수집 정지 / ADR 판단 보류 — 2026-10-02 실사고: 네이버 레거시 시세 페이지가 죽은 뒤(마지막 정상 9/10) 크롤 실패가
     * 0 으로 저장돼 ADR(20일)이 3주간 "9/3~9/10 6일치"였는데 배치 모니터는 '성공'이었다(0 을 저장하고 끝났으니까). 그 값이
     * 모닝브리핑·AI 분석·시장 알림으로 매일 나갔다. 지금은 KIS 국내업종 현재지수로 받고 실패하면 행을 만들지 않는다 —
     * 그래서 사망은 '0 행'이 아니라 <b>마지막 수집일이 멈추는 것</b>으로 보인다.
     *
     * @param latestCountedDate     등락 수가 실제로 있는 가장 최근 날(없으면 null)
     * @param tradingDaysBehind     그 날 뒤로 마감된 거래일 수(오늘 마감 전이면 오늘은 안 센다)
     * @param validDays             ADR 창(최근 20거래일) 안 등락 수가 있는 날 수
     */
    public static Anomaly marketBreadthStall(LocalDate latestCountedDate, int tradingDaysBehind, int validDays) {
        if (latestCountedDate == null || tradingDaysBehind >= BREADTH_STALE_TRADING_DAYS) {
            return new Anomaly(WARNING, "market-breadth-stall",
                    "시장 폭(상승·하락 종목 수) 수집 정지 — 마지막 수집 "
                            + (latestCountedDate == null ? "없음" : latestCountedDate + " · 거래일 " + tradingDaysBehind + "일 밀림"),
                    "16:30 MarketTimingService·16:45 장 마감 알림이 KIS 국내업종 현재지수(FHPUP02100000)의 ascn/down/stnr_issu_cnt "
                            + "로 등락 수를 받는다. 실패하면 행을 만들지 않는다(0 저장 금지 — 2026-09 크롤 사망 때 0 이 정상값처럼 쌓였다). "
                            + "확인 — ① 로그 grep '[시장 폭]' ② KIS 토큰·rt_cd ③ 16:45 재시도 로그. 길어지면 ADR 판단 보류가 늘어난다.",
                    "마지막 " + latestCountedDate + " · 밀린 거래일 " + tradingDaysBehind);
        }
        if (validDays < com.myplatform.backend.service.MarketBreadth.MIN_VALID_DAYS) {
            return new Anomaly(INFO, "market-breadth-adr-suspended",
                    "ADR 판단 보류 중 — 최근 " + com.myplatform.backend.service.MarketBreadth.ADR_PERIOD
                            + "거래일 중 등락 수 " + validDays + "일(" + com.myplatform.backend.service.MarketBreadth.MIN_VALID_DAYS + "일 필요)",
                    "2026-09-11~10-01 크롤 사망 구간은 과거 등락 수 소스가 없어 메울 수 없다(KIS 는 당일 값만). 매 거래일 16:30 "
                            + "수집으로 창이 다시 찬다. 그동안 오늘 탭·시장 타이밍·모닝브리핑·AI 분석은 ADR 판단을 보류한다(고장 아님 — 상태).",
                    "유효 " + validDays + "/" + com.myplatform.backend.service.MarketBreadth.ADR_PERIOD);
        }
        return null;
    }

    // ==================== ⑫ KIS 분봉 API 실패율 ====================
    /** 판정에 필요한 최소 시도 수 — 그 아래는 비율이 요동쳐 오탐이 된다. */
    static final long MINUTE_CHART_MIN_ATTEMPTS = 5;
    static final int MINUTE_CHART_FAIL_PCT = 50;

    /**
     * KIS 당일분봉조회(FHKST03010200) 실패율 — 2026-09-02 실사고: 필수 파라미터 FID_ETC_CLS_CODE 가 빠져 KIS 가
     * HTTP 200 + rt_cd≠0 "INPUT FIELD NOT FOUND" 로 답했고, VWAP 는 WARN 5줄/일로만 새고 종목상세 '1일' 탭은
     * 로그 없이 빈 차트였다. 언제부터였는지 아무도 모른다(컨테이너 재생성으로 로그 소실). 예외가 안 나는 실패라
     * rt_cd 를 세어야만 보인다({@code KisCallTally}).
     *
     * <p>집계는 프로세스 메모리(부팅 이후 오늘분) — 재시작하면 0 부터다. 시도가 {@value #MINUTE_CHART_MIN_ATTEMPTS}건
     * 미만이면 판정 보류(장전·휴장·아무도 안 열었음 = 정상 0, §4c 위장 금지).
     */
    public static Anomaly minuteChartFailureRate(long attempts, long failures) {
        if (attempts < MINUTE_CHART_MIN_ATTEMPTS) return null;
        long pct = failures * 100 / attempts;
        if (pct < MINUTE_CHART_FAIL_PCT) return null;
        return new Anomaly(WARNING, "kis-minute-chart-failing",
                "KIS 분봉 API 실패율 " + pct + "% — 오늘 " + attempts + "회 중 " + failures + "회 rt_cd≠0",
                "VWAP·종목상세 '1일' 탭이 빈 차트가 된다. KIS 는 틀린 요청에도 200 을 주므로 예외가 없다. "
                        + "확인 — ① 로그 grep \"분봉 API\" 로 msg1 확인(INPUT FIELD NOT FOUND 면 파라미터 누락) "
                        + "② KoreaInvestmentService.buildMinuteChartUrl 을 공식 샘플(open-trading-api "
                        + "inquire_time_itemchartprice) 파라미터 5개와 대조 ③ 토큰/앱키 상태.",
                "부팅 이후 오늘: 시도 " + attempts + " / 실패 " + failures);
    }

    // ==================== ⑬ KIS 잔고 조회 실패 ====================
    /**
     * 하루 이만큼부터 울린다 — 단일 비행 전 24건, 후 0건. 그 사이 어디든 이상이다.
     * <p>단위는 <b>호출</b>이다(2026-09-03): 실패 = 재시도 3회 소진 또는 비재시도 실패. 그 전엔 재시도 안쪽에서
     * 세어 EGW00215 블립 한 번도 실패였고 소진 1건이 4건이었다 — "24건"은 그 부풀린 수치다(호출 단위론 더 적었다).
     */
    static final long BALANCE_FAIL_MIN = 5;

    /**
     * KIS 잔고 조회(TTTC8434R) 실패 건수 — 2026-09-02 실사고: 공시 5분·급락 2분 모니터가 같은 초에 각자 잔고를
     * 호출해 서로를 EGW00215(초당 거래건수 초과)로 실패시켰다(하루 24건, ERROR 로그 속에 묻혀 있었다). 실패한
     * 회차는 알림 모니터가 보유 종목을 건너뛰었고 매매 직전 잔고 조회도 같은 충돌에 노출돼 있었다. 단일 비행으로
     * 해소했지만 재발(새 호출자·토큰 만료·계좌 설정)은 이 규칙이 잡는다. 집계는 프로세스 메모리(부팅 이후 오늘분).
     */
    public static Anomaly balanceLookupFailures(long attempts, long failures) {
        if (failures < BALANCE_FAIL_MIN) return null;
        return new Anomaly(WARNING, "kis-balance-failing",
                "KIS 잔고 조회 실패 " + failures + "건 — 오늘 시도 " + attempts + "회",
                "실패 회차마다 공시·급락·악재 알림이 실계좌 보유 종목을 건너뛰고, 매매 직전 잔고 조회(force)도 같은 원인에 "
                        + "노출된다. 확인 — ① 로그 grep \"잔고 조회 실패\" 의 msg: EGW00215 면 초당 한도 충돌(같은 초에 "
                        + "여러 호출자 — RealTradeService 단일 비행 잠금이 풀렸는지, 새 호출자가 getBalance 를 직접 부르는지) "
                        + "② 토큰 만료/앱키 ③ 계좌번호 설정. 실패 시각이 :00/:02/:05 tick 이면 충돌이다.",
                "부팅 이후 오늘: 시도 " + attempts + " / 실패 " + failures);
    }

    // ==================== ⑭ 액면변경으로 저장 이력 비교 불가 ====================

    /** 메시지에 코드를 몇 개까지 나열할지 — 나머지는 "외 N건". */
    static final int CORPORATE_ACTION_SAMPLE = 5;

    /**
     * 액면변경(병합/분할) 의심 — 2026-09-11 실사고: 조일알미늄(018470) 현재가 4,865 가 저장가 973 의 <b>정확히
     * 5.00배</b>로 튀어 가격 이상치 그물에 걸렸는데 로그는 "응답 일괄 배수 오염 강력 의심"이라고 말했다.
     * 실제로는 거래정지 중 액면병합 5:1 이었다(저장 봉이 973원·거래량 0 으로 굳어 있었다). 오진이 위험한 이유는
     * 사람을 KIS 응답 버그 추적으로 보내기 때문이다 — 그쪽엔 아무것도 없다.
     *
     * <p><b>이건 고장이 아니라 상태다</b>: 종목은 멀쩡하고 저장 이력만 못 쓴다. 게이트({@code isActive})와
     * 무관하고 가격도 보정하지 않는다(§3). 실질 영향은 <b>봇 진입 차단</b> — {@code PriceSanityGuard} 앵커가
     * 저장 이력 종가라 배수만큼 어긋나 ±50% 임계에 걸린다(안전한 방향이지만 이유를 모르면 오래 헤맨다).
     * 저녁 {@code DailyBarRefreshService}(400종목/일)가 봉을 갱신하면 스스로 풀린다.
     *
     * @param suspected 코드 → 근거({@code StockStatusService.getSuspectedCorporateActions()})
     */
    public static Anomaly corporateActionHistoryStale(java.util.Map<String, String> suspected) {
        if (suspected == null || suspected.isEmpty()) return null;

        List<String> codes = new ArrayList<>(suspected.keySet());
        java.util.Collections.sort(codes);
        String sample = String.join(", ", codes.subList(0, Math.min(CORPORATE_ACTION_SAMPLE, codes.size())));
        if (codes.size() > CORPORATE_ACTION_SAMPLE) {
            sample += " 외 " + (codes.size() - CORPORATE_ACTION_SAMPLE) + "건";
        }

        return new Anomaly(WARNING, "corporate-action-history-stale",
                "액면변경 의심 " + codes.size() + "종목 — 저장 이력과 현재가 비교 불가",
                "거래정지(거래량 0) 뒤 현재가가 저장가의 정수배로 바뀐 종목이다. 배수 오염이 아니라 액면병합/분할이며 "
                        + "종목 자체는 정상 — 고칠 것은 없고 알고 있어야 하는 상태다. 영향 — ① 봇 진입이 "
                        + "PriceSanityGuard(앵커=저장 이력 종가, ±50%)에서 차단된다 ② 차트·낙폭과대 트랙이 옛 가격을 본다. "
                        + "저녁 일봉 갱신(400종목/일)이 봉을 채우면 자동 해소되니, 며칠 지나도 남아 있으면 그 종목의 "
                        + "일봉 갱신이 도는지 확인할 것. ⚠ 가격을 손으로 보정하지 말 것(§3 미보정 불변식).",
                codes.size() + "종목: " + sample);
    }

    // ==================== ⑯ 외부 공개 수치 대조(종가) ====================

    /**
     * 대조 실행 한 번 — {@code ExternalCrosscheckService.RunSummary} 를 관제실이 옮겨 담는다(이 클래스는 순수).
     * {@code closeStatusByCode} 는 종목 행에서 다시 읽은 종목별 결과다(끝나지 못한 실행도 이것으로 센다 — 저장 집계가 0 이어도
     * 이미 찾은 불일치가 사라지지 않게). {@code detailed=false} 면 종목별 결과를 읽지 않은 옛 실행이라 판정에 쓰지 않는다.
     */
    public record CrosscheckRunStat(LocalDate runDate, LocalDate targetBarDate, String status, int planned,
                                    java.util.Map<String, String> closeStatusByCode,
                                    java.util.Map<String, java.math.BigDecimal> diffPctByCode,
                                    boolean staleMixedWithMatch, boolean detailed) {}

    /**
     * 대조가 돌았어야 하는가 — 관제실이 달력·시계로 계산해 넘긴다.
     *
     * @param expectedRunDate   실행이 있어야 할 마지막 거래일(그날 기한이 지났으면 오늘, 아니면 직전 거래일)
     * @param missedTradingDays 마지막 실행 뒤 그 날까지 실행이 빠진 거래일 수(실행 기록이 없으면 0)
     * @param firstRunDue       실행 기록이 한 번도 없는데, 이 프로세스가 뜬 뒤 돌았어야 할 기한이 지났는가
     */
    public record CrosscheckDue(LocalDate expectedRunDate, int missedTradingDays, boolean firstRunDue) {}

    /** 그날 대조한 종목 중 이 비율 이상 어긋나면 한꺼번에 틀린 것 — CRITICAL. */
    static final int CROSSCHECK_WIDE_MISMATCH_PCT = 30;
    /** 비율 판정에 필요한 최소 대조 종목 수. */
    static final int CROSSCHECK_WIDE_MIN_COMPARED = 10;
    /** 이 안의 차이면 저녁 값(KIS 일봉 그날 행) 의심, 넘으면 권리·액면 등 다른 사정 의심 — 단정하지 않는다. */
    static final java.math.BigDecimal CROSSCHECK_EVENING_DIFF_PCT = new java.math.BigDecimal("2");

    private static final String CROSSCHECK_STALE_MIXED_DETAIL =
            " ⚠ 이 봉의 실행엔 '하루 늦음'으로 분류한 종목이 이미 넘어간 종목(앞 봉과 값이 다른데 일치)과 섞여 있다 — 넘어가는 시각은 종목마다 "
                    + "같을 것이므로 그 종목들은 하루 늦음이 아니라 진짜 불일치일 수 있다(넘어간 종목이 5건 이상이면 실행이 이미 불일치로 다시 분류한다).";

    /** 같은 대상 봉의 실행들을 합친 결과. */
    record CrosscheckMerged(LocalDate targetBarDate, java.util.Map<String, String> statusByCode,
                            java.util.Map<String, java.math.BigDecimal> diffByCode, boolean staleMixed,
                            String latestStatus) {
        int matched() { return count("MATCH"); }
        int mismatched() { return count("MISMATCH"); }
        int total() { return statusByCode.size(); }
        int notCompared() { return total() - matched() - mismatched(); }
        List<String> mismatchedCodes() {
            List<String> out = new ArrayList<>();
            statusByCode.forEach((k, v) -> { if ("MISMATCH".equals(v)) out.add(k); });
            java.util.Collections.sort(out);
            return out;
        }
        java.util.Map<String, Integer> notComparedReasons() {
            java.util.Map<String, Integer> out = new java.util.LinkedHashMap<>();
            statusByCode.values().forEach(v -> { if (!"MATCH".equals(v) && !"MISMATCH".equals(v)) out.merge(v, 1, Integer::sum); });
            return out;
        }
        private int count(String status) {
            int n = 0;
            for (String v : statusByCode.values()) if (status.equals(v)) n++;
            return n;
        }
    }

    /**
     * 같은 대상 봉의 실행들을 오래된 것부터 합친다. 종목마다 마지막으로 <b>대조한</b> 결과(일치·불일치)가 이기고, 뒤 실행의
     * '대조 못 함'은 앞 실행의 대조 결과를 지우지 않는다 — 뒤 실행이 막혀도(429·재배포) 앞 실행이 찾은 불일치는 그 종목을 다시
     * 대조해 일치할 때만 사라진다.
     */
    static CrosscheckMerged mergeBar(List<CrosscheckRunStat> recentDesc, LocalDate bar) {
        java.util.Map<String, String> status = new java.util.LinkedHashMap<>();
        java.util.Map<String, java.math.BigDecimal> diff = new java.util.LinkedHashMap<>();
        boolean mixed = false;
        String latestStatus = null;
        for (int i = recentDesc.size() - 1; i >= 0; i--) {
            CrosscheckRunStat r = recentDesc.get(i);
            if (!r.detailed() || !java.util.Objects.equals(r.targetBarDate(), bar)) continue;
            latestStatus = r.status();
            mixed |= r.staleMixedWithMatch();
            if (r.closeStatusByCode() == null) continue;
            for (var e : r.closeStatusByCode().entrySet()) {
                String prev = status.get(e.getKey());
                boolean compared = "MATCH".equals(e.getValue()) || "MISMATCH".equals(e.getValue());
                boolean prevCompared = "MATCH".equals(prev) || "MISMATCH".equals(prev);
                if (compared || !prevCompared) {
                    status.put(e.getKey(), e.getValue());
                    java.math.BigDecimal d = r.diffPctByCode() == null ? null : r.diffPctByCode().get(e.getKey());
                    if (d != null) diff.put(e.getKey(), d); else diff.remove(e.getKey());
                }
            }
        }
        return new CrosscheckMerged(bar, status, diff, mixed, latestStatus);
    }

    /**
     * 외부 공개 수치 대조 — 우리 마지막 확정 봉 종가 vs 네이버 '전일'(직전 거래일 KRX 종가). 2026년 가을 큰 데이터 오류(저녁 일봉이
     * KRX 종가가 아니었던 것 등)는 전부 사람이 외부 수치와 손으로 대조해 찾았다 — 그것을 매 거래일 10:20 에 자동으로 한다.
     *
     * <p>판정은 <b>같은 대상 봉의 실행들을 합친 결과</b>로 한다({@link #mergeBar}). 종가는 정확히 같아야 하는 값이라 한꺼번에 틀리면
     * 하루 만에 CRITICAL(그날 11:30 채점에 들어간다). 종목 하나는 대상 봉이 다른 직전 실행에서도 어긋났으면 WARNING — 어긋난 종목은
     * 다음 실행 표본에 다시 들어가므로 이 비교가 실제로 일어난다. '대조 못 함'은 일치가 아니다(§4c) — 절반이 넘으면 따로 올린다.
     * 돌았어야 할 날 실행이 없으면 그날 바로 경고한다(기록이 한 번도 없을 때도).
     */
    public static List<Anomaly> externalCloseCrosscheck(List<CrosscheckRunStat> recentDesc, CrosscheckDue due, boolean enabled) {
        List<Anomaly> out = new ArrayList<>();
        if (!enabled) {
            out.add(new Anomaly(INFO, "external-crosscheck-off", "외부 공개 수치 대조가 꺼져 있다",
                    "우리 종가를 외부 공개 수치와 견주지 않는다. 켜려면 EXTERNAL_CROSSCHECK_ENABLED=true.", "enabled=false"));
            return out;
        }
        List<CrosscheckRunStat> runs = recentDesc == null ? List.of() : recentDesc;
        if (runs.isEmpty()) {
            if (due != null && due.firstRunDue()) {
                out.add(new Anomaly(WARNING, "external-crosscheck-none",
                        "외부 공개 수치 대조가 한 번도 돌지 않았다 — 돌았어야 할 시각(" + due.expectedRunDate() + " 10:30)이 지났다",
                        "평일 10:20:40 크론(ExternalCrosscheckService)이 기록을 남기지 않았다. 확인 — ① 로그 grep '[외부 대조]' "
                                + "② 그 시각에 재시작이 있었는지(관제실 ⑨) ③ 수동 실행 POST /api/admin/crosscheck/run. 대조가 없는 동안 우리 종가가 맞는지 아무도 모른다.",
                        "실행 0건 · 기한 " + due.expectedRunDate()));
            } else {
                out.add(new Anomaly(INFO, "external-crosscheck-none", "외부 공개 수치 대조 — 아직 첫 실행 전",
                        "거래일 10:20:40 에 돈다. 그 시각(10:30)이 지나도 기록이 없으면 WARNING 으로 바뀐다.", "실행 0건"));
            }
            return out;
        }

        CrosscheckRunStat latest = runs.get(0);
        if (due != null && due.missedTradingDays() >= 1) {
            out.add(new Anomaly(WARNING, "external-crosscheck-stale",
                    (due.missedTradingDays() == 1
                            ? "외부 공개 수치 대조가 " + due.expectedRunDate() + " 에 돌지 않았다"
                            : "외부 공개 수치 대조가 멈췄다 — 거래일 " + due.missedTradingDays() + "일 빠짐")
                            + " (마지막 실행 " + latest.runDate() + ")",
                    "평일 10:20:40 크론(ExternalCrosscheckService)이 기록을 남기지 않았다(늦게 여는 날은 장 시작 뒤 기한이 그만큼 밀린다). 확인 — "
                            + "① 로그 grep '[외부 대조]' ② 그 시각에 재시작이 있었는지(관제실 ⑨) ③ 수동 실행 POST /api/admin/crosscheck/run "
                            + "(대조 창 안에서만, 하루 3회). 대조가 없는 동안 우리 종가가 맞는지 아무도 모른다.",
                    "마지막 " + latest.runDate() + " · 기한 " + due.expectedRunDate() + " · 빠진 거래일 " + due.missedTradingDays()));
        }

        CrosscheckMerged bar = mergeBar(runs, latest.targetBarDate());
        String mixed = bar.staleMixed() ? CROSSCHECK_STALE_MIXED_DETAIL : "";
        String reasons = reasonsText(bar.notComparedReasons());
        boolean blind = bar.total() == 0 || bar.notCompared() * 2 >= bar.total();
        if (blind) {
            out.add(new Anomaly(WARNING, "external-crosscheck-blind",
                    "외부 대조를 하지 못했다(" + bar.targetBarDate() + " 봉) — '일치'가 아니다",
                    (bar.total() == 0
                            ? "대조한 종목이 없다 — 표본이 비었거나(대상 봉을 가진 종목이 없다 → 07:40 아침 봉 재수집 확인) 첫 종목 전에 끝났다. "
                            : "이 봉에 대해 시도한 " + bar.total() + "종목 중 대조 못 함 " + bar.notCompared() + ". ")
                            + "마지막 실행 상태 " + bar.latestStatus() + ". FETCH_FAILED 가 대부분이면 외부 주소가 막혔거나 바뀐 것 — "
                            + "브라우저를 흉내 내는 헤더를 붙여 우회하지 말 것. NO_EXTERNAL_VALUE·WRONG_ITEM 이면 응답 모양이 바뀐 것(칸 이름·종목코드). "
                            + "NO_OUR_BAR 가 많으면 우리 대상 봉 종가 칸이 비었다. EXTERNAL_STALE 이 대부분이면 외부 값이 넘어가는 시각 가정"
                            + "(10:20 이면 넘어가 있다)이 틀린 것." + mixed,
                    "사유: " + reasons + " · 실행 " + latest.runDate() + " " + latest.status()));
        }

        int compared = bar.matched() + bar.mismatched();
        List<String> codes = bar.mismatchedCodes();
        String evidence = bar.targetBarDate() + " 봉 · 대조 " + compared + " · 불일치 " + bar.mismatched()
                + (codes.isEmpty() ? "" : " · " + diffList(codes, bar.diffByCode()));
        if (compared >= CROSSCHECK_WIDE_MIN_COMPARED && bar.mismatched() * 100 >= CROSSCHECK_WIDE_MISMATCH_PCT * compared) {
            out.add(new Anomaly(CRITICAL, "external-close-mismatch-wide",
                    "외부 종가 대조 — " + compared + "종목 중 " + bar.mismatched() + "종목 종가 불일치(" + bar.targetBarDate() + " 봉)",
                    "우리 " + bar.targetBarDate() + " 일봉 종가가 네이버 '전일'(KRX 종가)과 다르다. 여러 종목이 한꺼번에 다르면 07:40 아침 봉 "
                            + "재수집이 저녁 값을 KRX 종가로 바꾸지 못했을 가능성이 크다 — 이 값이 오늘 11:30 기술 채점·D+3 평가에 들어간다. "
                            + "확인 — ① 로그 grep '[일봉갱신] 아침 갱신' 의 재수집 수·'값이 달라 고친 봉' ② 어긋난 종목의 차이가 저녁 값 수준(약 ±1~2%)인지 "
                            + "(GET /api/control-room/crosscheck 의 diffPct) ③ 다음 거래일 대조에서 풀리는지. 값은 고치지 않는다(§3)." + mixed,
                    evidence));
        } else {
            List<String> repeated = repeatedMismatches(runs, bar);
            if (bar.mismatched() >= 2 || !repeated.isEmpty()) {
                out.add(new Anomaly(WARNING, "external-close-mismatch",
                        "외부 종가 대조 — 불일치 " + bar.mismatched() + "종목"
                                + (repeated.isEmpty() ? "" : " · 대상 봉이 다른 직전 실행에서도 " + String.join(", ", repeated)),
                        "종목별로 다르면 그 종목의 봉 수집 문제이거나 권리락·액면변경(그날 외부 '전일'은 기준가일 수 있다). 차이가 약 ±1~2% 면 "
                                + "저녁 값(KIS 일봉의 그날 행) 의심, 그보다 크면 권리·액면 사정 의심 — 단정하지 않는다. 확인 — ① 종목 상세 차트의 "
                                + "마지막 봉 ② 그 종목 공시(권리락·분할·병합) ③ 관제실 ⑭ 액면변경 규칙에 같은 종목이 있는지. 값은 고치지 않는다(§3)." + mixed,
                        evidence));
            } else if (bar.mismatched() == 1) {
                java.math.BigDecimal d = bar.diffByCode().get(codes.get(0));
                out.add(new Anomaly(INFO, "external-close-mismatch-single",
                        "외부 종가 대조 — 1종목 불일치(" + codes.get(0) + (d == null ? "" : " " + d.stripTrailingZeros().toPlainString() + "%") + ")",
                        diffHint(d) + " 이 종목은 다음 실행 표본에 다시 들어간다 — 대상 봉이 다른 다음 실행에서도 어긋나면 WARNING 으로 올라간다." + mixed,
                        evidence));
            }
        }

        if (!blind && bar.staleMixed() && out.stream().noneMatch(a -> a.key().startsWith("external-close-mismatch"))) {
            out.add(new Anomaly(INFO, "external-close-stale-mixed",
                    "외부 대조 — '하루 늦음' 분류가 넘어간 종목과 섞여 있다(" + bar.targetBarDate() + " 봉)",
                    CROSSCHECK_STALE_MIXED_DETAIL.trim() + " 확인 — GET /api/control-room/crosscheck 에서 EXTERNAL_STALE 행의 종목을 보고, "
                            + "그 종목의 우리 " + bar.targetBarDate() + " 봉이 맞는지 본다.",
                    "사유: " + reasons));
        }
        return out;
    }

    /** 차이 크기로 말하는 짐작 — 단정하지 않는다. */
    static String diffHint(java.math.BigDecimal diffPct) {
        if (diffPct == null) return "차이를 모른다.";
        String v = diffPct.stripTrailingZeros().toPlainString() + "%";
        return diffPct.abs().compareTo(CROSSCHECK_EVENING_DIFF_PCT) <= 0
                ? "차이 " + v + " — 저녁 값(KIS 일봉의 그날 행)이 남은 것으로 의심된다(아침 재수집이 그 종목을 못 받았는지 확인)."
                : "차이 " + v + " — 권리락·액면변경 같은 사정이 의심된다(그날 외부 '전일'은 기준가일 수 있다).";
    }

    private static String diffList(List<String> codes, java.util.Map<String, java.math.BigDecimal> diffs) {
        List<String> parts = new ArrayList<>();
        for (String c : codes.subList(0, Math.min(10, codes.size()))) {
            java.math.BigDecimal d = diffs.get(c);
            parts.add(d == null ? c : c + " " + d.stripTrailingZeros().toPlainString() + "%");
        }
        return String.join(", ", parts) + (codes.size() > 10 ? " 외 " + (codes.size() - 10) + "종목" : "");
    }

    /** 이 봉의 불일치 중 대상 봉이 다른 직전 실행(들을 합친 결과)에서도 불일치였던 종목. */
    private static List<String> repeatedMismatches(List<CrosscheckRunStat> recentDesc, CrosscheckMerged current) {
        LocalDate prevBar = null;
        for (CrosscheckRunStat r : recentDesc) {
            if (r.detailed() && r.targetBarDate() != null && !r.targetBarDate().equals(current.targetBarDate())) {
                prevBar = r.targetBarDate();
                break;
            }
        }
        if (prevBar == null) return List.of();
        List<String> previous = mergeBar(recentDesc, prevBar).mismatchedCodes();
        List<String> out = new ArrayList<>();
        for (String code : current.mismatchedCodes()) if (previous.contains(code)) out.add(code);
        return out;
    }

    private static String reasonsText(java.util.Map<String, Integer> reasons) {
        if (reasons == null || reasons.isEmpty()) return "없음";
        List<String> parts = new ArrayList<>();
        reasons.entrySet().stream()
                .sorted(java.util.Map.Entry.<String, Integer>comparingByValue().reversed())
                .forEach(e -> parts.add(e.getKey() + " " + e.getValue()));
        return String.join(" · ", parts);
    }

    public static List<Anomaly> sortBySeverity(List<Anomaly> found) {
        List<Anomaly> out = new ArrayList<>();
        if (found == null) return out;
        for (Anomaly a : found) if (a != null) out.add(a);
        out.sort(java.util.Comparator.comparingInt(a -> switch (a.severity()) {
            case CRITICAL -> 0;
            case WARNING -> 1;
            default -> 2;
        }));
        return out;
    }
}
