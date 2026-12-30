package com.myplatform.backend.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.MonthDay;
import java.util.Set;

/**
 * 한국 증시 캘린더 — 휴장일/장중 시간 통합 가드.
 *
 * 기존엔 SectorTradingService 가 자체 isMarketClosed() 보유, 다른 스케줄러들은
 * MON-FRI cron 만 의존해 평일 공휴일(어린이날 등) 에 빈 데이터로 KIS API 두드리던 문제.
 * 한 곳에 모아 모든 스케줄러가 동일 기준으로 가드하도록 함.
 */
@Service
@Slf4j
public class MarketCalendarService {

    public static final LocalTime MARKET_OPEN = LocalTime.of(9, 0);
    /**
     * 정규장 종료 = 15:40 (KRX 접속매매는 15:30 까지). 15:30~15:40 은 <b>종가 단일가매매</b> 구간으로,
     * 봇/섹터 판정이 이 버퍼까지 정규장으로 봐야 종가 체결을 정상 처리한다. 의도된 값(15:30 아님). (P2-7)
     */
    public static final LocalTime MARKET_CLOSE = LocalTime.of(15, 40);

    /**
     * 장이 평소와 다른 시각에 열리고 닫히는 날 — 크론은 그대로 두고 판정만 이 표를 따른다(2026-11-04). 마감은 {@link #MARKET_CLOSE} 와
     * 같은 정의(접속매매 종료 + 10분). 해마다 날짜가 바뀌니 휴장일 표와 같은 주기로 갱신한다 — 관례로 짐작하지 말고 KRX 공지로 확인해 넣는다.
     * <ul>
     *   <li>2026-11-19 수능일 — 10:00~16:30(KRX 공지 2026-11-05).</li>
     *   <li>2027-01-04 연초 개장일 — 여는 시각만 10:00, 닫는 시각은 평소대로(KRX 공지 2026-12-17). 그래서 {@link #closesLate} 가 아니고
     *       배포 보류 창 표({@code scripts/deploy-window.sh})에도 넣지 않는다.</li>
     * </ul>
     */
    private static final java.util.Map<LocalDate, SessionHours> SHIFTED_SESSIONS = java.util.Map.of(
            LocalDate.of(2026, 11, 19), new SessionHours(LocalTime.of(10, 0), LocalTime.of(16, 40), LocalTime.of(10, 0)),
            LocalDate.of(2027, 1, 4), new SessionHours(LocalTime.of(10, 0), MARKET_CLOSE, LocalTime.of(10, 0)));

    /** {@code tradingStart} = 그날 거래가 처음 열리는 시각(KRX·NXT 중 이른 쪽). 두 날 모두 NXT 프리마켓이 없어 10:00. */
    private record SessionHours(LocalTime open, LocalTime close, LocalTime tradingStart) {
    }

    /** 한국 고정(양력) 공휴일 + KRX 고정 휴장일 */
    private static final Set<MonthDay> KOREA_FIXED_HOLIDAYS = Set.of(
            MonthDay.of(1, 1),   // 신정
            MonthDay.of(3, 1),   // 삼일절
            MonthDay.of(5, 1),   // 근로자의날 — 법정공휴일은 아니지만 KRX 휴장(2026-08-21 보강)
            MonthDay.of(5, 5),   // 어린이날
            MonthDay.of(6, 6),   // 현충일
            MonthDay.of(8, 15),  // 광복절
            MonthDay.of(10, 3),  // 개천절
            MonthDay.of(10, 9),  // 한글날
            MonthDay.of(12, 25), // 크리스마스
            // 연말 폐장일 — KRX 는 연말 마지막 영업일 휴장. 12/31 이 주말인 해는 직전 평일이 폐장일이라
            // 이 고정 규칙이 못 잡는다(2025~2027 은 12/31 이 전부 평일이라 안전). 해당 해엔 아래
            // KOREA_SUBSTITUTE_HOLIDAYS 에 폐장일을 명시할 것.
            MonthDay.of(12, 31)
    );

    /**
     * 대체공휴일 테이블 (2026-08-21 보강). 규칙은 결정적이라 미리 산출해 박아 둔다:
     * <ul>
     *   <li>삼일절·어린이날·광복절·개천절·한글날·부처님오신날·성탄절·노동절·제헌절 — <b>토요일·일요일</b> 또는 다른 공휴일과
     *       겹치면 다음 첫 평일이 휴장.</li>
     *   <li><b>설·추석 연휴 — 일요일 또는 다른 공휴일과 겹칠 때만.</b> 토요일 겹침은 대체하지 않는다.
     *       ⚠ 2026-09-28 을 "추석 토요일 겹침"으로 넣었다가 <b>정상 거래일을 휴장으로</b> 처리한 실사고가 있다
     *       (재무·수급 수집·종합추천·알림이 전부 스킵, 시그널 D+N 이 하루씩 밀림) — 휴장일을 빠뜨리는 것보다
     *       거래일을 휴장으로 넣는 쪽이 더 넓게 망가진다.</li>
     * </ul>
     *
     * <p><b>⚠ 매년 갱신 필요</b>(음력 테이블과 동일 주기로 함께 볼 것). <b>임시공휴일</b>(선거일 등
     * 정부 수시 지정)은 예측 불가라 이 테이블로 못 막는다 — 발표 시 수동 추가.
     *
     * <p>미수록의 대가는 "다음 거래일 오전 수급·기술 동시 미채점"(노후 가드의 minAcceptable 이
     * 유령 거래일을 물고 있어 정상 데이터를 노후로 오판) + 휴장일 배치가 KIS 를 헛두드리며
     * 유령 일자 행 적재 가능 — 2026-08-17 이 실제로 이렇게 지나갔다.
     */
    private static final Set<LocalDate> KOREA_SUBSTITUTE_HOLIDAYS = Set.of(
            // 2025: 삼일절(3/1 토)→3/3, 어린이날·석탄일 겹침(5/5)→5/6, 추석 연휴 일요일 겹침→10/8
            LocalDate.of(2025, 3, 3), LocalDate.of(2025, 5, 6), LocalDate.of(2025, 10, 8),
            // 2026: 삼일절(3/1 일)→3/2, 석탄일(5/24 일)→5/25, 광복절(8/15 토)→8/17, 개천절(10/3 토)→10/5
            //       (추석 연휴 9/24~26 은 토요일과만 겹쳐 대체 없음 — 9/28 은 정상 거래일)
            LocalDate.of(2026, 3, 2), LocalDate.of(2026, 5, 25), LocalDate.of(2026, 8, 17),
            LocalDate.of(2026, 10, 5),
            // 2026 선거일: 지방선거(6/3 수) — 임기만료 선거일은 법정공휴일이지만 날짜가 매번 달라 여기 둔다.
            //       다음 예정은 2028-04-12(총선) — 연례 갱신 때 KRX 공지로 확인 후 추가(추측으로 넣지 말 것).
            LocalDate.of(2026, 6, 3),
            // 2027: 설 연휴 일요일 겹침(2/7)→2/9, 노동절(5/1 토)→5/3, 제헌절(7/17 토)→7/19, 광복절(8/15 일)→8/16,
            //       개천절(10/3 일)→10/4, 한글날(10/9 토)→10/11, 성탄절(12/25 토)→12/27
            //       (2026-12-24 에 정부 「2027년 월력요항」과 하나씩 대조 — 노동절·제헌절 대체가 빠져 있었다)
            LocalDate.of(2027, 2, 9), LocalDate.of(2027, 5, 3), LocalDate.of(2027, 7, 19), LocalDate.of(2027, 8, 16),
            LocalDate.of(2027, 10, 4), LocalDate.of(2027, 10, 11), LocalDate.of(2027, 12, 27)
    );

    /**
     * 음력 유래 공휴일(설날·추석·부처님오신날)의 <b>양력 환산일</b> 테이블. (P2-8)
     *
     * <p>Java 표준엔 한국 음력 달력이 없어 매년 발표되는 공식 휴장일을 양력으로 박아 둔다.
     * <b>⚠ 매년 갱신 필요</b> — 미수록 연도는 이 휴일들이 "정상 거래일"로 처리됨(false negative, 안전한 열화).
     * 대체공휴일은 {@link #KOREA_SUBSTITUTE_HOLIDAYS}, 근로자의날(5/1)·연말폐장(12/31)은 고정 테이블에
     * 있다(2026-08-21 보강). <b>임시공휴일</b>(정부 수시 지정)만 여전히 수동 추가 대상.
     */
    private static final Set<LocalDate> KOREA_LUNAR_DERIVED_HOLIDAYS = Set.of(
            // 설날 연휴
            LocalDate.of(2025, 1, 28), LocalDate.of(2025, 1, 29), LocalDate.of(2025, 1, 30),
            LocalDate.of(2026, 2, 16), LocalDate.of(2026, 2, 17), LocalDate.of(2026, 2, 18),
            LocalDate.of(2027, 2, 6),  LocalDate.of(2027, 2, 7),  LocalDate.of(2027, 2, 8),
            // 추석 연휴
            LocalDate.of(2025, 10, 5), LocalDate.of(2025, 10, 6), LocalDate.of(2025, 10, 7),
            LocalDate.of(2026, 9, 24), LocalDate.of(2026, 9, 25), LocalDate.of(2026, 9, 26),
            LocalDate.of(2027, 9, 14), LocalDate.of(2027, 9, 15), LocalDate.of(2027, 9, 16),
            // 부처님오신날 (음력 4/8)
            LocalDate.of(2025, 5, 5),  LocalDate.of(2026, 5, 24), LocalDate.of(2027, 5, 13)
    );

    /**
     * 제헌절(7/17) — 2008년 공휴일에서 빠졌다가 <b>2026년부터 다시 공휴일</b>(18년 만). KRX 도 2026-07-17 휴장했다.
     * 고정 테이블({@link #KOREA_FIXED_HOLIDAYS})에 넣지 않고 연도 조건을 둔 이유: 그러면 2025년 이전 7/17 까지
     * 휴장으로 잡힌다. 누락돼 있던 동안(2026-07-17) 그날 잡이 전부 돌아 휴장일 날짜 행을 쌓았다(2026-09-28 발견).
     * 토요일·일요일과 겹치면 대체공휴일이 붙는다 — 2027-07-17(토)의 대체 7/19(월)는 정부 월력요항으로 확인해
     * {@link #KOREA_SUBSTITUTE_HOLIDAYS} 에 넣었다(2026-12-24).
     */
    private static final MonthDay CONSTITUTION_DAY = MonthDay.of(7, 17);
    private static final int CONSTITUTION_DAY_HOLIDAY_FROM = 2026;

    /** 휴장일 = 주말 또는 (고정 양력 + 제헌절(2026~) + 음력 유래 + 대체·선거일) 공휴일 */
    public boolean isMarketClosed() {
        return isMarketClosed(LocalDate.now());
    }

    public boolean isMarketClosed(LocalDate date) {
        DayOfWeek dow = date.getDayOfWeek();
        if (dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY) return true;
        return KOREA_FIXED_HOLIDAYS.contains(MonthDay.from(date))
                || (date.getYear() >= CONSTITUTION_DAY_HOLIDAY_FROM && CONSTITUTION_DAY.equals(MonthDay.from(date)))
                || KOREA_LUNAR_DERIVED_HOLIDAYS.contains(date)
                || KOREA_SUBSTITUTE_HOLIDAYS.contains(date);
    }

    /**
     * 정규장 시간(09:00~{@link #MARKET_CLOSE 15:40}) — 프리/애프터마켓 제외.
     *
     * <p><b>종료가 15:40 인 이유</b>: KRX 접속(연속)매매는 15:30 까지지만 15:30~15:40 은
     * <b>종가 단일가매매</b> 구간이다. 봇·섹터 판정이 이 10분 버퍼까지 정규장으로 봐야
     * 종가 체결을 정상 처리한다 → 의도적으로 15:30 이 아닌 15:40. 상수 정의는 {@link #MARKET_CLOSE}. (P2-7)
     */
    public boolean isRegularSession() {
        return isRegularSession(LocalDate.now(), LocalTime.now());
    }

    /** 테스트 가능 오버로드 — 경계(15:30·15:31·15:40·15:41) 검증용. (P2-7) */
    public boolean isRegularSession(LocalDate date, LocalTime time) {
        if (isMarketClosed(date)) return false;
        return !time.isBefore(marketOpenOf(date)) && !time.isAfter(marketCloseOf(date));
    }

    /** 그날 정규장 시작 — 평소 {@link #MARKET_OPEN}, 수능일처럼 밀리는 날은 표의 값. */
    public LocalTime marketOpenOf(LocalDate date) {
        SessionHours shifted = SHIFTED_SESSIONS.get(date);
        return shifted != null ? shifted.open() : MARKET_OPEN;
    }

    /** 그날 정규장 종료(종가 버퍼 포함) — 평소 {@link #MARKET_CLOSE}, 수능일처럼 밀리는 날은 표의 값. */
    public LocalTime marketCloseOf(LocalDate date) {
        SessionHours shifted = SHIFTED_SESSIONS.get(date);
        return shifted != null ? shifted.close() : MARKET_CLOSE;
    }

    /**
     * 그날 거래가 처음 열리는 시각(KRX·NXT 중 이른 쪽) — 화면 시간대 국면(허브 '장 진행 중')의 시작. 평소 {@link #NXT_OPEN}(NXT 프리마켓 08:00).
     * 표시 전용이다 — 캐시 워머 창({@link #isNxtSession})은 그대로 둔다.
     */
    public LocalTime tradingStartOf(LocalDate date) {
        SessionHours shifted = SHIFTED_SESSIONS.get(date);
        return shifted != null ? shifted.tradingStart() : NXT_OPEN;
    }

    /** 평소보다 늦게 닫히는 날인가 — 고정 시각 크론(15:50·16:00·16:30)이 장중에 돌게 되는 날이다. */
    public boolean closesLate(LocalDate date) {
        return marketCloseOf(date).isAfter(MARKET_CLOSE);
    }

    /** NXT 기준 표시·추천·캐시워밍 시간의 시작·끝(§2, 양 끝 포함). */
    public static final LocalTime NXT_OPEN = LocalTime.of(8, 0);
    public static final LocalTime NXT_CLOSE = LocalTime.of(20, 0);

    /**
     * 장이 열린 날의 NXT 시간(08:00~20:00)인가 — 캐시 워머가 도는 창(2026-10-07).
     *
     * <p>워머들이 시각만 봐서 토·일·평일 공휴일에도 08~20시 내내 KIS 를 불렀다(스마트머니 30초마다 2회 = 하루 약 2,880회,
     * 🎯종합 순위는 시각조차 안 봐서 밤에도). 장이 닫힌 날 받은 값은 직전 거래일 그대로다. 정규장 판정({@link #isRegularSession})과
     * 섞지 말 것 — 봇·섹터는 KRX 09:00~15:40, 표시·워밍은 NXT 08:00~20:00 으로 의도적으로 나뉘어 있다(§2).
     */
    public boolean isNxtSession(LocalDate date, LocalTime time) {
        if (isMarketClosed(date)) return false;
        return !time.isBefore(NXT_OPEN) && !time.isAfter(NXT_CLOSE);
    }

    /**
     * {@code from} 기준 {@code tradingDays} 거래일 이전 날짜 — 주말·공휴일을 건너뛰며 역행.
     *
     * <p>"3거래일 후 평가" 컷오프용(SignalOutcome/ManualTradeJournal). 달력일 minusDays(3) 는
     * 금요일 시그널이 월요일(1거래일 경과)에 평가되는 왜곡이 있었다.
     */
    public LocalDate minusTradingDays(LocalDate from, int tradingDays) {
        LocalDate d = from;
        int remaining = tradingDays;
        while (remaining > 0) {
            d = d.minusDays(1);
            if (!isMarketClosed(d)) remaining--;
        }
        return d;
    }

    /**
     * 그 해 연말 배당락일(2026-12-28) — 결산배당 기준일을 12월 말로 둔 회사의 주식을 이날부터 사면 그 배당을 받지 못한다. 결제가 이틀 뒤라
     * (T+2) 마지막 거래일의 직전 거래일이다: 2024 12/27 · 2025 12/29 · 2026 12/29(거래소 공지와 일치). 결제 주기가 바뀌면 같이 바꿀 것.
     *
     * <p>거래소는 현금배당만큼 기준가격을 내리지 않는다 — 이날의 지수·종목 등락률엔 배당만큼 내린 몫이 섞인다. 표시에만 쓴다.
     */
    public LocalDate yearEndExDividendDay(int year) {
        return minusTradingDays(LocalDate.of(year + 1, 1, 1), 2);
    }

    /**
     * 그 기준일의 주주가 되려면 늦어도 이날 사야 한다(2026-12-29) — 결제가 이틀 뒤라(T+2) 기준일(휴장이면 그 앞 거래일)의 이틀 전 거래일이다.
     * 12/31 기준이면 12/28 = {@link #yearEndExDividendDay} 의 전날. 결제 주기가 바뀌면 같이 바꿀 것. 표시에만 쓴다.
     */
    public LocalDate lastDayToBuyFor(LocalDate recordDate) {
        return minusTradingDays(recordDate.plusDays(1), 3);
    }

    /** {@code date} 가 연말 배당락일인가. */
    public boolean isYearEndExDividendDay(LocalDate date) {
        return date != null && date.equals(yearEndExDividendDay(date.getYear()));
    }

    /**
     * 두 날 사이에 낀 '평일인데 장이 닫힌 날' 수 — {@code fromExclusive} 다음 날부터 {@code toInclusive} 까지(2026-12-24).
     *
     * <p>달력일로 재는 '오래됨' 임계들은 주말까지만 셈에 넣고 정해졌다. 연말·설·추석처럼 휴장일이 붙은 연휴엔 거래일에만 도는 잡이
     * 멈춘 것처럼 보이므로, 그만큼 더 기다리게 할 때 쓴다.
     */
    public int closedWeekdaysBetween(LocalDate fromExclusive, LocalDate toInclusive) {
        int closed = 0;
        for (LocalDate d = fromExclusive.plusDays(1); !d.isAfter(toInclusive); d = d.plusDays(1)) {
            if (d.getDayOfWeek().getValue() <= 5 && isMarketClosed(d)) closed++;
        }
        return closed;
    }

    /**
     * {@code now} 기준 <b>마지막으로 정규장이 끝난 거래일</b> — 공용 단일 출처(2026-09-17 감사 F2/F4/F5).
     *
     * <p>오늘이 거래일이고 아직 {@link #MARKET_CLOSE}(15:40) 전이면 <b>직전 거래일</b>, 휴장일이면 직전
     * 거래일, 거래일이고 마감 뒤면 오늘이다. "지금 판단에 쓸 수 있는 데이터의 최신 기준일"을 묻는 곳이
     * 여럿이라(시그널 D+3 확정, 결론 스냅샷 신선도, 체크리스트 노후) 여기 한 벌만 둔다.
     *
     * <p>⚠ KRX 종가 기준이다 — NXT 표시 시간(20:00)과 합치지 말 것(§2 시간대 경계 분리).
     */
    public LocalDate lastClosedTradingDay(java.time.LocalDateTime now) {
        LocalDate d = now.toLocalDate();
        if (!isMarketClosed(d) && now.toLocalTime().isBefore(marketCloseOf(d))) {
            return minusTradingDays(d, 1);
        }
        if (isMarketClosed(d)) {
            return minusTradingDays(d, 1);
        }
        return d;
    }

    /**
     * {@code asOf} 가 {@code now} 기준 허용 거래일 수 안에 있는가 — 노후 판정 단일 출처.
     * {@code asOf} 가 null 이면 false(모르는 것을 신선하다고 하지 않는다 §4c).
     *
     * @param maxLagTradingDays 마지막 마감 거래일로부터 허용하는 거래일 지연(0 = 당일치여야 함)
     */
    public boolean isFreshWithin(LocalDate asOf, java.time.LocalDateTime now, int maxLagTradingDays) {
        if (asOf == null) return false;
        LocalDate oldestAllowed = minusTradingDaysInclusive(lastClosedTradingDay(now), maxLagTradingDays);
        return !asOf.isBefore(oldestAllowed);
    }

    /** {@code from} 자신을 0 으로 세어 {@code tradingDays} 만큼 거래일 역행. 0 이면 {@code from}. */
    public LocalDate minusTradingDaysInclusive(LocalDate from, int tradingDays) {
        return tradingDays <= 0 ? from : minusTradingDays(from, tradingDays);
    }

    /**
     * {@code from} 에서 거래일로 {@code tradingDays} 만큼 뒤 — 휴장일·주말을 건너뛴다.
     *
     * <p>시그널 D+3 종료일 계산용(2026-09-17). "봉이 있는 다음 3개"가 아니라 <b>달력이 먼저 날짜를
     * 정하고</b> 그 날짜의 봉을 찾는다 — 거래 없는 날을 건너뛰어 다음 봉을 쓰면 평가 기간이 늘어난다.
     */
    public LocalDate plusTradingDays(LocalDate from, int tradingDays) {
        LocalDate d = from;
        int remaining = tradingDays;
        while (remaining > 0) {
            d = d.plusDays(1);
            if (!isMarketClosed(d)) remaining--;
        }
        return d;
    }

    /**
     * 아침 브리핑이 날짜 아래에 적는 장 안내(2026-12-30) — 여닫는 시각이 평소와 다른 날, 다음 평일이 휴장인 날. 보통 날은 빈 글.
     * 표시에만 쓴다.
     */
    public String sessionNotice(LocalDate today) {
        StringBuilder notice = new StringBuilder();
        if (closesLate(today)) {
            notice.append(String.format("⏰ 오늘은 장이 %s에 열고 %s에 닫습니다 (평소 09:00~15:30)\n\n",
                    marketOpenOf(today), marketCloseOf(today).minusMinutes(10)));   // 표의 닫는 시각은 종가 버퍼 10분을 품는다
        } else if (!marketOpenOf(today).equals(MARKET_OPEN)) {
            notice.append(String.format("⏰ 오늘은 장이 %s에 엽니다 (평소 09:00)\n\n", marketOpenOf(today)));
        }
        LocalDate next = plusTradingDays(today, 1);
        String closed = today.plusDays(1).datesUntil(next).filter(d -> d.getDayOfWeek().getValue() <= 5)
                .map(MarketCalendarService::dayLabel).collect(java.util.stream.Collectors.joining("·"));
        if (!closed.isEmpty()) {
            notice.append(String.format("📅 휴장 %s — 다음 거래일 %s%s\n\n", closed, dayLabel(next),
                    marketOpenOf(next).equals(MARKET_OPEN) ? "" : ", " + marketOpenOf(next) + " 개장"));
        }
        return notice.toString();
    }

    private static String dayLabel(LocalDate d) {
        return String.format("%d/%d(%s)", d.getMonthValue(), d.getDayOfMonth(), "월화수목금토일".charAt(d.getDayOfWeek().getValue() - 1));
    }

    /** 오늘이 평일이고, 컨테이너 시작 시점이 cron 시각 이후라 catch-up 이 의미있는지.
     *  - 평일 + 개장 1시간 전~정오 사이 시작이면 morning 작업 catch-up 가치 있음.
     *  - 너무 늦게(오후·저녁) 시작했으면 morning 작업 catch-up 은 노이즈. */
    public boolean shouldCatchUpMorningTask() {
        if (isMarketClosed()) return false;
        LocalTime t = LocalTime.now();
        return t.isAfter(LocalTime.of(8, 0)) && t.isBefore(LocalTime.of(12, 0));
    }
}
