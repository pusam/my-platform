package com.myplatform.backend.service;

import com.myplatform.backend.dto.StockDiagnosisDto;
import com.myplatform.backend.dto.StockDiagnosisDto.*;
import com.myplatform.backend.dto.TechnicalIndicatorsDto;
import com.myplatform.backend.entity.InvestorDailyTrade;
import com.myplatform.backend.entity.StockFinancialData;
import com.myplatform.backend.entity.StockPriceHistory;
import com.myplatform.backend.repository.InvestorDailyTradeRepository;
import com.myplatform.backend.entity.InvestorStockDaily;
import com.myplatform.backend.repository.InvestorStockDailyRepository;
import com.myplatform.backend.repository.StockFinancialDataRepository;
import com.myplatform.backend.repository.StockPriceHistoryRepository;
import com.myplatform.backend.repository.StockPriceRepository;
import com.myplatform.backend.util.DailyBarUpsertRule;
import com.myplatform.backend.util.StockNameResolver;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * 종목 상세 진단 서비스
 *
 * 마법의 공식 등에서 선택한 종목의 '더블 체크' 분석 수행:
 * 1. 재무 건전성: 영업이익 vs 당기순이익 비교 (일회성 이익 경고)
 * 2. 수급 현황: 최근 5일 외국인/기관 순매수 체크
 * 3. 기술적 분석: 이평선 정배열 여부, RSI 상태 확인
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class StockAnalysisService {

    private final StockFinancialDataRepository stockFinancialDataRepository;
    private final InvestorDailyTradeRepository investorDailyTradeRepository;
    private final StockPriceHistoryRepository stockPriceHistoryRepository;
    private final StockPriceRepository stockPriceRepository;
    private final TechnicalIndicatorService technicalIndicatorService;
    private final KoreaInvestmentService koreaInvestmentService;
    // 일봉 확정 판정(2026-10-07) — 마감 전 날짜의 봉은 저장하지 않는다(isSettledBar)
    private final MarketCalendarService marketCalendar;

    /** 종목별 수급 확정치 — 있으면 5일 합이 이 표를 읽는다({@link #supplyRows}). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private InvestorStockDailyRepository investorStockDailyRepository;

    // 기술적 분석에 필요한 최소 데이터 개수
    private static final int MIN_PRICE_DATA_COUNT = 60;

    // 상수
    private static final int SUPPLY_DEMAND_DAYS = 5;
    private static final int PRICE_DATA_DAYS = 120;  // 기술적 분석용 가격 데이터 일수
    private static final BigDecimal ONE_TIME_GAIN_THRESHOLD = new BigDecimal("50");  // 50% 이상 차이시 경고

    /**
     * 배치 점수 조회 — 여러 종목을 병렬 진단 후 경량 점수+수급만 반환
     *
     * @param stockCodes 종목코드 리스트
     * @return { "005930": { tradingScore, fundamentalScore, foreignBuying, instBuying } }
     */
    public Map<String, Map<String, Object>> batchScores(List<String> stockCodes) {
        Map<String, Map<String, Object>> result = new ConcurrentHashMap<>();

        List<CompletableFuture<Void>> futures = stockCodes.stream()
                .map(code -> CompletableFuture.runAsync(() -> {
                    try {
                        StockDiagnosisDto diagnosis = diagnose(code);

                        int techScore = diagnosis.getTechnicalAnalysis() != null
                                ? diagnosis.getTechnicalAnalysis().getScore() : 50;
                        int supplyScore = diagnosis.getSupplyDemand() != null
                                ? diagnosis.getSupplyDemand().getScore() : 50;

                        // 단기 점수 = 기술(60%) + 수급(40%)
                        int tradingScore = (int) Math.round(techScore * 0.6 + supplyScore * 0.4);
                        // 중장기 점수 = overallScore (재무30 + 수급35 + 기술35)
                        Integer fundamentalScore = diagnosis.getOverallScore();   // null = 모름(분석 불가)

                        boolean foreignBuying = diagnosis.getSupplyDemand() != null
                                && diagnosis.getSupplyDemand().isForeignBuying();
                        boolean instBuying = diagnosis.getSupplyDemand() != null
                                && diagnosis.getSupplyDemand().isInstitutionBuying();

                        Map<String, Object> scoreMap = new HashMap<>();
                        scoreMap.put("tradingScore", tradingScore);
                        scoreMap.put("fundamentalScore", fundamentalScore);
                        scoreMap.put("foreignBuying", foreignBuying);
                        scoreMap.put("instBuying", instBuying);

                        result.put(code, scoreMap);
                    } catch (Exception e) {
                        log.warn("배치 점수 조회 실패 [{}]: {}", code, e.getMessage());
                    }
                }))
                .collect(Collectors.toList());

        // 모든 진단이 끝날 때까지 대기
        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();

        log.info("배치 점수 조회 완료: {}/{} 종목 성공", result.size(), stockCodes.size());
        return result;
    }

    /**
     * 종목 상세 진단 수행
     *
     * @param stockCode 종목코드
     * @return 진단 결과 DTO
     */
    public StockDiagnosisDto diagnose(String stockCode) {
        log.info("종목 상세 진단 시작: {}", stockCode);

        // 기본 정보 조회
        // 미래 날짜(추정치 잔여) 행을 걸러낸 최신 1건 — FinancialRowSynthesizer.excludeFutureDated (2026-09-02)
        Optional<StockFinancialData> financialDataOpt = FinancialRowSynthesizer.excludeFutureDated(
                        stockFinancialDataRepository.findTop10ByStockCodeOrderByReportDateDesc(stockCode),
                        java.time.LocalDate.now())
                .stream().findFirst();

        if (financialDataOpt.isEmpty()) {
            log.warn("종목 {} 의 재무 데이터가 없습니다.", stockCode);
            return createEmptyDiagnosis(stockCode);
        }

        StockFinancialData financialData = financialDataOpt.get();

        // 1. 재무 건전성 분석
        FinancialHealthDto financialHealth = analyzeFinancialHealth(financialData);

        // 2. 수급 현황 분석
        SupplyDemandDto supplyDemand = analyzeSupplyDemand(stockCode);

        // 3. 기술적 분석
        TechnicalAnalysisDto technicalAnalysis = analyzeTechnical(stockCode);

        // 4. 종합 의견 도출
        List<String> warnings = new ArrayList<>();
        List<String> positives = new ArrayList<>();

        // 경고 수집 - 매도 경고 강화
        if (financialHealth.isHasOneTimeGainWarning()) {
            warnings.add("일회성 이익 의심: " + financialHealth.getOneTimeGainReason());
        }

        // 수급 경고 - 매도는 반드시 경고!
        if (supplyDemand.isBothSelling()) {
            // 동반 매도는 가장 심각한 경고
            warnings.add(BOTH_SELLING_WARNING);
        } else {
            // 개별 매도 경고
            if (supplyDemand.getForeignNet5Days() != null &&
                supplyDemand.getForeignNet5Days().compareTo(BigDecimal.ZERO) < 0) {
                warnings.add(sellWarning("외국인", supplyDemand.getForeignNet5Days()));
            }
            if (supplyDemand.getInstitutionNet5Days() != null &&
                supplyDemand.getInstitutionNet5Days().compareTo(BigDecimal.ZERO) < 0) {
                warnings.add(sellWarning("기관", supplyDemand.getInstitutionNet5Days()));
            }
        }
        if (technicalAnalysis.isRsiOverbought()) {
            warnings.add("RSI 과열 구간 (단기 조정 가능성)");
        }
        if (Boolean.TRUE.equals(technicalAnalysis.getIsDeadCross())) {
            warnings.add("데드크로스 발생");
        }
        if (Boolean.TRUE.equals(technicalAnalysis.getIsArrangedUp()) == false &&
            technicalAnalysis.getIsArrangedUp() != null) {
            // 역배열 체크는 별도로
        }

        // 긍정 요소 수집
        if (financialHealth.getOperatingMargin() != null &&
            financialHealth.getOperatingMargin().compareTo(new BigDecimal("10")) > 0) {
            positives.add("영업이익률 " + financialHealth.getOperatingMargin() + "% (양호)");
        }
        // ⚠️ 핵심 수정: 동반 매수는 둘 다 양수(>0)일 때만 표시!
        if (supplyDemand.isBothBuying() &&
            supplyDemand.getForeignNet5Days() != null &&
            supplyDemand.getForeignNet5Days().compareTo(BigDecimal.ZERO) > 0 &&
            supplyDemand.getInstitutionNet5Days() != null &&
            supplyDemand.getInstitutionNet5Days().compareTo(BigDecimal.ZERO) > 0) {
            positives.add("외국인+기관 동반 매수 중 (최근 5일)");
        }
        // 외국인만 매수
        else if (supplyDemand.isForeignBuying() &&
                 supplyDemand.getForeignNet5Days() != null &&
                 supplyDemand.getForeignNet5Days().compareTo(BigDecimal.ZERO) > 0) {
            positives.add("외국인 순매수 중 (최근 5일)");
        }
        // 기관만 매수
        else if (supplyDemand.isInstitutionBuying() &&
                 supplyDemand.getInstitutionNet5Days() != null &&
                 supplyDemand.getInstitutionNet5Days().compareTo(BigDecimal.ZERO) > 0) {
            positives.add("기관 순매수 중 (최근 5일)");
        }
        if (Boolean.TRUE.equals(technicalAnalysis.getIsArrangedUp())) {
            positives.add("이평선 정배열 (상승 추세)");
        }
        if (Boolean.TRUE.equals(technicalAnalysis.getIsGoldenCross())) {
            positives.add("골든크로스 발생");
        }
        if (technicalAnalysis.isRsiOversold()) {
            positives.add("RSI 30 이하 (과매도 구간)");
        }

        // 종합 점수 계산
        int overallScore = calculateOverallScore(financialHealth, supplyDemand, technicalAnalysis);
        VerdictLevel verdictLevel = determineVerdictLevel(overallScore, warnings.size());
        String verdict = verdictLevel.getLabel();

        // ⭐ 종목명 최종 검증 (코드로 표시되면 안됨!)
        String stockName = financialData.getStockName();
        if (stockName == null || stockName.isEmpty() || stockName.equals(stockCode)) {
            stockName = fetchStockNameFallback(stockCode);
        }

        return StockDiagnosisDto.builder()
                .stockCode(stockCode)
                .stockName(stockName)
                .market(financialData.getMarket())
                .currentPrice(financialData.getCurrentPrice())
                .diagnosisDate(LocalDate.now())
                .financialHealth(financialHealth)
                .supplyDemand(supplyDemand)
                .technicalAnalysis(technicalAnalysis)
                .verdict(verdict)
                .verdictLevel(verdictLevel)
                .overallScore(overallScore)
                .warnings(warnings)
                .positives(positives)
                .build();
    }

    /**
     * 1. 재무 건전성 분석
     * - 영업이익 vs 당기순이익 비교
     * - 차이가 클 경우 일회성 이익 경고
     * - operatingProfit/netIncome이 없으면 다른 분기 데이터에서 조회
     */
    /** 일회성 이익 판정 결과 — 경고 여부·사유·(순이익 − 영업이익) ÷ 영업이익 비율(영업이익이 양수일 때만, 아니면 null). */
    record OneTimeGain(boolean warning, String reason, BigDecimal gapRatio) {}

    /**
     * 일회성 이익 판정(순수, 2026-10-07 분리). 경고 여부는 종전과 같다 — (순이익 − 영업이익) ÷ |영업이익| 이 50% 초과이거나
     * 영업이익 흑자·순이익 적자. 바뀐 것은 <b>영업이익이 음수일 때의 문구와 비율</b>: 예전엔 '순이익이 영업이익 대비 128.8% 높음'
     * (삼성SDI — 영업손실 −11,297억·순이익 +3,255억)처럼 음수를 기준으로 한 % 를 말해 읽을 수 없었다. 그때는 사실을 말하고 비율은 비운다.
     */
    static OneTimeGain judgeOneTimeGain(BigDecimal operatingProfit, BigDecimal netIncome) {
        if (operatingProfit == null || netIncome == null || operatingProfit.signum() == 0) {
            return new OneTimeGain(false, null, null);
        }
        BigDecimal gapRatio = netIncome.subtract(operatingProfit)
                .divide(operatingProfit.abs(), 4, RoundingMode.HALF_UP)
                .multiply(new BigDecimal("100"));
        boolean gainHeavy = gapRatio.compareTo(ONE_TIME_GAIN_THRESHOLD) > 0;
        if (operatingProfit.signum() < 0) {
            // 음수 기준의 '대비 %'는 읽을 수 없다 — 비율은 비우고 사실만
            if (!gainHeavy) return new OneTimeGain(false, null, null);
            String reason = netIncome.signum() > 0
                    ? "영업손실인데 순이익 흑자 — 영업외 이익(자산매각·지분법·환차익 등) 확인 필요"
                    : "영업손실보다 순손실이 크게 작음 — 영업외 이익(자산매각·지분법·환차익 등) 확인 필요";
            return new OneTimeGain(true, reason, null);
        }
        // 순이익이 영업이익보다 50% 이상 많으면 일회성 이익 의심
        if (gainHeavy) {
            return new OneTimeGain(true, String.format("순이익이 영업이익 대비 %.1f%% 높음 (자산매각, 환차익 등 확인 필요)",
                    gapRatio.doubleValue()), gapRatio);
        }
        // 영업이익은 흑자인데 순이익이 적자면 영업외비용 경고
        if (netIncome.signum() < 0) {
            return new OneTimeGain(true, "영업이익 흑자, 순이익 적자 (영업외비용 확인 필요)", gapRatio);
        }
        return new OneTimeGain(false, null, gapRatio);
    }

    private FinancialHealthDto analyzeFinancialHealth(StockFinancialData data) {
        BigDecimal operatingProfit = data.getOperatingProfit();
        BigDecimal netIncome = data.getNetIncome();
        BigDecimal operatingMargin = data.getOperatingMargin();
        BigDecimal netMargin = data.getNetMargin();
        BigDecimal roe = data.getRoe();
        BigDecimal debtRatio = data.getDebtRatio();
        BigDecimal revenue = data.getRevenue();
        BigDecimal totalEquity = data.getTotalEquity();

        // operatingProfit/netIncome/totalEquity 중 하나라도 없으면 가장 최근 분기 데이터에서 조회
        if ((operatingProfit == null || netIncome == null || totalEquity == null || roe == null) && data.getStockCode() != null) {
            List<StockFinancialData> historicalData = FinancialRowSynthesizer.excludeFutureDated(
                    stockFinancialDataRepository.findByStockCodeOrderByReportDateDesc(data.getStockCode()),
                    java.time.LocalDate.now());   // 미래 날짜(추정치 잔여) 행 제외(2026-09-02)
            for (StockFinancialData hist : historicalData) {
                if (operatingProfit == null && hist.getOperatingProfit() != null) {
                    operatingProfit = hist.getOperatingProfit();
                    log.debug("[재무분석] {} 영업이익 보완: {} (from {})",
                            data.getStockCode(), operatingProfit, hist.getReportDate());
                }
                if (netIncome == null && hist.getNetIncome() != null) {
                    netIncome = hist.getNetIncome();
                    log.debug("[재무분석] {} 당기순이익 보완: {} (from {})",
                            data.getStockCode(), netIncome, hist.getReportDate());
                }
                if (revenue == null && hist.getRevenue() != null) {
                    revenue = hist.getRevenue();
                }
                if (totalEquity == null && hist.getTotalEquity() != null) {
                    totalEquity = hist.getTotalEquity();
                }
                if (roe == null && hist.getRoe() != null) {
                    roe = hist.getRoe();
                    log.debug("[재무분석] {} ROE 보완: {} (from {})",
                            data.getStockCode(), roe, hist.getReportDate());
                }
                if (debtRatio == null && hist.getDebtRatio() != null) {
                    debtRatio = hist.getDebtRatio();
                }
                if (operatingProfit != null && netIncome != null
                        && revenue != null && totalEquity != null && roe != null) break;
            }
        }

        // ★ 영업이익률: TTM 기준 항상 재계산 (DB의 연간 ratio API 값 대신 TTM 사용)
        if (operatingProfit != null && revenue != null
                && revenue.compareTo(BigDecimal.ZERO) > 0) {
            operatingMargin = operatingProfit
                    .divide(revenue, 6, RoundingMode.HALF_UP)
                    .multiply(new BigDecimal("100"))
                    .setScale(2, RoundingMode.HALF_UP);
            log.info("[재무분석] {} 영업이익률 TTM 재계산: {}% (영업이익: {}, 매출: {})",
                    data.getStockCode(), operatingMargin, operatingProfit, revenue);
        }

        // ★ 순이익률: TTM 기준 항상 재계산
        if (netIncome != null && revenue != null
                && revenue.compareTo(BigDecimal.ZERO) > 0) {
            netMargin = netIncome
                    .divide(revenue, 6, RoundingMode.HALF_UP)
                    .multiply(new BigDecimal("100"))
                    .setScale(2, RoundingMode.HALF_UP);
            log.info("[재무분석] {} 순이익률 TTM 재계산: {}% (순이익: {}, 매출: {})",
                    data.getStockCode(), netMargin, netIncome, revenue);
        }

        // ★ ROE: TTM 기준 항상 재계산 (자본총계 있으면)
        if (netIncome != null && totalEquity != null
                && totalEquity.compareTo(BigDecimal.ZERO) > 0) {
            roe = netIncome
                    .divide(totalEquity, 6, RoundingMode.HALF_UP)
                    .multiply(new BigDecimal("100"))
                    .setScale(2, RoundingMode.HALF_UP);
            log.info("[재무분석] {} ROE TTM 재계산: {}% (순이익: {}, 자본총계: {})",
                    data.getStockCode(), roe, netIncome, totalEquity);
        }

        // 일회성 이익 분석 — 판정은 judgeOneTimeGain(순수) 한 곳
        BigDecimal profitGap = (operatingProfit != null && netIncome != null && operatingProfit.signum() != 0)
                ? netIncome.subtract(operatingProfit) : null;
        OneTimeGain oneTimeGain = judgeOneTimeGain(operatingProfit, netIncome);
        boolean hasOneTimeGainWarning = oneTimeGain.warning();
        String oneTimeGainReason = oneTimeGain.reason();
        BigDecimal profitGapRatio = oneTimeGain.gapRatio();

        // 점수 계산
        int score = calculateFinancialScore(operatingMargin, roe, debtRatio, hasOneTimeGainWarning);
        String assessment = score >= 70 ? "양호" : score >= 40 ? "보통" : "주의";

        return FinancialHealthDto.builder()
                .operatingProfit(operatingProfit)
                .netIncome(netIncome)
                .profitGap(profitGap)
                .profitGapRatio(profitGapRatio)
                .hasOneTimeGainWarning(hasOneTimeGainWarning)
                .oneTimeGainReason(oneTimeGainReason)
                .operatingMargin(operatingMargin)
                .netMargin(netMargin)
                .roe(roe)
                .debtRatio(debtRatio)
                .score(score)
                .assessment(assessment)
                .build();
    }

    /**
     * 2. 수급 현황 분석
     * - 최근 5일 외국인/기관 순매수 합계
     * - netBuyAmount가 양수면 순매수, 음수면 순매도
     */
    /**
     * 외국인·기관 5일 합이 둘 다 음수일 때의 경고 — 합 기준이라고 말한다(2026-10-07). 예전 '동반 매도 중'은 지금도 팔고 있다는
     * 말이라, 기관이 최근 3일 연속 순매수인데 5일 합만 음수인 삼성전자(10/7)에도 그렇게 떴다.
     */
    static final String BOTH_SELLING_WARNING = "🚨 외국인·기관 둘 다 5일 누적 순매도";

    /** 수급을 모으지 않는 종목의 평가 — 예전엔 '혼조 (5일 누적)'라 해서 사고판 것이 엇갈린 종목처럼 읽혔다(2026-12-28). */
    static final String SUPPLY_NOT_COLLECTED = "일별 수급을 아직 모으지 않은 종목이라 모릅니다";

    SupplyDemandDto analyzeSupplyDemand(String stockCode) {
        LocalDate endDate = LocalDate.now();
        LocalDate startDate = supplyWindowStart(endDate, marketCalendar);

        SupplyRows supply = supplyRows(stockCode, startDate, endDate);
        List<InvestorDailyTrade> trades = supply.rows();

        // 외국인 수급
        BigDecimal foreignNet5Days = BigDecimal.ZERO;
        int foreignBuyDays = 0;
        int foreignSellDays = 0;
        // 표시층 감사 A-2(2026-08-27) — "행이 하나도 없었다"와 "합이 0이다"를 구분하기 위한 카운터.
        // 이 값이 0 이면 DTO 에 null 을 실어 화면이 '-' 로 그리게 한다(0억 = 균형으로 위장 금지, §4c).
        int foreignDataDays = 0;
        int institutionDataDays = 0;

        // 기관 수급
        BigDecimal institutionNet5Days = BigDecimal.ZERO;
        int institutionBuyDays = 0;
        int institutionSellDays = 0;

        // 일자별 집계
        List<LocalDate> recentDates = trades.stream()
                .map(InvestorDailyTrade::getTradeDate)
                .distinct()
                .sorted((a, b) -> b.compareTo(a))  // 최신순
                .limit(SUPPLY_DEMAND_DAYS)
                .collect(Collectors.toList());

        for (LocalDate date : recentDates) {
            // 외국인 — 그날 행의 부호 있는 순매수 합(SELL 행은 이미 음수로 저장된다 — signedNet 참고)
            BigDecimal foreignDayNet = dayNet(trades, date, "FOREIGN");

            boolean foreignHasRow = trades.stream()
                    .anyMatch(t -> t.getTradeDate().equals(date) && "FOREIGN".equals(t.getInvestorType()));
            if (foreignHasRow) foreignDataDays++;

            foreignNet5Days = foreignNet5Days.add(foreignDayNet);
            if (foreignDayNet.compareTo(BigDecimal.ZERO) > 0) {
                foreignBuyDays++;
            } else if (foreignDayNet.compareTo(BigDecimal.ZERO) < 0) {
                foreignSellDays++;
            }

            // 기관 — 같은 규칙
            BigDecimal institutionDayNet = dayNet(trades, date, "INSTITUTION");

            boolean institutionHasRow = trades.stream()
                    .anyMatch(t -> t.getTradeDate().equals(date) && "INSTITUTION".equals(t.getInvestorType()));
            if (institutionHasRow) institutionDataDays++;

            institutionNet5Days = institutionNet5Days.add(institutionDayNet);
            if (institutionDayNet.compareTo(BigDecimal.ZERO) > 0) {
                institutionBuyDays++;
            } else if (institutionDayNet.compareTo(BigDecimal.ZERO) < 0) {
                institutionSellDays++;
            }
        }

        // ⚠️ 핵심 로직: 양수(>0)일때만 매수, 음수(<0)일때만 매도
        boolean isForeignBuying = foreignNet5Days.compareTo(BigDecimal.ZERO) > 0;
        boolean isForeignSelling = foreignNet5Days.compareTo(BigDecimal.ZERO) < 0;
        boolean isInstitutionBuying = institutionNet5Days.compareTo(BigDecimal.ZERO) > 0;
        boolean isInstitutionSelling = institutionNet5Days.compareTo(BigDecimal.ZERO) < 0;

        // 동반 매수: 둘 다 양수(순매수)일 때만!
        boolean isBothBuying = isForeignBuying && isInstitutionBuying;
        // 동반 매도: 둘 다 음수(순매도)일 때!
        boolean isBothSelling = isForeignSelling && isInstitutionSelling;

        // 점수 계산 - 매도 시 감점 반영
        int score = calculateSupplyDemandScoreV2(
                foreignNet5Days, institutionNet5Days,
                foreignBuyDays, institutionBuyDays,
                foreignSellDays, institutionSellDays
        );

        // 평가 - 매도 시 경고 강화
        String assessment;
        if (recentDates.isEmpty()) {
            assessment = SUPPLY_NOT_COLLECTED;
        } else if (isBothBuying) {
            assessment = "✅ 외국인+기관 동반 매수 (5일 누적)";
        } else if (isBothSelling) {
            assessment = "⚠️ 외국인·기관 매도 우위 (5일 누적)";
        } else if (isForeignSelling && isInstitutionSelling) {
            // 이미 isBothSelling에서 처리됨
            assessment = "⚠️ 매도 우위 (5일 누적)";
        } else if (isForeignSelling) {
            assessment = "⚠️ 외국인 매도 (5일 누적)";
        } else if (isInstitutionSelling) {
            assessment = "⚠️ 기관 매도 (5일 누적)";
        } else if (isForeignBuying && !isInstitutionBuying) {
            assessment = "외국인 매수 / 기관 관망 (5일 누적)";
        } else if (!isForeignBuying && isInstitutionBuying) {
            assessment = "기관 매수 / 외국인 관망 (5일 누적)";
        } else {
            assessment = "혼조 (5일 누적)";
        }

        log.debug("[수급분석] {} - 외국인: {}억({}일 매수/{}일 매도), 기관: {}억({}일 매수/{}일 매도), 평가: {}",
                stockCode,
                foreignNet5Days.setScale(0, RoundingMode.HALF_UP),
                foreignBuyDays, foreignSellDays,
                institutionNet5Days.setScale(0, RoundingMode.HALF_UP),
                institutionBuyDays, institutionSellDays,
                assessment);

        // 표시층 감사 A-2 — 행이 하나도 없었으면 표시값은 null.
        // 내부 계산(score·isForeignBuying 등)은 위에서 ZERO 로 이미 끝났으므로 영향 없다.
        // 이 종목이 최근 창에서 순매수 상위 20위에 한 번도 못 들면 이 경로를 탄다.
        return SupplyDemandDto.builder()
                .foreignNet5Days(displayNet(foreignNet5Days, foreignDataDays))
                .foreignBuyDays(foreignBuyDays)
                .foreignSellDays(foreignSellDays)
                .isForeignBuying(isForeignBuying)
                .institutionNet5Days(displayNet(institutionNet5Days, institutionDataDays))
                .institutionBuyDays(institutionBuyDays)
                .institutionSellDays(institutionSellDays)
                .isInstitutionBuying(isInstitutionBuying)
                .isBothBuying(isBothBuying)
                .isBothSelling(isBothSelling)
                .basis(recentDates.isEmpty() ? null : supply.confirmed() ? InvestorDailyTrade.BASIS_FINAL : SUPPLY_BASIS_RANK)
                .fromDate(recentDates.isEmpty() ? null : recentDates.get(recentDates.size() - 1))
                .toDate(recentDates.isEmpty() ? null : recentDates.get(0))
                .days(recentDates.size())
                .score(score)
                .assessment(assessment)
                .build();
    }


    /**
     * 수급 표시값 — 행이 하나도 없었으면 <b>null</b>(2026-08-27 표시층 감사 A-2). 순수 함수.
     *
     * <p>원천이 KIS <b>순매수 상위 20위</b> API 라, 그 종목이 최근 창에서 한 번도 상위권에 못 들면
     * 합계가 구조적으로 0 이 된다. 그걸 그대로 내보내면 화면이 "순매수 +0억"으로 그리고
     * (0 은 {@code v >= 0} 이라 <b>'순매수'로 분류</b>된다) 사용자는 균형 상태로 읽는다.
     * 실제로는 데이터가 없다.
     *
     * <p><b>실측 0 과 구분된다</b> — 상위권에 들었는데 매수·매도가 정확히 같으면
     * {@code dataDays > 0} 이라 0 이 그대로 나간다.
     *
     * <p>내부 계산(score·isForeignBuying)은 이 함수를 거치지 않는다 — 그쪽은 ZERO 로 계속 돈다.
     */
    static BigDecimal displayNet(BigDecimal total, int dataDays) {
        return dataDays > 0 ? total : null;
    }

    /**
     * '최근 5거래일' 행을 읽을 조회 시작일 — 달력 열흘과 여섯 거래일 전 중 이른 쪽(2026-12-24).
     *
     * <p>오늘 행은 장이 끝나야 생겨 어제까지 다섯 거래일이 필요하다. 달력 열흘이면 평소엔 넉넉한데, 휴장일이 붙은 연휴 뒤엔 모자란다 —
     * 2027-01-04(월)엔 12/28~12/30 사흘만 더하고 '최근 5일 누적'이라 했을 것이다.
     */
    static LocalDate supplyWindowStart(LocalDate today, MarketCalendarService calendar) {
        LocalDate tenDays = today.minusDays(SUPPLY_DEMAND_DAYS + 5L);
        LocalDate sixSessions = calendar.minusTradingDays(today, SUPPLY_DEMAND_DAYS + 1);
        return sixSessions.isBefore(tenDays) ? sixSessions : tenDays;
    }

    /**
     * 5일 수급의 일별 행 — 종목별 확정치가 있으면 그것, 없으면 순위 행(2026-11-06).
     *
     * <p>순위 행은 그날 상위 30 에 든 날만 있어 나머지 날이 합에서 빠졌다(현대차 11/5 기준 외국인 −250억 vs 실제 −382억, 기관 +651억 vs +690억).
     * 확정치 표는 후보 풀·최근 순위·화면 목록({@link SupplyDisplaySource}) 종목의 모든 거래일을 담는다. 그 밖 종목은 표에 없으니 종전대로 순위 행이다.
     */
    private SupplyRows supplyRows(String stockCode, LocalDate startDate, LocalDate endDate) {
        if (investorStockDailyRepository != null) {
            try {
                List<InvestorDailyTrade> confirmed = asTradeRows(investorStockDailyRepository
                        .findByStockCodeAndTradeDateBetween(stockCode, startDate, endDate));
                if (!confirmed.isEmpty()) return new SupplyRows(confirmed, true);
            } catch (Exception e) {
                log.warn("[수급분석] {} 확정치 조회 실패 — 순위 행으로 계산: {}", stockCode, e.getMessage());
            }
        }
        return new SupplyRows(investorDailyTradeRepository.findByStockCodeAndDateRange(stockCode, startDate, endDate), false);
    }

    /** 5일 합의 원천 — {@code confirmed} 면 종목별 확정치(모든 거래일), 아니면 순위 행(그날 상위 30 에 든 날만). */
    private record SupplyRows(List<InvestorDailyTrade> rows, boolean confirmed) {}

    /** {@link SupplyDemandDto#getBasis()} — 일별 순위 행만으로 더했다. */
    static final String SUPPLY_BASIS_RANK = "RANK";

    /** 확정치를 순위 행과 같은 모양으로 — 빈 칸은 0 이 아니라 그 투자자의 행이 없는 것이다. 순수 함수. */
    static List<InvestorDailyTrade> asTradeRows(List<InvestorStockDaily> rows) {
        List<InvestorDailyTrade> out = new ArrayList<>();
        for (InvestorStockDaily r : rows) {
            if (r.getForeignNet() != null) out.add(tradeRow(r, "FOREIGN", r.getForeignNet()));
            if (r.getInstitutionNet() != null) out.add(tradeRow(r, "INSTITUTION", r.getInstitutionNet()));
        }
        return out;
    }

    private static InvestorDailyTrade tradeRow(InvestorStockDaily r, String investorType, BigDecimal net) {
        return InvestorDailyTrade.builder().stockCode(r.getStockCode()).tradeDate(r.getTradeDate())
                .investorType(investorType).tradeType(net.signum() < 0 ? "SELL" : "BUY").netBuyAmount(net).build();
    }

    /** 최근 5거래일 외국인/기관 순매수 누적(<b>억원</b> — 저장 단위 그대로). null=데이터 없음. days=실제 집계 거래일 수. */
    public record FiveDaySupply(BigDecimal foreignNetEok, BigDecimal institutionNetEok, int days) {}

    /**
     * 최근 5거래일 외국인/기관 순매수 누적 — <b>StockDetail AI 프롬프트 등 재사용</b>(장전 당일 0 대신 실수급 제공).
     * {@link #analyzeSupplyDemand}(진단 산식)와 <b>동일 소스·정의</b>이나, 그 tested 메서드를 건드리지 않기 위해
     * 합산 코어({@link #sumNet5Days})만 별도 노출한다(값은 동일). 데이터 없으면 null.
     */
    public FiveDaySupply getFiveDayNetBuy(String stockCode) {
        LocalDate endDate = LocalDate.now();
        LocalDate startDate = supplyWindowStart(endDate, marketCalendar);
        List<InvestorDailyTrade> trades = supplyRows(stockCode, startDate, endDate).rows();
        if (trades.isEmpty()) return null;
        List<LocalDate> recentDates = trades.stream()
                .map(InvestorDailyTrade::getTradeDate)
                .distinct()
                .sorted((a, b) -> b.compareTo(a))
                .limit(SUPPLY_DEMAND_DAYS)
                .collect(Collectors.toList());
        return new FiveDaySupply(
                sumNet5Days(trades, recentDates, "FOREIGN"),
                sumNet5Days(trades, recentDates, "INSTITUTION"),
                recentDates.size());
    }

    /**
     * 지정 일자들의 순매수 합(억원) — 순수 함수(테스트 대상). analyzeSupplyDemand 의 per-date 정의와 같다({@link #dayNet}).
     */
    static BigDecimal sumNet5Days(List<InvestorDailyTrade> trades, List<LocalDate> dates, String investorType) {
        BigDecimal sum = BigDecimal.ZERO;
        for (LocalDate date : dates) {
            sum = sum.add(dayNet(trades, date, investorType));
        }
        return sum;
    }

    /** 그날 그 투자자의 순매수(억원) — 행마다 {@link #signedNet} 을 더한다. 순수 함수. */
    static BigDecimal dayNet(List<InvestorDailyTrade> trades, LocalDate date, String investorType) {
        return trades.stream()
                .filter(t -> date.equals(t.getTradeDate()))
                .filter(t -> investorType.equals(t.getInvestorType()))
                .map(StockAnalysisService::signedNet)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /**
     * 순매수 행의 부호 있는 금액(억원) — 매매 구분이 부호를 정한다(2026-10-03 화면 점검).
     *
     * <p>수집기는 순매도 순위(SELL) 행을 <b>음수</b>로 저장한다(운영 30일 SELL 2,205행 전부 음수). 예전 계산은 그날
     * {@code BUY 합 − SELL 합} 이라 음수를 한 번 더 빼서 <b>순매도한 날이 순매수로</b> 더해졌다 — 삼성전기 외국인 5일이
     * 실제 −1,063억인데 +3,282억으로 나왔고 '외국인+기관 동반 매수'·'동반 매도 경고 없음'이 그 값을 따랐다.
     * 저장 부호가 바뀌어도 같은 답이 나오게 크기에 매매 구분의 부호를 붙인다.
     */
    /**
     * 5일 순매도 경고 문구 — 금액은 이미 억원(investor_daily_trade)이다. 예전엔 1억으로 또 나눠 "외국인 순매도 0억"이었다
     * (10/6 운영 화면: 삼성전기 5일 −1,063억 → '0억'). 순수.
     */
    static String sellWarning(String investor, BigDecimal net5DaysEok) {
        return "⚠️ " + investor + " 순매도 " + net5DaysEok.abs().setScale(0, RoundingMode.HALF_UP).toPlainString()
                + "억 (최근 5일) - 신중히 접근!";
    }

    static BigDecimal signedNet(InvestorDailyTrade t) {
        BigDecimal v = t.getNetBuyAmount();
        if (v == null) return BigDecimal.ZERO;
        return "SELL".equals(t.getTradeType()) ? v.abs().negate() : v.abs();
    }

    /** 새 봉을 못 받았을 때 저장 봉을 며칠 묵은 것까지 쓰는가(거래일) — 넘으면 기술적 판단을 하지 않는다. */
    private static final int MAX_STALE_BAR_DAYS = 5;

    /**
     * 3. 기술적 분석
     * - TechnicalIndicatorService 활용
     * - StockPriceHistory DB 우선 조회, 부족하면 KIS API로 수집 후 DB 저장
     * - 볼린저 밴드 & MFI 지표 포함
     */
    private TechnicalAnalysisDto analyzeTechnical(String stockCode) {
        List<BigDecimal> closePrices = new ArrayList<>();
        List<KoreaInvestmentService.OhlcvData> ohlcvData = null;
        LocalDate basisDate = null;   // 지표가 쓴 마지막 종가의 날짜(2026-10-07)

        // 1차: StockPriceHistory DB에서 조회
        List<StockPriceHistory> historyData = stockPriceHistoryRepository
                .findByStockCodeOrderByTradeDateDesc(stockCode, PageRequest.of(0, PRICE_DATA_DAYS));

        // 저장 봉이 직전 거래일까지 있어야 최신이다(2026-12-28). 예전엔 '달력으로 나흘 안'이라, 봉이 매일 오지 않는 종목(추천 후보가 아닌
        // 종목 — 저평가 목록 83종목 중 51종목)은 하루 이틀 전 종가로 RSI·이평선이 계산됐다.
        boolean enoughBars = historyData.size() >= MIN_PRICE_DATA_COUNT;
        LocalDate lastTradingDay = marketCalendar.minusTradingDays(LocalDate.now(java.time.ZoneId.of("Asia/Seoul")), 1);
        boolean isDbDataFresh = enoughBars && !historyData.get(0).getTradeDate().isBefore(lastTradingDay);
        if (enoughBars && !isDbDataFresh) {
            log.debug("종목 {} 저장 봉이 {} 까지다(직전 거래일 {}) → KIS 에서 다시 받는다",
                    stockCode, historyData.get(0).getTradeDate(), lastTradingDay);
        }

        if (isDbDataFresh) {
            // DB에 충분하고 최신 데이터가 있음
            closePrices = closesOf(historyData);
            ohlcvData = ohlcvOf(historyData);   // MFI 계산용
            basisDate = historyData.get(0).getTradeDate();
            log.debug("종목 {} StockPriceHistory에서 {} 건의 일봉 조회 (최신: {})",
                    stockCode, closePrices.size(), historyData.get(0).getTradeDate());
        }

        // 2차: DB 데이터 부족 → KIS API에서 수집 후 DB 저장 (재시도 포함)
        if (closePrices.size() < MIN_PRICE_DATA_COUNT) {
            log.info("종목 {} 저장 봉 {}건{} — KIS 에서 받는다", stockCode, historyData.size(),
                    enoughBars ? "(" + historyData.get(0).getTradeDate() + " 까지)" : "(부족 — " + MIN_PRICE_DATA_COUNT + "건 필요)");

            // ⚠️ Rate Limit 방어: API 호출 전 딜레이
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return TechnicalAnalysisDto.builder()
                        .score(50)
                        .assessment("분석 중단됨")
                        .signalDescription("스레드 인터럽트로 중단")
                        .build();
            }

            // KIS API에서 OHLCV 데이터 조회 (재시도 포함)
            int maxRetries = 2;
            for (int retry = 0; retry <= maxRetries && (ohlcvData == null || ohlcvData.isEmpty()); retry++) {
                if (retry > 0) {
                    log.info("종목 {} KIS API 재시도 {}/{}", stockCode, retry, maxRetries);
                    try {
                        Thread.sleep(500L * retry);  // 재시도 시 더 긴 딜레이
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return TechnicalAnalysisDto.builder()
                                .score(50)
                                .assessment("분석 중단됨")
                                .signalDescription("스레드 인터럽트로 중단")
                                .build();
                    }
                }

                try {
                    ohlcvData = koreaInvestmentService.getDailyOhlcv(stockCode, PRICE_DATA_DAYS);
                } catch (Exception e) {
                    log.warn("종목 {} KIS API 조회 실패 (시도 {}): {}", stockCode, retry + 1, e.getMessage());
                }
            }

            if (ohlcvData != null && !ohlcvData.isEmpty()) {
                log.debug("종목 {} KIS API에서 {} 건의 일봉 데이터 조회 성공 - DB 저장 중...",
                        stockCode, ohlcvData.size());   // 요청(종목 진단)마다 — DEBUG(§5)

                // DB에 저장 (중복 방지를 위해 날짜별로 체크)
                savePriceHistoryToDb(stockCode, ohlcvData);

                // 계산도 마감이 확정된 봉만(2026-10-07) — 저장은 이미 거르는데(isSettledBar) 이 경로는 응답을 바로 써서, 저장 봉이 모자란
                // 종목만 오늘 형성 봉(장중 시세)으로 지표가 나왔다. 같은 '20일선' 칸이 종목에 따라 기준이 달랐다.
                LocalDate settledDay = SignalD3EvaluationService.lastSettledTradingDay(
                        java.time.LocalDateTime.now(java.time.ZoneId.of("Asia/Seoul")), marketCalendar);
                ohlcvData = ohlcvData.stream()
                        .filter(d -> d.getTradeDate() == null || isSettledBar(d.getTradeDate(), settledDay))
                        .collect(Collectors.toList());
                basisDate = ohlcvData.stream().map(KoreaInvestmentService.OhlcvData::getTradeDate)
                        .filter(java.util.Objects::nonNull).max(LocalDate::compareTo).orElse(null);

                // 종가 추출
                closePrices = ohlcvData.stream()
                        .map(KoreaInvestmentService.OhlcvData::getClose)
                        .filter(p -> p != null && p.compareTo(BigDecimal.ZERO) > 0)
                        .collect(Collectors.toList());

                log.info("종목 {} 일봉 데이터 DB 저장 완료 - {} 건", stockCode, closePrices.size());
            } else {
                log.warn("종목 {} KIS API 일봉 조회 최종 실패", stockCode);
                if (enoughBars && historyData.get(0).getTradeDate().isBefore(marketCalendar.minusTradingDays(lastTradingDay, MAX_STALE_BAR_DAYS))) {
                    // 몇 달 묵은 봉으로는 지금을 말하지 않는다(2026-12-30) — 후보가 아닌 종목은 저장 봉이 6월에 끝나 있기도 하다
                    return TechnicalAnalysisDto.builder()
                            .score(50)
                            .assessment("최근 봉 없음 (" + historyData.get(0).getTradeDate() + " 까지)")
                            .signalDescription("최근 일봉을 받지 못했습니다 — 저장된 봉이 " + historyData.get(0).getTradeDate() + " 까지라 기술적 판단을 하지 않습니다")
                            .build();
                }
                if (enoughBars) {
                    // 며칠 지난 봉이라도 '데이터 부족'보다 낫다 — 화면이 기준 날짜(basisDate)를 함께 말한다
                    closePrices = closesOf(historyData);
                    ohlcvData = ohlcvOf(historyData);
                    basisDate = historyData.get(0).getTradeDate();
                }
            }
        }

        // 최소 데이터 검증 (20개 미만이면 분석 불가)
        if (closePrices.size() < 20) {
            log.warn("종목 {} 의 가격 데이터가 부족합니다 ({} 건). 최소 20건 필요.", stockCode, closePrices.size());
            return TechnicalAnalysisDto.builder()
                    .score(50)
                    .assessment("데이터 부족 (" + closePrices.size() + "/20)")
                    .signalDescription("가격 데이터 " + closePrices.size() + "건 (최소 20건 필요)")
                    .build();
        }

        // 기술적 지표 계산
        TechnicalIndicatorsDto indicators = technicalIndicatorService.calculate(closePrices);

        // RSI 상태 변환
        String rsiStatus = indicators.getRsiStatus() != null ? indicators.getRsiStatus().getLabel() : "알 수 없음";
        boolean isRsiOversold = indicators.getRsi14() != null &&
                indicators.getRsi14().compareTo(new BigDecimal("30")) <= 0;
        boolean isRsiOverbought = indicators.getRsi14() != null &&
                indicators.getRsi14().compareTo(new BigDecimal("70")) >= 0;

        // 볼린저 밴드 계산
        TechnicalIndicatorService.BollingerBandsResult bbResult =
                technicalIndicatorService.calculateBollingerBands(closePrices);

        // MFI 계산 (OHLCV 데이터가 있는 경우)
        TechnicalIndicatorService.MfiResult mfiResult = null;
        if (ohlcvData != null && !ohlcvData.isEmpty()) {
            // KIS API OhlcvData → TechnicalIndicatorService OhlcvData 변환
            List<TechnicalIndicatorService.OhlcvData> convertedOhlcv = ohlcvData.stream()
                    .map(d -> new TechnicalIndicatorService.OhlcvData(
                            d.getOpen(), d.getHigh(), d.getLow(), d.getClose(), d.getVolume()))
                    .collect(Collectors.toList());
            mfiResult = technicalIndicatorService.calculateMFI(convertedOhlcv);
        }

        // 종합 신호 변환
        String overallSignal = indicators.getOverallSignal() != null ?
                indicators.getOverallSignal().getLabel() : "중립";

        // 점수 계산 (볼린저 밴드 & MFI 반영)
        int score = calculateTechnicalScore(indicators, bbResult, mfiResult);
        String assessment = score >= 60 ? "매수 신호" : score <= 40 ? "매도 신호" : "중립";

        // 신호 설명 업데이트
        String signalDesc = generateEnhancedSignalDescription(indicators, bbResult, mfiResult);

        return TechnicalAnalysisDto.builder()
                .isArrangedUp(indicators.getIsArrangedUp())
                .isAboveMa20(indicators.getIsAboveMa20())
                .isAboveMa60(indicators.getIsAboveMa60())
                .isGoldenCross(indicators.getIsGoldenCross())
                .isDeadCross(indicators.getIsDeadCross())
                // 지표 바의 "20일선" 칸이 읽는 값 — 이 줄이 없어 어느 종목에서나 '-' 였다(2026-08-28)
                .disparity20(indicators.getDisparity20())
                .basisDate(basisDate)
                .basisFinal(SignalD3EvaluationService.isBarFinal(basisDate, java.time.LocalDateTime.now(java.time.ZoneId.of("Asia/Seoul")), marketCalendar))
                .rsi14(indicators.getRsi14())
                .rsiStatus(rsiStatus)
                .isRsiOversold(isRsiOversold)
                .isRsiOverbought(isRsiOverbought)
                // 볼린저 밴드
                .upperBand(bbResult != null ? bbResult.getUpperBand() : null)
                .middleBand(bbResult != null ? bbResult.getMiddleBand() : null)
                .lowerBand(bbResult != null ? bbResult.getLowerBand() : null)
                .bandWidth(bbResult != null ? bbResult.getBandWidth() : null)
                .isSqueeze(bbResult != null ? bbResult.getIsSqueeze() : null)
                .isBreakout(bbResult != null ? bbResult.getIsBreakout() : null)
                // MFI
                .mfiScore(mfiResult != null ? mfiResult.getMfiScore() : null)
                .mfiStatus(mfiResult != null && mfiResult.getMfiStatus() != null ?
                        mfiResult.getMfiStatus().getLabel() : null)
                // 종합
                .overallSignal(overallSignal)
                .buySignalStrength(score)
                .signalDescription(signalDesc)
                .score(score)
                .assessment(assessment)
                .build();
    }

    private static List<BigDecimal> closesOf(List<StockPriceHistory> bars) {
        return bars.stream().map(StockPriceHistory::getClosePrice)
                .filter(p -> p != null && p.compareTo(BigDecimal.ZERO) > 0).collect(Collectors.toList());
    }

    private static List<KoreaInvestmentService.OhlcvData> ohlcvOf(List<StockPriceHistory> bars) {
        return bars.stream().map(h -> new KoreaInvestmentService.OhlcvData(h.getOpenPrice(), h.getHighPrice(), h.getLowPrice(),
                h.getClosePrice(), h.getVolume())).collect(Collectors.toList());
    }

    /**
     * 기술적 점수 계산 (볼린저 밴드 & MFI 포함)
     */
    private int calculateTechnicalScore(TechnicalIndicatorsDto indicators,
                                         TechnicalIndicatorService.BollingerBandsResult bbResult,
                                         TechnicalIndicatorService.MfiResult mfiResult) {
        int score = indicators.getBuySignalStrength() != null ? indicators.getBuySignalStrength() : 50;

        // 볼린저 밴드 가산점
        if (bbResult != null) {
            // 스퀴즈 상태 (에너지 응축) +5
            if (Boolean.TRUE.equals(bbResult.getIsSqueeze())) {
                score += 5;
            }
            // 상단 돌파 +10 (강한 상승 신호)
            if (Boolean.TRUE.equals(bbResult.getIsBreakout())) {
                score += 10;
            }
        }

        // MFI 가산점
        if (mfiResult != null && mfiResult.getMfiScore() != null) {
            BigDecimal mfi = mfiResult.getMfiScore();
            // MFI 침체 (20 이하): 매수 기회 +10
            if (mfi.compareTo(new BigDecimal("20")) <= 0) {
                score += 10;
            }
            // MFI 과열 (80 이상): 매도 신호 -5
            else if (mfi.compareTo(new BigDecimal("80")) >= 0) {
                score -= 5;
            }
        }

        return Math.max(0, Math.min(100, score));
    }

    /**
     * 향상된 신호 설명 생성 (볼린저 밴드 & MFI 포함)
     */
    private String generateEnhancedSignalDescription(TechnicalIndicatorsDto indicators,
                                                      TechnicalIndicatorService.BollingerBandsResult bbResult,
                                                      TechnicalIndicatorService.MfiResult mfiResult) {
        List<String> signals = new ArrayList<>();

        // 기존 신호
        if (Boolean.TRUE.equals(indicators.getIsGoldenCross())) {
            signals.add("골든크로스");
        }
        if (Boolean.TRUE.equals(indicators.getIsDeadCross())) {
            signals.add("데드크로스");
        }
        if (Boolean.TRUE.equals(indicators.getIsArrangedUp())) {
            signals.add("정배열");
        }
        if (Boolean.TRUE.equals(indicators.getIsArrangedDown())) {
            signals.add("역배열");
        }

        // RSI
        if (indicators.getRsi14() != null) {
            if (indicators.getRsi14().compareTo(new BigDecimal("70")) >= 0) {
                signals.add("RSI 과열");
            } else if (indicators.getRsi14().compareTo(new BigDecimal("30")) <= 0) {
                signals.add("RSI 침체");
            }
        }

        // 볼린저 밴드
        if (bbResult != null) {
            if (Boolean.TRUE.equals(bbResult.getIsSqueeze())) {
                signals.add("볼린저 밴드 폭 좁아짐");
            }
            if (Boolean.TRUE.equals(bbResult.getIsBreakout())) {
                signals.add("볼린저 밴드 상단 돌파");
            }
        }

        // MFI
        if (mfiResult != null && mfiResult.getMfiStatus() != null) {
            switch (mfiResult.getMfiStatus()) {
                case OVERBOUGHT:
                    signals.add("MFI 과열");
                    break;
                case OVERSOLD:
                    signals.add("MFI 침체");
                    break;
                default:
                    break;
            }
        }

        if (signals.isEmpty()) {
            return "특이 신호 없음";
        }

        return String.join(" / ", signals);
    }

    /**
     * 재무 건전성 점수 계산
     */
    private int calculateFinancialScore(BigDecimal operatingMargin, BigDecimal roe,
                                         BigDecimal debtRatio, boolean hasOneTimeGainWarning) {
        int score = 50;

        // 영업이익률
        if (operatingMargin != null) {
            if (operatingMargin.compareTo(new BigDecimal("15")) > 0) score += 20;
            else if (operatingMargin.compareTo(new BigDecimal("10")) > 0) score += 15;
            else if (operatingMargin.compareTo(new BigDecimal("5")) > 0) score += 10;
            else if (operatingMargin.compareTo(BigDecimal.ZERO) > 0) score += 5;
            else score -= 10;
        }

        // ROE
        if (roe != null) {
            if (roe.compareTo(new BigDecimal("15")) > 0) score += 15;
            else if (roe.compareTo(new BigDecimal("10")) > 0) score += 10;
            else if (roe.compareTo(new BigDecimal("5")) > 0) score += 5;
            else if (roe.compareTo(BigDecimal.ZERO) < 0) score -= 15;
        }

        // 부채비율
        if (debtRatio != null) {
            if (debtRatio.compareTo(new BigDecimal("50")) < 0) score += 10;
            else if (debtRatio.compareTo(new BigDecimal("100")) < 0) score += 5;
            else if (debtRatio.compareTo(new BigDecimal("200")) > 0) score -= 15;
        }

        // 일회성 이익 경고
        if (hasOneTimeGainWarning) {
            score -= 20;
        }

        return Math.max(0, Math.min(100, score));
    }

    /**
     * 수급 점수 계산 (기존 - deprecated)
     */
    @Deprecated
    private int calculateSupplyDemandScore(boolean isForeignBuying, boolean isInstitutionBuying,
                                            int foreignBuyDays, int institutionBuyDays) {
        return calculateSupplyDemandScoreV2(
                isForeignBuying ? BigDecimal.ONE : BigDecimal.ONE.negate(),
                isInstitutionBuying ? BigDecimal.ONE : BigDecimal.ONE.negate(),
                foreignBuyDays, institutionBuyDays, 0, 0
        );
    }

    /**
     * 수급 점수 계산 V2 - 매도 시 감점 강화 (뇌동매매 방지)
     *
     * 점수 기준:
     * - 50점 기준
     * - 순매수: +15점 기본 + 매수일*3점
     * - 순매도: -20점 기본 - 매도일*4점 (강화!)
     * - 동반매도: 추가 -15점 (강화!)
     * - 대량매도(100억 이상): 추가 -10점
     */
    private int calculateSupplyDemandScoreV2(BigDecimal foreignNet, BigDecimal institutionNet,
                                              int foreignBuyDays, int institutionBuyDays,
                                              int foreignSellDays, int institutionSellDays) {
        int score = 50;  // 기준점
        BigDecimal BILLION_100 = new BigDecimal("100");  // 100억 — 순매수 금액은 억원 단위(예전 1e10 은 원 단위라 이 페널티가 한 번도 안 걸렸다)

        // 외국인 수급
        if (foreignNet.compareTo(BigDecimal.ZERO) > 0) {
            // 순매수: 가점
            score += 15;
            score += foreignBuyDays * 3;
        } else if (foreignNet.compareTo(BigDecimal.ZERO) < 0) {
            // 순매도: 감점 강화!
            score -= 20;  // 기본 감점 (15→20)
            score -= foreignSellDays * 4;  // 매도일 페널티 강화 (3→4)

            // 대량 매도 추가 페널티 (100억 이상)
            if (foreignNet.abs().compareTo(BILLION_100) > 0) {
                score -= 10;
            }
        }

        // 기관 수급
        if (institutionNet.compareTo(BigDecimal.ZERO) > 0) {
            // 순매수: 가점
            score += 15;
            score += institutionBuyDays * 3;
        } else if (institutionNet.compareTo(BigDecimal.ZERO) < 0) {
            // 순매도: 감점 강화!
            score -= 20;  // 기본 감점 (15→20)
            score -= institutionSellDays * 4;  // 매도일 페널티 강화 (3→4)

            // 대량 매도 추가 페널티 (100억 이상)
            if (institutionNet.abs().compareTo(BILLION_100) > 0) {
                score -= 10;
            }
        }

        // 동반 매도 추가 페널티 강화!
        if (foreignNet.compareTo(BigDecimal.ZERO) < 0 && institutionNet.compareTo(BigDecimal.ZERO) < 0) {
            score -= 15;  // 동반 매도 시 추가 감점 (10→15)
        }

        return Math.max(0, Math.min(100, score));
    }

    /**
     * 종합 점수 계산
     */
    private int calculateOverallScore(FinancialHealthDto financial, SupplyDemandDto supply, TechnicalAnalysisDto technical) {
        // 가중 평균: 재무 30%, 수급 35%, 기술적 35%
        double weightedScore = financial.getScore() * 0.3 +
                              supply.getScore() * 0.35 +
                              technical.getScore() * 0.35;

        return (int) Math.round(weightedScore);
    }

    /**
     * 종합 의견 레벨 결정
     */
    private VerdictLevel determineVerdictLevel(int overallScore, int warningCount) {
        // 경고가 많으면 레벨 다운
        int adjustedScore = overallScore - (warningCount * 10);

        if (adjustedScore >= 75) {
            return VerdictLevel.STRONG_BUY;
        } else if (adjustedScore >= 60) {
            return VerdictLevel.BUY;
        } else if (adjustedScore >= 45) {
            return VerdictLevel.NEUTRAL;
        } else if (adjustedScore >= 30) {
            return VerdictLevel.CAUTION;
        } else {
            return VerdictLevel.AVOID;
        }
    }

    /**
     * KIS API에서 조회한 일봉 데이터를 DB에 저장
     * - 중복 방지: 이미 존재하는 날짜는 스킵
     * - OhlcvData.tradeDate 사용 (KIS API stck_bsop_date 필드에서 추출)
     */
    /**
     * 특정 종목의 일봉 데이터를 KIS API에서 가져와 DB에 저장
     * 이중 수집 방지: 진행 중인 종목은 스킵
     */
    private final Set<String> collectingStocks = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** 이 프로세스에서 값이 달라 다시 쓴 봉 수(누적) — 아침 갱신이 저녁 값을 실제로 고쳤는지 센다. */
    private final java.util.concurrent.atomic.AtomicLong correctedBars = new java.util.concurrent.atomic.AtomicLong();

    public long correctedBarCount() {
        return correctedBars.get();
    }

    public void collectPriceHistory(String stockCode) {
        tryCollectPriceHistory(stockCode);
    }

    /**
     * {@link #collectPriceHistory} 와 같고, KIS 가 봉을 돌려줬는지를 알려준다(2026-11-19).
     *
     * <p>false = 조회 실패·빈 응답(예: KIS '호출 후처리(MCI전송) 오류'). 다른 스레드가 같은 종목을 받는 중이면 true(그쪽이 받는다).
     * 일봉 보정 배치가 실패를 '재수집 완료'로 세던 것을 가리려고 만들었다 — 11/19 아침 462종목 중 144종목이 실패했는데 완료 로그는 462 였다.
     */
    public boolean tryCollectPriceHistory(String stockCode) {
        if (!collectingStocks.add(stockCode)) {
            return true; // 이미 수집 중 — 그쪽이 받는다
        }
        try {
            List<KoreaInvestmentService.OhlcvData> ohlcv = koreaInvestmentService.getDailyOhlcv(stockCode, 60);
            if (ohlcv != null && !ohlcv.isEmpty()) {
                savePriceHistoryToDb(stockCode, ohlcv);
                return true;
            }
            return false;
        } catch (Exception e) {
            log.debug("일봉 수집 실패 {}: {}", stockCode, e.getMessage());
            return false;
        } finally {
            collectingStocks.remove(stockCode);
        }
    }

    /**
     * 날짜 범위 일봉 수집 결과(2026-09-17). {@code bars} 는 KIS 가 <b>실제로 돌려준</b> 봉 — 호출부는
     * "필요한 날짜가 응답에 있는가"를 이걸로 판단하고, DB 의 옛 봉과 섞지 않는다.
     *
     * @param alreadyCollecting 다른 스레드가 같은 종목을 수집 중이라 건너뜀(받은 것 없음)
     * @param bars              응답 봉(빈 목록 = 빈 응답/실패)
     * @param persisted         저장(신규+갱신)된 행 수
     */
    public record CollectResult(boolean alreadyCollecting, List<KoreaInvestmentService.OhlcvData> bars, int persisted) {
        public static CollectResult busy() { return new CollectResult(true, List.of(), 0); }
    }

    /**
     * 날짜 범위 일봉 수집 — <b>응답 봉을 그대로 돌려주고, 저장 실패는 호출부로 올린다</b>(2026-09-17).
     *
     * <p>{@link #collectPriceHistory} 는 실패를 삼키고 빈 응답·수집 중에도 그냥 반환해서, 호출부가
     * "봉을 새로 받은 뒤 평가한다"를 보장할 수 없었다. 저장 실패도 삼켰다(savePriceHistoryToDb 의
     * catch). 이 메서드는 ① 받은 봉 목록을 돌려주고(개수가 아니라 <b>어느 날짜가 왔는지</b>를 호출부가
     * 본다) ② 저장 예외를 그대로 던진다(DataAccessException 등) ③ KIS 예외도 삼키지 않는다.
     */
    public CollectResult collectPriceHistoryRange(String stockCode, LocalDate start, LocalDate end) {
        if (!collectingStocks.add(stockCode)) {
            return CollectResult.busy();
        }
        try {
            List<KoreaInvestmentService.OhlcvData> ohlcv = koreaInvestmentService.getDailyOhlcvRange(stockCode, start, end);
            if (ohlcv == null || ohlcv.isEmpty()) return new CollectResult(false, List.of(), 0);
            int persisted = persistBarsStrict(stockCode, ohlcv);
            return new CollectResult(false, List.copyOf(ohlcv), persisted);
        } finally {
            collectingStocks.remove(stockCode);
        }
    }

    /**
     * 그 날의 일봉이 마감으로 확정됐는가 — 순수 함수(2026-10-07). 기준은 D+3 평가와 같은
     * {@link SignalD3EvaluationService#lastSettledTradingDay}(KRX 15:40 + 30분) 한 곳. 날짜를 모르면 확정으로 보지 않는다.
     */
    static boolean isSettledBar(LocalDate tradeDate, LocalDate lastSettledDay) {
        return tradeDate != null && lastSettledDay != null && !tradeDate.isAfter(lastSettledDay);
    }

    /** 기존 호출부용 — 실패를 삼킨다(동작 불변). 새 코드는 {@link #collectPriceHistoryRange} 를 쓸 것. */
    private void savePriceHistoryToDb(String stockCode, List<KoreaInvestmentService.OhlcvData> ohlcvData) {
        try {
            persistBarsStrict(stockCode, ohlcvData);
        } catch (Exception e) {
            log.error("종목 {} 일봉 데이터 저장 실패: {}", stockCode, e.getMessage());
        }
    }

    /** 일봉 업서트 — 예외를 던진다. 반환 = 신규+갱신 행 수. */
    private int persistBarsStrict(String stockCode, List<KoreaInvestmentService.OhlcvData> ohlcvData) {
        {
            LocalDate today = LocalDate.now();
            // 마감이 확정된 마지막 거래일 — 그보다 뒤 날짜(장 시작 전·장중의 '오늘' 형성 봉)는 저장하지 않는다(2026-10-07).
            // 예전엔 09시 종합추천 계산이 받은 형성 봉(09:0x 값)이 그날 하루 '오늘 종가'로 기술 채점에 쓰였고, 18:30 보정(하루 상한)에서
            // 빠진 종목은 다음 날 '어제 종가'로도 남았다. 확정된 날의 봉은 그날 장 마감 뒤나 다음 날 수집이 저장한다.
            LocalDate settledDay = SignalD3EvaluationService.lastSettledTradingDay(
                    java.time.LocalDateTime.now(java.time.ZoneId.of("Asia/Seoul")), marketCalendar);
            int savedCount = 0;
            int updatedCount = 0;
            int skippedCount = 0;
            int unsettledCount = 0;
            int fallbackIndex = 0;

            // 종목명 1회 조회: stock_price → 하드코딩 맵 → null
            String stockName = stockPriceRepository.findTopByStockCodeOrderByFetchedAtDesc(stockCode)
                    .map(p -> p.getStockName())
                    .filter(n -> n != null && !n.isBlank())
                    .orElseGet(() -> StockNameResolver.getName(stockCode));

            for (int i = 0; i < ohlcvData.size(); i++) {
                KoreaInvestmentService.OhlcvData data = ohlcvData.get(i);
                // API에서 제공한 거래일자 사용, 없으면 인덱스로 추정
                LocalDate tradeDate = data.getTradeDate();
                if (tradeDate == null) {
                    // 폴백: 인덱스로 날짜 추정 (영업일만)
                    tradeDate = today.minusDays(fallbackIndex);
                    while (tradeDate.getDayOfWeek().getValue() >= 6) {
                        tradeDate = tradeDate.minusDays(1);
                    }
                    fallbackIndex++;
                }

                // 마감 전 날짜의 봉은 저장하지 않는다 — 확정되면 그때 받는다
                if (!isSettledBar(tradeDate, settledDay)) {
                    unsettledCount++;
                    continue;
                }

                // 유효한 데이터만 저장
                if (data.getClose() == null || data.getClose().compareTo(BigDecimal.ZERO) <= 0) {
                    continue;
                }

                // 기존 행 조회 후 upsert 판정 (P2-19 ①) — "존재하면 스킵"이면 장중 수집된 당일 미확정 봉이
                // 영구 확정돼 RSI/MA/5일누적이 오염된다. 당일 봉은 항상 최신화, 과거 봉은 값이 다를 때만.
                StockPriceHistory existing = stockPriceHistoryRepository
                        .findByStockCodeAndTradeDate(stockCode, tradeDate).orElse(null);
                DailyBarUpsertRule.Bar fresh = new DailyBarUpsertRule.Bar(
                        data.getOpen(), data.getHigh(), data.getLow(), data.getClose(), data.getVolume());
                if (!DailyBarUpsertRule.shouldWrite(existing, fresh, tradeDate, today)) {
                    skippedCount++;
                    continue;
                }

                // 전일 대비 등락률 — 리스트는 최신순이라 다음 원소가 직전 거래일. 직전 종가가 없으면
                // null 유지(§4c). 기존엔 changeRate 를 아예 안 실어 낙폭과대 트랙의 "당일 양봉(+3)"
                // 판정이 영구 null 로 죽어 있었다(2026-07-28).
                BigDecimal changeRate = null;
                if (i + 1 < ohlcvData.size()) {
                    BigDecimal prevClose = ohlcvData.get(i + 1).getClose();
                    if (prevClose != null && prevClose.signum() > 0) {
                        changeRate = data.getClose().subtract(prevClose)
                                .multiply(BigDecimal.valueOf(100))
                                .divide(prevClose, 2, RoundingMode.HALF_UP);
                    }
                }

                // 기존 행이 있으면 id 를 물려 UPDATE (UNIQUE(stockCode, tradeDate) 충돌 방지).
                StockPriceHistory history = StockPriceHistory.builder()
                        .id(existing != null ? existing.getId() : null)
                        .stockCode(stockCode)
                        .stockName(stockName)
                        .tradeDate(tradeDate)
                        .openPrice(data.getOpen())
                        .highPrice(data.getHigh())
                        .lowPrice(data.getLow())
                        .closePrice(data.getClose())
                        .volume(data.getVolume())
                        .changeRate(changeRate)
                        .dataSource("KIS")
                        .build();
                if (existing != null) {
                    history.setCreatedAt(existing.getCreatedAt());   // 최초 수집 시각 보존
                    updatedCount++;
                } else {
                    savedCount++;
                }
                stockPriceHistoryRepository.save(history);
            }

            // 종목별 줄은 DEBUG — 09시 종합추천(600여 종목)·18:30 일봉 보정(400) 같은 회차 안에서 불린다(§5, 2026-10-07).
            // 회차 요약은 호출부가 한 줄로 남긴다.
            log.debug("종목 {} 일봉 데이터 저장 완료 - 신규: {}, 갱신: {}, 스킵(동일): {}, 마감 전 제외: {}",
                    stockCode, savedCount, updatedCount, skippedCount, unsettledCount);
            correctedBars.addAndGet(updatedCount);
            return savedCount + updatedCount;
        }
    }

    /**
     * 빈 진단 결과 생성
     */
    private StockDiagnosisDto createEmptyDiagnosis(String stockCode) {
        return StockDiagnosisDto.builder()
                .stockCode(stockCode)
                .stockName(fetchStockNameFallback(stockCode))
                .diagnosisDate(LocalDate.now())
                .verdict("분석 불가")
                .verdictLevel(VerdictLevel.NEUTRAL)
                .overallScore(null)   // 모름 — 예전 0 은 화면에 '진단 점수 0 · 위험'·'종합 점수: 0점'으로 보였다(2026-10-19)
                .warnings(List.of("재무 데이터가 없습니다. 먼저 데이터를 수집해주세요."))
                .positives(new ArrayList<>())
                .build();
    }

    /**
     * 종목명 폴백 조회 (코드가 아닌 한글 이름 반환)
     * - KIS API 조회 → DB 조회 → 주요 종목 맵 순서로 시도
     */
    private String fetchStockNameFallback(String stockCode) {
        // 1차: KIS API에서 조회
        try {
            com.fasterxml.jackson.databind.JsonNode response = koreaInvestmentService.getStockPrice(stockCode);
            if (response != null && response.has("output")) {
                com.fasterxml.jackson.databind.JsonNode output = response.get("output");
                String name = output.has("hts_kor_isnm") ? output.get("hts_kor_isnm").asText() : null;
                if (name != null && !name.isEmpty() && !name.equals(stockCode)) {
                    return name;
                }
            }
        } catch (Exception e) {
            log.debug("KIS API 종목명 조회 실패 [{}]: {}", stockCode, e.getMessage());
        }

        // 2차: 주요 종목 맵에서 조회
        return StockNameResolver.getNameOrDefault(stockCode, stockCode);
    }
}
