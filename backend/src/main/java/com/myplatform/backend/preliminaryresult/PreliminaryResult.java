package com.myplatform.backend.preliminaryresult;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 거래소 실적 공시 한 건에서 읽은 분기 실적(V84, 2026-12-29) — 정기보고서보다 먼저 나오는 값이다. <b>표시 전용</b>: 목록 카드의 분기 이익 줄만
 * 읽는다. 추천·봇·시그널·실적 판정·PER 에 넣지 않는다(감사 전 값이고, 정정되기도 한다).
 */
@Entity
@Table(name = "preliminary_result", indexes = @Index(name = "idx_pr_stock_end", columnList = "stockCode,periodEnd"))
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PreliminaryResult {

    /** 한 분기의 이익을 읽었다 — 화면은 이것만 읽는다. */
    public static final String OK = "OK";
    /** 실적이 아니라 '언제 내겠다'는 예고('결산실적공시예고') — {@link #expectedOn} 만 있고 금액은 없다. 그 날짜도 null 이면 언제인지 모른다(미정으로 고쳤다). */
    public static final String NOTICE = "NOTICE";
    /** 1년 전 공시 — 그 분기({@link #periodEnd})의 실적이 <b>언제</b> 나왔는지만 적는다. 금액은 읽지 않는다. */
    public static final String PAST = "PAST";
    /** 석 달짜리 분기가 아니다(월별 매출 등) — 한 해 실적은 그 회사의 회계연도를 모를 때. */
    public static final String NOT_QUARTER = "NOT_QUARTER";
    /** 이익 칸이 없다(매출만 낸 공시). */
    public static final String NO_PROFIT = "NO_PROFIT";
    /** 연결 회사의 별도 실적처럼 정기보고서와 범위가 다르다. */
    public static final String OTHER_BASIS = "OTHER_BASIS";
    /**
     * 공시가 적은 지난 값이 우리가 가진 보고서와 맞지 않는다 — 단위를 잘못 적었거나, 잘못 읽었거나, 작년을 다시 적었다. 한 해 실적은 3분기 보고서가 없어
     * 뺄 수 없을 때도 여기다.
     */
    public static final String MISMATCH = "MISMATCH";
    /** 서식을 읽지 못했다. */
    public static final String UNREADABLE = "UNREADABLE";
    /** 원본 파일이 없다고 한다. */
    public static final String NO_FILE = "NO_FILE";

    /** DART 접수번호 — 같은 분기를 다시 내면(정정) 번호가 더 크다. */
    @Id
    @Column(length = 20)
    private String rceptNo;

    @Column(nullable = false, length = 10)
    private String stockCode;

    @Column(nullable = false)
    private LocalDate announcedOn;

    /** 연결 기준인가 — 읽지 못했으면 null. */
    private Boolean consolidated;

    @Column(nullable = false, length = 20)
    private String status;

    /** 실적 기간의 마지막 날 — 못 읽었으면 null. */
    private LocalDate periodEnd;

    /** 예고한 발표일 — {@link #NOTICE} 인 행만(V85). */
    private LocalDate expectedOn;

    /** 이하 억원. 공시가 적지 않은 칸은 null 이다(0 아님). */
    @Column(precision = 15, scale = 2)
    private BigDecimal revenue;

    @Column(precision = 15, scale = 2)
    private BigDecimal revenueYearAgo;

    @Column(precision = 15, scale = 2)
    private BigDecimal operatingProfit;

    @Column(precision = 15, scale = 2)
    private BigDecimal operatingProfitYearAgo;

    @Column(precision = 15, scale = 2)
    private BigDecimal netIncome;

    @Column(precision = 15, scale = 2)
    private BigDecimal netIncomeYearAgo;

    @Column(nullable = false)
    private LocalDateTime collectedAt;
}
