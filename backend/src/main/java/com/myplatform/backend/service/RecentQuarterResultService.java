package com.myplatform.backend.service;

import com.myplatform.backend.dartfinancial.DartCompany;
import com.myplatform.backend.dartfinancial.DartCompanyRepository;
import com.myplatform.backend.dartfinancial.DartQuarterly;
import com.myplatform.backend.entity.StockQuarterlyFinancial;
import com.myplatform.backend.preliminaryresult.PreliminaryResult;
import com.myplatform.backend.preliminaryresult.PreliminaryResultService;
import com.myplatform.backend.repository.StockQuarterlyFinancialRepository;
import com.myplatform.backend.service.QuarterlyFinancials.Figures;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 목록 종목들의 최근 분기 이익과 1년 전 같은 분기(2026-12-28) — 💎저평가·👑주도주 카드가 나란히 보인다.
 *
 * <p>저평가 순서를 정하는 PER 은 <b>지난 네 분기</b> 이익으로 나눈 값이라 방금 적자로 돌아선 회사도 싸 보인다. 12/28 목록의 1조 이상
 * 4위 금호석유화학은 7~9월 영업손실 208억(1년 전 844억 이익), 3천억 이상 4위 유니드는 영업손실 21억(1년 전 188억 이익)이었는데 카드엔 그 말이
 * 없었다. 사실만 보이고 판정하지 않는다 — 점수·순서·추천·봇·시그널에 넣지 않는다.
 *
 * <p>분기 값은 실적 판정과 같은 입구({@link QuarterlyFinancials#usableFromStored})로 읽고, '최신 실적'이라 하기에 묵은 분기
 * ({@link EarningSurpriseService#outdated})는 말하지 않는다. 정기보고서보다 뒤 분기의 잠정실적을 회사가 먼저 냈으면 그 값을 '잠정'으로 보인다
 * (2026-12-29 — 4분기 보고서는 3월 말에야 나온다). 같은 분기의 보고서가 들어오면 보고서 값이다.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class RecentQuarterResultService {

    /** 최신 분기가 묵었다고 보기 직전(200일)이어도 그 1년 전 분기가 창에 든다. */
    private static final int LOOKBACK_MONTHS = 24;

    private final StockQuarterlyFinancialRepository repository;
    private final DartCompanyRepository companyRepository;
    private final PreliminaryResultService preliminaryResults;
    private final MarketCalendarService marketCalendar;
    private final Clock clock;

    /**
     * 금액은 억 원. 모르는 값은 null — 1년 전 분기가 없으면 {@code yearAgo…} 가 null 이다(0 아님).
     *
     * @param preliminaryOn 회사가 먼저 낸 잠정실적이면 그 공시일, 정기보고서 값이면 null
     * @param nextResultOn  회사가 다음 분기 실적을 내겠다고 예고한 날('결산실적공시예고') — 예고가 없거나 이미 냈으면 null
     * @param nextResultAround    예고가 없을 때 어림한 날 — {@code nextResultYearAgoOn} 의 52주 뒤(같은 요일, 휴장일이면 다음 거래일). 모르거나 지났거나
     *                            이미 냈으면 둘 다 null
     * @param nextResultYearAgoOn 다음 분기와 같은 1년 전 분기의 실적이 처음 나온 날 — 어림의 근거로 같이 보인다
     */
    public record Quarter(LocalDate periodEnd, BigDecimal operatingProfitEok, BigDecimal yearAgoOperatingProfitEok,
                          BigDecimal netIncomeEok, BigDecimal yearAgoNetIncomeEok, LocalDate preliminaryOn, LocalDate nextResultOn,
                          LocalDate nextResultAround, LocalDate nextResultYearAgoOn) {

        /**
         * 다음 실적의 날짜를 붙인다 — 예고한 그 분기의 숫자가 이미 여기 있으면 지난 이야기라 보지 않는다.
         *
         * @param resultDays 분기마다 실적이 처음 나온 날(우리가 숫자를 쓰지 못한 공시까지) — 다음 분기가 여기 있으면 이미 나온 것이라 어림하지 않는다
         */
        private Quarter expecting(PreliminaryResult notice, Map<YearMonth, LocalDate> resultDays, MarketCalendarService calendar, LocalDate today) {
            boolean noticed = notice != null && (notice.getPeriodEnd() == null || notice.getPeriodEnd().isAfter(periodEnd));
            YearMonth next = YearMonth.from(periodEnd).plusMonths(3);
            LocalDate yearAgo = noticed || resultDays == null || resultDays.containsKey(next) ? null : resultDays.get(next.minusYears(1));
            // 같은 날짜가 아니라 같은 요일로 — 1년 뒤 같은 날짜는 주말일 수 있고, 실적일은 주 단위로 돈다(2026년 삼성전자 확정 실적은 네 번 모두 목요일)
            // 휴장일이면 그다음 거래일이다 — 2027-02-09 는 설 대체공휴일인데 SK 가 1년 전 2/10(화)에 냈다
            LocalDate around = yearAgo == null ? null : calendar.plusTradingDays(yearAgo.plusWeeks(52).minusDays(1), 1);
            boolean ahead = around != null && !around.isBefore(today);
            return new Quarter(periodEnd, operatingProfitEok, yearAgoOperatingProfitEok, netIncomeEok, yearAgoNetIncomeEok, preliminaryOn,
                    noticed ? notice.getExpectedOn() : null, ahead ? around : null, ahead ? yearAgo : null);
        }
    }

    /**
     * @param available 읽었는가 — false 면 조회 실패
     * @param byCode    종목별 최근 분기 — 모르거나 묵었으면 그 종목이 없다
     */
    public record Quarters(boolean available, Map<String, Quarter> byCode) {}

    /** 종목 상세 표의 한 줄 — 금액은 억 원, 모르면 null. {@code preliminaryOn} 은 회사가 먼저 낸 값이면 그 공시일. */
    public record QuarterRow(LocalDate periodEnd, BigDecimal revenueEok, BigDecimal operatingProfitEok, BigDecimal netIncomeEok,
                             LocalDate preliminaryOn) {
        private boolean blank() {
            return revenueEok == null && operatingProfitEok == null && netIncomeEok == null;
        }
    }

    /**
     * 종목 상세의 분기 실적(2026-12-29).
     *
     * @param available 읽었는가 — false 면 조회 실패(빈 표와 다르다)
     * @param latest    목록 카드와 같은 '최근 분기와 1년 전' — 모르거나 묵었으면 null
     * @param rows      최근 다섯 분기, 새 것부터 — 맨 위와 맨 아래가 같은 계절이다. 가운데 모르는 분기는 빈 줄로 남긴다
     */
    public record History(boolean available, Quarter latest, List<QuarterRow> rows) {}

    public Quarters of(Collection<String> codes) {
        if (codes == null || codes.isEmpty()) return new Quarters(true, Map.of());
        LocalDate today = LocalDate.now(clock);
        try {
            Map<String, List<StockQuarterlyFinancial>> rows = repository
                    .findByStockCodeInAndPeriodEndGreaterThanEqual(codes, today.minusMonths(LOOKBACK_MONTHS)).stream()
                    .collect(Collectors.groupingBy(StockQuarterlyFinancial::getStockCode));
            Map<String, Integer> fiscalMonths = fiscalMonths(codes);
            Map<String, PreliminaryResult> announced = preliminaryResults.latestOf(codes, today.minusMonths(LOOKBACK_MONTHS));
            Map<String, PreliminaryResult> notices = preliminaryResults.upcomingOf(codes);
            Map<String, Map<YearMonth, LocalDate>> resultDays = resultDays(codes, today);
            Map<String, Quarter> byCode = new HashMap<>();
            rows.forEach((code, own) -> {
                Quarter q = latest(own, announced.get(code), fiscalMonths.get(code), today);
                if (q != null) byCode.put(code, q.expecting(notices.get(code), resultDays.get(code), marketCalendar, today));
            });
            return new Quarters(true, byCode);
        } catch (Exception e) {
            log.warn("[목록 분기 이익] 조회 실패 — 분기 이익 없이 목록을 준다: {}", e.getMessage());
            return new Quarters(false, Map.of());
        }
    }

    /** 한 종목의 최근 다섯 분기 — 목록 카드에서 본 '1년 전보다 -51%'를 눌러 들어왔을 때 그 앞뒤 분기를 보인다. 표시 전용. */
    public History historyOf(String code) {
        LocalDate today = LocalDate.now(clock);
        List<String> one = List.of(code);
        try {
            List<StockQuarterlyFinancial> own = repository.findByStockCodeInAndPeriodEndGreaterThanEqual(one, today.minusMonths(LOOKBACK_MONTHS));
            PreliminaryResult announced = preliminaryResults.latestOf(one, today.minusMonths(LOOKBACK_MONTHS)).get(code);
            Quarter latest = latest(own, announced, fiscalMonths(one).get(code), today);
            return new History(true, latest == null ? null
                    : latest.expecting(preliminaryResults.upcomingOf(one).get(code), resultDays(one, today).get(code), marketCalendar, today),
                    rows(own, announced));
        } catch (Exception e) {
            log.warn("[분기 실적] {} 조회 실패: {}", code, e.getMessage());
            return new History(false, null, List.of());
        }
    }

    /** 분기마다 실적이 처음 나온 날 — 다음 분기의 1년 전(최근 분기가 묵었다고 보기 직전 200일이어도 든다)부터 방금 끝난 분기까지. */
    private Map<String, Map<YearMonth, LocalDate>> resultDays(Collection<String> codes, LocalDate today) {
        return preliminaryResults.firstAnnouncedOf(codes, today.minusMonths(17), today);
    }

    private static List<QuarterRow> rows(List<StockQuarterlyFinancial> own, PreliminaryResult announced) {
        List<Figures> individuals = QuarterlyFinancials.usableFromStored(own).stream().filter(f -> f.periodEnd() != null).toList();
        Figures newest = individuals.stream().max(Comparator.comparing(Figures::periodEnd)).orElse(null);
        if (newest == null) return List.of();
        Map<YearMonth, QuarterRow> byMonth = new HashMap<>();
        for (Figures f : individuals) byMonth.put(YearMonth.from(f.periodEnd()), rowOf(f));

        YearMonth top = YearMonth.from(newest.periodEnd());
        Figures yearAgo;
        if (announced != null && announced.getPeriodEnd().isAfter(newest.periodEnd())) {
            top = YearMonth.from(announced.getPeriodEnd());
            byMonth.put(top, new QuarterRow(announced.getPeriodEnd(), announced.getRevenue(), announced.getOperatingProfit(),
                    announced.getNetIncome(), announced.getAnnouncedOn()));
            yearAgo = new Figures(null, top.minusYears(1).atEndOfMonth(), announced.getRevenueYearAgo(),
                    announced.getOperatingProfitYearAgo(), announced.getNetIncomeYearAgo(), false);
            QuarterRow filed = byMonth.get(top.minusYears(1));
            if (filed != null) {
                yearAgo = new Figures(null, filed.periodEnd(), orElse(yearAgo.revenue(), filed.revenueEok()),
                        orElse(yearAgo.operatingProfit(), filed.operatingProfitEok()), orElse(yearAgo.netIncome(), filed.netIncomeEok()), false);
            }
        } else {
            yearAgo = QuarterlyFinancials.comparableYearAgo(own, individuals, newest);
            if (yearAgo != null && restated(QuarterlyFinancials.sameQuarterYearAgo(individuals, newest), yearAgo)) {
                yearAgo = new Figures(null, yearAgo.periodEnd(), null, yearAgo.operatingProfit(), yearAgo.netIncome(), false);
            }
        }
        // 작년 칸은 머리 줄이 견준 바로 그 값 — 회사가 다시 적은 숫자 옆에 옛 숫자를 두면 말과 표가 어긋난다
        if (yearAgo != null) byMonth.put(top.minusYears(1), rowOf(yearAgo));

        List<QuarterRow> out = new ArrayList<>();
        for (int back = 0; back <= 12; back += 3) {
            YearMonth month = top.minusMonths(back);
            out.add(byMonth.getOrDefault(month, new QuarterRow(month.atEndOfMonth(), null, null, null, null)));
        }
        while (!out.isEmpty() && out.get(out.size() - 1).blank()) out.remove(out.size() - 1);
        return out;
    }

    /**
     * 회사가 작년 영업이익을 다시 적었나 — 그러면 작년 매출도 바뀌었을 텐데 그 값은 우리에게 없어 모른다고 한다. 운영 12/28 의 3분기 보고서: 영업이익을
     * 3% 넘게 다시 적은 125곳 가운데 92곳이 매출도 다시 적었고(사업을 떼어 냈다), 그대로인 2,271곳(순이익만 고친 21곳 포함)에선 16곳뿐이다.
     */
    private static boolean restated(Figures filed, Figures comparable) {
        return filed != null && filed.operatingProfit() != null && comparable.operatingProfit() != null
                && filed.operatingProfit().compareTo(comparable.operatingProfit()) != 0
                && !DartQuarterly.sameFigure(comparable.operatingProfit(), filed.operatingProfit());
    }

    private static QuarterRow rowOf(Figures f) {
        return new QuarterRow(f.periodEnd(), f.revenue(), f.operatingProfit(), f.netIncome(), null);
    }

    private static BigDecimal orElse(BigDecimal value, BigDecimal other) {
        return value != null ? value : other;
    }

    private static Quarter latest(List<StockQuarterlyFinancial> own, PreliminaryResult announced, Integer fiscalMonth, LocalDate today) {
        List<Figures> individuals = QuarterlyFinancials.usableFromStored(own);
        Figures newest = individuals.stream().filter(f -> f.periodEnd() != null)
                .max(Comparator.comparing(Figures::periodEnd)).orElse(null);
        if (announced != null && newest != null && announced.getPeriodEnd().isAfter(newest.periodEnd())
                && !EarningSurpriseService.outdated(announced.getPeriodEnd(), fiscalMonth, today)) {
            return new Quarter(announced.getPeriodEnd(), announced.getOperatingProfit(), announced.getOperatingProfitYearAgo(),
                    announced.getNetIncome(), announced.getNetIncomeYearAgo(), announced.getAnnouncedOn(), null, null, null);
        }
        if (newest == null || (newest.operatingProfit() == null && newest.netIncome() == null)) return null;
        if (EarningSurpriseService.outdated(newest.periodEnd(), fiscalMonth, today)) return null;
        Figures yearAgo = QuarterlyFinancials.comparableYearAgo(own, individuals, newest);
        return new Quarter(newest.periodEnd(), newest.operatingProfit(), yearAgo == null ? null : yearAgo.operatingProfit(),
                newest.netIncome(), yearAgo == null ? null : yearAgo.netIncome(), null, null, null, null);
    }

    /** 결산월 — 모르면 다음 보고서 기한을 길게 본다({@link QuarterlyFinancials#isSuperseded}). */
    private Map<String, Integer> fiscalMonths(Collection<String> codes) {
        Map<String, Integer> out = new HashMap<>();
        for (DartCompany c : companyRepository.findAllById(codes)) {
            if (c.getFiscalMonth() != null) out.put(c.getStockCode(), Integer.parseInt(c.getFiscalMonth()));
        }
        return out;
    }
}
