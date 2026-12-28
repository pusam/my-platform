package com.myplatform.backend.listperformance;

import com.myplatform.backend.service.MarketCalendarService;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * '이 목록대로 샀다면' — 발굴 목록의 지난 성적(2026-12-28). 순수 계산.
 *
 * <p><b>정의</b>: 어느 날 장이 끝난 뒤의 목록을 보고 <b>다음 거래일 종가</b>에 목록 종목을 똑같이 나눠 사서, N거래일 뒤 종가에 판 것으로 친다.
 * 목록이 나온 날의 종가로 재면 그날 밤 목록을 본 사람이 살 수 없던 등락이 섞인다 — 저평가 목록으로 재 보니 그것만으로 한 달 성적이
 * +0.95% 에서 +0.28% 로 줄었다(10/13~11/25 시작). 견줄 것은 같은 날 같은 크기 종목 전체의 평균과 코스피다.
 *
 * <p><b>무엇이 아닌가</b>: 믿고 사도 된다는 판정이 아니다. 시작일이 하루씩 밀린 기간이라 서로 겹치고({@link Horizon#separateTests}), 거래 비용을
 * 빼지 않았고, 한 시기의 장세만 담겼다. 그래서 사실만 낸다 — 임계·점수·색 판정을 만들지 않는다. 추천·봇·시그널은 읽지 않는다.
 */
public final class ListPerformance {

    /** 보유 기간(거래일) — 약 한 달·두 달·석 달. */
    public static final List<Integer> HOLDING_DAYS = List.of(20, 40, 60);

    /** 하루 가격제한폭(±30%)으로 설명되지 않는 비율 — 액면변경·권리락. 재무 행의 주가는 수정주가가 아니라 그 구간은 잴 수 없다. */
    static final double MAX_DAILY_RATIO = 1.32;
    static final double MIN_DAILY_RATIO = 0.68;
    /** 이만큼의 거래일 동안 값이 한 번도 움직이지 않았으면 거래정지로 본다. */
    static final int HALT_WINDOW_DAYS = 10;
    static final int HALT_MIN_OBSERVATIONS = 6;

    private ListPerformance() {}

    /** 어느 날 장이 끝난 뒤의 목록 — {@code picks} 는 목록 종목, {@code peers} 는 견줄 같은 크기 종목 전체. */
    public record DayList(LocalDate day, List<String> picks, Collection<String> peers) {}

    /**
     * 보유 기간 하나의 성적. 시작일이 하나도 없으면 값은 null 이고 {@code firstResultDay} 가 첫 결과가 나올 날이다.
     *
     * @param startDays     시작일 수
     * @param aheadDays     그중 목록이 같은 크기 전체보다 나았던 시작일 수
     * @param separateTests 기간이 서로 겹치지 않게 고를 수 있는 시작일 수 — 시작일이 많아도 이만큼만 따로 시험한 것이다
     * @param firstDay      첫 시작일(목록이 나온 날)
     */
    public record Horizon(int holdingDays, int startDays, int aheadDays, int separateTests, BigDecimal listPct, BigDecimal peerPct,
                          BigDecimal kospiPct, LocalDate firstDay, LocalDate lastDay, LocalDate firstResultDay) {}

    /** @param lists 날짜 오름차순 */
    public static Horizon measure(List<DayList> lists, DailyCloses closes, MarketCalendarService calendar, int holdingDays) {
        double listSum = 0, peerSum = 0, kospiSum = 0;
        int days = 0, ahead = 0, separate = 0;
        LocalDate first = null, last = null, busyUntil = null;
        for (DayList list : lists) {
            LocalDate buy = calendar.plusTradingDays(list.day(), 1);
            LocalDate sell = calendar.plusTradingDays(buy, holdingDays);
            if (!closes.has(buy) || !closes.has(sell)) continue;       // 옆 날의 값으로 대신하지 않는다
            Average picks = average(list.picks(), closes, calendar, buy, sell);
            Average peers = average(list.peers(), closes, calendar, buy, sell);
            if (picks.count() * 2 <= list.picks().size() || peers.count() == 0) continue;
            days++;
            listSum += picks.pct();
            peerSum += peers.pct();
            kospiSum += (closes.kospi().get(sell) / closes.kospi().get(buy) - 1) * 100;
            if (picks.pct() > peers.pct()) ahead++;
            if (busyUntil == null || !buy.isBefore(busyUntil)) {
                separate++;
                busyUntil = sell;
            }
            if (first == null) first = list.day();
            last = list.day();
        }
        LocalDate firstResult = lists.isEmpty() ? null : calendar.plusTradingDays(lists.get(0).day(), 1 + holdingDays);
        if (days == 0) return new Horizon(holdingDays, 0, 0, 0, null, null, null, null, null, firstResult);
        return new Horizon(holdingDays, days, ahead, separate, pct(listSum / days), pct(peerSum / days), pct(kospiSum / days),
                first, last, firstResult);
    }

    /** 로그 한 줄. */
    public static String summary(List<Horizon> horizons) {
        List<String> parts = new ArrayList<>();
        for (Horizon h : horizons) {
            parts.add(h.startDays() == 0 ? h.holdingDays() + "일 아직 없음(" + h.firstResultDay() + "부터)"
                    : h.holdingDays() + "일 목록 " + h.listPct() + "% · 전체 " + h.peerPct() + "% · 코스피 " + h.kospiPct() + "% (시작일 "
                    + h.startDays() + ", 앞선 날 " + h.aheadDays() + ")");
        }
        return String.join(" / ", parts);
    }

    /** 최근 {@value #HALT_WINDOW_DAYS}거래일 내내 값이 그대로인가 — 지난 날의 거래정지 기록은 남아 있지 않아 값으로 짐작한다. 모르면 false. */
    public static boolean looksHalted(DailyCloses closes, MarketCalendarService calendar, String code, LocalDate day) {
        LocalDate from = calendar.minusTradingDays(day, HALT_WINDOW_DAYS - 1);
        Double seen = null;
        int n = 0;
        for (Map<String, Double> prices : closes.stocks().subMap(from, true, day, true).values()) {
            Double p = prices.get(code);
            if (p == null) continue;
            if (seen != null && !seen.equals(p)) return false;
            seen = p;
            n++;
        }
        return n >= HALT_MIN_OBSERVATIONS;
    }

    private record Average(double pct, int count) {}

    private static Average average(Collection<String> codes, DailyCloses closes, MarketCalendarService calendar, LocalDate buy, LocalDate sell) {
        double sum = 0;
        int n = 0;
        List<LocalDate> known = new ArrayList<>(closes.stocks().subMap(buy, true, sell, true).keySet());
        int[] gaps = new int[known.size()];
        for (int i = 1; i < known.size(); i++) gaps[i] = tradingDaysBetween(calendar, known.get(i - 1), known.get(i));
        for (String code : codes) {
            Double a = closes.of(code, buy), b = closes.of(code, sell);
            if (a == null || b == null || hasUnexplainedJump(code, closes, known, gaps)) continue;
            sum += (b / a - 1) * 100;
            n++;
        }
        return new Average(n == 0 ? 0 : sum / n, n);
    }

    private static boolean hasUnexplainedJump(String code, DailyCloses closes, List<LocalDate> known, int[] gaps) {
        Double prev = null;
        int gap = 0;
        for (int i = 0; i < known.size(); i++) {
            gap += gaps[i];
            Double p = closes.of(code, known.get(i));
            if (p == null) continue;
            if (prev != null) {
                double ratio = p / prev;
                if (ratio > Math.pow(MAX_DAILY_RATIO, gap) || ratio < Math.pow(MIN_DAILY_RATIO, gap)) return true;
            }
            prev = p;
            gap = 0;
        }
        return false;
    }

    private static int tradingDaysBetween(MarketCalendarService calendar, LocalDate from, LocalDate to) {
        int n = 0;
        for (LocalDate d = from; d.isBefore(to); d = calendar.plusTradingDays(d, 1)) n++;
        return n;
    }

    private static BigDecimal pct(double v) {
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP);
    }
}
