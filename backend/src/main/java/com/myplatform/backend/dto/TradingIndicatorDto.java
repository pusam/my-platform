package com.myplatform.backend.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 트레이딩 핵심 지표 DTO
 * - VWAP, 나스닥 선물, 주도 섹터 (RSI 다이버전스 결과는 TechnicalIndicatorService.DivergenceResult)
 */
public class TradingIndicatorDto {

    // ========== 1. VWAP (거래량 가중 평균 가격) ==========

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class VwapResult {
        private String stockCode;
        private String stockName;
        private BigDecimal vwap;              // 하루 평균 체결가(원) — 모르면 null, 이유는 interpretation
        private BigDecimal currentPrice;       // 현재가
        private BigDecimal deviation;          // 괴리율 (%)
        private String interpretation;         // 해석
        private boolean isReliable;            // 08:00~09:10 이면 false — 하루 평균이라 부르기엔 표본이 적다
        private LocalDateTime calculatedAt;
    }

    // ========== 2. 나스닥 선물 (Global Market) ==========

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class NasdaqFuturesResult {
        private String symbol;                 // NQ=F (나스닥 100 선물)
        private String name;                   // "Nasdaq 100 Futures"
        private BigDecimal price;              // 현재가
        private BigDecimal change;             // 등락폭
        private BigDecimal changeRate;         // 등락률 (%)
        private GlobalMarketSignal signal;     // 글로벌 악재 필터 신호
        private String interpretation;         // 해석
        private boolean isTradingHalt;         // 매수 보류 여부 (-0.5% 이하 시 true)
        private LocalDateTime fetchedAt;
    }

    public enum GlobalMarketSignal {
        POSITIVE("긍정적", "+0.5% 이상 상승"),
        NEUTRAL("중립", "-0.5% ~ +0.5%"),
        CAUTION("주의", "-0.5% ~ -1.0%"),
        NEGATIVE("부정적", "-1.0% 이하, 매수 보류 권장");

        private final String label;
        private final String description;

        GlobalMarketSignal(String label, String description) {
            this.label = label;
            this.description = description;
        }

        public String getLabel() { return label; }
        public String getDescription() { return description; }
    }

    // ========== 3. 주도 섹터 랭킹 ==========

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class LeadingSectorResult {
        private List<SectorRanking> topSectors;        // 상위 섹터 리스트
        private List<SectorRanking> bottomSectors;     // 하위 섹터 리스트
        private String marketLeader;                    // 시장 주도 섹터
        private String interpretation;                  // 해석
        private LocalDateTime calculatedAt;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SectorRanking {
        private int rank;                      // 순위
        private String sectorCode;             // 섹터 코드
        private String sectorName;             // 섹터명
        private BigDecimal averageChangeRate;  // 평균 등락률 (%)
        private String leadingStockCode;       // 대장주 종목코드
        private String leadingStockName;       // 대장주 종목명
        private BigDecimal leadingStockChange; // 대장주 등락률 (%)
        private int stockCount;                // 섹터 내 종목 수
    }
}
