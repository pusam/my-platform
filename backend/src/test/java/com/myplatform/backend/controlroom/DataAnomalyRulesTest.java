package com.myplatform.backend.controlroom;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 데이터 이상 판정 규칙 ({@link DataAnomalyRules}) — 2026-08-27 신설.
 *
 * <p><b>각 규칙은 실제로 겪은 사고에서 나왔다.</b> 그래서 테스트도 그날의 실측 수치를 그대로 넣는다 —
 * "그때 이 규칙이 있었다면 울렸을까"가 유일하게 의미 있는 검증이다.
 *
 * <p>그리고 반대 방향을 같이 고정한다: <b>정상일 때 조용한가.</b> 정상에서 시끄러우면
 * 사람이 경고를 무시하게 되고, 그러면 다음 사고도 똑같이 지나간다.
 */
class DataAnomalyRulesTest {

    @Nested
    @DisplayName("분기 누적 판정 쏠림")
    class CumulativeSkew {

        @Test
        @DisplayName("2026-08-27 실측 재현 — 2,618종목 중 95종목만 누적이면 울린다")
        void reproducesTheRealIncident() {
            DataAnomalyRules.Anomaly a = DataAnomalyRules.cumulativeSkew(95, 2618);

            assertThat(a).isNotNull();
            assertThat(a.severity()).isEqualTo(DataAnomalyRules.CRITICAL);
            assertThat(a.title()).contains("4%");           // 95/2618 = 3.63% → 반올림 4%
            assertThat(a.evidence()).isEqualTo("95/2618종목이 누적으로 판정됨");
            // 무엇을 확인해야 하는지까지 담는다 — "이상함"만 알리면 다음 사람이 또 헤맨다
            assertThat(a.detail()).contains("단조 증가");
        }

        @Test
        @DisplayName("대부분 누적이면 조용하다 — KIS 분기 데이터의 정상 상태")
        void healthyIsSilent() {
            assertThat(DataAnomalyRules.cumulativeSkew(2400, 2618)).isNull();
        }

        @Test
        @DisplayName("절반이 경계 — 딱 절반이면 아직 안 울린다")
        void halfIsTheBoundary() {
            assertThat(DataAnomalyRules.cumulativeSkew(500, 1000)).isNull();
            assertThat(DataAnomalyRules.cumulativeSkew(499, 1000)).isNotNull();
        }

        @Test
        @DisplayName("표본이 적으면 판정하지 않는다 — 비율이 요동쳐 오탐이 된다")
        void tooFewStocksIsSilent() {
            assertThat(DataAnomalyRules.cumulativeSkew(0, 50)).isNull();
        }
    }

    @Nested
    @DisplayName("미래 날짜 행")
    class FutureDated {

        @Test
        @DisplayName("2026-08-26 실측 재현 — 342행이면 울린다(단, info 톤)")
        void reproducesTheRealIncident() {
            DataAnomalyRules.Anomaly a = DataAnomalyRules.futureDatedRows(342);

            assertThat(a).isNotNull();
            // 현재는 120일 가드가 막고 있어 무해하다 — 그래서 critical 이 아니라 info
            assertThat(a.severity()).isEqualTo(DataAnomalyRules.INFO);
            assertThat(a.title()).contains("342건");
            assertThat(a.detail()).contains("report_date <= 오늘");
        }

        @Test
        @DisplayName("0건이면 조용하다")
        void noneIsSilent() {
            assertThat(DataAnomalyRules.futureDatedRows(0)).isNull();
        }
    }

    @Nested
    @DisplayName("분기 데이터 노후")
    class StaleQuarterly {

        private static final LocalDate TODAY = LocalDate.of(2026, 8, 27);

        @Test
        @DisplayName("직전 분기(2026-06-30)는 정상 — 공시 주기 안이다")
        void recentQuarterIsSilent() {
            assertThat(DataAnomalyRules.staleQuarterlyData(LocalDate.of(2026, 6, 30), TODAY)).isNull();
        }

        @Test
        @DisplayName("공시 주기(200일)를 넘으면 울린다")
        void staleFires() {
            DataAnomalyRules.Anomaly a =
                    DataAnomalyRules.staleQuarterlyData(LocalDate.of(2025, 9, 30), TODAY);
            assertThat(a).isNotNull();
            assertThat(a.severity()).isEqualTo(DataAnomalyRules.WARNING);
            assertThat(a.detail()).contains("[분기재무]");
        }

        @Test
        @DisplayName("null 은 노후가 아니라 부재 — 여기서 판정하지 않는다")
        void nullIsAbsenceNotStaleness() {
            assertThat(DataAnomalyRules.staleQuarterlyData(null, TODAY)).isNull();
        }

        @Test
        @DisplayName("분기 사이엔 새 기간이 없어도 노후가 아니다 — 배치 생사는 별도 규칙")
        void betweenQuartersIsNormal() {
            // 5월 = 3월말 기준일로부터 약 60일. 아직 정상
            assertThat(DataAnomalyRules.staleQuarterlyData(
                    LocalDate.of(2026, 3, 31), LocalDate.of(2026, 5, 30))).isNull();
        }
    }

    @Nested
    @DisplayName("수집 배치 정체")
    class StaleCollection {

        private static final LocalDateTime NOW = LocalDateTime.of(2026, 8, 27, 10, 0);

        @Test
        @DisplayName("오늘 아침 수집이면 조용하다")
        void freshIsSilent() {
            assertThat(DataAnomalyRules.staleCollection(
                    LocalDateTime.of(2026, 8, 27, 9, 2), NOW)).isNull();
        }

        @Test
        @DisplayName("36시간을 넘으면 울린다 — 하루 2회 배치 기준")
        void staleFires() {
            DataAnomalyRules.Anomaly a = DataAnomalyRules.staleCollection(
                    LocalDateTime.of(2026, 8, 25, 9, 0), NOW);
            assertThat(a).isNotNull();
            assertThat(a.severity()).isEqualTo(DataAnomalyRules.WARNING);
            // 회계기간 노후와 다른 신호라는 것을 문장이 말해 줘야 한다
            assertThat(a.detail()).contains("별개 신호");
        }

        @Test
        @DisplayName("어제 오후 수집은 아직 정상 — 주말·연휴 오탐 방지")
        void yesterdayIsSilent() {
            assertThat(DataAnomalyRules.staleCollection(
                    LocalDateTime.of(2026, 8, 26, 15, 40), NOW)).isNull();
        }
    }

    @Nested
    @DisplayName("정렬")
    class Sorting {

        @Test
        @DisplayName("심각도 순 — 컨텍스트 상한에 잘려도 중요한 것이 남아야 한다")
        void sortsBySeverity() {
            List<DataAnomalyRules.Anomaly> sorted = DataAnomalyRules.sortBySeverity(Arrays.asList(
                    new DataAnomalyRules.Anomaly(DataAnomalyRules.INFO, "i", "info", null, null),
                    new DataAnomalyRules.Anomaly(DataAnomalyRules.CRITICAL, "c", "critical", null, null),
                    new DataAnomalyRules.Anomaly(DataAnomalyRules.WARNING, "w", "warning", null, null)));

            assertThat(sorted).extracting(DataAnomalyRules.Anomaly::key)
                    .containsExactly("c", "w", "i");
        }

        @Test
        @DisplayName("null(정상 판정)은 걸러진다 — 규칙이 정상이면 null 을 돌려주기 때문")
        void dropsNulls() {
            assertThat(DataAnomalyRules.sortBySeverity(Arrays.asList(
                    null,
                    new DataAnomalyRules.Anomaly(DataAnomalyRules.WARNING, "w", "warning", null, null),
                    null))).hasSize(1);
            assertThat(DataAnomalyRules.sortBySeverity(null)).isEmpty();
        }
    }
    @Nested
    @DisplayName("배치 심박")
    class StaleBatch {

        private static final java.time.Instant NOW = java.time.Instant.parse("2026-08-28T00:05:00Z");
        private static final java.time.Instant LAST = java.time.Instant.parse("2026-08-16T09:00:00Z");

        @Test
        @DisplayName("2026-08-28 실측 재현 — 주간 리포트 11.6일 경과면 울린다")
        void reproducesTheRealIncident() {
            DataAnomalyRules.Anomaly a = DataAnomalyRules.staleBatch(
                    "weekly-report", "시그널 주간 리포트(일 18:00)", "STALE", LAST, 9, NOW);

            assertThat(a).isNotNull();
            assertThat(a.severity()).isEqualTo(DataAnomalyRules.CRITICAL);
            assertThat(a.title()).contains("11.6일 경과");
            // 주 1회 잡이 왜 매일 울리는지까지 설명해야 다음 사람이 안 헤맨다
            assertThat(a.detail()).contains("주 1회");
        }

        @Test
        @DisplayName("OK 면 조용하다")
        void okIsSilent() {
            assertThat(DataAnomalyRules.staleBatch("k", "L", "OK", NOW, 9, NOW)).isNull();
        }

        @Test
        @DisplayName("MISSING(콜드스타트)·UNKNOWN(감시 시스템 장애)은 이상이 아니다 — 배치 사망으로 위장 금지")
        void missingAndUnknownAreNotAnomalies() {
            assertThat(DataAnomalyRules.staleBatch("k", "L", "MISSING", null, 9, NOW)).isNull();
            assertThat(DataAnomalyRules.staleBatch("k", "L", "UNKNOWN", null, 9, NOW)).isNull();
        }

        @Test
        @DisplayName("키가 잡별로 갈린다 — 두 배치가 동시에 죽으면 두 건으로 보여야 한다")
        void keyIsPerJob() {
            assertThat(DataAnomalyRules.staleBatch("a", "A", "STALE", LAST, 9, NOW).key())
                    .isNotEqualTo(DataAnomalyRules.staleBatch("b", "B", "STALE", LAST, 9, NOW).key());
        }
    }

    @Nested
    @DisplayName("주간 스냅샷 구멍")
    class WeeklyGap {

        private java.time.LocalDate d(String s) { return java.time.LocalDate.parse(s); }

        @Test
        @DisplayName("2026-08-28 실사고 재현 — 8/10 주가 빠진 것을 잡는다")
        void reproducesTheRealIncident() {
            // 8/16(일) 크론이 8/03 주를 만들고, 8/23(일) 크론이 서버 다운으로 빠졌다.
            // 그래서 8/10 주 시작일이 시계열에서 통째로 없다.
            DataAnomalyRules.Anomaly a = DataAnomalyRules.weeklySnapshotGap(
                    List.of(d("2026-08-17"), d("2026-08-03"), d("2026-07-27")));

            assertThat(a).isNotNull();
            assertThat(a.severity()).isEqualTo(DataAnomalyRules.WARNING);
            assertThat(a.title()).contains("1주 구멍");
            assertThat(a.evidence()).contains("2026-08-10");
        }

        @Test
        @DisplayName("7일 간격이 이어지면 조용하다")
        void continuousIsSilent() {
            assertThat(DataAnomalyRules.weeklySnapshotGap(
                    List.of(d("2026-08-17"), d("2026-08-10"), d("2026-08-03")))).isNull();
        }

        @Test
        @DisplayName("여러 주가 빠지면 전부 센다")
        void countsMultipleGaps() {
            DataAnomalyRules.Anomaly a = DataAnomalyRules.weeklySnapshotGap(
                    List.of(d("2026-08-24"), d("2026-08-03")));   // 08-10, 08-17 두 주 결측

            assertThat(a.title()).contains("2주 구멍");
            assertThat(a.evidence()).contains("2026-08-10").contains("2026-08-17");
        }

        @Test
        @DisplayName("스냅샷이 0~1개면 판정 불가 — 간격을 만들 수 없다")
        void tooFewIsSilent() {
            assertThat(DataAnomalyRules.weeklySnapshotGap(null)).isNull();
            assertThat(DataAnomalyRules.weeklySnapshotGap(List.of())).isNull();
            assertThat(DataAnomalyRules.weeklySnapshotGap(List.of(d("2026-08-17")))).isNull();
        }
    }
    @Nested
    @DisplayName("재무 금액 단위")
    class UnitMismatch {

        @Test
        @DisplayName("2026-08-28 실사고 재현 — 100배 작으면 중앙값이 0.005 대로 내려간다")
        void reproducesTheRealIncident() {
            // 정상이면 매출/시총 ≈ 0.5. 매출이 100배 작으면 ≈ 0.005.
            DataAnomalyRules.Anomaly a = DataAnomalyRules.financialUnitMismatch(0.005, 2100);

            assertThat(a).isNotNull();
            assertThat(a.severity()).isEqualTo(DataAnomalyRules.WARNING);
            // 한쪽만 고치면 ROE 가 틀어진다는 함정을 문장이 말해야 한다
            assertThat(a.detail()).contains("ROE");
            assertThat(a.evidence()).contains("2100");
        }

        @Test
        @DisplayName("정상 비율이면 조용하다 — 업종 분산(0.1~5)에 오탐이 없어야 한다")
        void normalRatioIsSilent() {
            assertThat(DataAnomalyRules.financialUnitMismatch(0.5, 2100)).isNull();
            assertThat(DataAnomalyRules.financialUnitMismatch(0.08, 2100)).isNull();
            assertThat(DataAnomalyRules.financialUnitMismatch(3.2, 2100)).isNull();
        }

        @Test
        @DisplayName("표본이 적으면 판정하지 않는다 — 중앙값이 요동친다")
        void tooFewSamplesIsSilent() {
            assertThat(DataAnomalyRules.financialUnitMismatch(0.005, 50)).isNull();
        }

        @Test
        @DisplayName("중앙값이 null 이면 판정 불가 — 0 으로 세지 않는다(§4c)")
        void nullMedianIsSilent() {
            assertThat(DataAnomalyRules.financialUnitMismatch(null, 2100)).isNull();
        }
    }
    @Nested
    @DisplayName("KRX 종목상태 동기화")
    class StockStatusStale {

        private static final java.time.LocalDateTime NOW = java.time.LocalDateTime.of(2026, 8, 31, 9, 0);

        @Test
        @DisplayName("2026-08-31 실사고 재현 — 기동 후 한 번도 성공 못 하면 울린다")
        void reproducesTheRealIncident() {
            // 금요일 15:50 재기동 → 월요일 08:30 OTP 실패 → 여전히 0회
            java.time.LocalDateTime booted = java.time.LocalDateTime.of(2026, 8, 28, 15, 50);
            DataAnomalyRules.Anomaly a = DataAnomalyRules.stockStatusStale(null, booted, NOW);

            assertThat(a).isNotNull();
            assertThat(a.severity()).isEqualTo(DataAnomalyRules.CRITICAL);
            // 무엇을 확인해야 하는지 + 메모리라 기간을 못 믿는다는 한계까지 담아야 한다
            assertThat(a.detail()).contains("KIS 종목마스터").contains("재기동");
        }

        @Test
        @DisplayName("기동 직후 24시간 안이면 판정하지 않는다 — 아직 08:30 크론을 못 만났을 수 있다")
        void freshBootIsSilent() {
            java.time.LocalDateTime booted = NOW.minusHours(3);
            assertThat(DataAnomalyRules.stockStatusStale(null, booted, NOW)).isNull();
        }

        @Test
        @DisplayName("최근 동기화 성공이면 조용하다")
        void recentSyncIsSilent() {
            assertThat(DataAnomalyRules.stockStatusStale(NOW.minusHours(1), NOW.minusDays(5), NOW)).isNull();
        }

        @Test
        @DisplayName("48시간을 넘으면 울린다 — 그 사이 정지·상폐된 종목이 유니버스에 남는다")
        void staleSyncFires() {
            DataAnomalyRules.Anomaly a =
                    DataAnomalyRules.stockStatusStale(NOW.minusHours(60), NOW.minusDays(10), NOW);
            assertThat(a).isNotNull();
            assertThat(a.title()).contains("60시간");
        }

        @Test
        @DisplayName("기동 시각을 모르면 '한 번도 성공'을 고장으로 단정하지 않는다(§4c)")
        void unknownBootIsSilent() {
            assertThat(DataAnomalyRules.stockStatusStale(null, null, NOW)).isNull();
        }

        @Test
        @DisplayName("2026-12-14 재현 — 동기화는 평일 08:30 만 돈다. 주말엔 놓친 실행이 없으니 시간만으로 울리지 않는다")
        void weekendGapIsSilent() {
            // 금 17:35 배포 → 부팅 동기화 17:36:59 성공 → 월 08:01 관제실에 '62시간째' CRITICAL 이 떴다
            LocalDateTime fridayBootSync = LocalDateTime.of(2026, 12, 11, 17, 36, 59);
            LocalDateTime booted = LocalDateTime.of(2026, 12, 11, 17, 35);
            assertThat(DataAnomalyRules.stockStatusStale(
                    fridayBootSync, booted, LocalDateTime.of(2026, 12, 14, 8, 1, 44))).isNull();

            // 금 08:30 크론 성공이 마지막이어도 일요일 낮(51시간)엔 조용하다 — 다음 실행은 월 08:30
            LocalDateTime fridayCronSync = LocalDateTime.of(2026, 12, 11, 8, 30, 2);
            assertThat(DataAnomalyRules.stockStatusStale(
                    fridayCronSync, booted.minusDays(3), LocalDateTime.of(2026, 12, 13, 12, 0))).isNull();
        }

        @Test
        @DisplayName("월요일 08:30 동기화가 실패하면 그때부터 울린다 — 실패를 주말 탓으로 숨기지 않는다")
        void mondayFailureStillFires() {
            LocalDateTime fridayBootSync = LocalDateTime.of(2026, 12, 11, 17, 36, 59);
            // 08:30 실행이 도는 몇 초 동안은 아직 결과가 없다 — 그때 울리면 성공해도 잠깐 빨갛게 보인다
            assertThat(DataAnomalyRules.stockStatusStale(
                    fridayBootSync, null, LocalDateTime.of(2026, 12, 14, 8, 30, 5))).isNull();

            DataAnomalyRules.Anomaly a = DataAnomalyRules.stockStatusStale(
                    fridayBootSync, null, LocalDateTime.of(2026, 12, 14, 9, 0));
            assertThat(a).isNotNull();
            assertThat(a.key()).isEqualTo("stock-status-stale");
            assertThat(a.severity()).isEqualTo(DataAnomalyRules.CRITICAL);
        }

        @Test
        @DisplayName("평일 기준은 그대로 — 하루 실패는 조용하고 이틀 연속 실패면 울린다")
        void weekdayToleranceUnchanged() {
            LocalDateTime mondaySync = LocalDateTime.of(2026, 12, 7, 8, 30, 2);
            // 화 08:30 실패 — 24시간대라 아직
            assertThat(DataAnomalyRules.stockStatusStale(
                    mondaySync, null, LocalDateTime.of(2026, 12, 8, 10, 0))).isNull();
            // 수 08:30 도 실패 — 48시간을 넘은 09:31 에 울린다
            assertThat(DataAnomalyRules.stockStatusStale(
                    mondaySync, null, LocalDateTime.of(2026, 12, 9, 9, 31))).isNotNull();
        }

        @Test
        @DisplayName("기동 후 0회여도 그 뒤 예정된 08:30 이 아직 없었으면(주말) 고장으로 단정하지 않는다")
        void neverSyncedOverWeekendWaitsForTheNextRun() {
            LocalDateTime booted = LocalDateTime.of(2026, 12, 11, 17, 35);   // 금요일 배포, 부팅 동기화 실패
            // 토 18:00 — 24시간은 지났지만 08:30 크론이 다시 시도한 적이 없다
            assertThat(DataAnomalyRules.stockStatusStale(
                    null, booted, LocalDateTime.of(2026, 12, 12, 18, 0))).isNull();
            // 월 08:30 도 실패 — 이제는 고장이다
            assertThat(DataAnomalyRules.stockStatusStale(
                    null, booted, LocalDateTime.of(2026, 12, 14, 9, 0))).isNotNull();
        }

        @Test
        @DisplayName("판정이 보는 예정 시각은 실제 동기화 크론 그대로다 — 크론을 바꾸면 판정도 따라간다")
        void scheduleIsTheRealCron() throws NoSuchMethodException {
            org.springframework.scheduling.annotation.Scheduled s =
                    com.myplatform.backend.service.StockStatusService.class.getMethod("scheduledSync")
                            .getAnnotation(org.springframework.scheduling.annotation.Scheduled.class);
            assertThat(s.cron()).isEqualTo(com.myplatform.backend.service.StockStatusService.SYNC_CRON);
            // 판정은 서울 시각(LocalDateTime)으로 비교한다 — 크론 시간대가 다르면 어긋난다
            assertThat(s.zone()).isEqualTo("Asia/Seoul");
        }
    }

    @Nested
    @DisplayName("⑨ 재료 파이프라인 정지")
    class CatalystStall {

        private static final LocalDate TODAY = LocalDate.of(2026, 8, 31);

        private DataAnomalyRules.CatalystDayStat day(int daysAgo, long total, long none) {
            return new DataAnomalyRules.CatalystDayStat(TODAY.minusDays(daysAgo), total, none);
        }

        @Test
        @DisplayName("건강 기준선(2026-08-31 prod 실측: NONE 19~50%)은 조용하다")
        void healthyBaselineIsSilent() {
            List<DataAnomalyRules.CatalystDayStat> days = List.of(
                    day(0, 27, 6), day(3, 13, 5), day(4, 7, 2), day(5, 12, 6));
            assertThat(DataAnomalyRules.catalystStall(days, TODAY)).isNull();
        }

        @Test
        @DisplayName("2026-07-01 실사고 재현 — 연속 전-NONE 이면 울린다")
        void reproducesTheAllNoneIncident() {
            List<DataAnomalyRules.CatalystDayStat> days = List.of(
                    day(0, 27, 27), day(1, 25, 25), day(2, 28, 28));
            DataAnomalyRules.Anomaly a = DataAnomalyRules.catalystStall(days, TODAY);

            assertThat(a).isNotNull();
            assertThat(a.key()).isEqualTo("catalyst-all-none");
            // 확인 순서(2026-07-01 세 원인)까지 안내해야 한다
            assertThat(a.detail()).contains("키 배선").contains("인코딩");
        }

        @Test
        @DisplayName("90% NONE 이틀이면 충분히 울린다 — 건강 최대치(50%)와 겹칠 수 없다")
        void ninetyPercentTwoDaysFires() {
            List<DataAnomalyRules.CatalystDayStat> days = List.of(
                    day(0, 20, 19), day(1, 10, 9));
            assertThat(DataAnomalyRules.catalystStall(days, TODAY)).isNotNull();
        }

        @Test
        @DisplayName("하루만 전-NONE 이면 조용하다 — 진짜 뉴스 없는 날일 수 있다")
        void singleAllNoneDayIsSilent() {
            List<DataAnomalyRules.CatalystDayStat> days = List.of(
                    day(0, 20, 20), day(1, 25, 6), day(2, 27, 8));
            assertThat(DataAnomalyRules.catalystStall(days, TODAY)).isNull();
        }

        @Test
        @DisplayName("표본이 얇은 날(5건 미만)은 판정에 안 끼운다 — 소표본으로 사망 단정 금지")
        void thinDaysAreExcluded() {
            List<DataAnomalyRules.CatalystDayStat> days = List.of(
                    day(0, 3, 3), day(1, 4, 4), day(2, 2, 2));
            assertThat(DataAnomalyRules.catalystStall(days, TODAY)).isNull();
        }

        @Test
        @DisplayName("유입 정지 — 최신 분류가 4일보다 오래면 울린다(행 자체가 안 쌓이는 죽음)")
        void inflowStaleFires() {
            List<DataAnomalyRules.CatalystDayStat> days = List.of(day(5, 27, 6));
            DataAnomalyRules.Anomaly a = DataAnomalyRules.catalystStall(days, TODAY);

            assertThat(a).isNotNull();
            assertThat(a.key()).isEqualTo("catalyst-inflow-stale");
        }

        @Test
        @DisplayName("주말+공휴일 연휴(3일 공백)는 정상이다")
        void holidayGapIsSilent() {
            List<DataAnomalyRules.CatalystDayStat> days = List.of(
                    day(3, 27, 6), day(4, 25, 7));
            assertThat(DataAnomalyRules.catalystStall(days, TODAY)).isNull();
        }

        @Test
        @DisplayName("데이터가 아예 없으면 조용하다 — 콜드스타트를 사망으로 위장하지 않는다(§4c)")
        void emptyIsSilent() {
            assertThat(DataAnomalyRules.catalystStall(List.of(), TODAY)).isNull();
            assertThat(DataAnomalyRules.catalystStall(null, TODAY)).isNull();
        }
    }

    @Nested
    @DisplayName("⑩ 대조군 유입 정지")
    class ControlInflow {

        @Test
        @DisplayName("시그널은 흐르는데 대조군 0건 — R2 게이트 강화 직후 가장 경계해야 할 죽음")
        void signalsWithoutControlFires() {
            DataAnomalyRules.Anomaly a = DataAnomalyRules.controlInflowStall(20, 0, 5);
            assertThat(a).isNotNull();
            assertThat(a.key()).isEqualTo("control-inflow-stall");
            // 확인 경로(enabled 플래그·시도 소진 로그)까지 안내해야 한다
            assertThat(a.detail()).contains("enabled").contains("캐시 미스");
        }

        @Test
        @DisplayName("대조군이 한 건이라도 있으면 조용하다 — 유입 감소는 예상된 정상")
        void anyControlIsSilent() {
            assertThat(DataAnomalyRules.controlInflowStall(20, 1, 5)).isNull();
            assertThat(DataAnomalyRules.controlInflowStall(20, 15, 5)).isNull();
        }

        @Test
        @DisplayName("시그널 자체가 적으면 판단 보류 — 조용한 장을 사망으로 위장하지 않는다(§4c)")
        void fewSignalsIsSilent() {
            assertThat(DataAnomalyRules.controlInflowStall(0, 0, 5)).isNull();
            assertThat(DataAnomalyRules.controlInflowStall(4, 0, 5)).isNull();
        }
    }
}
