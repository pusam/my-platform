package com.myplatform.backend.dto;

import com.myplatform.backend.dto.MarketTimingDto.MarketCondition;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 간단 시장 상태 응답 DTO (대시보드 위젯용)
 */
@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class SimpleMarketStatusResponse {

    private LocalDate analysisDate;
    private BigDecimal combinedAdr;
    private MarketCondition condition;
    private String conditionEmoji;
    private String diagnosis;

    private BigDecimal kospiIndex;
    private BigDecimal kospiChange;
    private BigDecimal kosdaqIndex;
    private BigDecimal kosdaqChange;

    /** 위 지수 값의 거래일(2026-12-30) — 장 전·휴장일엔 직전 거래일이다. 모르면 null. */
    private LocalDate indexAsOf;
}
