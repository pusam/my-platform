package com.myplatform.backend.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.myplatform.backend.aspect.ScheduledJobRun;
import com.myplatform.backend.entity.InvestorDailyTrade;
import com.myplatform.backend.repository.InvestorDailyTradeRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 한국투자증권 API를 통한 투자자별 매매 데이터 수집 서비스
 * KoreaInvestmentService를 통해 API 호출
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class KisInvestorDataCollector {

    private final InvestorDailyTradeRepository investorTradeRepository;
    private final KoreaInvestmentService koreaInvestmentService;
    private final ObjectMapper objectMapper;
    private final StockMasterService stockMasterService;
    private final MarketCalendarService marketCalendar;

    private static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMdd");

    /**
     * 장 마감 후 자동 수집 (평일 16:00)
     * 15:30 장 마감 후 30분 여유를 두고 수집
     *
     * 참고: InvestorTradeScheduler가 15:50에 먼저 수집하므로
     *      이 스케줄러는 백업/보완 역할로만 동작
     *      데이터 삭제는 InvestorTradeService.collectInvestorTradeData에서 처리
     */
    @Scheduled(scheduler = "batchScheduler", cron = "0 0 16 * * MON-FRI", zone = "Asia/Seoul")
    public void scheduledDailyCollection() {
        LocalDate today = LocalDate.now();

        // 휴장일 체크 — 주말만 보던 가드가 평일 공휴일을 통과시켜 직전 거래일 값을 '오늘' 행으로
        // 적재했다(2026-09-24·25 각 167행). 달력은 주말을 포함한다.
        if (marketCalendar.isMarketClosed(today)) {
            log.info("[배치] 16:00 휴장일 — 투자자 일별 보완 수집 스킵");
            return;
        }

        // 장이 늦게 닫히는 날(수능일)은 16:00 도 장중이다 — 잠정치를 쌓지 않고 18:00 보완 수집에 맡긴다
        if (marketCalendar.closesLate(today)) {
            log.info("[배치] 16:00 오늘은 마감이 늦다({}) — 투자자 일별 보완 수집 스킵", marketCalendar.marketCloseOf(today));
            return;
        }

        // 15:50 확정 기록이 있으면 스킵. 행은 있는데 확정이 아니면(장중 잠정치·외국인/기관 일부 누락) 여기서는 지우지 않고
        // 18:00 보완 수집(그날 행을 지우고 다시 넣는다)에 맡긴다 — 이 경로는 삭제 없이 덧붙이기만 해서 중복이 생긴다(2026-10-01).
        List<Object[]> summary = investorTradeRepository.summarizeByInvestorType(today);
        if (InvestorDailyConfirmation.isConfirmed(today, summary)) {
            log.debug("오늘({}) 확정 기록이 이미 존재합니다. 16:00 수집 스킵.", today);
            return;
        }
        if (InvestorDailyConfirmation.hasRows(summary)) {
            log.warn("[배치] 16:00 - 오늘({}) 행이 확정 기록이 아님(장중 잠정치 또는 일부 누락) — 18:00 보완 수집이 다시 받는다", today);
            return;
        }

        log.info("=== 장 마감 후 보완 수집 시작 (16:00) ===");
        Map<String, Integer> result = collectDailyInvestorTrades(today);
        int total = result.values().stream().mapToInt(Integer::intValue).sum();
        log.info("=== 장 마감 후 보완 수집 완료: {}건 ===", total);
    }

    /**
     * 특정 일자의 투자자별 매매 데이터 수집
     * KOSPI 상위 50종목의 투자자별 매매 데이터를 수집합니다.
     * KoreaInvestmentService를 통해 토큰 관리
     *
     * [개선] 각 투자자 유형별 수집을 독립적으로 처리
     * - 하나의 투자자 유형 수집 실패 시에도 나머지는 계속 수집
     * - 중복 키 오류 등이 발생해도 전체 롤백 방지
     */
    public Map<String, Integer> collectDailyInvestorTrades(LocalDate tradeDate) {
        Map<String, Integer> result = new HashMap<>();
        String dateStr = tradeDate.format(DATE_FORMATTER);

        // 외국인 순매수 상위
        try {
            int foreignBuy = collectInvestorRanking("KOSPI", "FOREIGN", "BUY", dateStr, 50);
            result.put("KOSPI_FOREIGN_BUY", foreignBuy);
        } catch (Exception e) {
            log.error("외국인 순매수 수집 실패: {}", e.getMessage());
            notCollected("FOREIGN", "BUY", e);
            result.put("KOSPI_FOREIGN_BUY", 0);
        }

        // 외국인 순매도 상위
        try {
            int foreignSell = collectInvestorRanking("KOSPI", "FOREIGN", "SELL", dateStr, 50);
            result.put("KOSPI_FOREIGN_SELL", foreignSell);
        } catch (Exception e) {
            log.error("외국인 순매도 수집 실패: {}", e.getMessage());
            notCollected("FOREIGN", "SELL", e);
            result.put("KOSPI_FOREIGN_SELL", 0);
        }

        // 기관 순매수 상위
        try {
            int institutionBuy = collectInvestorRanking("KOSPI", "INSTITUTION", "BUY", dateStr, 50);
            result.put("KOSPI_INSTITUTION_BUY", institutionBuy);
        } catch (Exception e) {
            log.error("기관 순매수 수집 실패: {}", e.getMessage());
            notCollected("INSTITUTION", "BUY", e);
            result.put("KOSPI_INSTITUTION_BUY", 0);
        }

        // 기관 순매도 상위
        try {
            int institutionSell = collectInvestorRanking("KOSPI", "INSTITUTION", "SELL", dateStr, 50);
            result.put("KOSPI_INSTITUTION_SELL", institutionSell);
        } catch (Exception e) {
            log.error("기관 순매도 수집 실패: {}", e.getMessage());
            notCollected("INSTITUTION", "SELL", e);
            result.put("KOSPI_INSTITUTION_SELL", 0);
        }

        // 연기금 순매수 상위 (기관 API 응답에서 연기금 필드 추출)
        try {
            int pensionBuy = collectPensionRanking("KOSPI", "BUY", dateStr, 50);
            result.put("KOSPI_PENSION_BUY", pensionBuy);
        } catch (Exception e) {
            log.error("연기금 순매수 수집 실패: {}", e.getMessage());
            notCollected("PENSION", "BUY", e);
            result.put("KOSPI_PENSION_BUY", 0);
        }

        // 연기금 순매도 상위
        try {
            int pensionSell = collectPensionRanking("KOSPI", "SELL", dateStr, 50);
            result.put("KOSPI_PENSION_SELL", pensionSell);
        } catch (Exception e) {
            log.error("연기금 순매도 수집 실패: {}", e.getMessage());
            notCollected("PENSION", "SELL", e);
            result.put("KOSPI_PENSION_SELL", 0);
        }

        log.info("투자자별 매매 데이터 수집 완료: {}", result);

        return result;
    }

    /** 받지 못한 목록 — 이 수집을 부른 예약 작업의 배치 기록을 '실패'로 남긴다. 연기금 0건은 실패가 아니다(KIS 가 그렇게 답한 날이 있다). */
    private static void notCollected(String investorType, String tradeType, String why) {
        ScheduledJobRun.markFailed("투자자 매매 수집(" + investorType + " " + tradeType + ") — " + why);
    }

    private static void notCollected(String investorType, String tradeType, Exception cause) {
        ScheduledJobRun.markFailed("투자자 매매 수집(" + investorType + " " + tradeType + ")", cause);
    }

    /**
     * 특정 투자자 유형의 순위 데이터 수집
     * KoreaInvestmentService를 통해 API 호출
     *
     * 주의: 이 API는 외국인(1)과 기관(2)만 지원합니다.
     *       개인(INDIVIDUAL)은 별도 처리가 필요합니다.
     */
    private int collectInvestorRanking(String market, String investorType, String tradeType,
                                       String dateStr, int limit) {
        // 개인(INDIVIDUAL)은 이 API에서 지원하지 않음
        if ("INDIVIDUAL".equals(investorType)) {
            log.info("개인 투자자 데이터는 foreign-institution-total API에서 지원하지 않습니다. 건너뜁니다.");
            return 0;
        }

        if (!koreaInvestmentService.isConfigured()) {
            log.warn("한국투자증권 API 키가 설정되지 않았습니다. 수집을 건너뜁니다.");
            notCollected(investorType, tradeType, "KIS 키가 없다");
            return 0;
        }

        try {
            // 투자자 구분: 1=외국인, 2=기관계
            String investorCode = "FOREIGN".equals(investorType) ? "1" : "2";
            boolean isBuy = "BUY".equals(tradeType);

            log.info("API 호출 시작: {} {} {} (investorCode={}, isBuy={})",
                    market, investorType, tradeType, investorCode, isBuy);

            // KoreaInvestmentService를 통해 API 호출
            JsonNode response = koreaInvestmentService.getForeignInstitutionTotalWithPriority(
                    investorCode, isBuy, true, KisApiRateLimiter.Priority.LOW);

            if (response == null) {
                log.error("API 응답이 null입니다: {} {} {}", market, investorType, tradeType);
                notCollected(investorType, tradeType, "KIS 응답 없음");
                return 0;
            }

            log.info("API 응답 수신: rt_cd={}, msg1={}",
                    response.has("rt_cd") ? response.get("rt_cd").asText() : "없음",
                    response.has("msg1") ? response.get("msg1").asText() : "없음");

            return parseAndSaveRankingData(response, market, investorType, tradeType,
                    LocalDate.parse(dateStr, DATE_FORMATTER), limit);

        } catch (Exception e) {
            log.error("순위 데이터 수집 실패: {} {} {} - {}", market, investorType, tradeType, e.getMessage(), e);
            notCollected(investorType, tradeType, e);
        }

        return 0;
    }

    /**
     * API 응답을 파싱하고 DB에 저장
     * foreign-institution-total(FHPTJ04400000) 응답 필드명 사용
     */
    private int parseAndSaveRankingData(JsonNode response, String market, String investorType,
                                        String tradeType, LocalDate tradeDate, int limit) {
        try {
            // 응답 코드 확인
            String rtCd = response.has("rt_cd") ? response.get("rt_cd").asText() : "";
            if (!"0".equals(rtCd)) {
                log.error("API 오류: {} - {}", rtCd, response.has("msg1") ? response.get("msg1").asText() : "");
                notCollected(investorType, tradeType, "KIS 오류 응답 " + rtCd);
                return 0;
            }

            JsonNode output = response.get("output");

            if (output == null || !output.isArray() || output.size() == 0) {
                log.warn("응답 데이터가 비어있습니다: {} {} {} (output size: {})",
                    market, investorType, tradeType, output != null ? output.size() : 0);
                notCollected(investorType, tradeType, "KIS 가 빈 목록을 줬다");
                return 0;
            }

            log.info("파싱할 데이터 개수: {}", output.size());

            List<InvestorDailyTrade> trades = new ArrayList<>();
            BigDecimal divider = BigDecimal.valueOf(100000000); // 1억
            int rank = 1;

            for (JsonNode item : output) {
                if (rank > limit) break;

                try {
                    // 첫 번째 항목에서 사용 가능한 필드 로깅
                    if (rank == 1) {
                        StringBuilder fields = new StringBuilder("API 응답 필드: ");
                        item.fieldNames().forEachRemaining(f -> fields.append(f).append("=").append(item.get(f).asText()).append(", "));
                        log.info(fields.toString());
                    }

                    // foreign-institution-total API 필드명
                    String stockCode = getJsonValue(item, "mksc_shrn_iscd");
                    String stockName = getJsonValue(item, "hts_kor_isnm");

                    if (stockCode == null || stockCode.isEmpty() || stockName == null || stockName.isEmpty()) {
                        log.debug("필수 필드 누락: rank {}", rank);
                        continue;
                    }
                    stockMasterService.cacheName(stockCode, stockName, "KIS");

                    // 순매수 금액 - 투자자 유형에 따라 다른 필드 사용
                    // frgn_ntby_tr_pbmn: 외국인, orgn_ntby_tr_pbmn: 기관 (백만원 단위)
                    String netBuyField = "FOREIGN".equals(investorType) ? "frgn_ntby_tr_pbmn" : "orgn_ntby_tr_pbmn";
                    BigDecimal netBuyAmount = getJsonBigDecimal(item, netBuyField);
                    // 백만원 단위 -> 억원 단위 (/100)
                    netBuyAmount = netBuyAmount.divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);

                    // 매수/매도 금액은 API에서 제공하지 않으므로 순매수 금액으로 대체
                    BigDecimal buyAmount = netBuyAmount.compareTo(BigDecimal.ZERO) > 0 ? netBuyAmount : BigDecimal.ZERO;
                    BigDecimal sellAmount = netBuyAmount.compareTo(BigDecimal.ZERO) < 0 ? netBuyAmount.abs() : BigDecimal.ZERO;

                    // 현재가, 등락률
                    BigDecimal currentPrice = getJsonBigDecimal(item, "stck_prpr");
                    BigDecimal changeRate = getJsonBigDecimal(item, "prdy_ctrt");

                    // 거래량
                    Long tradeVolume = getJsonLong(item, "acml_vol");

                    log.debug("종목 {}: netBuyAmount={} (억원)", stockCode, netBuyAmount);

                    InvestorDailyTrade trade = InvestorDailyTrade.builder()
                            .marketType(market)
                            .tradeDate(tradeDate)
                            .investorType(investorType)
                            .tradeType(tradeType)
                            .rankNum(rank)
                            .stockCode(stockCode)
                            .stockName(stockName)
                            .netBuyAmount(netBuyAmount)
                            .buyAmount(buyAmount)
                            .sellAmount(sellAmount)
                            .currentPrice(currentPrice)
                            .changeRate(changeRate)
                            .tradeVolume(tradeVolume)
                            .build();

                    trades.add(trade);
                    rank++;

                } catch (Exception e) {
                    log.warn("데이터 파싱 실패: rank {} - {}", rank, e.getMessage());
                }
            }

            if (!trades.isEmpty()) {
                investorTradeRepository.saveAll(trades);
                log.info("저장 완료: {} {} {} - {}건", market, investorType, tradeType, trades.size());
                return trades.size();
            } else {
                log.warn("파싱된 데이터가 없습니다: {} {} {}", market, investorType, tradeType);
                notCollected(investorType, tradeType, "읽을 수 있는 행이 없다");
            }

        } catch (Exception e) {
            log.error("응답 파싱 실패", e);
            notCollected(investorType, tradeType, e);
        }

        return 0;
    }

    /**
     * 연기금 순위 데이터 수집
     * 기관 API 응답에서 연기금 필드(fund_ntby_tr_pbmn)를 추출하여 저장
     */
    private int collectPensionRanking(String market, String tradeType, String dateStr, int limit) {
        if (!koreaInvestmentService.isConfigured()) {
            log.warn("한국투자증권 API 키가 설정되지 않았습니다. 연기금 수집을 건너뜁니다.");
            notCollected("PENSION", tradeType, "KIS 키가 없다");
            return 0;
        }

        try {
            boolean isBuy = "BUY".equals(tradeType);

            log.info("연기금 API 호출 시작: {} {} (기관 API에서 연기금 필드 추출)", market, tradeType);

            // 기관계(2) API 호출 - 응답에 연기금 필드 포함
            JsonNode response = koreaInvestmentService.getForeignInstitutionTotalWithPriority(
                    "2", isBuy, true, KisApiRateLimiter.Priority.LOW);

            if (response == null) {
                log.error("연기금 API 응답이 null입니다: {} {}", market, tradeType);
                notCollected("PENSION", tradeType, "KIS 응답 없음");
                return 0;
            }

            return parseAndSavePensionData(response, market, tradeType,
                    LocalDate.parse(dateStr, DATE_FORMATTER), limit);

        } catch (Exception e) {
            log.error("연기금 데이터 수집 실패: {} {} - {}", market, tradeType, e.getMessage(), e);
            notCollected("PENSION", tradeType, e);
        }

        return 0;
    }

    /**
     * 연기금 데이터 파싱 및 저장
     * API 응답에서 fund_ntby_tr_pbmn(연기금 순매수 대금) 필드 추출
     *
     * [KIS API 연기금 관련 필드]
     * - fund_ntby_qty: 연기금 순매수 수량
     * - fund_ntby_tr_pbmn: 연기금 순매수 거래대금 (백만원 단위)
     */
    private int parseAndSavePensionData(JsonNode response, String market, String tradeType,
                                        LocalDate tradeDate, int limit) {
        try {
            String rtCd = response.has("rt_cd") ? response.get("rt_cd").asText() : "";
            if (!"0".equals(rtCd)) {
                log.error("연기금 API 오류: {} - {}", rtCd, response.has("msg1") ? response.get("msg1").asText() : "");
                notCollected("PENSION", tradeType, "KIS 오류 응답 " + rtCd);
                return 0;
            }

            JsonNode output = response.get("output");
            if (output == null || !output.isArray() || output.size() == 0) {
                log.warn("연기금 응답 데이터가 비어있습니다: {} {}", market, tradeType);
                notCollected("PENSION", tradeType, "KIS 가 빈 목록을 줬다");
                return 0;
            }

            // 연기금 순매수 금액이 있는 항목만 필터링 후 정렬
            // fund_ntby_tr_pbmn: 연기금 순매수 거래대금 (올바른 필드명)
            List<JsonNode> pensionItems = new ArrayList<>();
            for (JsonNode item : output) {
                BigDecimal pensionAmount = getJsonBigDecimal(item, "fund_ntby_tr_pbmn");
                if (pensionAmount.abs().compareTo(BigDecimal.ZERO) > 0) {
                    pensionItems.add(item);
                }
            }

            // 디버깅: 첫 번째 항목의 연기금 관련 필드 확인
            if (output.size() > 0 && pensionItems.isEmpty()) {
                JsonNode firstItem = output.get(0);
                log.warn("연기금 데이터 파싱 실패 - 첫 번째 항목의 필드 확인: " +
                        "fund_ntby_tr_pbmn={}, fund_ntby_qty={}",
                        getJsonValue(firstItem, "fund_ntby_tr_pbmn"),
                        getJsonValue(firstItem, "fund_ntby_qty"));
            }

            log.info("연기금 필드 체크: output 항목 {}, fund_ntby_tr_pbmn 있는 항목 {}",
                    output.size(), pensionItems.size());

            // 순매수/순매도 금액 기준 정렬
            boolean isBuy = "BUY".equals(tradeType);
            pensionItems.sort((a, b) -> {
                BigDecimal amountA = getJsonBigDecimal(a, "fund_ntby_tr_pbmn");
                BigDecimal amountB = getJsonBigDecimal(b, "fund_ntby_tr_pbmn");
                if (isBuy) {
                    return amountB.compareTo(amountA);  // 내림차순 (순매수 상위)
                } else {
                    return amountA.compareTo(amountB);  // 오름차순 (순매도 상위)
                }
            });

            List<InvestorDailyTrade> trades = new ArrayList<>();
            int rank = 1;

            for (JsonNode item : pensionItems) {
                if (rank > limit) break;

                String stockCode = getJsonValue(item, "mksc_shrn_iscd");
                String stockName = getJsonValue(item, "hts_kor_isnm");

                if (stockCode == null || stockCode.isEmpty()) {
                    continue;
                }
                stockMasterService.cacheName(stockCode, stockName, "KIS");

                // 연기금 순매수 금액 (백만원 단위 -> 억원 단위)
                BigDecimal pensionAmount = getJsonBigDecimal(item, "fund_ntby_tr_pbmn");
                BigDecimal netBuyAmount = pensionAmount.divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);

                // 매수/매도 조건에 맞지 않으면 건너뛰기
                if (isBuy && netBuyAmount.compareTo(BigDecimal.ZERO) <= 0) continue;
                if (!isBuy && netBuyAmount.compareTo(BigDecimal.ZERO) >= 0) continue;

                BigDecimal buyAmount = netBuyAmount.compareTo(BigDecimal.ZERO) > 0 ? netBuyAmount : BigDecimal.ZERO;
                BigDecimal sellAmount = netBuyAmount.compareTo(BigDecimal.ZERO) < 0 ? netBuyAmount.abs() : BigDecimal.ZERO;

                BigDecimal currentPrice = getJsonBigDecimal(item, "stck_prpr");
                BigDecimal changeRate = getJsonBigDecimal(item, "prdy_ctrt");
                Long tradeVolume = getJsonLong(item, "acml_vol");

                InvestorDailyTrade trade = InvestorDailyTrade.builder()
                        .marketType(market)
                        .tradeDate(tradeDate)
                        .investorType("PENSION")
                        .tradeType(tradeType)
                        .rankNum(rank)
                        .stockCode(stockCode)
                        .stockName(stockName)
                        .netBuyAmount(netBuyAmount)
                        .buyAmount(buyAmount)
                        .sellAmount(sellAmount)
                        .currentPrice(currentPrice)
                        .changeRate(changeRate)
                        .tradeVolume(tradeVolume)
                        .build();

                trades.add(trade);
                rank++;
            }

            if (!trades.isEmpty()) {
                investorTradeRepository.saveAll(trades);
                log.info("연기금 저장 완료: {} {} - {}건", market, tradeType, trades.size());
                return trades.size();
            } else {
                log.warn("파싱된 연기금 데이터가 없습니다: {} {}", market, tradeType);
            }

        } catch (Exception e) {
            log.error("연기금 응답 파싱 실패", e);
            notCollected("PENSION", tradeType, e);
        }

        return 0;
    }

    /**
     * JSON 필드값 가져오기
     */
    private String getJsonValue(JsonNode node, String fieldName) {
        if (node.has(fieldName) && !node.get(fieldName).isNull()) {
            return node.get(fieldName).asText().trim();
        }
        return null;
    }

    /**
     * JSON BigDecimal 값 가져오기
     */
    private BigDecimal getJsonBigDecimal(JsonNode node, String fieldName) {
        if (node.has(fieldName) && !node.get(fieldName).isNull()) {
            String value = node.get(fieldName).asText().replace(",", "").trim();
            if (value.isEmpty() || value.equals("-")) {
                return BigDecimal.ZERO;
            }
            try {
                return new BigDecimal(value);
            } catch (NumberFormatException e) {
                return BigDecimal.ZERO;
            }
        }
        return BigDecimal.ZERO;
    }

    /**
     * JSON Long 값 가져오기
     */
    private Long getJsonLong(JsonNode node, String fieldName) {
        if (node.has(fieldName) && !node.get(fieldName).isNull()) {
            String value = node.get(fieldName).asText().replace(",", "").trim();
            if (value.isEmpty()) {
                return 0L;
            }
            try {
                return Long.parseLong(value);
            } catch (NumberFormatException e) {
                return 0L;
            }
        }
        return 0L;
    }
}
