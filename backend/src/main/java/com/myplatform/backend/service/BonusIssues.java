package com.myplatform.backend.service;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 무상증자 권리락과 신주 상장 사이의 '곧 상장될 주식 수' (순수 함수, 2026-12-24).
 *
 * <p>권리락 날 주가는 바로 나뉘는데 신주는 3~4주 뒤에 상장된다. KIS 의 상장주식수(lstn_stcn)·시가총액은 상장일에야 바뀌므로 그 사이
 * EPS·BPS 를 상장주식수로만 나누면 PER·PBR 이 배정 비율만큼 낮다. 운영 실측(2026-10~12): 케이아이이 PER 4.1 → 1.9(10/20 권리락) →
 * 4.3(11/12 상장), 코나아이 3.1 → 4.9, 슈피겐코리아 3.8 → 1.3·PBR 0.38 → 0.13(12/14). 그동안 저평가 목록 맨 위에 올랐다.
 *
 * <p>필드는 KIS 공식 샘플의 COLUMN_MAPPING 그대로다(koreainvestment/open-trading-api,
 * {@code examples_llm/domestic_stock/ksdinfo_bonus_issue/chk_ksdinfo_bonus_issue.py} — 예탁원정보(무상증자일정)[국내주식-144]).
 * 날짜는 {@code 20240325}(상장일이 정해지지 않았으면 빈칸), 수량은 앞이 공백으로 채워진 숫자다.
 */
public final class BonusIssues {

    /** 신주 상장일이 비어 있는 일정을 '아직 상장 전'으로 보는 기간(일) — 권리락 뒤 상장까지 실측 17~29일. */
    static final int MAX_DAYS_WITHOUT_LISTING_DATE = 60;

    /** 상장주식수가 (발행 전 + 신주)의 이만큼을 넘으면 신주가 이미 들어 있는 것으로 본다. */
    private static final double ALREADY_LISTED_SHARE = 0.97;

    /** 신주 수 ÷ (발행 전 주식 수 × 배정율) — 자기주식엔 배정하지 않아 1 보다 작다. 이 밖이면 칸의 뜻이 다른 것이라 쓰지 않는다. */
    private static final double MIN_ALLOTTED = 0.3;
    private static final double MAX_ALLOTTED = 1.05;

    private BonusIssues() {
    }

    /**
     * @param rightDate    권리락일 — 이날부터 주가가 나뉘어 있다
     * @param listDate     신주 상장일 — 정해지지 않았으면 null
     * @param issuedShares 발행 전 주식 수(그 코드)
     * @param newShares    새로 발행할 주식 수 — 배정율이 아니라 이 값을 쓴다(자기주식 몫이 빠져 있다)
     */
    public record Event(String stockCode, LocalDate recordDate, LocalDate rightDate, LocalDate listDate,
                        long issuedShares, long newShares) {
    }

    /**
     * @param incomplete  종목코드·권리락일·주식 수가 없어 버린 줄(비상장 회사 등)
     * @param implausible 신주 수가 배정율과 맞지 않아 버린 줄 — 0 이 아니면 응답의 뜻이 바뀌었는지 볼 것
     */
    public record Parsed(List<Event> events, int incomplete, int implausible) {
    }

    /** 응답 {@code output1} → 일정. 같은 종목·기준일이 여러 줄이면(조회 구간이 겹치거나 주식 종류가 나뉜 줄) 신주가 가장 많은 한 줄만. */
    public static Parsed parse(Iterable<JsonNode> rows) {
        Map<String, Event> byKey = new LinkedHashMap<>();
        int incomplete = 0;
        int implausible = 0;
        for (JsonNode row : rows) {
            String code = row.path("sht_cd").asText("").trim();
            LocalDate recordDate = date(row.path("record_date").asText(""));
            LocalDate rightDate = date(row.path("right_dt").asText(""));
            long issued = count(row.path("tot_issue_stk_qty").asText(""));
            long added = count(row.path("issue_stk_qty").asText(""));
            if (!code.matches("[0-9A-Z]{6}") || rightDate == null || issued <= 0 || added <= 0) {
                incomplete++;
                continue;
            }
            BigDecimal rate = decimal(row.path("fix_rate").asText(""));
            if (rate != null && rate.signum() > 0) {
                double allotted = added / (issued * rate.doubleValue() / 100.0);
                if (allotted < MIN_ALLOTTED || allotted > MAX_ALLOTTED) {
                    implausible++;
                    continue;
                }
            }
            Event event = new Event(code, recordDate, rightDate, date(row.path("list_date").asText("")), issued, added);
            byKey.merge(code + "|" + recordDate, event, (a, b) -> b.newShares() > a.newShares() ? b : a);
        }
        return new Parsed(List.copyOf(byKey.values()), incomplete, implausible);
    }

    /**
     * 그날 권리락은 지났는데 아직 상장되지 않은 무상신주 수(주) — 없으면 0.
     *
     * <p>보통주(코드 끝 0)로 물으면 같은 회사 우선주의 신주도 더한다 — EPS·BPS 의 분모가 보통주 + 우선주이기 때문이다. 우선주 코드로 물으면
     * 그 코드의 신주만.
     *
     * @param listedShares 그날 그 코드의 상장주식수 — 신주가 이미 들어 있으면 더하지 않는다. 모르면 0(날짜로만 판단)
     */
    public static long pendingShares(Collection<Event> events, String stockCode, LocalDate asOf, long listedShares) {
        if (events == null || stockCode == null || stockCode.length() != 6 || asOf == null) return 0L;
        boolean common = stockCode.endsWith("0");
        long pending = 0L;
        for (Event e : events) {
            boolean own = e.stockCode().equals(stockCode);
            if (!own && !(common && e.stockCode().startsWith(stockCode.substring(0, 5)))) continue;
            if (!awaitingListing(e, asOf)) continue;
            if (own && listedShares > 0
                    && listedShares >= (e.issuedShares() + e.newShares()) * ALREADY_LISTED_SHARE) continue;
            pending += e.newShares();
        }
        return pending;
    }

    /** 권리락일 당일부터 상장일 전날까지. 상장일이 비어 있으면 권리락 뒤 {@link #MAX_DAYS_WITHOUT_LISTING_DATE}일까지. */
    static boolean awaitingListing(Event e, LocalDate asOf) {
        if (asOf.isBefore(e.rightDate())) return false;
        return e.listDate() != null
                ? asOf.isBefore(e.listDate())
                : !asOf.isAfter(e.rightDate().plusDays(MAX_DAYS_WITHOUT_LISTING_DATE));
    }

    /** {@code 20240325}·{@code 2024/03/25} — 빈칸·형식이 다르면 null. */
    private static LocalDate date(String raw) {
        String digits = raw == null ? "" : raw.replaceAll("[^0-9]", "");
        if (digits.length() != 8) return null;
        try {
            return LocalDate.parse(digits, DateTimeFormatter.BASIC_ISO_DATE);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static long count(String raw) {
        BigDecimal v = decimal(raw);
        return v == null || v.signum() <= 0 ? 0L : v.setScale(0, RoundingMode.DOWN).longValue();
    }

    private static BigDecimal decimal(String raw) {
        String s = raw == null ? "" : raw.replace(",", "").trim();
        if (s.isEmpty()) return null;
        try {
            return new BigDecimal(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 신주 상장을 기다리는 종목코드 — 우선주의 신주는 보통주 코드로도 담는다(보통주의 EPS·BPS 분모가 바뀐다). */
    static List<String> codesAwaitingListing(Collection<Event> events, LocalDate asOf) {
        List<String> codes = new ArrayList<>();
        for (Event e : events) {
            if (!awaitingListing(e, asOf)) continue;
            for (String code : List.of(e.stockCode(), e.stockCode().substring(0, 5) + "0")) {
                if (!codes.contains(code)) codes.add(code);
            }
        }
        return codes;
    }
}
