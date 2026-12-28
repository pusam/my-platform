package com.myplatform.backend.dartfinancial;

import com.fasterxml.jackson.databind.JsonNode;
import com.myplatform.backend.dartfinancial.ControllingEarnings.ReportCode;
import com.myplatform.backend.dartfinancial.ControllingEarnings.ReportKey;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * DART 공시 목록({@code list.json}, 정기공시)에서 읽은 정기보고서 접수(2026-12-28, §4c.71) — 순수 함수.
 *
 * <p>보고서 이름은 '사업보고서 (2026.12)'·'[기재정정]분기보고서 (2026.09)' 모양이고 괄호 안은 그 보고서의 <b>기간이 끝난 달</b>이다.
 */
final class PeriodicFilings {

    private static final Pattern NAME = Pattern.compile("(사업|반기|분기)보고서\\s*\\((\\d{4})\\.(0[1-9]|1[0-2])\\)");

    private PeriodicFilings() {}

    /** 접수 한 건 — {@code kind} 는 사업·반기·분기. */
    record Filing(String stockCode, String kind, YearMonth periodEnd, LocalDate receivedOn) {

        /** 그 회사 회계연도의 보고서 키 — 기간이 끝난 달이 그 결산월과 맞지 않으면(결산월을 바꾼 회사) null. */
        ReportKey key(int fiscalMonth) {
            int months = Math.floorMod(periodEnd.getMonthValue() - fiscalMonth, 12);
            ReportCode code = switch (kind) {
                case "사업" -> months == 0 ? ReportCode.FY : null;
                case "반기" -> months == 6 ? ReportCode.H1 : null;
                default -> months == 3 ? ReportCode.Q1 : months == 9 ? ReportCode.Q3 : null;
            };
            return code == null ? null : ReportKey.ofDart(periodEnd.getYear(), code, fiscalMonth);
        }
    }

    /** 목록 한 쪽 → 접수. 정기보고서가 아닌 것·비상장·첨부만 고친 정정([첨부정정]·[첨부추가] — 숫자는 그대로다)은 뺀다. */
    static List<Filing> parse(JsonNode list) {
        List<Filing> out = new ArrayList<>();
        if (list == null || !list.isArray()) return out;
        for (JsonNode item : list) {
            String stockCode = item.path("stock_code").asText("").trim();
            String name = item.path("report_nm").asText("").trim();
            String received = item.path("rcept_dt").asText("").trim();
            Matcher m = NAME.matcher(name);
            if (stockCode.length() != 6 || name.startsWith("[첨부") || !received.matches("\\d{8}") || !m.find()) continue;
            out.add(new Filing(stockCode, m.group(1), YearMonth.of(Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3))),
                    LocalDate.parse(received, DateTimeFormatter.BASIC_ISO_DATE)));
        }
        return out;
    }

    /** 한 회사의 접수 → 보고서마다 가장 나중 접수일. */
    static Map<ReportKey, LocalDate> latestByReport(List<Filing> filings, int fiscalMonth) {
        Map<ReportKey, LocalDate> out = new HashMap<>();
        for (Filing f : filings) {
            ReportKey key = f.key(fiscalMonth);
            if (key != null) out.merge(key, f.receivedOn(), (a, b) -> a.isAfter(b) ? a : b);
        }
        return out;
    }

    /** 조회 후보(최신부터)에 기한 전이지만 이미 접수된 보고서를 앞에 붙인다. */
    static List<ReportKey> withFiledEarly(List<ReportKey> dueNewestFirst, Map<ReportKey, LocalDate> filed) {
        List<ReportKey> out = new ArrayList<>(filed.keySet().stream()
                .filter(k -> dueNewestFirst.isEmpty() || k.compareTo(dueNewestFirst.get(0)) > 0)
                .sorted(java.util.Comparator.reverseOrder()).toList());
        out.addAll(dueNewestFirst);
        return out;
    }
}
