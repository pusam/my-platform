package com.myplatform.backend.service;

import com.myplatform.backend.controller.RecommendationController;
import com.myplatform.backend.dartfinancial.DartCompany;
import com.myplatform.backend.dartfinancial.DartCompanyRepository;
import com.myplatform.backend.entity.StockQuarterlyFinancial;
import com.myplatform.backend.repository.StockQuarterlyFinancialRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 저평가·주도주 카드의 최근 분기 이익(2026-12-28) — PER 은 지난 네 분기 이익이라 방금 적자로 돌아선 회사도 싸 보인다. 표시 전용. */
class RecentQuarterResultServiceTest {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final LocalDate SEP = LocalDate.of(2026, 9, 30);

    private final StockQuarterlyFinancialRepository repository = mock(StockQuarterlyFinancialRepository.class);
    private final DartCompanyRepository companies = mock(DartCompanyRepository.class);

    private RecentQuarterResultService service(LocalDate today) {
        return new RecentQuarterResultService(repository, companies, Clock.fixed(today.atTime(12, 0).atZone(KST).toInstant(), KST));
    }

    private RecentQuarterResultService service() {
        return service(LocalDate.of(2026, 12, 28));
    }

    /** DART 로 채운 개별 분기 행. */
    private static StockQuarterlyFinancial row(String code, LocalDate end, String operating, String net) {
        return StockQuarterlyFinancial.builder().stockCode(code).periodEnd(end)
                .fiscalPeriod(String.format("%04d%02d", end.getYear(), end.getMonthValue())).source("DART_FNLTT")
                .revenue(new BigDecimal("1000")).operatingProfit(operating == null ? null : new BigDecimal(operating))
                .netIncome(net == null ? null : new BigDecimal(net)).build();
    }

    private void stored(StockQuarterlyFinancial... rows) {
        when(repository.findByStockCodeInAndPeriodEndGreaterThanEqual(anyCollection(), any())).thenReturn(List.of(rows));
    }

    private void fiscalMonth(String code, String month) {
        when(companies.findAllById(any())).thenReturn(List.of(DartCompany.builder().stockCode(code).fiscalMonth(month).build()));
    }

    @Test
    @DisplayName("재현: 금호석유화학 7~9월 영업손실 208억 — 1년 전 같은 분기(844억 이익)와 나란히 준다. 표에 없는 종목은 0 이 아니라 없다")
    void latestQuarterBesideTheYearAgoQuarter() {
        stored(row("011780", LocalDate.of(2025, 9, 30), "844.34", "1069.26"), row("011780", LocalDate.of(2025, 12, 31), "600", "500"),
                row("011780", LocalDate.of(2026, 6, 30), "500", "400"), row("011780", SEP, "-208.28", "-220"));

        RecentQuarterResultService.Quarters q = service().of(List.of("011780", "005930"));

        assertThat(q.available()).isTrue();
        assertThat(q.byCode()).containsOnlyKeys("011780");
        RecentQuarterResultService.Quarter own = q.byCode().get("011780");
        assertThat(own.periodEnd()).isEqualTo(SEP);
        assertThat(own.operatingProfitEok()).isEqualByComparingTo("-208.28");
        assertThat(own.yearAgoOperatingProfitEok()).isEqualByComparingTo("844.34");
        assertThat(own.netIncomeEok()).isEqualByComparingTo("-220");
        assertThat(own.yearAgoNetIncomeEok()).isEqualByComparingTo("1069.26");
        verify(repository).findByStockCodeInAndPeriodEndGreaterThanEqual(eq(List.of("011780", "005930")), eq(LocalDate.of(2024, 12, 28)));
    }

    @Test
    @DisplayName("1년 전 분기를 모르면 null 이다 — 다른 분기로 메우지 않는다")
    void unknownYearAgoStaysUnknown() {
        stored(row("0011A0", LocalDate.of(2026, 6, 30), "10", "8"), row("0011A0", SEP, "12", null));

        RecentQuarterResultService.Quarter own = service().of(List.of("0011A0")).byCode().get("0011A0");

        assertThat(own.operatingProfitEok()).isEqualByComparingTo("12");
        assertThat(own.yearAgoOperatingProfitEok()).isNull();
        assertThat(own.netIncomeEok()).isNull();
        assertThat(own.yearAgoNetIncomeEok()).isNull();
    }

    @Test
    @DisplayName("다음 분기 보고서 기한이 지났는데도 그대로인 분기는 '최근 실적'이라 하지 않는다 — 실적 판정과 같은 규칙")
    void outdatedQuarterIsNotSaid() {
        stored(row("000001", LocalDate.of(2025, 6, 30), "5", "5"), row("000001", LocalDate.of(2026, 6, 30), "10", "8"));
        fiscalMonth("000001", "12");

        assertThat(service(LocalDate.of(2026, 12, 14)).of(List.of("000001")).byCode()).containsOnlyKeys("000001");
        assertThat(service(LocalDate.of(2026, 12, 15)).of(List.of("000001")).byCode()).isEmpty();
    }

    @Test
    @DisplayName("못 읽으면 조회 실패(available=false) · 종목이 없으면 부르지 않는다")
    void failureIsNotEmpty() {
        assertThat(service().of(List.of()).available()).isTrue();
        verifyNoInteractions(repository);

        when(repository.findByStockCodeInAndPeriodEndGreaterThanEqual(anyCollection(), any())).thenThrow(new IllegalStateException("db"));
        RecentQuarterResultService.Quarters q = service().of(List.of("011780"));
        assertThat(q.available()).isFalse();
        assertThat(q.byCode()).isEmpty();
    }

    @Test
    @DisplayName("저평가 목록 응답에 그 목록 종목들의 최근 분기를 싣는다 — 점수·순서는 그대로")
    void valueListResponseCarriesTheQuarter() {
        stored(row("011780", LocalDate.of(2025, 9, 30), "844.34", "1069.26"), row("011780", SEP, "-208.28", "-220"));
        RecommendationService recommendations = mock(RecommendationService.class);
        when(recommendations.getValueTop10View(10000, false)).thenReturn(new RecommendationService.Top5Response(
                List.of(RecommendationService.RecommendationDto.builder().stockCode("011780").build()), "10:00 기준", true, Map.of()));

        Map<?, ?> body = (Map<?, ?>) new RecommendationController(recommendations, mock(JudgmentBoardService.class),
                mock(ValueListPerformanceService.class), mock(RecentNetBuyService.class), mock(ValueDividendService.class), service())
                .getValueTop10(10000, false).getBody();

        assertThat(((RecentQuarterResultService.Quarters) body.get("quarter")).byCode()).containsOnlyKeys("011780");
    }
}
