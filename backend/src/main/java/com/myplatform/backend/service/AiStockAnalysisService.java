package com.myplatform.backend.service;

import com.myplatform.backend.aspect.ScheduledJobRun;
import com.myplatform.backend.dto.AiAnalysisResponseDto;
import com.myplatform.backend.dto.AiStockRecommendationDto;
import com.myplatform.backend.dto.ConsecutiveBuyDto;
import com.myplatform.backend.dto.StockPriceDto;
import com.myplatform.backend.dto.TechnicalIndicatorsDto;
import com.myplatform.backend.entity.InvestorDailyTrade;
import com.myplatform.backend.entity.StockFinancialData;
import com.myplatform.backend.entity.StockPriceHistory;
import com.myplatform.backend.repository.InvestorDailyTradeRepository;
import com.myplatform.backend.repository.StockFinancialDataRepository;
import com.myplatform.backend.repository.StockPriceHistoryRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * AI 주식 분석 서비스
 * - 종합 점수 계산 (기술적 분석 + 수급 분석 + 기본적 분석)
 * - AI 4대장 앙상블 시뮬레이션
 * - 단기/중장기 TOP PICK 추천
 * - 텔레그램 알림 (점수 90 이상)
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class AiStockAnalysisService {

    private final InvestorDailyTradeRepository investorDailyTradeRepository;
    private final StockFinancialDataRepository stockFinancialDataRepository;
    private final StockPriceHistoryRepository stockPriceHistoryRepository;
    private final InvestorTradeService investorTradeService;
    private final StockPriceService stockPriceService;
    private final TelegramNotificationService telegramService;
    private final MarketTimingService marketTimingService;
    private final GeminiService geminiService;
    private final RedisCacheService redisCacheService;
    private final TechnicalIndicatorService technicalIndicatorService;
    // 시그널 적중률 — phase 24 통합. ObjectProvider 로 안전 주입.
    private final org.springframework.beans.factory.ObjectProvider<SignalOutcomeService> signalOutcomeProvider;
    private final MarketCalendarService marketCalendar;   // 휴장일 게이트(2026-10-07)

    /** 이름을 올린 종목의 최근 위험 공시 한 줄(§4b.9, 2026-12-24) — 표시 전용. 없으면(단위 테스트) 붙이지 않는다. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RiskManagementService riskManagementService;

    // 분석 결과 캐시
    private volatile AiAnalysisResponseDto cachedAnalysis;
    /** 이 시각이 지나면 조회 때 다시 분석한다 — null 이면 아직 한 번도 안 돌았다. */
    private volatile LocalDateTime nextAnalysisAt;
    private volatile boolean onHold;               // 시세가 모자라 미룬 상태 — 로그는 상태가 바뀔 때만(§5.9)

    private static final int REFRESH_MINUTES = 60;
    private static final int RETRY_MINUTES = 10;
    /** 마지막으로 성립한 결과의 사본 — 저녁 배포로 재시작해도 그날 결과가 남게(Redis, 값의 날짜는 {@link #ifCurrent} 가 본다). */
    private static final String LAST_RESULT_KEY = "last";
    private static final java.time.Duration LAST_RESULT_TTL = java.time.Duration.ofDays(6);

    // 점수 가중치 (TA = DB 일봉 캐시 기반. 데이터 부족 종목은 점수 50으로 폴백되므로 영향 안전)
    private static final double TECHNICAL_WEIGHT = 0.15;   // 기술적 분석 15%
    private static final double SUPPLY_WEIGHT = 0.50;      // 수급 분석 50%
    private static final double FUNDAMENTAL_WEIGHT = 0.35; // 기본적 분석 35%

    // TA 계산을 위한 최소 일봉 데이터 (RSI 14 + 여유분)
    private static final int MIN_DAYS_FOR_TA = 30;
    // TA 계산용 일봉 조회 개수
    private static final int TA_LOOKBACK_DAYS = 60;

    // 텔레그램 알림 임계값
    private static final int ALERT_SCORE_THRESHOLD = 90;

    /**
     * 오늘 이미 알린 TOP PICK('유형:종목' → 날짜) — 같은 날 한 번만(2026-10-07). 분석은 9·12·15시 크론 말고도 2분 워머가 결과가
     * 1시간 지나면 다시 돌려 같은 종목이 장중 매시간 다시 나갈 수 있었다. 프로세스 메모리라 재시작하면 그날 한 번 더 나갈 수 있다.
     */
    private final Map<String, LocalDate> alertedToday = new java.util.concurrent.ConcurrentHashMap<>();

    /** 오늘 처음이면 기록하고 true — 순수(맵만 바꾼다). 지난 날 기록은 지운다(맵이 날마다 자라지 않게). */
    static boolean shouldAlert(Map<String, LocalDate> alerted, String key, LocalDate today) {
        if (today.equals(alerted.get(key))) return false;
        alerted.entrySet().removeIf(e -> !today.equals(e.getValue()));
        alerted.put(key, today);
        return true;
    }

    /** 알림의 현재가 줄 — 등락률을 모르면 '(0.00%)'(보합)로 쓰지 않고 뺀다(2026-10-07, §4c). 순수. */
    static String priceLine(java.math.BigDecimal price, java.math.BigDecimal changeRate) {
        String priceStr = price != null ? String.format("%,.0f원", price) : "N/A";
        if (changeRate == null) return "💰 현재가: <b>" + priceStr + "</b>";
        String sign = changeRate.signum() >= 0 ? "+" : "";
        return "💰 현재가: <b>" + priceStr + "</b> (" + sign + String.format("%.2f", changeRate) + "%)";
    }

    /**
     * AI 분석 결과 조회 (캐시된 데이터 반환).
     *
     * Redis L2 → 내부 메모리 캐시 → 즉시 재계산 순으로 fallback.
     * 워머(MarketCacheWarmerService) 가 2분마다 Redis 를 갱신하므로 평시에는
     * Redis HIT 로 끝나고 KIS / 무거운 계산은 안 탐. 프론트 트래픽과 계산 경로 분리.
     */
    public AiAnalysisResponseDto getAnalysis() {
        // 1) Redis L2 우선
        AiAnalysisResponseDto l2 = redisCacheService.get(
                MarketCacheWarmerService.getCacheAiStrategy(), "snapshot",
                AiAnalysisResponseDto.class);
        if (l2 != null) {
            return l2;
        }
        return getComputedAnalysis();
    }

    /**
     * 워머 전용 — Redis 를 거치지 않는 메모리 결과(1시간 넘었으면 다시 계산)(2026-10-03). 예전 워머는 위 getAnalysis(Redis 우선)를
     * 읽어 같은 값을 다시 put 해 TTL 이 계속 연장됐다 — 9·12·15시 정기 분석이 돌아도 화면엔 그날 첫 스냅샷이 남았다.
     */
    public AiAnalysisResponseDto getComputedAnalysis() {
        // 내부 메모리 캐시 (1시간 이내면 재사용). 결과가 없다고 매번 다시 돌지 않는다 — 종합 신호는 종목마다 부른다.
        if (nextAnalysisAt == null || !LocalDateTime.now().isBefore(nextAnalysisAt)) {
            runAnalysis();
        }
        return ifCurrent(cachedAnalysis);
    }

    /**
     * 강제 새로고침
     */
    public AiAnalysisResponseDto refreshAnalysis() {
        runAnalysis();
        return ifCurrent(cachedAnalysis);
    }

    /**
     * 정기 분석 스케줄 (장 시작 전, 장중, 장 마감 후)
     */
    @Scheduled(scheduler = "batchScheduler", cron = "0 0 9,12,15 * * MON-FRI", zone = "Asia/Seoul")
    public void scheduledAnalysis() {
        // 휴장일엔 돌지 않는다(2026-10-07) — 직전 거래일 데이터 그대로라 90점+ 'AI TOP PICK' 텔레그램이 회차마다 같은 내용으로 나간다.
        if (marketCalendar.isMarketClosed()) { log.debug("AI 주식 분석 — 휴장일 스킵"); return; }
        log.info("AI 주식 분석 스케줄 실행");
        runAnalysis();
    }

    /**
     * 시세를 아는 종목이 후보의 5분의 1은 돼야 분석이다(2026-12-28, §4b.11) — 순수. 분석은 KIS 를 부르지 않고 5분 캐시만 읽어서, 캐시가 빈
     * 09:00 정각(0/50)이나 저녁(1~5/50)에 돌면 '추천할 종목이 없다'가 아니라 '모른다'다.
     */
    static boolean enoughPrices(int priced, int candidates) {
        return priced > 0 && priced * 5 >= candidates;
    }

    /** 지금 장(그날 거래 시작 전·휴장일엔 직전 거래일)에 낸 결과만 — 그보다 오래된 것은 모름(null)이다. */
    private AiAnalysisResponseDto ifCurrent(AiAnalysisResponseDto result) {
        if (result == null || result.getAnalyzedAt() == null) return null;
        LocalDateTime now = LocalDateTime.now();
        LocalDate day = now.toLocalDate();
        boolean started = !marketCalendar.isMarketClosed(day) && !now.toLocalTime().isBefore(marketCalendar.tradingStartOf(day));
        LocalDate session = started ? day : marketCalendar.minusTradingDays(day, 1);
        return result.getAnalyzedAt().toLocalDate().isBefore(session) ? null : result;
    }

    /**
     * 분석 실행
     */
    private synchronized void runAnalysis() {
        nextAnalysisAt = LocalDateTime.now().plusMinutes(RETRY_MINUTES);     // 미루거나 실패하면 이만큼 뒤에 다시
        try {
            log.debug("AI 주식 분석 시작...");

            // 1. 연속 순매수 종목 조회
            List<ConsecutiveBuyDto> foreignConsecutive = investorTradeService.getConsecutiveBuyStocks("FOREIGN", 3);
            List<ConsecutiveBuyDto> institutionConsecutive = investorTradeService.getConsecutiveBuyStocks("INSTITUTION", 3);

            // 2. 후보 종목 수집 (연속 순매수 + 최근 거래 상위)
            Set<String> candidateCodes = new HashSet<>();
            foreignConsecutive.forEach(c -> candidateCodes.add(c.getStockCode()));
            institutionConsecutive.forEach(c -> candidateCodes.add(c.getStockCode()));

            // 최근 투자자별 거래 상위 종목 추가 (외국인 + 기관)
            LocalDate today = LocalDate.now();
            LocalDate startDate = today.minusDays(5);
            List<InvestorDailyTrade> foreignTrades = investorDailyTradeRepository
                    .findByInvestorTypeAndDateRange("FOREIGN", startDate, today);
            foreignTrades.stream()
                    .filter(t -> t.getTradeType().equals("BUY"))
                    .map(InvestorDailyTrade::getStockCode)
                    .forEach(candidateCodes::add);

            List<InvestorDailyTrade> institutionTrades = investorDailyTradeRepository
                    .findByInvestorTypeAndDateRange("INSTITUTION", startDate, today);
            institutionTrades.stream()
                    .filter(t -> t.getTradeType().equals("BUY"))
                    .map(InvestorDailyTrade::getStockCode)
                    .forEach(candidateCodes::add);

            // 최대 50개로 제한
            List<String> stockCodes = candidateCodes.stream()
                    .limit(50)
                    .collect(Collectors.toList());

            log.debug("분석 대상 종목 수: {}", stockCodes.size());

            // 3. 주가 데이터 캐시에서 일괄 조회 (API 호출 없이)
            Map<String, StockPriceDto> priceMap = stockPriceService.getStockPricesFromCacheOnly(stockCodes);
            log.debug("캐시된 주가 데이터: {}/{}개", priceMap.size(), stockCodes.size());
            if (!enoughPrices(priceMap.size(), stockCodes.size())) {
                if (cachedAnalysis == null) {
                    cachedAnalysis = redisCacheService.get(
                            MarketCacheWarmerService.getCacheAiStrategy(), LAST_RESULT_KEY, AiAnalysisResponseDto.class);
                }
                if (!onHold) {
                    AiAnalysisResponseDto kept = ifCurrent(cachedAnalysis);
                    log.info("AI 분석 보류 — 시세를 아는 종목 {}/{}, {} ({}분마다 다시)", priceMap.size(), stockCodes.size(),
                            kept == null ? "앞 결과 없음(모름)" : "앞 결과 유지 " + kept.getAnalyzedAt().withNano(0), RETRY_MINUTES);
                }
                onHold = true;
                return;
            }

            // 4. 각 종목 분석 (캐시된 데이터만 사용)
            Map<String, ConsecutiveBuyDto> foreignMap = foreignConsecutive.stream()
                    .collect(Collectors.toMap(ConsecutiveBuyDto::getStockCode, c -> c, (a, b) -> a));
            Map<String, ConsecutiveBuyDto> institutionMap = institutionConsecutive.stream()
                    .collect(Collectors.toMap(ConsecutiveBuyDto::getStockCode, c -> c, (a, b) -> a));

            List<AiStockRecommendationDto> allRecommendations = new ArrayList<>();
            int failed = 0;

            for (String stockCode : stockCodes) {
                StockPriceDto priceDto = priceMap.get(stockCode);
                if (priceDto == null) {
                    // 캐시에 없으면 건너뛰기 (API 호출 안함)
                    continue;
                }

                try {
                    AiStockRecommendationDto recommendation = analyzeStockWithPrice(
                            stockCode,
                            priceDto,
                            foreignMap.get(stockCode),
                            institutionMap.get(stockCode)
                    );
                    if (recommendation != null && recommendation.getTotalScore() > 50) {
                        allRecommendations.add(recommendation);
                        // 시그널 적중률 추적 — 90+ 점만 AI_STRONG, 70+ 는 AI_BUY (phase 24).
                        recordAiSignal(recommendation, priceDto);
                    }
                } catch (Exception e) {
                    log.warn("종목 분석 실패: {} - {}", stockCode, e.getMessage());
                    failed++;
                }
            }
            ScheduledJobRun.markFailedIfMost("AI 종목 분석", failed, priceMap.size());

            // 4. 점수순 정렬
            allRecommendations.sort((a, b) -> b.getTotalScore().compareTo(a.getTotalScore()));

            // 5. 단기/중장기 TOP PICK 분류
            List<AiStockRecommendationDto> shortTermPicks = new ArrayList<>();
            List<AiStockRecommendationDto> longTermPicks = new ArrayList<>();

            for (AiStockRecommendationDto rec : allRecommendations) {
                if (rec.getShortTermScore() >= rec.getLongTermScore()) {
                    if (shortTermPicks.size() < 5) {
                        rec.setType("short");
                        shortTermPicks.add(rec);
                    }
                } else {
                    if (longTermPicks.size() < 5) {
                        rec.setType("long");
                        longTermPicks.add(rec);
                    }
                }
                if (shortTermPicks.size() >= 5 && longTermPicks.size() >= 5) break;
            }

            // 부족한 경우 상위 종목에서 채움
            if (shortTermPicks.size() < 3) {
                for (AiStockRecommendationDto rec : allRecommendations) {
                    if (!shortTermPicks.contains(rec) && shortTermPicks.size() < 3) {
                        rec.setType("short");
                        shortTermPicks.add(rec);
                    }
                }
            }
            if (longTermPicks.size() < 3) {
                for (AiStockRecommendationDto rec : allRecommendations) {
                    if (!longTermPicks.contains(rec) && !shortTermPicks.contains(rec) && longTermPicks.size() < 3) {
                        rec.setType("long");
                        longTermPicks.add(rec);
                    }
                }
            }

            // 6. 상위 3개 종목만 Gemini AI로 요약 보강 (Rate Limit 방지)
            enhanceTopPicksWithAi(shortTermPicks, 3);
            enhanceTopPicksWithAi(longTermPicks, 3);

            // 7. 시장 지표 조회
            AiAnalysisResponseDto.MarketIndicators marketIndicators = getMarketIndicators();

            // 8. AI 앙상블 정보 생성
            // AI 4대장(GPT·Claude·Gemini·Deepseek) 점수는 평균에 난수를 더해 지어낸 값이었다 — 내보내지 않는다(2026-10-03, §4c)
            AiAnalysisResponseDto.AiEnsembleInfo ensembleInfo = null;

            // 9. 결과 저장
            cachedAnalysis = AiAnalysisResponseDto.builder()
                    .shortTermPicks(shortTermPicks)
                    .longTermPicks(longTermPicks)
                    .marketIndicators(marketIndicators)
                    .ensembleInfo(ensembleInfo)
                    .analyzedAt(LocalDateTime.now())
                    .build();
            nextAnalysisAt = LocalDateTime.now().plusMinutes(REFRESH_MINUTES);
            onHold = false;
            redisCacheService.put(MarketCacheWarmerService.getCacheAiStrategy(), LAST_RESULT_KEY, cachedAnalysis, LAST_RESULT_TTL);

            // 10. 고득점 종목 텔레그램 알림
            sendHighScoreAlerts(shortTermPicks, longTermPicks);

            log.info("AI 분석 완료 - 단기: {}개, 중장기: {}개 (시세 {}/{}종목)",
                    shortTermPicks.size(), longTermPicks.size(), priceMap.size(), stockCodes.size());

        } catch (Exception e) {
            log.error("AI 분석 실패: {}", e.getMessage(), e);
            ScheduledJobRun.markFailed("AI 종목 분석", e);
        }
    }

    /**
     * AI 분석 시그널 적중률 추적 (phase 24).
     * - 90+점 → AI_STRONG (풀매수)
     * - 70~89점 → AI_BUY
     * - <70 → 미기록 (관망/매도는 시그널 아님)
     * 같은 (type/stock/date) 중복은 SignalOutcomeService 가 차단.
     */
    private void recordAiSignal(AiStockRecommendationDto rec, StockPriceDto priceDto) {
        try {
            SignalOutcomeService outcome = signalOutcomeProvider.getIfAvailable();
            if (outcome == null) return;
            if (priceDto == null || priceDto.getCurrentPrice() == null
                    || priceDto.getCurrentPrice().signum() <= 0) return;
            int score = rec.getTotalScore() != null ? rec.getTotalScore() : 0;
            String signalType;
            if (score >= 90) signalType = "AI_STRONG";
            else if (score >= 70) signalType = "AI_BUY";
            else return;
            outcome.record(signalType, rec.getStockCode(), rec.getStockName(),
                    score, priceDto.getCurrentPrice());
        } catch (Exception e) {
            ScheduledJobRun.markFailed("AI 시그널 기록", e);   // 분석·화면은 그대로(best-effort)
        }
    }

    /**
     * 개별 종목 분석 (캐시된 주가 데이터 사용)
     */
    private AiStockRecommendationDto analyzeStockWithPrice(String stockCode,
                                                            StockPriceDto priceDto,
                                                            ConsecutiveBuyDto foreignConsec,
                                                            ConsecutiveBuyDto institutionConsec) {
        if (priceDto == null || priceDto.getCurrentPrice() == null) {
            return null;
        }

        // 재무 데이터 조회
        // 미래 날짜(추정치 잔여) 행을 걸러낸 최신 1건 — FinancialRowSynthesizer.excludeFutureDated (2026-09-02)
        Optional<StockFinancialData> financialOpt = FinancialRowSynthesizer.excludeFutureDated(
                        stockFinancialDataRepository.findTop10ByStockCodeOrderByReportDateDesc(stockCode),
                        java.time.LocalDate.now())
                .stream().findFirst();

        // 점수 계산
        AiStockRecommendationDto.ScoreDetails scoreDetails = calculateScoreDetails(
                stockCode, priceDto, foreignConsec, institutionConsec, financialOpt.orElse(null)
        );

        // 기술적 점수 (RSI, MACD, 볼린저, VWAP)
        int technicalScore = calculateTechnicalScore(scoreDetails);

        // 수급 점수 (외국인, 기관 순매수)
        int supplyScore = calculateSupplyScore(scoreDetails);

        // 기본적 점수 (밸류에이션, 수익성)
        int fundamentalScore = calculateFundamentalScore(scoreDetails);

        // 단기 점수 (수급 + TA 모멘텀 중심)
        int shortTermScore = (int) Math.round(
                technicalScore * 0.30 + supplyScore * 0.55 + fundamentalScore * 0.15
        );

        // 중장기 점수 (펀더멘털 중심, TA 비중 작게)
        int longTermScore = (int) Math.round(
                technicalScore * 0.10 + supplyScore * 0.30 + fundamentalScore * 0.60
        );

        // 종합 점수
        int totalScore = (int) Math.round(
                technicalScore * TECHNICAL_WEIGHT +
                supplyScore * SUPPLY_WEIGHT +
                fundamentalScore * FUNDAMENTAL_WEIGHT
        );

        // 의견 결정
        String opinion;
        String opinionClass;
        if (totalScore >= 85) {
            opinion = "풀매수";
            opinionClass = "strong-buy";
        } else if (totalScore >= 70) {
            opinion = "매수";
            opinionClass = "buy";
        } else if (totalScore >= 50) {
            opinion = "관망";
            opinionClass = "hold";
        } else {
            opinion = "매도";
            opinionClass = "sell";
        }

        // AI 코멘트 생성
        String aiSummary = generateAiSummary(priceDto.getStockName(), scoreDetails, totalScore);
        List<String> buyReasons = generateBuyReasons(scoreDetails);
        List<String> riskFactors = generateRiskFactors(scoreDetails);

        return AiStockRecommendationDto.builder()
                .stockCode(stockCode)
                .stockName(priceDto.getStockName())
                .currentPrice(priceDto.getCurrentPrice())
                .changeRate(priceDto.getChangeRate())
                .changePrice(priceDto.getChangePrice())
                .shortTermScore(shortTermScore)
                .longTermScore(longTermScore)
                .totalScore(totalScore)
                .opinion(opinion)
                .opinionClass(opinionClass)
                .aiSummary(aiSummary)
                .buyReasons(buyReasons)
                .riskFactors(riskFactors)
                .scoreDetails(scoreDetails)
                .analyzedAt(LocalDateTime.now())
                .build();
    }

    /**
     * 세부 점수 계산
     */
    private AiStockRecommendationDto.ScoreDetails calculateScoreDetails(
            String stockCode,
            StockPriceDto priceDto,
            ConsecutiveBuyDto foreignConsec,
            ConsecutiveBuyDto institutionConsec,
            StockFinancialData financial) {

        AiStockRecommendationDto.ScoreDetails.ScoreDetailsBuilder builder =
                AiStockRecommendationDto.ScoreDetails.builder();

        // TA 점수: DB 일봉 캐시 기반 계산 (KIS 추가 호출 없음). 데이터 부족 종목은 null 유지.
        enrichTechnicalScores(builder, stockCode, priceDto.getCurrentPrice());

        // 외국인 연속 매수 점수
        if (foreignConsec != null) {
            int days = foreignConsec.getConsecutiveDays();
            builder.foreignerConsecutiveDays(days);
            builder.foreignerNetBuy(foreignConsec.getTotalNetBuyAmount().longValue());
            // 3일: 60점, 5일: 80점, 7일 이상: 100점
            builder.foreignerScore(Math.min(100, 50 + days * 10));
        } else {
            builder.foreignerScore(30);
        }

        // 기관 연속 매수 점수
        if (institutionConsec != null) {
            int days = institutionConsec.getConsecutiveDays();
            builder.institutionConsecutiveDays(days);
            builder.institutionNetBuy(institutionConsec.getTotalNetBuyAmount().longValue());
            builder.institutionScore(Math.min(100, 50 + days * 10));
        } else {
            builder.institutionScore(30);
        }

        // 외국인+기관 동시 연속 매수시 추가 점수
        if (foreignConsec != null && institutionConsec != null) {
            builder.consecutiveBuyScore(95);
        } else if (foreignConsec != null || institutionConsec != null) {
            builder.consecutiveBuyScore(70);
        } else {
            builder.consecutiveBuyScore(40);
        }

        // 기본적 분석 점수
        if (financial != null) {
            // PER 점수 (10 이하 고득점)
            BigDecimal per = financial.getPer();
            if (per != null && per.compareTo(BigDecimal.ZERO) > 0) {
                builder.per(per.doubleValue());
                if (per.compareTo(BigDecimal.valueOf(10)) <= 0) {
                    builder.valuationScore(90);
                } else if (per.compareTo(BigDecimal.valueOf(20)) <= 0) {
                    builder.valuationScore(70);
                } else if (per.compareTo(BigDecimal.valueOf(30)) <= 0) {
                    builder.valuationScore(50);
                } else {
                    builder.valuationScore(30);
                }
            } else {
                builder.valuationScore(40);
            }

            // PBR — 0 은 "저평가"가 아니라 **결측**이다(§4c).
            // stock_financial_data 는 파싱 실패를 0 으로 적는다(parseBigDecimal("")=0) — prod 실측
            // 2026-08-31 기준 당일 1,943행 중 pbr=0 이 128건. 이걸 그대로 넘기면 Gemini 프롬프트에
            // "PBR: 0.00배"가 실려 LLM 이 극도의 저평가로 읽는다. 바로 위 PER 과 같은 가드를 건다.
            // 결측은 null 로 두면 아래 프롬프트 조립이 해당 줄을 통째로 생략한다.
            if (financial.getPbr() != null && financial.getPbr().signum() > 0) {
                builder.pbr(financial.getPbr().doubleValue());
            }

            // 영업이익률 점수
            BigDecimal opMargin = financial.getOperatingMargin();
            if (opMargin != null) {
                builder.operatingMargin(opMargin.doubleValue());
                if (opMargin.compareTo(BigDecimal.valueOf(15)) >= 0) {
                    builder.profitabilityScore(90);
                } else if (opMargin.compareTo(BigDecimal.valueOf(10)) >= 0) {
                    builder.profitabilityScore(75);
                } else if (opMargin.compareTo(BigDecimal.valueOf(5)) >= 0) {
                    builder.profitabilityScore(60);
                } else if (opMargin.compareTo(BigDecimal.ZERO) >= 0) {
                    builder.profitabilityScore(45);
                } else {
                    builder.profitabilityScore(20);  // 적자
                }
            } else {
                builder.profitabilityScore(50);
            }

            // 성장성 점수 (매출/이익 성장률 기반)
            builder.growthScore(calculateGrowthScore(financial.getRevenueGrowth(), financial.getProfitGrowth()));
        } else {
            builder.valuationScore(50);
            builder.profitabilityScore(50);
            builder.growthScore(50);
        }

        return builder.build();
    }

    /**
     * 상위 N개 종목에 대해 Gemini AI 분석 보강
     * - Rate Limit 방지를 위해 제한된 수만 호출
     */
    private void enhanceTopPicksWithAi(List<AiStockRecommendationDto> picks, int maxCount) {
        // 표시용 코멘트라 Gemini 하루 한도의 저우선 예산을 쓴다(2026-10-19) — 소진이면 부르지 않는다(호출 간 2초 대기도 건너뛴다)
        if (!geminiService.lowPriorityCallAllowed()) {
            log.debug("AI 분석 보강 생략 — Gemini 저우선 예산 소진(재료 분류·종목 상세 AI 분석 몫 보존)");
            return;
        }
        int count = 0;
        for (AiStockRecommendationDto stock : picks) {
            if (count >= maxCount) break;
            if (stock.getTotalScore() < 70) continue;  // 70점 이상만

            try {
                String stockData = buildStockDataSummary(stock.getStockName(), stock.getScoreDetails());
                String aiAnalysis = geminiService.analyzeStockRecommendation(stockData);

                if (aiAnalysis != null && !aiAnalysis.isEmpty() &&
                    !aiAnalysis.startsWith("AI 서버") && !aiAnalysis.startsWith("Rate Limit") &&
                    !aiAnalysis.startsWith("분석할")) {
                    stock.setAiSummary(aiAnalysis);
                    count++;
                    log.debug("AI 분석 보강: {} - {}", stock.getStockName(), aiAnalysis.substring(0, Math.min(30, aiAnalysis.length())));
                }

                // Rate Limit 방지를 위해 호출 간 딜레이
                Thread.sleep(2000);
            } catch (Exception e) {
                log.debug("AI 분석 보강 실패: {} - {}", stock.getStockName(), e.getMessage());
            }
        }
    }

    /**
     * 기술적 분석 종합 점수
     */
    private int calculateTechnicalScore(AiStockRecommendationDto.ScoreDetails details) {
        int rsi = details.getRsiScore() != null ? details.getRsiScore() : 50;
        int macd = details.getMacdScore() != null ? details.getMacdScore() : 50;
        int vwap = details.getVwapScore() != null ? details.getVwapScore() : 50;
        int bollinger = details.getBollingerScore() != null ? details.getBollingerScore() : 50;

        return (int) Math.round(rsi * 0.4 + macd * 0.2 + vwap * 0.2 + bollinger * 0.2);
    }

    /**
     * 수급 분석 종합 점수
     */
    private int calculateSupplyScore(AiStockRecommendationDto.ScoreDetails details) {
        int foreigner = details.getForeignerScore() != null ? details.getForeignerScore() : 30;
        int institution = details.getInstitutionScore() != null ? details.getInstitutionScore() : 30;
        int consecutive = details.getConsecutiveBuyScore() != null ? details.getConsecutiveBuyScore() : 40;

        return (int) Math.round(foreigner * 0.4 + institution * 0.4 + consecutive * 0.2);
    }

    /**
     * 기본적 분석 종합 점수
     */
    private int calculateFundamentalScore(AiStockRecommendationDto.ScoreDetails details) {
        int valuation = details.getValuationScore() != null ? details.getValuationScore() : 50;
        int profitability = details.getProfitabilityScore() != null ? details.getProfitabilityScore() : 50;
        int growth = details.getGrowthScore() != null ? details.getGrowthScore() : 50;

        return (int) Math.round(valuation * 0.4 + profitability * 0.35 + growth * 0.25);
    }

    /**
     * TA 점수 채우기 (DB 일봉 캐시 → RSI / 이동평균 / 볼린저)
     * - KIS 추가 호출 없이 stock_price_history 테이블만 읽음
     * - 데이터 30일 미만이면 점수 null 유지 → calculateTechnicalScore에서 50으로 폴백
     */
    private void enrichTechnicalScores(AiStockRecommendationDto.ScoreDetails.ScoreDetailsBuilder builder,
                                        String stockCode,
                                        BigDecimal currentPrice) {
        try {
            List<StockPriceHistory> history = stockPriceHistoryRepository
                    .findByStockCodeOrderByTradeDateDesc(stockCode, PageRequest.of(0, TA_LOOKBACK_DAYS));

            if (history.size() < MIN_DAYS_FOR_TA) {
                return;
            }

            List<BigDecimal> closePrices = history.stream()
                    .map(StockPriceHistory::getClosePrice)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toList());

            if (closePrices.size() < MIN_DAYS_FOR_TA) {
                return;
            }

            TechnicalIndicatorsDto indicators = technicalIndicatorService.calculate(closePrices);
            TechnicalIndicatorService.BollingerBandsResult bb =
                    technicalIndicatorService.calculateBollingerBands(closePrices);

            // RSI 점수
            if (indicators.getRsi14() != null) {
                builder.rsiScore(scoreFromRsi(indicators.getRsi14()));
                builder.rsi(indicators.getRsi14().doubleValue());
            }

            // VWAP 자리에 이동평균 위치 점수 (현재가 vs MA20/MA60 + 정배열/골든크로스)
            builder.vwapScore(scoreFromMovingAverages(indicators));

            // 볼린저밴드 점수
            if (bb != null && currentPrice != null) {
                builder.bollingerScore(scoreFromBollinger(currentPrice, bb));
            }

            // MACD는 미연동 → null 유지 (calculateTechnicalScore에서 50으로 폴백)

        } catch (Exception e) {
            log.debug("TA 점수 계산 실패 [{}]: {}", stockCode, e.getMessage());
        }
    }

    /**
     * RSI → 점수 매핑
     * - 30 이하(과매도): 80 (매수 기회)
     * - 30~40: 70 (반등권)
     * - 40~60: 55 (중립)
     * - 60~70: 45 (약간 과열)
     * - 70 이상(과매수): 25 (진입 부적합)
     */
    private int scoreFromRsi(BigDecimal rsi) {
        double v = rsi.doubleValue();
        if (v <= 30) return 80;
        if (v <= 40) return 70;
        if (v <= 60) return 55;
        if (v <= 70) return 45;
        return 25;
    }

    /**
     * 이동평균 위치 → 점수 (정배열/골든크로스 우대, 역배열 감점)
     */
    private int scoreFromMovingAverages(TechnicalIndicatorsDto ind) {
        int score = 50;
        if (Boolean.TRUE.equals(ind.getIsAboveMa20())) score += 10;
        else if (Boolean.FALSE.equals(ind.getIsAboveMa20())) score -= 10;

        if (Boolean.TRUE.equals(ind.getIsAboveMa60())) score += 10;
        else if (Boolean.FALSE.equals(ind.getIsAboveMa60())) score -= 5;

        if (Boolean.TRUE.equals(ind.getIsArrangedUp())) score += 15;
        if (Boolean.TRUE.equals(ind.getIsArrangedDown())) score -= 15;
        if (Boolean.TRUE.equals(ind.getIsGoldenCross())) score += 10;
        if (Boolean.TRUE.equals(ind.getIsDeadCross())) score -= 10;

        return Math.max(0, Math.min(100, score));
    }

    /**
     * 볼린저밴드 위치 → 점수
     * - 하단 이탈: 80 (반등 기대)
     * - 하단 ~ 중단: 60
     * - 중단 ~ 상단: 50
     * - 상단 돌파: 25 (단기 과열)
     */
    private int scoreFromBollinger(BigDecimal currentPrice, TechnicalIndicatorService.BollingerBandsResult bb) {
        BigDecimal upper = bb.getUpperBand();
        BigDecimal middle = bb.getMiddleBand();
        BigDecimal lower = bb.getLowerBand();
        if (upper == null || middle == null || lower == null) return 50;

        if (currentPrice.compareTo(lower) <= 0) return 80;
        if (currentPrice.compareTo(upper) >= 0) return 25;
        if (currentPrice.compareTo(middle) > 0) return 50;
        return 60; // 중단 아래(하단 위) — 반등권
    }

    /**
     * 성장성 점수 (매출/이익 성장률)
     *  - 둘 중 더 강한 쪽을 기준으로 평가 (이익 성장이 매출보다 빠르게 점수 상승)
     *  - 둘 다 음수면 역성장으로 감점
     */
    private int calculateGrowthScore(BigDecimal revenueGrowth, BigDecimal profitGrowth) {
        if (revenueGrowth == null && profitGrowth == null) {
            return 50;
        }

        double rev = revenueGrowth != null ? revenueGrowth.doubleValue() : 0.0;
        double profit = profitGrowth != null ? profitGrowth.doubleValue() : 0.0;

        if ((revenueGrowth != null && rev < 0) && (profitGrowth != null && profit < 0)) {
            return 30; // 둘 다 역성장
        }
        if (rev >= 30 || profit >= 50) return 90;  // 고성장
        if (rev >= 15 || profit >= 25) return 75;
        if (rev >= 5 || profit >= 10) return 60;
        if (rev >= 0 && profit >= 0) return 50;     // 정체
        return 40;                                   // 한쪽 마이너스
    }

    /**
     * AI 요약 코멘트 생성 (Gemini AI 연동)
     */
    private String generateAiSummary(String stockName, AiStockRecommendationDto.ScoreDetails details, int totalScore) {
        // 1. 기본 요약 생성 (폴백용)
        StringBuilder fallbackSummary = new StringBuilder();

        if (details.getForeignerConsecutiveDays() != null && details.getForeignerConsecutiveDays() >= 3) {
            fallbackSummary.append(String.format("외국인 %d일 연속 순매수 중. ", details.getForeignerConsecutiveDays()));
        }
        if (details.getInstitutionConsecutiveDays() != null && details.getInstitutionConsecutiveDays() >= 3) {
            fallbackSummary.append(String.format("기관 %d일 연속 순매수 중. ", details.getInstitutionConsecutiveDays()));
        }
        if (details.getOperatingMargin() != null && details.getOperatingMargin() >= 10) {
            fallbackSummary.append(String.format("영업이익률 %.1f%%로 수익성 양호. ", details.getOperatingMargin()));
        }
        if (details.getPer() != null && details.getPer() < 15) {
            fallbackSummary.append(String.format("PER %.1f배로 저평가 매력. ", details.getPer()));
        }

        if (fallbackSummary.length() == 0) {
            if (totalScore >= 70) {
                fallbackSummary.append("전반적인 지표가 양호하여 관심 필요.");
            } else {
                fallbackSummary.append("현재 뚜렷한 매수 신호는 없으나 모니터링 권장.");
            }
        }

        // 2. Gemini AI 분석은 최종 TOP PICK 선정 후 별도로 수행 (Rate Limit 방지)
        // 여기서는 기본 요약만 반환

        return fallbackSummary.toString().trim();
    }

    /**
     * Gemini AI용 종목 데이터 요약 문자열 생성
     */
    private String buildStockDataSummary(String stockName, AiStockRecommendationDto.ScoreDetails details) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("종목: %s\n", stockName));

        if (details.getForeignerConsecutiveDays() != null) {
            sb.append(String.format("- 외국인 연속 순매수: %d일\n", details.getForeignerConsecutiveDays()));
        }
        if (details.getInstitutionConsecutiveDays() != null) {
            sb.append(String.format("- 기관 연속 순매수: %d일\n", details.getInstitutionConsecutiveDays()));
        }
        if (details.getPer() != null) {
            sb.append(String.format("- PER: %.1f배\n", details.getPer()));
        }
        if (details.getPbr() != null) {
            sb.append(String.format("- PBR: %.2f배\n", details.getPbr()));
        }
        if (details.getOperatingMargin() != null) {
            sb.append(String.format("- 영업이익률: %.1f%%\n", details.getOperatingMargin()));
        }

        return sb.toString();
    }

    /**
     * 매수 근거 리스트 생성
     */
    private List<String> generateBuyReasons(AiStockRecommendationDto.ScoreDetails details) {
        List<String> reasons = new ArrayList<>();

        if (details.getForeignerConsecutiveDays() != null && details.getForeignerConsecutiveDays() >= 3) {
            reasons.add("외국인 " + details.getForeignerConsecutiveDays() + "일 연속 순매수");
        }
        if (details.getInstitutionConsecutiveDays() != null && details.getInstitutionConsecutiveDays() >= 3) {
            reasons.add("기관 " + details.getInstitutionConsecutiveDays() + "일 연속 순매수");
        }
        if (details.getPer() != null && details.getPer() < 15) {
            reasons.add(String.format("저평가 PER %.1f배", details.getPer()));
        }
        if (details.getOperatingMargin() != null && details.getOperatingMargin() >= 10) {
            reasons.add(String.format("높은 영업이익률 %.1f%%", details.getOperatingMargin()));
        }
        if (details.getForeignerConsecutiveDays() != null && details.getInstitutionConsecutiveDays() != null) {
            reasons.add("외국인+기관 동반 매수");
        }

        return reasons;
    }

    /**
     * 리스크 요인 리스트 생성
     */
    private List<String> generateRiskFactors(AiStockRecommendationDto.ScoreDetails details) {
        List<String> risks = new ArrayList<>();

        if (details.getPer() != null && details.getPer() > 30) {
            risks.add("고평가 PER");
        }
        if (details.getOperatingMargin() != null && details.getOperatingMargin() < 0) {
            risks.add("영업적자 지속");
        }
        if (details.getForeignerConsecutiveDays() == null && details.getInstitutionConsecutiveDays() == null) {
            risks.add("수급 모멘텀 부재");
        }
        if (details.getPbr() != null && details.getPbr() > 5) {
            risks.add("높은 PBR");
        }

        if (risks.isEmpty()) {
            risks.add("현재 특별한 리스크 요인 없음");
        }

        return risks;
    }

    /**
     * 시장 지표 조회
     */
    private AiAnalysisResponseDto.MarketIndicators getMarketIndicators() {
        try {
            var timing = marketTimingService.getCurrentMarketTiming();
            if (timing != null) {
                // ADR 이 없으면(시장 폭 데이터 부족 — MarketBreadth) 100 으로 채워 "정상"·공포탐욕 100 으로 만들지 않는다(§4c).
                Double adr = timing.getCombinedAdr() != null ? timing.getCombinedAdr().doubleValue() : null;
                String sentiment;
                if (adr == null) {
                    sentiment = "판단 보류(시장 폭 데이터 부족)";
                } else if (adr >= 120) {
                    sentiment = "과열";
                } else if (adr <= 80) {
                    sentiment = "침체";
                } else {
                    sentiment = "정상";
                }

                // 공포/탐욕 지수 계산 (ADR 기반 단순화) — ADR 을 모르면 모른다
                Double fearGreedIndex = adr == null ? null : Math.min(100, Math.max(0, adr));

                // KOSPI/KOSDAQ 지수 정보
                Double kospiIndex = null;
                Double kospiChange = null;
                Double kosdaqIndex = null;
                Double kosdaqChange = null;

                if (timing.getKospi() != null) {
                    kospiIndex = timing.getKospi().getIndexClose() != null ?
                            timing.getKospi().getIndexClose().doubleValue() : null;
                    kospiChange = timing.getKospi().getIndexChangeRate() != null ?
                            timing.getKospi().getIndexChangeRate().doubleValue() : null;
                }
                if (timing.getKosdaq() != null) {
                    kosdaqIndex = timing.getKosdaq().getIndexClose() != null ?
                            timing.getKosdaq().getIndexClose().doubleValue() : null;
                    kosdaqChange = timing.getKosdaq().getIndexChangeRate() != null ?
                            timing.getKosdaq().getIndexChangeRate().doubleValue() : null;
                }

                return AiAnalysisResponseDto.MarketIndicators.builder()
                        .kospiIndex(kospiIndex)
                        .kospiChange(kospiChange)
                        .kosdaqIndex(kosdaqIndex)
                        .kosdaqChange(kosdaqChange)
                        .adr(adr)
                        .marketSentiment(sentiment)
                        .fearGreedIndex(fearGreedIndex)
                        .build();
            }
        } catch (Exception e) {
            log.warn("시장 지표 조회 실패: {}", e.getMessage());
            ScheduledJobRun.markFailed("AI 종목 분석 — 시장 지표", e);
        }

        return AiAnalysisResponseDto.MarketIndicators.builder()
                .marketSentiment("알 수 없음")
                .build();
    }



    /**
     * 고득점 종목 텔레그램 알림 발송
     */
    private void sendHighScoreAlerts(List<AiStockRecommendationDto> shortTerm,
                                      List<AiStockRecommendationDto> longTerm) {
        // 장이 닫힌 날엔 보내지 않는다(2026-10-19) — 크론은 휴장일에 안 돌지만, 요청 경로(휴장일에 종목 화면 → 복합 신호 → 재계산)가
        // 직전 거래일 데이터로 'AI TOP PICK' 을 보냈다.
        if (marketCalendar.isMarketClosed()) {
            log.debug("[AI TOP PICK] 휴장일 — 알림 생략");
            return;
        }
        // 90점 이상 종목만 알림
        List<AiStockRecommendationDto> highScoreStocks = new ArrayList<>();
        highScoreStocks.addAll(shortTerm.stream()
                .filter(s -> s.getTotalScore() >= ALERT_SCORE_THRESHOLD)
                .toList());
        highScoreStocks.addAll(longTerm.stream()
                .filter(s -> s.getTotalScore() >= ALERT_SCORE_THRESHOLD)
                .toList());

        LocalDate today = LocalDate.now(java.time.ZoneId.of("Asia/Seoul"));
        for (AiStockRecommendationDto stock : highScoreStocks) {
            if (!shouldAlert(alertedToday, stock.getType() + ":" + stock.getStockCode(), today)) {
                log.debug("[AI TOP PICK] 오늘 이미 알림 — {} {}", stock.getType(), stock.getStockCode());
                continue;
            }
            sendAiRecommendationAlert(stock);
        }
    }

    /**
     * AI 추천 종목 텔레그램 알림
     */
    private void sendAiRecommendationAlert(AiStockRecommendationDto stock) {
        String type = "short".equals(stock.getType()) ? "단기" : "중장기";
        String reasons = String.join("\n• ", stock.getBuyReasons());

        String message = String.format(
            """
            <b>🤖 AI %s TOP PICK!</b>

            📊 <b>%s</b> (%s)
            %s
            %s🎯 AI 점수: <b>%d점</b> / 의견: <b>%s</b>

            📈 <b>매수 근거</b>
            • %s

            💬 <b>AI 코멘트</b>
            %s

            ⏰ %s
            ━━━━━━━━━━━━━━━━
            🤖 MyPlatform AI 분석
            """,
            type,
            stock.getStockName(), stock.getStockCode(),
            priceLine(stock.getCurrentPrice(), stock.getChangeRate()),
            riskManagementService == null ? "" : TelegramNotificationService.riskLine(
                    riskManagementService.recentRiskNote(stock.getStockCode(), stock.getStockName())),
            stock.getTotalScore(), stock.getOpinion(),
            reasons.isEmpty() ? "분석 중" : reasons,
            stock.getAiSummary(),
            LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"))
        );

        telegramService.sendMessage(message);
    }
}
