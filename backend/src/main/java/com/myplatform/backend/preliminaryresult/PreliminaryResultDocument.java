package com.myplatform.backend.preliminaryresult;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.parser.Parser;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipInputStream;

/**
 * 거래소 실적 공시 두 가지('영업(잠정)실적(공정공시)' · '매출액또는손익구조 30% 이상 변동')와 '결산실적공시예고'의 원문 표 읽기 — 순수 함수(2026-12-29, §ia.9).
 *
 * <p>서식이 정해져 있다: '실적기간' 표에 당기실적의 시작·끝 날짜, '연결실적내용' 표에 단위와 항목별 '당해실적' 줄(당기 · 전기 · 증감율 · 전환 ·
 * <b>전년동기</b> · 증감율 · 전환). 손익구조 공시는 한 해 값이다('당해사업연도' · '직전사업연도' · 증감금액 · 증감비율). 정정공시는 앞에 정정 전후 표가 붙고 그 뒤에 온전한 서식이 다시 나오므로 <b>마지막에 나온 값</b>을 읽는다.
 * 모르는 모양이면 짐작하지 않고 null 이다.
 */
final class PreliminaryResultDocument {

    /** 한 항목의 이번 분기 · 직전 분기 · 작년 같은 분기 값(억원) — 적지 않은 칸은 null. */
    record Amount(BigDecimal current, BigDecimal previous, BigDecimal yearAgo) {
        static final Amount UNKNOWN = new Amount(null, null, null);
    }

    /** 공시가 말한 기간과 값. 기간을 못 읽으면 {@code periodStart}·{@code periodEnd} 가 null. */
    record Parsed(LocalDate periodStart, LocalDate periodEnd, Amount revenue, Amount operatingProfit, Amount netIncome) {

        /** 석 달짜리 한 분기인가 — 월별 매출이나 연간 실적을 같은 서식으로 내는 회사가 있다. */
        boolean isQuarter() {
            if (periodStart == null || periodEnd == null) return false;
            YearMonth end = YearMonth.from(periodEnd);
            return periodEnd.equals(end.atEndOfMonth()) && periodStart.equals(end.minusMonths(2).atDay(1));
        }

        boolean hasProfit() {
            return operatingProfit.current() != null || netIncome.current() != null;
        }
    }

    /** 손익구조 변동 공시가 말한 한 해 — {@code yearAgo} 는 직전 사업연도. 연결인지 별도인지 못 읽었으면 {@code consolidated} 가 null. */
    record Annual(Boolean consolidated, Amount revenue, Amount operatingProfit, Amount netIncome) {
        boolean hasProfit() {
            return operatingProfit.current() != null || netIncome.current() != null;
        }
    }

    private static final Pattern DATE = Pattern.compile("(20\\d{2})\\s*[-./년]\\s*(\\d{1,2})\\s*[-./월]\\s*(\\d{1,2})");
    private static final Pattern UNIT = Pattern.compile("단위\\s*[:：]?\\s*([가-힣]*원)");
    private static final Pattern NUMBER = Pattern.compile("[0-9]+(\\.[0-9]+)?");

    private PreliminaryResultDocument() {}

    /** 표를 읽는다 — 값이 있는 줄도 기간도 없으면 null(모르는 서식). */
    static Parsed parse(String html) {
        if (html == null || html.isBlank()) return null;
        Parsed p = read(Jsoup.parse(html));
        return p != null ? p : read(Jsoup.parse(html, "", Parser.xmlParser()));   // DART 고유 칸 태그(<TE>·<TU>)는 HTML 로 읽으면 표 밖으로 빠진다
    }

    private static Parsed read(Document doc) {
        LocalDate start = null;
        LocalDate end = null;
        BigDecimal unit = null;
        Amount revenue = Amount.UNKNOWN;
        Amount operating = Amount.UNKNOWN;
        Amount net = Amount.UNKNOWN;
        boolean anyRow = false;
        for (List<String> cells : rows(doc)) {
            String label = cells.get(0).replace(" ", "");
            if ("당기실적".equals(label)) {
                List<LocalDate> dates = dates(String.join(" ", cells.subList(1, cells.size())));
                if (dates.size() == 2) {
                    start = dates.get(0);
                    end = dates.get(1);
                }
                continue;
            }
            unit = unitOf(cells, unit);
            if (cells.size() < 2 || !"당해실적".equals(cells.get(1).replace(" ", ""))) continue;
            Amount a = amount(cells, unit);
            if (a == null) continue;
            switch (label) {
                case "매출액" -> revenue = a;
                case "영업이익" -> operating = a;
                case "당기순이익" -> net = a;
                default -> { continue; }
            }
            anyRow = true;
        }
        return anyRow || end != null ? new Parsed(start, end, revenue, operating, net) : null;
    }

    /** '결산실적공시예고'가 말한 것 — 어느 기간의 실적({@code periodEnd}, 못 읽었으면 null)을 언제 내겠다는지. */
    record Notice(LocalDate periodEnd, LocalDate expectedOn) {}

    /** 실적 발표 예고를 읽는다 — 예정일이 날짜 하나로 적혀 있지 않으면 null. 정정공시는 앞에 '정정 전 · 정정 후' 줄이 있어 맨 뒤(본문) 줄을 따른다. */
    static Notice parseNotice(String html) {
        if (html == null || html.isBlank()) return null;
        Notice n = readNotice(Jsoup.parse(html));
        return n != null ? n : readNotice(Jsoup.parse(html, "", Parser.xmlParser()));
    }

    private static Notice readNotice(Document doc) {
        LocalDate end = null;
        LocalDate expected = null;
        for (List<String> cells : rows(doc)) {
            String label = cells.get(0).replace(" ", "");
            boolean expectedRow = label.endsWith("결산실적공시예정일");
            if (!expectedRow && !label.equals("종료일")) continue;
            List<LocalDate> dates = dates(String.join(" ", cells.subList(1, cells.size())));
            LocalDate only = dates.size() == 1 ? dates.get(0) : null;   // '추후 공시'면 앞줄의 옛 날짜를 쓰지 않는다
            if (expectedRow) expected = only;
            else end = only;
        }
        return expected == null ? null : new Notice(end, expected);
    }

    /** 손익구조 변동 공시의 표를 읽는다 — 매출·이익 줄이 하나도 없으면 null(모르는 서식). */
    static Annual parseAnnual(String html) {
        if (html == null || html.isBlank()) return null;
        Annual a = readAnnual(Jsoup.parse(html));
        return a != null ? a : readAnnual(Jsoup.parse(html, "", Parser.xmlParser()));
    }

    private static Annual readAnnual(Document doc) {
        Boolean consolidated = null;
        BigDecimal unit = null;
        Amount revenue = Amount.UNKNOWN;
        Amount operating = Amount.UNKNOWN;
        Amount net = Amount.UNKNOWN;
        boolean anyRow = false;
        for (List<String> cells : rows(doc)) {
            String label = cells.get(0).replace(" ", "").replaceAll("^-|\\(.*$", "");   // '- 매출액(재화의 판매 및 …에 한함)'
            if (label.endsWith("재무제표의종류") && cells.size() > 1) {
                String kind = cells.get(1).replace(" ", "");
                consolidated = kind.startsWith("연결") ? Boolean.TRUE : kind.startsWith("별도") || kind.startsWith("개별") ? Boolean.FALSE : null;
                continue;
            }
            unit = unitOf(cells, unit);
            if (cells.size() < 5 || unit == null) continue;   // 정정 전후 표는 3칸
            Amount a = new Amount(eok(cells.get(1), unit), null, eok(cells.get(2), unit));
            switch (label) {
                case "매출액" -> revenue = a;
                case "영업이익" -> operating = a;
                case "당기순이익" -> net = a;
                default -> { continue; }
            }
            anyRow = true;
        }
        return anyRow ? new Annual(consolidated, revenue, operating, net) : null;
    }

    /** 표의 줄마다 칸의 글 — 빈 줄은 뺀다. */
    private static List<List<String>> rows(Document doc) {
        return doc.select("tr").stream().map(tr -> tr.children().stream().filter(c -> c.is("td,th,te,tu"))
                .map(c -> c.text().replace('\u00a0', ' ').trim()).toList()).filter(cells -> !cells.isEmpty()).toList();
    }

    /** 줄에 단위가 적혀 있으면 그 단위(모르는 단위면 null — 앞 표의 단위로 읽지 않는다), 없으면 {@code before}. */
    private static BigDecimal unitOf(List<String> cells, BigDecimal before) {
        Matcher m = UNIT.matcher(String.join(" ", cells));
        return m.find() ? unitInEok(m.group(1)) : before;
    }

    /** '당해실적' 줄 — 9칸(증감율·전환 두 벌) 또는 7칸(증감율만 두 벌). 다른 모양이면 null. */
    private static Amount amount(List<String> cells, BigDecimal unit) {
        int yearAgo = cells.size() == 9 ? 6 : cells.size() == 7 ? 5 : -1;
        if (yearAgo < 0 || unit == null) return null;
        return new Amount(eok(cells.get(2), unit), eok(cells.get(3), unit), eok(cells.get(yearAgo), unit));
    }

    private static BigDecimal eok(String text, BigDecimal unit) {
        String s = text.replaceAll("[,\\s]", "");
        boolean negative = s.startsWith("-") || s.startsWith("△") || s.startsWith("▲") || (s.startsWith("(") && s.endsWith(")"));
        String digits = s.replaceAll("^[-△▲(]+|\\)$", "");
        if (!NUMBER.matcher(digits).matches()) return null;
        BigDecimal v = new BigDecimal(digits).multiply(unit).setScale(2, RoundingMode.HALF_UP);
        return negative ? v.negate() : v;
    }

    /** 단위 한 개가 몇 억원인가 — 모르는 단위는 null. */
    private static BigDecimal unitInEok(String unit) {
        return switch (unit) {
            case "원" -> new BigDecimal("0.00000001");
            case "천원" -> new BigDecimal("0.00001");
            case "백만원" -> new BigDecimal("0.01");
            case "억원" -> BigDecimal.ONE;
            case "십억원" -> BigDecimal.TEN;
            case "조원" -> new BigDecimal("10000");   // 삼성전자의 분기 초 잠정실적
            default -> null;
        };
    }

    private static List<LocalDate> dates(String text) {
        List<LocalDate> out = new ArrayList<>();
        Matcher m = DATE.matcher(text);
        while (m.find()) {
            try {
                out.add(LocalDate.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3))));
            } catch (DateTimeException e) {
                return List.of();   // 없는 날짜(9월 31일)를 적은 공시 — 짐작하지 않는다
            }
        }
        return out;
    }

    /** 원본 zip 안의 문서들을 이어 붙인 글 — zip 이 아니면(오류 응답 등) null. */
    static String unzip(byte[] body) throws IOException {
        if (body == null || body.length < 4 || body[0] != 'P' || body[1] != 'K') return null;
        StringBuilder out = new StringBuilder();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(body))) {
            while (zip.getNextEntry() != null) {
                ByteArrayOutputStream entry = new ByteArrayOutputStream();
                zip.transferTo(entry);
                out.append(decode(entry.toByteArray())).append('\n');
            }
        }
        return out.toString();
    }

    /** 문서마다 인코딩이 다르다(UTF-8 · EUC-KR) — UTF-8 로 온전히 읽히지 않으면 한글 윈도우 인코딩으로. */
    private static String decode(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            return new String(bytes, Charset.forName("MS949"));
        }
    }
}
