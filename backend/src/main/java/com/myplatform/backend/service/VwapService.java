package com.myplatform.backend.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.myplatform.backend.dto.TradingIndicatorDto.VwapResult;
import com.myplatform.backend.util.DayTradedValue;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;

/**
 * VWAP(거래량 가중 평균 가격) — 그날 하루의 평균 체결가. 표시 전용(추천·봇·시그널에 쓰지 않는다).
 *
 * <p><b>하루 누적 거래대금 ÷ 누적 거래량</b>이다(2026-12-28). 예전엔 분봉을 더했는데 KIS 는 한 번에 1분봉 30건만 주므로
 * '당일 VWAP' 이 실제로는 최근 30분 평균이었다. 두 누적값은 같은 분봉 응답의 {@code output1} 에 있다
 * (공식 샘플 inquire_time_itemchartprice: {@code acml_tr_pbmn}·{@code acml_vol}) — 호출을 더 하지 않는다.
 *
 * <p>현재가가 이 값보다 높다는 것은 '그날 평균적으로 거래된 가격보다 높다'까지다. 장 전·휴장일엔 직전 거래일 값일 수 있어 '오늘'이라 하지 않는다. 누가 샀는지·더 오를지는 말하지 않는다.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class VwapService {

    private final KoreaInvestmentService kisService;

    private static final BigDecimal HUNDRED = new BigDecimal("100");
    private static final int SCALE = 4;
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    /** 이 폭(%) 안이면 '거의 같다'고 말한다. */
    private static final BigDecimal NEAR_PERCENT = new BigDecimal("0.3");

    /** 단위가 맞지 않는 응답을 알린 날 — 종목마다 되풀이하지 않는다. */
    private volatile LocalDate mismatchLoggedOn;

    /** 못 받은 이유는 로그에 남기고 화면엔 이 한 문장만 — KIS 원문·예외 문구를 보이지 않는다. */
    private static final String NOT_RECEIVED = "하루 거래량·거래대금을 받지 못했습니다";

    /** 하루 평균 체결가 — 모르면 {@code vwap} 이 null 이고 {@code interpretation} 이 이유다. */
    public VwapResult calculateVwap(String stockCode) {
        if (!kisService.isConfigured()) {
            log.warn("VWAP 계산 불가 - 한투 API 미설정");
            return createErrorResult(stockCode, NOT_RECEIVED);
        }

        try {
            JsonNode response = kisService.getStockMinuteChart(stockCode);
            if (response == null || !"0".equals(response.path("rt_cd").asText())) {
                log.warn("[VWAP] {} 분봉 조회 실패: {}", stockCode, response == null ? "응답 없음" : response.path("msg1").asText());
                return createErrorResult(stockCode, NOT_RECEIVED);
            }

            // 하루 누적값과 현재가 — output1. output2(최근 1분봉 30건)는 하루가 아니라서 쓰지 않는다
            JsonNode day = response.path("output1");
            String stockName = day.path("hts_kor_isnm").asText(stockCode);
            BigDecimal currentPrice = getDecimalValue(day, "stck_prpr");
            BigDecimal volume = getDecimalValue(day, "acml_vol");
            BigDecimal tradedValue = getDecimalValue(day, "acml_tr_pbmn");
            if (currentPrice == null || volume == null || tradedValue == null) {
                return createErrorResult(stockCode, NOT_RECEIVED);
            }
            if (volume.signum() == 0) {
                return createErrorResult(stockCode, "아직 체결이 없습니다");
            }
            BigDecimal vwap = DayTradedValue.averagePrice(tradedValue, volume, currentPrice);
            if (vwap == null) {
                LocalDate today = LocalDate.now(KST);
                if (!today.equals(mismatchLoggedOn)) {
                    mismatchLoggedOn = today;
                    log.warn("[VWAP] {} 거래대금 {} ÷ 거래량 {} 이 현재가 {} 와 동떨어졌다 — 값을 내지 않는다(단위 확인, 오늘 한 번만 알림)",
                            stockCode, tradedValue, volume, currentPrice);
                }
                return createErrorResult(stockCode, "하루 거래량·거래대금을 읽지 못했습니다");
            }

            // 괴리율 계산: (현재가 - VWAP) / VWAP × 100
            BigDecimal deviation = currentPrice.subtract(vwap)
                    .divide(vwap, SCALE, RoundingMode.HALF_UP)
                    .multiply(HUNDRED)
                    .setScale(2, RoundingMode.HALF_UP);

            boolean reliable = !earlySession(LocalTime.now(KST));

            VwapResult result = VwapResult.builder()
                    .stockCode(stockCode)
                    .stockName(stockName)
                    .vwap(vwap)
                    .currentPrice(currentPrice)
                    .deviation(deviation)
                    .interpretation(describe(deviation))
                    .isReliable(reliable)
                    .calculatedAt(LocalDateTime.now())
                    .build();

            log.debug("[VWAP] {} 하루 평균 {} · 현재가 {} · 거리 {}%", stockCode, vwap, currentPrice, deviation);

            return result;

        } catch (Exception e) {
            log.error("VWAP 계산 실패 [{}]: {}", stockCode, e.getMessage(), e);
            return createErrorResult(stockCode, NOT_RECEIVED);
        }
    }

    /** 장 초반이라 하루 평균이라 부르기엔 표본이 적은 때 — 08:00(NXT 개장)~09:10. 장이 끝난 뒤는 하루가 다 찬 값이다. 순수 함수. */
    static boolean earlySession(LocalTime now) {
        return !now.isBefore(LocalTime.of(8, 0)) && now.isBefore(LocalTime.of(9, 10));
    }

    /** 현재가와 하루 평균 체결가의 거리 — 사실만 말한다. 순수 함수. */
    static String describe(BigDecimal deviation) {
        if (deviation.abs().compareTo(NEAR_PERCENT) <= 0) return "현재가가 하루 평균 체결가와 거의 같습니다.";
        return String.format("현재가가 하루 평균 체결가보다 %.1f%% %s.", deviation.abs(), deviation.signum() > 0 ? "높습니다" : "낮습니다");
    }

    /**
     * JsonNode에서 BigDecimal 값 추출
     */
    private BigDecimal getDecimalValue(JsonNode node, String field) {
        if (node == null || !node.has(field)) {
            return null;
        }
        try {
            String value = node.get(field).asText().replace(",", "");
            if (value.isEmpty()) return null;
            return new BigDecimal(value);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 에러 결과 생성
     */
    private VwapResult createErrorResult(String stockCode, String message) {
        return VwapResult.builder()
                .stockCode(stockCode)
                .interpretation(message)
                .isReliable(false)
                .calculatedAt(LocalDateTime.now())
                .build();
    }
}
