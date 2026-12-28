package com.myplatform.backend.service;

import com.myplatform.backend.dartfinancial.DartCompany;
import com.myplatform.backend.dartfinancial.DartCompanyRepository;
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
    private final Clock clock;

    /**
     * 금액은 억 원. 모르는 값은 null — 1년 전 분기가 없으면 {@code yearAgo…} 가 null 이다(0 아님).
     *
     * @param preliminaryOn 회사가 먼저 낸 잠정실적이면 그 공시일, 정기보고서 값이면 null
     */
    public record Quarter(LocalDate periodEnd, BigDecimal operatingProfitEok, BigDecimal yearAgoOperatingProfitEok,
                          BigDecimal netIncomeEok, BigDecimal yearAgoNetIncomeEok, LocalDate preliminaryOn) {}

    /**
     * @param available 읽었는가 — false 면 조회 실패
     * @param byCode    종목별 최근 분기 — 모르거나 묵었으면 그 종목이 없다
     */
    public record Quarters(boolean available, Map<String, Quarter> byCode) {}

    public Quarters of(Collection<String> codes) {
        if (codes == null || codes.isEmpty()) return new Quarters(true, Map.of());
        LocalDate today = LocalDate.now(clock);
        try {
            Map<String, List<StockQuarterlyFinancial>> rows = repository
                    .findByStockCodeInAndPeriodEndGreaterThanEqual(codes, today.minusMonths(LOOKBACK_MONTHS)).stream()
                    .collect(Collectors.groupingBy(StockQuarterlyFinancial::getStockCode));
            Map<String, Integer> fiscalMonths = fiscalMonths(codes);
            Map<String, PreliminaryResult> announced = preliminaryResults.latestOf(codes, today.minusMonths(LOOKBACK_MONTHS));
            Map<String, Quarter> byCode = new HashMap<>();
            rows.forEach((code, own) -> {
                Quarter q = latest(own, announced.get(code), fiscalMonths.get(code), today);
                if (q != null) byCode.put(code, q);
            });
            return new Quarters(true, byCode);
        } catch (Exception e) {
            log.warn("[목록 분기 이익] 조회 실패 — 분기 이익 없이 목록을 준다: {}", e.getMessage());
            return new Quarters(false, Map.of());
        }
    }

    private static Quarter latest(List<StockQuarterlyFinancial> own, PreliminaryResult announced, Integer fiscalMonth, LocalDate today) {
        List<Figures> individuals = QuarterlyFinancials.usableFromStored(own);
        Figures newest = individuals.stream().filter(f -> f.periodEnd() != null)
                .max(Comparator.comparing(Figures::periodEnd)).orElse(null);
        if (announced != null && newest != null && announced.getPeriodEnd().isAfter(newest.periodEnd())
                && !EarningSurpriseService.outdated(announced.getPeriodEnd(), fiscalMonth, today)) {
            return new Quarter(announced.getPeriodEnd(), announced.getOperatingProfit(), announced.getOperatingProfitYearAgo(),
                    announced.getNetIncome(), announced.getNetIncomeYearAgo(), announced.getAnnouncedOn());
        }
        if (newest == null || (newest.operatingProfit() == null && newest.netIncome() == null)) return null;
        if (EarningSurpriseService.outdated(newest.periodEnd(), fiscalMonth, today)) return null;
        Figures yearAgo = QuarterlyFinancials.comparableYearAgo(own, individuals, newest);
        return new Quarter(newest.periodEnd(), newest.operatingProfit(), yearAgo == null ? null : yearAgo.operatingProfit(),
                newest.netIncome(), yearAgo == null ? null : yearAgo.netIncome(), null);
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
