package com.myplatform.backend.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/** 저평가 순위 종목의 20거래일 평균 거래대금 하루치(V82, 2026-12-28) — 표시·지난 성적 전용. 칸의 뜻은 마이그레이션 주석. */
@Entity
@Table(name = "value_traded_average",
       uniqueConstraints = @UniqueConstraint(name = "uq_vta_basis_stock", columnNames = {"basis_date", "stock_code"}))
@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ValueTradedAverage {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "basis_date", nullable = false)
    private LocalDate basisDate;

    @Column(name = "stock_code", nullable = false, length = 10)
    private String stockCode;

    /** 억 원. null = 재 봤지만 봉이 모자라 모른다(0 아님). */
    @Column(name = "avg_eok", precision = 14, scale = 4)
    private BigDecimal avgEok;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;
}
