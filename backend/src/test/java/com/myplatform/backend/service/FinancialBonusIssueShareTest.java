package com.myplatform.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.myplatform.backend.dartfinancial.DartCompany;
import com.myplatform.backend.dartfinancial.DartCompanyRepository;
import com.myplatform.backend.dartfinancial.DartControllingFinancial;
import com.myplatform.backend.dartfinancial.DartControllingFinancialRepository;
import com.myplatform.backend.entity.StockFinancialData;
import com.myplatform.backend.repository.StockFinancialDataRepository;
import com.myplatform.backend.repository.StockQuarterlyFinancialRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 무상증자 권리락 뒤 신주 상장 전 종목의 EPS·BPS 는 곧 상장될 주식까지 넣어 나눈다(2026-12-24).
 *
 * <p>재현(슈피겐코리아 192440, 12/24 운영값): 12/14 권리락으로 주가가 34,600원 → 11,730원이 됐는데 상장주식수는 그대로라 EPS 9,413원·
 * BPS 94,109원으로 계산해 PER 1.4·PBR 0.14 였다. 네이버가 보여 주는 값은 EPS 3,056원·BPS 31,198원(주식 수 약 1,800만)이다. 그래서 저평가
 * 점수 만점에 PER 이 가장 낮아 목록 맨 위에 올랐다. 신주 수 1,202만 7천 주는 그 공개 BPS 에서 되짚은 어림값이다.
 */
class FinancialBonusIssueShareTest {

    private static final String SPIGEN = "192440";
    private static final long NEW_SHARES = 12_027_000L;

    private KoreaInvestmentService kis;
    private DartControllingFinancialRepository dartRepo;
    private DartCompanyRepository companyRepo;
    private StockStatusService status;
    private BonusIssueService bonus;
    private StockFinancialDataCollector collector;
    private StockFinancialData today;

    @BeforeEach
    void setUp() throws Exception {
        StockFinancialDataRepository dailyRepo = mock(StockFinancialDataRepository.class);
        dartRepo = mock(DartControllingFinancialRepository.class);
        companyRepo = mock(DartCompanyRepository.class);
        kis = mock(KoreaInvestmentService.class);
        status = mock(StockStatusService.class);
        bonus = mock(BonusIssueService.class);
        collector = new StockFinancialDataCollector(dailyRepo, mock(StockQuarterlyFinancialRepository.class), kis,
                mock(RestTemplate.class), new ObjectMapper(), mock(StockMasterService.class), dartRepo, companyRepo);
        collector.stockStatusService = status;
        collector.bonusIssueService = bonus;
        collector.kisStatementEnabled = false;   // 운영 기본 — KIS 재무 API 는 종료됐다
        today = new StockFinancialData();
        when(dailyRepo.findByStockCodeAndReportDate(anyString(), any())).thenReturn(Optional.of(today));
        when(dartRepo.findByStockCodeAndStatus(anyString(), anyString())).thenReturn(List.of());
        when(status.isPreferredSharesLoaded()).thenReturn(true);
        when(bonus.isLoaded()).thenReturn(true);
        quote("12860", "12860");
    }

    /** KIS 현재가 — price 현재가, base 그날 기준가(권리락 날엔 나뉜 값). */
    private void quote(String price, String base) throws Exception {
        when(kis.getStockPrice(SPIGEN)).thenReturn(new ObjectMapper().readTree(
                "{\"rt_cd\":\"0\",\"output\":{\"hts_kor_isnm\":\"슈피겐코리아\",\"stck_prpr\":\"" + price + "\",\"stck_sdpr\":\"" + base
                        + "\",\"hts_avls\":\"767\",\"per\":\"1.60\",\"pbr\":\"0.15\",\"eps\":\"8000\",\"bps\":\"86000\",\"lstn_stcn\":\"5964230\"}}"));
    }

    private static DartControllingFinancial report(int year, String reprt, String ni, String niPrev, String equity, LocalDate filedOn) {
        return DartControllingFinancial.builder().stockCode(SPIGEN).corpCode("00958521").bsnsYear(year).reprtCode(reprt)
                .fsDiv("CFS").status(DartControllingFinancial.STATUS_OK).filedOn(filedOn)
                .ctrlNetIncome(new BigDecimal(ni)).ctrlNetIncomePrev(new BigDecimal(niPrev))
                .ctrlEquity(new BigDecimal(equity)).collectedAt(LocalDateTime.now()).build();
    }

    /** 최근 4분기 지배주주 순이익 561.41억(= EPS 9,413원 × 5,964,230주)·지배지분 자본 5,612.88억(= BPS 94,109원 × 같은 주식 수). */
    private void dartReports() {
        when(companyRepo.findById(SPIGEN)).thenReturn(Optional.of(DartCompany.builder().stockCode(SPIGEN)
                .corpCode("00958521").fiscalMonth("12").collectedAt(LocalDateTime.now()).build()));
        LocalDate now = LocalDate.now();
        when(dartRepo.findByStockCodeAndStatus(eq(SPIGEN), eq(DartControllingFinancial.STATUS_OK))).thenReturn(List.of(
                report(2026, "11014", "420.00", "300.00", "5612.88", now.minusDays(40)),
                report(2025, "11011", "441.41", "380.00", "5200.00", now.minusDays(270))));
    }

    private void awaitingListing() {
        when(bonus.pendingShares(eq(SPIGEN), any(), anyLong())).thenReturn(NEW_SHARES);
    }

    @Test
    @DisplayName("재현(슈피겐코리아): 신주 상장 전이면 그 주식까지 넣어 나눈다 — PER 1.4·PBR 0.14 가 PER 4.1·PBR 0.41(공개 EPS 3,056·BPS 31,198)")
    void perShareValuesIncludeSharesAwaitingListing() {
        dartReports();
        awaitingListing();

        assertThat(collector.collectStockFinancialDataSimple(SPIGEN)).isTrue();

        assertThat(today.getEps()).as("561.41억 ÷ 17,991,230주").isEqualByComparingTo("3120");
        assertThat(today.getPer()).isEqualByComparingTo("4.1");
        assertThat(today.getBps()).as("5,612.88억 ÷ 17,991,230주").isEqualByComparingTo("31198");
        assertThat(today.getPbr()).isEqualByComparingTo("0.41");
        assertThat(today.getPerBasis()).isEqualTo("CTRL");
        assertThat(today.getMarketCap()).as("시가총액은 KIS 값 그대로").isEqualByComparingTo("767");
        assertThat(collector.drainStateSummary()).contains("무상증자 신주 상장 전");
        verify(bonus).pendingShares(SPIGEN, LocalDate.now(), 5_964_230L);
    }

    @Test
    @DisplayName("기다리는 신주가 없으면 종전과 같다 — 상장주식수로 나눈다")
    void noPendingSharesLeavesValuesUnchanged() {
        dartReports();

        assertThat(collector.collectStockFinancialDataSimple(SPIGEN)).isTrue();

        assertThat(today.getEps()).isEqualByComparingTo("9413");
        assertThat(today.getPer()).isEqualByComparingTo("1.4");
        assertThat(today.getPbr()).isEqualByComparingTo("0.14");
    }

    @Test
    @DisplayName("권리락 날 아침, KIS 현재가가 아직 전날 종가면(기준가의 3배) 주식 수도 전날 것으로 나눈다 — 가격과 주식 수의 시점을 맞춘다")
    void unadjustedPriceOnTheExDateKeepsTheOldShareCount() throws Exception {
        quote("34600", "11530");
        dartReports();
        awaitingListing();

        assertThat(collector.collectStockFinancialDataSimple(SPIGEN)).isTrue();

        assertThat(today.getEps()).isEqualByComparingTo("9413");
        assertThat(today.getPer()).as("34,600 ÷ 9,413").isEqualByComparingTo("3.7");
    }

    @Test
    @DisplayName("KIS 가 준 주당 값밖에 없는 종목은 신주를 반영한 값인지 알 수 없다 — PER·EPS·PBR·BPS 를 모른다로 둔다")
    void kisOnlyValuesBecomeUnknown() {
        awaitingListing();   // DART 자료 없음 → per_basis KIS

        assertThat(collector.collectStockFinancialDataSimple(SPIGEN)).isTrue();

        assertThat(today.getPerBasis()).isEqualTo("KIS");
        assertThat(today.getRoe()).as("8,000 ÷ 86,000 — 둘 다 KIS 값이라 주식 수와 무관한 비율이다").isEqualByComparingTo("9.30");
        assertThat(today.getEps()).isNull();
        assertThat(today.getPer()).isNull();
        assertThat(today.getBps()).isNull();
        assertThat(today.getPbr()).isNull();
    }

    @Test
    @DisplayName("일정을 한 번도 못 받았으면 상장주식수로 나누고 회차 요약에 남긴다 — '없다'와 '모른다'를 가린다")
    void notLoadedIsCountedInTheSummary() {
        when(bonus.isLoaded()).thenReturn(false);
        dartReports();

        assertThat(collector.collectStockFinancialDataSimple(SPIGEN)).isTrue();

        assertThat(today.getEps()).isEqualByComparingTo("9413");
        assertThat(collector.drainStateSummary()).contains("무상증자 일정 미수신");
        verify(bonus, never()).pendingShares(anyString(), any(), anyLong());
    }
}
