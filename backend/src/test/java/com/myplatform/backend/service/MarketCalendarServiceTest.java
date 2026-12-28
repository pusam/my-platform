package com.myplatform.backend.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P2-7 (정규장 종료 15:40 경계) · P2-8 (음력 공휴일) · P2-9 (NXT/KRX 경계 특성화).
 */
class MarketCalendarServiceTest {

    private final MarketCalendarService svc = new MarketCalendarService();

    /** 평일·비휴일 (2026-06-04 목). 시각 경계만 보기 위한 고정 날짜. */
    private static final LocalDate WEEKDAY = LocalDate.of(2026, 6, 4);

    @Nested
    @DisplayName("P2-7: 정규장 종료 15:40 (종가 단일가매매 버퍼) 경계")
    class RegularSessionBoundary {
        @Test @DisplayName("09:00 개장 경계 포함 → true")
        void openInclusive() { assertThat(svc.isRegularSession(WEEKDAY, LocalTime.of(9, 0))).isTrue(); }

        @Test @DisplayName("08:59 개장 직전 → false")
        void beforeOpen() { assertThat(svc.isRegularSession(WEEKDAY, LocalTime.of(8, 59))).isFalse(); }

        @Test @DisplayName("15:30 접속매매 종료 → 아직 정규장(true)")
        void at1530() { assertThat(svc.isRegularSession(WEEKDAY, LocalTime.of(15, 30))).isTrue(); }

        @Test @DisplayName("15:31 종가단일가 구간 → true (15:40 버퍼)")
        void at1531() { assertThat(svc.isRegularSession(WEEKDAY, LocalTime.of(15, 31))).isTrue(); }

        @Test @DisplayName("15:40 종료 경계 포함 → true")
        void closeInclusive() { assertThat(svc.isRegularSession(WEEKDAY, LocalTime.of(15, 40))).isTrue(); }

        @Test @DisplayName("15:41 종료 직후 → false")
        void afterClose() { assertThat(svc.isRegularSession(WEEKDAY, LocalTime.of(15, 41))).isFalse(); }
    }

    /**
     * 연말 배당락일(2026-12-28) — 결제가 이틀 뒤라 마지막 거래일의 직전 거래일이다. 거래소 공지로 확인한 세 해.
     */
    @Nested
    @DisplayName("연말 배당락일 = 그 해 마지막 거래일의 직전 거래일")
    class YearEndExDividend {
        @Test @DisplayName("2024 12/27(금) · 2025 12/29(월) · 2026 12/29(화) — 거래소 공지와 같다")
        void matchesExchangeNotices() {
            assertThat(svc.yearEndExDividendDay(2024)).isEqualTo(LocalDate.of(2024, 12, 27));
            assertThat(svc.yearEndExDividendDay(2025)).isEqualTo(LocalDate.of(2025, 12, 29));
            assertThat(svc.yearEndExDividendDay(2026)).isEqualTo(LocalDate.of(2026, 12, 29));
        }

        @Test @DisplayName("그날만 배당락일이다 — 마지막 거래일·직전 날은 아니다")
        void onlyThatDay() {
            assertThat(svc.isYearEndExDividendDay(LocalDate.of(2026, 12, 29))).isTrue();
            assertThat(svc.isYearEndExDividendDay(LocalDate.of(2026, 12, 28))).isFalse();
            assertThat(svc.isYearEndExDividendDay(LocalDate.of(2026, 12, 30))).isFalse();
            assertThat(svc.isYearEndExDividendDay(LocalDate.of(2026, 6, 29))).isFalse();
        }
    }

    @Nested
    @DisplayName("P2-8: 음력 유래 공휴일은 휴장 + 정규장 false")
    class LunarHolidays {
        @Test @DisplayName("2026-02-17 설날 → 휴장")
        void seollal2026() {
            assertThat(svc.isMarketClosed(LocalDate.of(2026, 2, 17))).isTrue();
            assertThat(svc.isRegularSession(LocalDate.of(2026, 2, 17), LocalTime.of(10, 0))).isFalse();
        }

        @Test @DisplayName("2026-09-25 추석 → 휴장")
        void chuseok2026() {
            assertThat(svc.isMarketClosed(LocalDate.of(2026, 9, 25))).isTrue();
            assertThat(svc.isRegularSession(LocalDate.of(2026, 9, 25), LocalTime.of(10, 0))).isFalse();
        }

        @Test @DisplayName("2027-05-13 부처님오신날(평일) → 휴장")
        void buddha2027() {
            assertThat(svc.isMarketClosed(LocalDate.of(2027, 5, 13))).isTrue();
        }

        @Test @DisplayName("음력 연휴 다음 평일(2026-02-19 목)은 정상 개장")
        void dayAfterSeollalOpen() {
            assertThat(svc.isMarketClosed(LocalDate.of(2026, 2, 19))).isFalse();
            assertThat(svc.isRegularSession(LocalDate.of(2026, 2, 19), LocalTime.of(10, 0))).isTrue();
        }
    }

    @Nested
    @DisplayName("대체공휴일·근로자의날·연말폐장 (2026-08-21 보강) — 미수록 시 다음 거래일 오전 수급·기술 동시 미채점")
    class SubstituteHolidays {
        @Test @DisplayName("2026-05-01 근로자의날(금) → 휴장 (법정공휴일 아님·KRX 휴장)")
        void laborDay2026() {
            assertThat(svc.isMarketClosed(LocalDate.of(2026, 5, 1))).isTrue();
        }

        @Test @DisplayName("2026-08-17 광복절 대체휴일(월) → 휴장 — 실제로 미수록 상태로 지나간 날")
        void liberationSubstitute2026() {
            assertThat(svc.isMarketClosed(LocalDate.of(2026, 8, 17))).isTrue();
            assertThat(svc.isRegularSession(LocalDate.of(2026, 8, 17), LocalTime.of(10, 0))).isFalse();
        }

        @Test @DisplayName("2026-10-05 개천절 대체휴일(월) → 휴장 — 개천절은 토요일 겹침도 대체한다")
        void foundationSubstitute2026() {
            assertThat(svc.isMarketClosed(LocalDate.of(2026, 10, 5))).isTrue();
        }

        /**
         * 2026-09-28 실사고: 이 날짜를 "추석 대체휴일"로 넣어 <b>정상 거래일을 휴장으로</b> 처리했다 —
         * 재무·수급 수집, 종합추천, 알림, 일봉 갱신이 전부 {@code isMarketClosed()} 게이트에서 스킵되고
         * 시그널 D+N 날짜 계산이 하루씩 밀린다. 설·추석은 <b>일요일(또는 다른 공휴일)</b>과 겹칠 때만
         * 대체공휴일이 생긴다 — 2026 추석 연휴(9/24~26)는 토요일(9/26)과만 겹쳐 대상이 아니다.
         */
        @Test @DisplayName("설·추석은 토요일 겹침으로 대체공휴일이 생기지 않는다 — 2026-09-28(월) 정상 개장")
        void chuseokSaturdayOverlapIsNotSubstitute2026() {
            assertThat(svc.isMarketClosed(LocalDate.of(2026, 9, 28))).isFalse();
            assertThat(svc.isRegularSession(LocalDate.of(2026, 9, 28), LocalTime.of(10, 0))).isTrue();
            // 연휴 전 마지막 거래일(9/23) 다음 거래일은 9/28 — 시그널 D+1 이 9/29 로 밀리면 평가 창이 어긋난다
            assertThat(svc.minusTradingDays(LocalDate.of(2026, 9, 29), 1)).isEqualTo(LocalDate.of(2026, 9, 28));
            assertThat(svc.minusTradingDays(LocalDate.of(2026, 9, 28), 1)).isEqualTo(LocalDate.of(2026, 9, 23));
        }

        @Test @DisplayName("설 연휴가 일요일과 겹치면 대체한다 — 2027-02-09(화) 휴장(2/7 일요일 겹침)")
        void seollalSundayOverlapIsSubstitute2027() {
            assertThat(svc.isMarketClosed(LocalDate.of(2027, 2, 9))).isTrue();
        }

        /**
         * 2026-09-28 점검에서 일봉 0건 평일로 드러난 달력 누락 2건. 둘 다 KRX 휴장 공지가 있다.
         * 누락의 대가: 그날 달력 게이트 잡이 전부 돌아 휴장일 날짜 행을 쌓았고(7/17 가짜 BUY 7건이
         * 신뢰 게이트 표본에 들어감), 창에 7/17 이 낀 7/14~16 시그널 206건은 봉이 없어 MISSING_BARS 로 빠졌다.
         */
        @Test @DisplayName("제헌절(7/17)은 2026년부터 휴장 — 2025년은 평일, 2028년(월)도 휴장")
        void constitutionDayReinstatedFrom2026() {
            assertThat(svc.isMarketClosed(LocalDate.of(2026, 7, 17))).isTrue();
            assertThat(svc.isMarketClosed(LocalDate.of(2025, 7, 17))).isFalse();   // 공휴일 아니던 해
            assertThat(svc.isMarketClosed(LocalDate.of(2028, 7, 17))).isTrue();
            // 7/14 기록 시그널의 D+3 = 7/15·7/16·(7/17 휴장·주말)·7/20
            assertThat(svc.plusTradingDays(LocalDate.of(2026, 7, 14), 3)).isEqualTo(LocalDate.of(2026, 7, 20));
            assertThat(svc.minusTradingDays(LocalDate.of(2026, 7, 20), 1)).isEqualTo(LocalDate.of(2026, 7, 16));
        }

        @Test @DisplayName("2026-06-03 지방선거일(수) → 휴장 — 임기만료 선거일은 법정공휴일")
        void localElectionDay2026() {
            assertThat(svc.isMarketClosed(LocalDate.of(2026, 6, 3))).isTrue();
            assertThat(svc.isMarketClosed(LocalDate.of(2026, 6, 4))).isFalse();
        }

        /**
         * 재현(2026-12-24 새해 달력 대조): 2027년 노동절(5/1)·제헌절(7/17)은 둘 다 토요일이고 정부 「2027년 월력요항」이 5/3(월)·7/19(월)을
         * 대체공휴일로 정했는데 표에 없었다 — 그 두 날을 거래일로 보면 휴장일 날짜 행이 쌓이고 시그널 D+N 이 하루씩 어긋난다.
         * 한 해 평일 휴장일 전체를 적어 둔다(빠뜨림·잘못 넣음을 둘 다 잡는다).
         */
        @Test @DisplayName("재현: 2027년 평일 휴장일 전체 — 노동절 대체(5/3)·제헌절 대체(7/19) 포함")
        void weekdayClosures2027() {
            java.util.List<LocalDate> closed = new java.util.ArrayList<>();
            for (LocalDate d = LocalDate.of(2027, 1, 1); d.getYear() == 2027; d = d.plusDays(1)) {
                if (d.getDayOfWeek().getValue() <= 5 && svc.isMarketClosed(d)) closed.add(d);
            }
            assertThat(closed).containsExactly(
                    LocalDate.of(2027, 1, 1), LocalDate.of(2027, 2, 8), LocalDate.of(2027, 2, 9), LocalDate.of(2027, 3, 1),
                    LocalDate.of(2027, 5, 3), LocalDate.of(2027, 5, 5), LocalDate.of(2027, 5, 13), LocalDate.of(2027, 7, 19),
                    LocalDate.of(2027, 8, 16), LocalDate.of(2027, 9, 14), LocalDate.of(2027, 9, 15), LocalDate.of(2027, 9, 16),
                    LocalDate.of(2027, 10, 4), LocalDate.of(2027, 10, 11), LocalDate.of(2027, 12, 27), LocalDate.of(2027, 12, 31));
        }

        @Test @DisplayName("2026-12-31 연말 폐장일(목) → 휴장")
        void yearEndClosure2026() {
            assertThat(svc.isMarketClosed(LocalDate.of(2026, 12, 31))).isTrue();
        }

        @Test @DisplayName("대체휴일 다음 평일(2026-08-18 화)은 정상 개장")
        void dayAfterSubstituteOpen() {
            assertThat(svc.isMarketClosed(LocalDate.of(2026, 8, 18))).isFalse();
        }

        @Test @DisplayName("minusTradingDays 가 8/17 대체휴일을 건너뛴다 — 3거래일 평가 컷오프 정합")
        void minusTradingDaysSkipsSubstitute() {
            // 2026-08-19 수 → 8/18 화(1), [8/17 월 휴장 + 주말 skip], 8/14 금(2), 8/13 목(3)
            assertThat(svc.minusTradingDays(LocalDate.of(2026, 8, 19), 3))
                    .isEqualTo(LocalDate.of(2026, 8, 13));
        }
    }

    @Nested
    @DisplayName("minusTradingDays: 거래일 역산 (시그널 3거래일 평가 컷오프)")
    class MinusTradingDays {
        @Test @DisplayName("월요일 기준 3거래일 전 = 수요일 (주말 건너뜀) — 달력일이면 금요일이 되던 버그")
        void mondayGoesBackToWednesday() {
            // 2026-07-13 월 → 금(1), 목(2), 수(3)
            assertThat(svc.minusTradingDays(LocalDate.of(2026, 7, 13), 3))
                    .isEqualTo(LocalDate.of(2026, 7, 8));
        }

        @Test @DisplayName("목요일 기준 3거래일 전 = 월요일 (주중, 달력일과 동일)")
        void thursdayGoesBackToMonday() {
            // 2026-07-16 목 → 수(1), 화(2), 월(3)
            assertThat(svc.minusTradingDays(LocalDate.of(2026, 7, 16), 3))
                    .isEqualTo(LocalDate.of(2026, 7, 13));
        }

        @Test @DisplayName("설 연휴(2026-02-16~18) 걸치면 연휴만큼 더 역행")
        void skipsLunarHolidays() {
            // 2026-02-19 목 → 2/13 금(1), 2/12 목(2), 2/11 수(3) — 2/16~18 설 연휴 + 주말 건너뜀
            assertThat(svc.minusTradingDays(LocalDate.of(2026, 2, 19), 3))
                    .isEqualTo(LocalDate.of(2026, 2, 11));
        }

        @Test @DisplayName("0거래일 = 그대로 반환")
        void zeroReturnsSame() {
            assertThat(svc.minusTradingDays(WEEKDAY, 0)).isEqualTo(WEEKDAY);
        }
    }

    @Nested
    @DisplayName("P2-9: NXT(08~20) vs KRX 정규장(09~15:40) 경계는 의도적으로 다름")
    class NxtVsKrxGap {
        // 표시/추천/캐시워밍 = NXT 08~20 / 봇·섹터·정규장 판정 = KRX 09~15:40 (불변식 2).
        // NXT 단독 구간(08~09, 15:40~20:00)에는 KRX 정규장이 닫혀 있어야 한다.

        @Test @DisplayName("08:30 NXT 프리마켓 → KRX 정규장 닫힘")
        void premarketNotKrxRegular() {
            assertThat(svc.isRegularSession(WEEKDAY, LocalTime.of(8, 30))).isFalse();
            // 같은 시각, NXT 세션 분류는 PREMARKET (이미 PriceScalingDiagnosticServiceTest 에서 고정)
            assertThat(PriceScalingDiagnosticService.sessionOf(WEEKDAY.atTime(8, 30)))
                    .isEqualTo("NXT_PREMARKET");
        }

        @Test @DisplayName("16:00 NXT 애프터마켓 → KRX 정규장 닫힘")
        void afterhoursNotKrxRegular() {
            assertThat(svc.isRegularSession(WEEKDAY, LocalTime.of(16, 0))).isFalse();
            assertThat(PriceScalingDiagnosticService.sessionOf(WEEKDAY.atTime(16, 0)))
                    .isEqualTo("NXT_AFTERHOURS");
        }

        @Test @DisplayName("10:00 중첩 구간 → KRX 정규장 + NXT KRX_REGULAR 라벨 일치")
        void overlapBothOpen() {
            assertThat(svc.isRegularSession(WEEKDAY, LocalTime.of(10, 0))).isTrue();
            assertThat(PriceScalingDiagnosticService.sessionOf(WEEKDAY.atTime(10, 0)))
                    .isEqualTo("KRX_REGULAR");
        }
    }

    @Nested @DisplayName("plusTradingDays — 시그널 D+3 종료일(2026-09-17)")
    class PlusTradingDays {
        @Test @DisplayName("금요일 +3 → 다음 주 수요일(주말 건너뜀)")
        void skipsWeekend() {
            assertThat(svc.plusTradingDays(LocalDate.of(2026, 9, 11), 3)).isEqualTo(LocalDate.of(2026, 9, 16));
        }

        @Test @DisplayName("한글날(10/9 금) 앞 목요일 +1 → 월요일 — 휴장일도 건너뛴다")
        void skipsHoliday() {
            assertThat(svc.plusTradingDays(LocalDate.of(2026, 10, 8), 1)).isEqualTo(LocalDate.of(2026, 10, 12));
        }

        @Test @DisplayName("minusTradingDays 와 왕복이 맞는다")
        void roundTripsWithMinus() {
            LocalDate d = LocalDate.of(2026, 9, 7);
            assertThat(svc.minusTradingDays(svc.plusTradingDays(d, 3), 3)).isEqualTo(d);
        }
    }

    @Test
    @DisplayName("두 날 사이의 '장이 닫힌 평일' — 주말은 세지 않는다(연말 연휴 2일, 성탄절 1일, 평소 주 0일)")
    void closedWeekdaysBetween() {
        assertThat(svc.closedWeekdaysBetween(LocalDate.of(2026, 12, 30), LocalDate.of(2027, 1, 4))).isEqualTo(2);
        assertThat(svc.closedWeekdaysBetween(LocalDate.of(2026, 12, 24), LocalDate.of(2026, 12, 28))).isEqualTo(1);
        assertThat(svc.closedWeekdaysBetween(LocalDate.of(2026, 12, 4), LocalDate.of(2026, 12, 9))).isZero();
        assertThat(svc.closedWeekdaysBetween(LocalDate.of(2026, 12, 31), LocalDate.of(2026, 12, 31))).isZero();
    }
}
