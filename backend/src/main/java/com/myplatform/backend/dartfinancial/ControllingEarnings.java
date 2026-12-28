package com.myplatform.backend.dartfinancial;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 지배주주 순이익 — DART 정기보고서로 최근 4분기(TTM) 지배주주 순이익과 지배지분 자본을 만든다(2026-09-30).
 * 전부 부작용 없는 static 함수라 {@code ControllingEarningsTest} 로 고정한다.
 *
 * <p><b>왜</b>: KIS 손익계산서의 순이익({@code thtr_ntin})은 연결 당기순이익 — <b>비지배지분 몫까지 포함</b>이고, KIS 에는
 * 지배주주 순이익·지배지분 자본 필드가 없다(공식 샘플 필드 목록). 그 순이익으로 PER 을 만들면 지주사·그룹사가 2~4배
 * 싸 보인다(다우기술 PER 0.9 vs 지배 기준 2.1). DART 전체 재무제표({@code fnlttSinglAcntAll})는 지배주주 귀속 순이익과
 * 지배지분 자본을 XBRL 표준 계정으로 준다.
 *
 * <p><b>TTM = 최신 누적 + 직전 연도 연간 − 전년 동기 누적</b>: 분·반기 보고서 한 건이 당기 누적과 <b>전년 동기 누적</b>을
 * 같이 주므로 보고서 두 건(최신 분·반기 + 직전 사업보고서)이면 된다. 다우기술 2026 반기: 4,923.8 + 5,051.8 − 2,487.4
 * = 7,488.2억 — 네이버 분기 지배주주순이익 4개 합과 같다. 최신이 사업보고서면 그 연간값이 곧 TTM 이다.
 *
 * <p><b>§4c</b>: 필요한 값이 하나라도 없거나, 두 보고서의 연결/별도 구분이 다르거나, 최신 보고서가 오래됐으면 모른다(null)
 * — 호출부는 종전 정의로 남는다. 추정 비중을 곱해 만들지 않는다.
 */
public final class ControllingEarnings {

    private ControllingEarnings() {}

    /** 원 → 억원. */
    static final BigDecimal EOK = new BigDecimal("100000000");

    /** 최신 보고서 접수일이 이보다 오래면 TTM 을 만들지 않는다 — 분기 원본 노후 기준과 같은 200일. */
    public static final long MAX_REPORT_AGE_DAYS = 200;

    static final String ID_CTRL_NET_INCOME = "ifrs-full_ProfitLossAttributableToOwnersOfParent";
    static final String ID_NET_INCOME = "ifrs-full_ProfitLoss";
    /** 합계 줄 없이 계속영업·중단영업으로 나눠 적는 회사의 두 표준 계정(전체 순이익, 지배주주 몫) — 둘을 더한 것이 정의상 순이익이다. */
    private static final List<String> NET_INCOME_PARTS = List.of(
            "ifrs-full_ProfitLossFromContinuingOperations", "ifrs-full_ProfitLossFromDiscontinuedOperations");
    private static final List<String> CTRL_NET_INCOME_PARTS = List.of(
            "ifrs-full_IncomeFromContinuingOperationsAttributableToOwnersOfParent",
            "ifrs-full_IncomeFromDiscontinuedOperationsAttributableToOwnersOfParent");
    static final String ID_CTRL_EQUITY = "ifrs-full_EquityAttributableToOwnersOfParent";
    static final String ID_EQUITY = "ifrs-full_Equity";
    static final String ID_REVENUE = "ifrs-full_Revenue";
    static final String ID_OPERATING_PROFIT = "dart_OperatingIncomeLoss";
    static final String ID_ASSETS = "ifrs-full_Assets";
    static final String ID_LIABILITIES = "ifrs-full_Liabilities";

    /**
     * 표준 계정을 안 쓰는 회사(account_id 가 '-표준계정코드 미사용-')의 행 — 이름이 정확히 같을 때만 쓴다. 지배주주 귀속 순이익과 달리
     * 뜻이 갈리는 이름이 없다. '영업손실'은 넣지 않는다 — 손실을 양수로 적는 행이라 부호가 뒤집힌다.
     */
    private static final java.util.Set<String> REVENUE_NAMES = java.util.Set.of("매출액", "매출", "수익(매출액)", "영업수익");
    private static final java.util.Set<String> OPERATING_PROFIT_NAMES = java.util.Set.of("영업이익", "영업이익(손실)", "영업손익");
    /**
     * 순이익 줄의 이름(2026-12-28) — '분기순이익(손실)'·'연결당기순이익'·'당기순이익의 귀속' 처럼 전체 순이익뿐인 말만. 계속영업·지배주주 몫·
     * 법인세 차감 전은 걸리지 않는다. '분기순손실'도 넣지 않는다 — 영업손실과 같은 이유다.
     */
    private static final java.util.regex.Pattern NET_INCOME_NAME = java.util.regex.Pattern.compile(
            "(연결)?(당기|분기|반기|당분기|당반기)(연결)?순(이익|손익)(\\((순)?손실\\))?(의귀속)?");
    /** 줄 앞의 번호('Ⅸ.' · 'XI.' · '9.') — 이름이 아니다. */
    private static final java.util.regex.Pattern LINE_NUMBER = java.util.regex.Pattern.compile("^[\\p{Nl}IVX0-9]+\\.");

    /** 정기보고서 코드 — 한 회계연도 안의 순서·회계연도 시작부터의 개월 수와 제출 기한(기간 말 + 45일 / 사업보고서 + 90일). */
    public enum ReportCode {
        Q1("11013", 1, 3, 45),
        H1("11012", 2, 6, 45),
        Q3("11014", 3, 9, 45),
        FY("11011", 4, 12, 90);

        public final String code;
        final int order;
        final int endMonth;
        final int dueDays;

        ReportCode(String code, int order, int endMonth, int dueDays) {
            this.code = code;
            this.order = order;
            this.endMonth = endMonth;
            this.dueDays = dueDays;
        }

        public boolean annual() {
            return this == FY;
        }

        public static ReportCode of(String code) {
            for (ReportCode c : values()) {
                if (c.code.equals(code)) return c;
            }
            throw new IllegalArgumentException("unknown reprt_code: " + code);
        }
    }

    /**
     * 보고서 키 — 회계연도 + 보고서 코드 + 결산월(2026-12-24, §4c.69). {@code year} 는 그 회계연도가 <b>끝나는 해</b>다. 같은 회계연도 안에서는
     * 1분기 < 반기 < 3분기 < 사업보고서.
     *
     * <p>DART 의 {@code bsns_year} 는 '그 보고서 기간이 끝난 해'다 — 3월 결산 회사의 2026년 3월 사업보고서도, 2026년 9월 반기보고서도 2026 이다.
     * 12월 결산이면 둘이 같지만 그 밖에는 한 회계연도의 보고서가 두 표기 연도에 걸친다. 표기 연도로 짝을 맞추면 1년 어긋난다(동원모빌리티 296억 —
     * 실제 475억). 읽을 땐 {@link #ofDart}, 물을 땐 {@link #bsnsYear}. 2026-12-24 운영 26개 회사의 보고서 60여 건을 KIS 누적값과 대조해 확인했다.
     */
    public record ReportKey(int year, ReportCode code, int fiscalMonth) implements Comparable<ReportKey> {

        /** 12월 결산. */
        public ReportKey(int year, ReportCode code) {
            this(year, code, 12);
        }

        /** DART 표기 연도 → 그 회사 회계연도의 키. */
        public static ReportKey ofDart(int bsnsYear, ReportCode code, int fiscalMonth) {
            ReportKey sameYear = new ReportKey(bsnsYear, code, fiscalMonth);
            return sameYear.bsnsYear() == bsnsYear ? sameYear : new ReportKey(bsnsYear + 1, code, fiscalMonth);
        }

        /** 그 보고서의 기간이 끝나는 달. */
        public YearMonth periodEnd() {
            return YearMonth.of(year, fiscalMonth).minusMonths(12 - code.endMonth);
        }

        /** DART 에 물을 때의 {@code bsns_year}. */
        public int bsnsYear() {
            return periodEnd().getYear();
        }

        /** 같은 회계연도의 다른 보고서. */
        ReportKey with(ReportCode other) {
            return new ReportKey(year, other, fiscalMonth);
        }

        @Override
        public int compareTo(ReportKey o) {
            return periodEnd().compareTo(o.periodEnd());
        }

        /** 제출 기한 — 조회 계획용(이 날 이후에 조회한다). */
        public LocalDate dueDate() {
            return periodEnd().atEndOfMonth().plusDays(code.dueDays);
        }

        /** TTM 에 필요한 직전 사업보고서 — 사업보고서 자신이면 null. */
        public ReportKey priorAnnual() {
            return code.annual() ? null : new ReportKey(year - 1, ReportCode.FY, fiscalMonth);
        }

        /** 전년 같은 분기의 보고서 — 최신 보고서의 비교 칸이 그때 낸 값과 같은지 본다(§4c.67). */
        public ReportKey priorYear() {
            return new ReportKey(year - 1, code, fiscalMonth);
        }
    }

    /** 보고서 한 건에서 뽑은 값(억원). 누적 = 분·반기는 연초부터, 사업보고서는 연간. */
    public record Figures(BigDecimal ctrlNetIncome, BigDecimal ctrlNetIncomePrev, BigDecimal totalNetIncome,
                          BigDecimal ctrlEquity, BigDecimal totalEquity, LocalDate filedOn) {}

    /**
     * 보고서 한 건의 매출·영업이익(누적, 억원)·자산·부채(시점, 억원)·전년 동기 누적(비교 칸, 억원)·그 보고서의 3개월 금액(억원, 반기·3분기
     * 보고서만 — V77)·그 보고서가 적은 작년 같은 3개월(V83) — 계정이 없으면 null.
     */
    public record Statement(BigDecimal revenue, BigDecimal operatingProfit, BigDecimal totalAssets, BigDecimal totalLiabilities,
                            BigDecimal revenuePrev, BigDecimal operatingProfitPrev, BigDecimal netIncomePrev,
                            BigDecimal revenueQuarter, BigDecimal operatingProfitQuarter, BigDecimal netIncomeQuarter,
                            BigDecimal operatingProfitQuarterPrev, BigDecimal netIncomeQuarterPrev) {}

    /** 보고서의 매출·영업이익·순이익(비지배 포함, 누적, 억원) — 두 보고서가 같은 회사 범위인지 견주는 값. 모르는 칸은 null. */
    public record Totals(BigDecimal revenue, BigDecimal operatingProfit, BigDecimal netIncome) {

        static final Totals UNKNOWN = new Totals(null, null, null);

        /** 둘 다 아는 칸이 하나 이상이고 그 칸이 모두 같은가. */
        boolean sameAs(Totals o) {
            Boolean r = same(revenue, o.revenue);
            Boolean p = same(operatingProfit, o.operatingProfit);
            Boolean n = same(netIncome, o.netIncome);
            return !(r == null && p == null && n == null)
                    && !Boolean.FALSE.equals(r) && !Boolean.FALSE.equals(p) && !Boolean.FALSE.equals(n);
        }
    }

    /**
     * 저장된 보고서 한 건 — TTM 계산의 입력. {@code totals} 는 그 보고서의 누적, {@code comparative} 는 그 보고서가 적은 전년 동기 누적,
     * {@code totalEquity} 는 비지배지분까지의 자본총계(모르면 null — 비지배지분이 없었다고 보지 않는다).
     */
    public record Report(ReportKey key, String fsDiv, BigDecimal ctrlNetIncome, BigDecimal ctrlNetIncomePrev,
                         BigDecimal ctrlEquity, BigDecimal totalEquity, LocalDate filedOn, Totals totals, Totals comparative) {

        public Report(ReportKey key, String fsDiv, BigDecimal ctrlNetIncome, BigDecimal ctrlNetIncomePrev,
                      BigDecimal ctrlEquity, LocalDate filedOn) {
            this(key, fsDiv, ctrlNetIncome, ctrlNetIncomePrev, ctrlEquity, null, filedOn, Totals.UNKNOWN, Totals.UNKNOWN);
        }

        /** 그 시점에 비지배지분이 없었나 — 어느 쪽이든 모르면 null. 저장이 소수 2자리라 끝자리 1 은 같은 것으로 본다. */
        Boolean noMinority() {
            if ("OFS".equals(fsDiv)) return true;
            if (ctrlEquity == null || totalEquity == null) return null;
            return ctrlEquity.subtract(totalEquity).abs().compareTo(new BigDecimal("0.01")) <= 0;
        }
    }

    /** 최근 4분기를 만들 때 직전 연간에서 빼는 '전년 동기 누적'을 어디서 읽나 — {@link #priorPeriod}. */
    enum PriorPeriod { COMPARATIVE, PRIOR_YEAR_REPORT, UNKNOWN }

    /** 최근 4분기 지배주주 순이익(억원)·최신 지배지분 자본(억원). 둘 중 하나만 알 수 있으면 나머지는 null. */
    public record Ttm(BigDecimal netIncome, BigDecimal equity, ReportKey basedOn) {}

    // ==================== 파싱 ====================

    /** 손익 한 줄의 금액(억원) — 당기 누적·전년 동기 누적·3개월·전년 같은 3개월. 모르는 칸은 null. */
    private record Amounts(BigDecimal cumulative, BigDecimal previous, BigDecimal quarter, BigDecimal quarterPrevious) {

        static final Amounts UNKNOWN = new Amounts(null, null, null, null);

        static Amounts of(JsonNode row, ReportCode code) {
            return row == null ? UNKNOWN
                    : new Amounts(ControllingEarnings.cumulative(row, code), previousCumulative(row, code), threeMonth(row, code),
                            previousThreeMonth(row, code));
        }

        /** 두 줄의 합 — 한쪽이라도 모르는 칸은 모른다. */
        Amounts plus(Amounts o) {
            return new Amounts(sum(cumulative, o.cumulative), sum(previous, o.previous), sum(quarter, o.quarter),
                    sum(quarterPrevious, o.quarterPrevious));
        }

        private static BigDecimal sum(BigDecimal a, BigDecimal b) {
            return a == null || b == null ? null : a.add(b);
        }
    }

    /**
     * 비지배지분까지의 순이익 — 표준 계정, 없으면 이름이 순이익인 줄, 그것도 없으면 계속영업 + 중단영업(2026-12-28, §4c.70). 12/28 운영에서
     * 40여 회사가 표준 계정 없이 냈다. 못 읽으면 최근 4분기를 만들지 못해 작년 연간 이익으로 만든 PER 이 남는다(대한제강).
     */
    private static Amounts netIncome(JsonNode list, ReportCode code) {
        JsonNode row = incomeRow(list, ID_NET_INCOME);
        if (row == null) row = netIncomeRowByName(list);
        return row != null ? Amounts.of(row, code) : sumOf(list, NET_INCOME_PARTS, code);
    }

    /** 지배주주 순이익(연결) — 표준 계정만. 합계 줄이 없으면 표준 계정인 계속영업 + 중단영업의 지배주주 몫. 이름으로 짐작하지 않는다. */
    private static Amounts controllingNetIncome(JsonNode list, ReportCode code) {
        JsonNode row = incomeRow(list, ID_CTRL_NET_INCOME);
        return row != null ? Amounts.of(row, code) : sumOf(list, CTRL_NET_INCOME_PARTS, code);
    }

    private static Amounts sumOf(JsonNode list, List<String> accountIds, ReportCode code) {
        return accountIds.stream().map(id -> Amounts.of(incomeRow(list, id), code)).reduce(Amounts::plus).orElse(Amounts.UNKNOWN);
    }

    /**
     * {@code fnlttSinglAcntAll} 응답의 {@code list} → 값. 손익 계정은 손익계산서(IS)를 먼저 보고 없으면 포괄손익계산서(CIS) —
     * 다우기술·F&F홀딩스는 지배주주 귀속 순이익이 CIS 에만 있다(삼성전자는 IS). 연결({@code consolidated})이 아니면
     * 비지배지분이 없으므로 지배주주 = 당기순이익·자본총계다. 연결의 지배주주 몫은 표준 계정 ID 가 없으면(비표준 계정) 모른다(null).
     */
    public static Figures parse(JsonNode list, ReportCode code, boolean consolidated) {
        if (list == null || !list.isArray() || list.isEmpty()) {
            return new Figures(null, null, null, null, null, null);
        }
        Amounts totalNi = netIncome(list, code);
        Amounts ctrlNi = consolidated ? controllingNetIncome(list, code) : totalNi;
        JsonNode ctrlEq = balanceRow(list, consolidated ? ID_CTRL_EQUITY : ID_EQUITY);
        JsonNode totalEq = balanceRow(list, ID_EQUITY);
        return new Figures(
                ctrlNi.cumulative(), ctrlNi.previous(), totalNi.cumulative(),
                ctrlEq == null ? null : eok(ctrlEq.path("thstrm_amount").asText(null)),
                totalEq == null ? null : eok(totalEq.path("thstrm_amount").asText(null)),
                filedOn(list.get(0).path("rcept_no").asText(null)));
    }

    /**
     * 같은 응답의 매출·영업이익·자산·부채(2026-11-05) — 분기를 KIS 가 주지 않는 회사를 채우는 데 쓴다({@link DartQuarterly}).
     * 손익 행은 {@link #parse} 와 같이 IS 먼저, 없으면 CIS — 작은 회사는 포괄손익계산서 하나로 낸다.
     */
    public static Statement parseStatement(JsonNode list, ReportCode code) {
        if (list == null || !list.isArray() || list.isEmpty()) {
            return new Statement(null, null, null, null, null, null, null, null, null, null, null, null);
        }
        JsonNode revenue = incomeRow(list, ID_REVENUE);
        if (revenue == null) revenue = incomeRowByName(list, REVENUE_NAMES);
        JsonNode operating = incomeRow(list, ID_OPERATING_PROFIT);
        if (operating == null) operating = incomeRowByName(list, OPERATING_PROFIT_NAMES);
        Amounts netIncome = netIncome(list, code);
        JsonNode assets = balanceRow(list, ID_ASSETS);
        JsonNode liabilities = balanceRow(list, ID_LIABILITIES);
        return new Statement(cumulative(revenue, code), cumulative(operating, code),
                assets == null ? null : eok(assets.path("thstrm_amount").asText(null)),
                liabilities == null ? null : eok(liabilities.path("thstrm_amount").asText(null)),
                previousCumulative(revenue, code), previousCumulative(operating, code),
                netIncome.previous(),
                threeMonth(revenue, code), threeMonth(operating, code), netIncome.quarter(),
                previousThreeMonth(operating, code), netIncome.quarterPrevious());
    }

    /** 표준 계정 대신 이름으로 찾은 값이 있는 보고서인가 — 회차 요약의 '이름으로 찾음'. */
    static boolean foundByName(JsonNode list) {
        if (list == null || !list.isArray()) return false;
        return (incomeRow(list, ID_REVENUE) == null && incomeRowByName(list, REVENUE_NAMES) != null)
                || (incomeRow(list, ID_OPERATING_PROFIT) == null && incomeRowByName(list, OPERATING_PROFIT_NAMES) != null)
                || (incomeRow(list, ID_NET_INCOME) == null && netIncomeRowByName(list) != null);
    }

    /** 손익 행의 계정 이름 앞부분 — 표준 계정을 못 찾았을 때 로그로 남긴다. */
    static List<String> incomeAccounts(JsonNode list) {
        List<String> out = new ArrayList<>();
        if (list == null || !list.isArray()) return out;
        for (JsonNode row : list) {
            String sj = row.path("sj_div").asText();
            if (("IS".equals(sj) || "CIS".equals(sj)) && out.size() < 10) {
                out.add(row.path("account_nm").asText("") + "=" + row.path("account_id").asText(""));
            }
        }
        return out;
    }

    private static JsonNode incomeRowByName(JsonNode list, java.util.Set<String> names) {
        return incomeRowByName(list, row -> names.contains(row.path("account_nm").asText("").replace(" ", "")));
    }

    /** 이름이 순이익이고 금액이 적힌 줄 — 금액 없는 머리줄('당기순이익(손실)' 아래에 귀속을 나눠 적는 회사)은 건너뛴다. */
    private static JsonNode netIncomeRowByName(JsonNode list) {
        return incomeRowByName(list, row -> NET_INCOME_NAME.matcher(LINE_NUMBER.matcher(
                        row.path("account_nm").asText("").replaceAll("\\s+", "")).replaceFirst("")).matches()
                && (eok(row.path("thstrm_amount").asText(null)) != null || eok(row.path("thstrm_add_amount").asText(null)) != null));
    }

    private static JsonNode incomeRowByName(JsonNode list, java.util.function.Predicate<JsonNode> wanted) {
        JsonNode cis = null;
        for (JsonNode row : list) {
            if (!wanted.test(row)) continue;
            String sj = row.path("sj_div").asText();
            if ("IS".equals(sj)) return row;
            if ("CIS".equals(sj) && cis == null) cis = row;
        }
        return cis;
    }

    /**
     * 재무제표 금액의 통화가 원화가 아니면 그 통화(USD·CNY·JPY …), 원화이거나 표시가 없으면 null(2026-11-04).
     *
     * <p>응답의 {@code currency} 는 OpenDART 가이드(단일회사 전체 재무제표)의 '통화 단위' 칸이다. 금액은 그 통화 그대로
     * 오므로 {@link #eok} 로 나누면 '억 달러'가 '억원'이 된다 — 두산밥캣이 PER 12,312·PBR 929 로 저장됐다(네이버 9.52·0.60).
     * 11/4 운영 24종목(달러·위안·엔). 환율로 바꾸지 않는다 — 결산일·평균 환율을 구분해야 하고, 그 회사는 KIS 값이 원화다.
     * 쓰는 계정의 행만 본다.
     */
    public static String foreignCurrency(JsonNode list) {
        if (list == null || !list.isArray()) return null;
        for (JsonNode row : list) {
            String id = row.path("account_id").asText();
            if (!ID_EQUITY.equals(id) && !ID_CTRL_EQUITY.equals(id)
                    && !ID_NET_INCOME.equals(id) && !ID_CTRL_NET_INCOME.equals(id)) continue;
            String currency = row.path("currency").asText("").trim();
            if (!currency.isEmpty() && !"KRW".equalsIgnoreCase(currency)) {
                return currency.toUpperCase(java.util.Locale.ROOT);
            }
        }
        return null;
    }

    private static JsonNode incomeRow(JsonNode list, String accountId) {
        JsonNode cis = null;
        for (JsonNode row : list) {
            if (!accountId.equals(row.path("account_id").asText())) continue;
            String sj = row.path("sj_div").asText();
            if ("IS".equals(sj)) return row;
            if ("CIS".equals(sj) && cis == null) cis = row;
        }
        return cis;
    }

    private static JsonNode balanceRow(JsonNode list, String accountId) {
        for (JsonNode row : list) {
            if ("BS".equals(row.path("sj_div").asText()) && accountId.equals(row.path("account_id").asText())) {
                return row;
            }
        }
        return null;
    }

    /** 당기 누적 — 사업보고서는 연간(thstrm_amount), 분·반기는 누적(thstrm_add_amount), 1분기는 3개월이 곧 누적. */
    static BigDecimal cumulative(JsonNode row, ReportCode code) {
        if (row == null) return null;
        if (code.annual()) return eok(row.path("thstrm_amount").asText(null));
        BigDecimal add = eok(row.path("thstrm_add_amount").asText(null));
        if (add != null || code != ReportCode.Q1) return add;
        return eok(row.path("thstrm_amount").asText(null));
    }

    /**
     * 그 보고서의 3개월 금액(2026-11-12, V77) — 반기·3분기 보고서의 손익 행에서만. OpenDART 개발가이드: {@code thstrm_amount} 는
     * "분/반기 보고서이면서 (포괄)손익계산서일 경우 [3개월] 금액", {@code thstrm_add_amount} 가 누적이다. 누적 칸이 비어 있으면
     * {@code thstrm_amount} 가 3개월인지 누적인지 알 수 없어 쓰지 않는다(null). 1분기는 3개월이 곧 누적이라 따로 두지 않는다.
     */
    static BigDecimal threeMonth(JsonNode row, ReportCode code) {
        if (row == null || !DartQuarterly.hasThreeMonthColumn(code)) return null;
        if (eok(row.path("thstrm_add_amount").asText(null)) == null) return null;
        return eok(row.path("thstrm_amount").asText(null));
    }

    /**
     * 그 보고서가 적은 작년 같은 3개월(2026-12-28, V83) — {@code frmtrm_q_amount}, 개발가이드의 설명은 {@link #threeMonth} 의 칸과 같다.
     * 작년 누적 칸({@code frmtrm_add_amount})이 비어 있으면 3개월인지 누적인지 알 수 없어 쓰지 않는다.
     */
    static BigDecimal previousThreeMonth(JsonNode row, ReportCode code) {
        if (row == null || !DartQuarterly.hasThreeMonthColumn(code)) return null;
        if (eok(row.path("frmtrm_add_amount").asText(null)) == null) return null;
        return eok(row.path("frmtrm_q_amount").asText(null));
    }

    /** 전년 동기 누적 — 사업보고서는 전년 연간(frmtrm_amount), 분·반기는 frmtrm_add_amount, 1분기는 frmtrm_q_amount 도 된다. */
    static BigDecimal previousCumulative(JsonNode row, ReportCode code) {
        if (row == null) return null;
        if (code.annual()) return eok(row.path("frmtrm_amount").asText(null));
        BigDecimal add = eok(row.path("frmtrm_add_amount").asText(null));
        if (add != null || code != ReportCode.Q1) return add;
        return eok(row.path("frmtrm_q_amount").asText(null));
    }

    /** 원 단위 문자열 → 억원(소수 2자리). 빈 값·"-"·숫자 아님 = 모름(null) — 0 으로 만들지 않는다. */
    static BigDecimal eok(String won) {
        if (won == null) return null;
        String s = won.replace(",", "").trim();
        if (s.isEmpty() || "-".equals(s)) return null;
        try {
            return new BigDecimal(s).divide(EOK, 2, RoundingMode.HALF_UP);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 접수번호 앞 8자리 = 접수일(YYYYMMDD). */
    static LocalDate filedOn(String rceptNo) {
        if (rceptNo == null || rceptNo.length() < 8) return null;
        try {
            return LocalDate.parse(rceptNo.substring(0, 8), DateTimeFormatter.BASIC_ISO_DATE);
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ==================== TTM ====================

    /**
     * 저장된 보고서 → 최근 4분기 지배주주 순이익·최신 지배지분 자본. 알 수 없으면 null.
     * 최신 보고서가 분·반기면 직전 사업보고서가 있어야 하고, 빼는 전년 동기 누적이 그 연간과 같은 범위여야 한다({@link #priorPeriod}).
     * 순이익은 <b>보고서 키가 그 회사의 결산월로 읽혔을 때만</b> 만든다({@code fiscalMonth} — 모르거나 1년 주기가 아니면 null,
     * {@link DartCompany#annualCycleMonth}) — 자본은 최신 보고서의 시점 값이라 결산월과 무관하게 쓴다.
     */
    public static Ttm ttm(List<Report> reports, String fiscalMonth, LocalDate today) {
        if (reports == null || reports.isEmpty()) return null;
        Report latest = reports.stream().max(Comparator.comparing(Report::key)).orElseThrow();
        if (latest.filedOn() == null || latest.filedOn().isBefore(today.minusDays(MAX_REPORT_AGE_DAYS))) {
            return null;
        }
        BigDecimal netIncome = null;
        if (fiscalMonth == null || Integer.parseInt(fiscalMonth) != latest.key().fiscalMonth()) {
            // 결산월을 모르거나 키가 다른 달력(12월 표기)으로 읽혔다 — 어긋난 짝으로 틀린 값을 만든다(동원모빌리티 296억 vs 실제 475억).
            netIncome = null;
        } else if (latest.key().code().annual()) {
            netIncome = controlling(latest, reports);
        } else {
            Report annual = find(reports, latest.key().priorAnnual());
            Report priorYear = find(reports, latest.key().priorYear());
            BigDecimal subtract = switch (priorPeriod(latest, annual, priorYear)) {
                case COMPARATIVE -> comparativeControlling(latest, priorYear, reports);
                case PRIOR_YEAR_REPORT -> controlling(priorYear, reports);
                case UNKNOWN -> null;
            };
            BigDecimal now = controlling(latest, reports);
            BigDecimal year = annual == null ? null : controlling(annual, reports);
            netIncome = subtract == null || now == null || year == null ? null : now.add(year).subtract(subtract);
        }
        if (netIncome == null && latest.ctrlEquity() == null) return null;
        return new Ttm(netIncome, latest.ctrlEquity(), latest.key());
    }

    private static Report find(List<Report> reports, ReportKey key) {
        return reports.stream().filter(r -> r.key().equals(key)).findFirst().orElse(null);
    }

    /**
     * 직전 연간에서 빼도 되는 전년 동기 누적(2026-12-24, §4c.67) — 빼는 값은 <b>직전 연간과 같은 회사 범위</b>여야 한다.
     * <ul>
     *   <li>연결/별도가 같으면 최신 보고서의 비교 칸(V71 — 재분류가 반영돼 있고 공개 실적과도 이쪽이 맞는다). 단 직전 연간 매출이 비교 칸의
     *       누적 매출보다 작고 비교 칸이 그때 낸 보고서와도 다르면 모른다 — 4분기 매출이 음수가 되는 짝은 범위가 다르다. 앤씨앤은 별도 연간
     *       630억에서 작년 연결 누적 754억을 빼 영업적자 13억이 흑자 134억이 됐다.</li>
     *   <li>연결/별도가 다르면 모른다. 단 비교 칸이 그때 낸 보고서와 같고 그 보고서의 구분이 직전 연간과 같으면 같은 범위가 확인된 것이라
     *       그 보고서의 값을 뺀다 — 올해 연결을 시작한 회사(휴메딕스)가 여기서 이어진다.</li>
     * </ul>
     */
    static PriorPeriod priorPeriod(Report latest, Report annual, Report priorYear) {
        if (annual == null || latest.fsDiv() == null || annual.fsDiv() == null) return PriorPeriod.UNKNOWN;
        if (latest.fsDiv().equals(annual.fsDiv())) {
            BigDecimal comparative = latest.comparative().revenue();
            boolean negativeQuarter = comparative != null && annual.totals().revenue() != null
                    && annual.totals().revenue().compareTo(comparative) < 0;
            boolean asReported = priorYear != null && Boolean.TRUE.equals(same(comparative, priorYear.totals().revenue()));
            return negativeQuarter && !asReported ? PriorPeriod.UNKNOWN : PriorPeriod.COMPARATIVE;
        }
        return priorYear != null && annual.fsDiv().equals(priorYear.fsDiv()) && latest.comparative().sameAs(priorYear.totals())
                ? PriorPeriod.PRIOR_YEAR_REPORT : PriorPeriod.UNKNOWN;
    }

    /**
     * 비교 칸의 지배주주 순이익 — 회사가 <b>부호를 거꾸로 적은</b> 칸이면 작년 보고서의 값(2026-12-28, §4c.67). 멕아이씨에스는 작년 3분기 누적
     * −29.36억을 올해 보고서의 비교 칸에 +29.36억으로 적어, 최근 4분기가 흑자 30억인데 적자 29억(PER −8.9)이 됐다. HJ중공업 반기보고서도 같다.
     * 반대 방향이면 이익이 부풀어 '싼 종목' 맨 위에 선다.
     *
     * <p>오기로 보는 조건은 셋 다: 작년 보고서의 값과 크기가 같고 부호만 반대 · 비교 칸의 전체 순이익과 부호가 반대 · 작년 보고서 값은 그 부호와 맞는다.
     * 뒤집힌 쪽이 작년 보고서인 회사(아이톡시)와 비지배지분 탓에 실제로 부호가 다른 회사는 여기에 걸리지 않는다.
     */
    private static BigDecimal comparativeControlling(Report latest, Report priorYear, List<Report> reports) {
        BigDecimal written = latest.ctrlNetIncomePrev();
        BigDecimal total = latest.comparative().netIncome();
        // 비교 칸은 전년 동기의 누적이다 — 그때 보고서와 연결/별도가 같을 때만 그 기간의 비지배지분 유무를 이 칸에 옮긴다(§4c.70)
        if (total != null && priorYear != null && latest.fsDiv().equals(priorYear.fsDiv()) && noMinorityThrough(priorYear, reports)) {
            // 그 당기순이익 칸만 부호가 거꾸로면(지배주주 칸은 작년 보고서와 같다) 지배주주 칸 — 둘은 같은 값이어야 한다
            boolean totalFlipped = written != null && total.signum() != 0 && Boolean.TRUE.equals(same(written, total.negate()))
                    && Boolean.TRUE.equals(same(written, priorYear.totals().netIncome()));
            return totalFlipped ? written : total;
        }
        BigDecimal reported = priorYear == null ? null : priorYear.ctrlNetIncome();
        if (written == null || reported == null || total == null) return written;
        boolean flipped = written.signum() * reported.signum() < 0 && Boolean.TRUE.equals(same(written, reported.negate()))
                && total.signum() == reported.signum();
        return flipped ? reported : written;
    }

    /**
     * 보고서의 지배주주 순이익(누적) — 그 기간에 <b>비지배지분이 한 번도 없었으면 당기순이익</b>이다(2026-12-28, §4c.70). 다른 주주 몫이 없으니
     * 둘은 같을 수밖에 없는데, 회사가 이 계정에 다른 금액을 달아 내는 일이 있다. 한세실업은 3분기에 총포괄이익(환율 이득 포함) 236억을
     * 달았다 — 순이익은 97억이라 PER 19.4 가 10.4 로 보였다. 계정을 아예 달지 않은 회사(S-Oil)도 이 규칙으로는 안다.
     *
     * <p>근거가 없으면 적힌 값 그대로다. 기말에만 비지배지분이 없는 회사(디티씨 — 3분기에 지분을 다 사들였다)는 그 전까지의 몫이 실제로 다르다.
     */
    private static BigDecimal controlling(Report report, List<Report> reports) {
        BigDecimal total = report.totals().netIncome();
        return total != null && noMinorityThrough(report, reports) ? total : report.ctrlNetIncome();
    }

    /**
     * 그 보고서의 누적 기간 내내 비지배지분이 없었나 — 연초(직전 사업보고서)와 그 보고서의 시점에 없었고, 사이의 분·반기 보고서 중에 있었던
     * 것이 없을 때만. 연초를 모르면 false.
     */
    private static boolean noMinorityThrough(Report report, List<Report> reports) {
        if (report == null || !Boolean.TRUE.equals(report.noMinority())) return false;
        Report start = find(reports, new ReportKey(report.key().year() - 1, ReportCode.FY, report.key().fiscalMonth()));
        return start != null && Boolean.TRUE.equals(start.noMinority()) && reports.stream()
                .filter(r -> r.key().year() == report.key().year() && r.key().compareTo(report.key()) < 0)
                .noneMatch(r -> Boolean.FALSE.equals(r.noMinority()));
    }

    /** 두 금액이 같은가 — 1% 또는 1억원 안(끝자리 정정). 한쪽이라도 모르면 null. */
    private static Boolean same(BigDecimal a, BigDecimal b) {
        if (a == null || b == null) return null;
        BigDecimal tolerance = a.abs().max(b.abs()).multiply(new BigDecimal("0.01")).max(BigDecimal.ONE);
        return a.subtract(b).abs().compareTo(tolerance) <= 0;
    }

    // ==================== 조회 계획 ====================

    /**
     * 조회 후보 — 제출 기한이 지난 가장 최근 보고서부터 거꾸로 {@code count} 개. 기한 전에 미리 낸 회사는 공시 목록이 알려 준다
     * ({@link PeriodicFilings#withFiledEarly}, §4c.71) — 접수됐는지 모르는 보고서를 기한 전에 반복해 묻지 않는다.
     */
    public static List<ReportKey> candidates(LocalDate today, int count, int fiscalMonth) {
        List<ReportKey> out = new ArrayList<>();
        ReportCode[] order = {ReportCode.FY, ReportCode.Q3, ReportCode.H1, ReportCode.Q1};
        for (int year = today.getYear() + 1; year >= today.getYear() - 3 && out.size() < count; year--) {
            for (ReportCode code : order) {
                ReportKey key = new ReportKey(year, code, fiscalMonth);
                if (!key.dueDate().isAfter(today) && out.size() < count) {
                    out.add(key);
                }
            }
        }
        return out;
    }

    /** 12월 결산의 조회 후보. */
    public static List<ReportKey> candidates(LocalDate today, int count) {
        return candidates(today, count, 12);
    }
}
