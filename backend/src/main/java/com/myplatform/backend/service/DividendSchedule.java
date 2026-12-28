package com.myplatform.backend.service;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 배당 일정 — '언제까지 사야 그 배당을 받나'(순수 함수, 2026-12-29). 표시 전용이다: 점수·순서·추천·봇에 넣지 않는다.
 *
 * <p>카드엔 지난 1년 배당수익률만 있었다. 배당액을 먼저 정하고 기준일을 봄(2~4월)으로 옮긴 회사가 많아져 '얼마를, 언제까지 사면' 받는지를
 * 미리 알 수 있는데 화면이 말하지 않았다.
 *
 * <p>필드는 KIS 공식 샘플의 COLUMN_MAPPING 그대로다(koreainvestment/open-trading-api,
 * {@code examples_llm/domestic_stock/ksdinfo_dividend/chk_ksdinfo_dividend.py} — 예탁원정보(배당일정)[국내주식-145]).
 */
public final class DividendSchedule {

    /** 한 번에 묻는 기간 — 지난 300일(응답을 제대로 읽는지 지난 배당으로 확인한다)과 앞으로 64일, 합쳐 1년. */
    static final int LOOKBACK_DAYS = 300;
    static final int LOOKAHEAD_DAYS = 64;

    private DividendSchedule() {
    }

    /**
     * 배당 한 건.
     *
     * @param recordDate   기준일 — 이날 주주여야 받는다
     * @param cashPerShare 1주당 현금배당(원), 늘 양수. 금액이 비었거나 0 인 줄은 담지 않는다 — '아직 안 정해졌다'와 '배당이 없다'를 가를 수 없다(§4c)
     * @param payDate      지급일 — 모르면 null
     */
    public record Event(LocalDate recordDate, BigDecimal cashPerShare, LocalDate payDate) {
    }

    /** 화면이 받는 것 — {@code buyBy} 까지 사야 {@code recordDate} 의 주주가 된다. */
    public record Upcoming(LocalDate recordDate, LocalDate buyBy, BigDecimal cashPerShare, LocalDate payDate) {
    }

    /** 응답 {@code output1} → 그 종목의 현금배당, 기준일 순. 같은 기준일이 여러 줄이면 큰 금액 하나만. */
    public static List<Event> parse(String stockCode, Iterable<JsonNode> rows) {
        Map<LocalDate, Event> byDate = new TreeMap<>();
        for (JsonNode row : rows) {
            if (!row.path("sht_cd").asText("").trim().equals(stockCode)) continue;
            LocalDate recordDate = date(row.path("record_date").asText(""));
            BigDecimal cash = decimal(row.path("per_sto_divi_amt").asText(""));
            if (recordDate == null || cash == null || cash.signum() <= 0) continue;
            byDate.merge(recordDate, new Event(recordDate, cash, date(row.path("divi_pay_dt").asText(""))),
                    (a, b) -> b.cashPerShare().compareTo(a.cashPerShare()) > 0 ? b : a);
        }
        return List.copyOf(byDate.values());
    }

    /** 오늘 사도 받을 수 있는 가장 가까운 배당 — 없으면 null. */
    public static Upcoming next(Collection<Event> events, LocalDate today, MarketCalendarService calendar) {
        if (events == null) return null;
        return events.stream()
                .filter(e -> !e.recordDate().isBefore(today))
                .sorted(Comparator.comparing(Event::recordDate))
                .map(e -> new Upcoming(e.recordDate(), calendar.lastDayToBuyFor(e.recordDate()), e.cashPerShare(), e.payDate()))
                .filter(u -> !u.buyBy().isBefore(today))
                .findFirst().orElse(null);
    }

    /** {@code 20270226}·{@code 2027/02/26} — 빈칸·형식이 다르면 null. */
    private static LocalDate date(String raw) {
        String digits = raw.replaceAll("[^0-9]", "");
        if (digits.length() != 8) return null;
        try {
            return LocalDate.parse(digits, DateTimeFormatter.BASIC_ISO_DATE);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static BigDecimal decimal(String raw) {
        String s = raw.replace(",", "").trim();
        if (s.isEmpty()) return null;
        try {
            return new BigDecimal(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
