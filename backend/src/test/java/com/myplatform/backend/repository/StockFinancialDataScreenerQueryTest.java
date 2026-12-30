package com.myplatform.backend.repository;

import com.myplatform.backend.entity.StockFinancialData;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.data.jpa.autoconfigure.DataJpaRepositoriesAutoConfiguration;
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 스크리너 3곳(마법의 공식·PEG·성장)의 "종목별 최신 행" 선택은 미래 날짜 행을 집지 않는다(2026-10-01 감사).
 *
 * <p>운영 실측: 네이버 크롤이 남긴 {@code report_date=2026-12-31} 추정치 행 342개는 PER 이 전부 비어 있다.
 * 쿼리가 {@code MAX(report_date)} 로 그 행을 "최신"으로 집으면 조건을 못 넘어 <b>종목이 통째로 빠진다</b> —
 * 그중 오늘 KIS 행 기준으로는 조건을 넘는 종목이 251개(마법의 공식 후보 854 → 원래 약 1,105)였다.
 * 읽는 쪽 규칙({@code FinancialRowSynthesizer.excludeFutureDated}, 2026-09-02)을 이 세 쿼리만 빠뜨렸다.
 *
 * <p>인메모리 H2(MySQL 모드)에서 실제 JPQL 을 돌린다 — 설정은 {@link SignalOutcomeRepositoryD3Test} 와 같다.
 */
@SpringBootTest(classes = StockFinancialDataScreenerQueryTest.JpaOnly.class, webEnvironment = SpringBootTest.WebEnvironment.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:screenerlatest;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
        "spring.flyway.enabled=false"
})
@Transactional
class StockFinancialDataScreenerQueryTest {

    @Configuration
    @ImportAutoConfiguration({DataSourceAutoConfiguration.class, DataSourceTransactionManagerAutoConfiguration.class,
            HibernateJpaAutoConfiguration.class, DataJpaRepositoriesAutoConfiguration.class})
    @EntityScan(basePackageClasses = StockFinancialData.class)
    @EnableJpaRepositories(basePackageClasses = StockFinancialDataRepository.class)
    static class JpaOnly {}

    @Autowired
    StockFinancialDataRepository repo;

    private static final LocalDate TODAY = LocalDate.now();
    /** 연말 추정치 행 — 항상 오늘보다 뒤가 되게 잡는다(12-31 이 오늘이면 테스트가 미래를 못 만든다). */
    private static final LocalDate ESTIMATE_DATE = TODAY.plusDays(91);

    /** KIS 일별 스냅샷 행 — 시총이 채워져 있다. */
    private StockFinancialData kisRow(String code, String per, String roe, String opm, String peg,
                                      String epsGrowth, String profitGrowth) {
        return repo.saveAndFlush(StockFinancialData.builder()
                .stockCode(code).stockName(code).market("KOSPI").reportDate(TODAY)
                .marketCap(new BigDecimal("1000"))
                .per(dec(per)).roe(dec(roe)).operatingMargin(dec(opm))
                .peg(dec(peg)).epsGrowth(dec(epsGrowth)).profitGrowth(dec(profitGrowth))
                .build());
    }

    /** 네이버 연말 추정치 행 — 운영의 342개처럼 PER·PEG 가 비어 있고 시총도 없다. */
    private StockFinancialData estimateRow(String code, String per, String roe, String opm) {
        return repo.saveAndFlush(StockFinancialData.builder()
                .stockCode(code).stockName(code).market("KOSPI").reportDate(ESTIMATE_DATE)
                .per(dec(per)).roe(dec(roe)).operatingMargin(dec(opm))
                .build());
    }

    private static BigDecimal dec(String v) {
        return v == null ? null : new BigDecimal(v);
    }

    @Test
    @DisplayName("최근 성장률 — KIS 행 중 성장률이 있는 행만 최신순, 범위 밖·미래·네이버 행은 빼고 오늘 행(성장률 아직 없음)도 뺀다(2026-11-10)")
    void recentGrowthRowsForTheBatchWindow() {
        // 어제 행: 2단계가 채운 성장률 / 오늘 행: 1단계만 지나 성장률 없음(재무 수집 중)
        repo.saveAndFlush(StockFinancialData.builder().stockCode("052790").stockName("액토즈").market("KOSDAQ")
                .reportDate(TODAY.minusDays(1)).marketCap(new BigDecimal("534")).profitGrowth(new BigDecimal("539.76")).build());
        kisRow("052790", "1.0", "17.9", "51.1", null, null, null);
        // 범위(7일) 밖·네이버 행(시총 없음)·미래 행은 읽지 않는다
        repo.saveAndFlush(StockFinancialData.builder().stockCode("000001").stockName("옛").market("KOSPI")
                .reportDate(TODAY.minusDays(30)).marketCap(new BigDecimal("1000")).profitGrowth(new BigDecimal("10")).build());
        repo.saveAndFlush(StockFinancialData.builder().stockCode("000002").stockName("네이버").market("KOSPI")
                .reportDate(TODAY.minusDays(2)).profitGrowth(new BigDecimal("20")).build());
        repo.saveAndFlush(StockFinancialData.builder().stockCode("000003").stockName("미래").market("KOSPI")
                .reportDate(ESTIMATE_DATE).marketCap(new BigDecimal("1000")).profitGrowth(new BigDecimal("30")).build());

        List<Object[]> rows = repo.findRecentGrowthRows(TODAY.minusDays(7));

        assertThat(rows).hasSize(1);
        assertThat(rows.get(0)[0]).isEqualTo("052790");
        assertThat(rows.get(0)[1]).isEqualTo(TODAY.minusDays(1));
        assertThat((BigDecimal) rows.get(0)[2]).isEqualByComparingTo("539.76");
    }

    @Test
    @DisplayName("마법의 공식 — 오늘 행이 조건을 넘으면 미래 추정치 행(PER 없음) 때문에 종목이 빠지지 않는다")
    void magicFormulaKeepsStockWithFutureEstimateRow() {
        kisRow("A00001", "5.0", "15.0", "10.0", null, null, null);
        estimateRow("A00001", null, null, null);
        kisRow("B00002", "6.0", "12.0", "8.0", null, null, null);   // 미래 행 없는 대조

        List<StockFinancialData> rows = repo.findForMagicFormula(null);

        assertThat(rows).extracting(StockFinancialData::getStockCode).containsExactlyInAnyOrder("A00001", "B00002");
        assertThat(rows).extracting(StockFinancialData::getReportDate).containsOnly(TODAY);
    }

    @Test
    @DisplayName("마법의 공식 — 추정치 행이 조건을 넘어도 그 값(미래)을 읽지 않고 오늘 행을 쓴다")
    void magicFormulaNeverReadsTheEstimate() {
        kisRow("C00003", "10.0", "10.0", "5.0", null, null, null);
        estimateRow("C00003", "3.0", "30.0", "40.0");                  // 그럴듯한 추정치 — 읽으면 1등이 된다

        List<StockFinancialData> rows = repo.findForMagicFormula(null);

        assertThat(rows).singleElement().satisfies(r -> {
            assertThat(r.getReportDate()).isEqualTo(TODAY);
            assertThat(r.getPer()).isEqualByComparingTo("10.0");
        });
    }

    @Test
    @DisplayName("종목별 가장 새 시가총액(2026-11-19) — 오늘 수집이 도는 중이라 오늘 행이 일부 종목에만 있어도 나머지 종목이 빠지지 않는다. "
            + "창 밖·네이버 행(시총 없음)·미래 행은 읽지 않는다")
    void latestMarketCapPerStockSurvivesPartialCollectionDay() {
        // 오늘 행이 이미 쓰인 종목 — 어제 행도 있다(가장 새 행만)
        repo.saveAndFlush(StockFinancialData.builder().stockCode("005930").stockName("삼성전자").market("KOSPI")
                .reportDate(TODAY.minusDays(1)).marketCap(new BigDecimal("11000000")).build());
        repo.saveAndFlush(StockFinancialData.builder().stockCode("005930").stockName("삼성전자").market("KOSPI")
                .reportDate(TODAY).marketCap(new BigDecimal("11200000")).build());
        // 오늘 수집 차례가 아직 안 온 종목 — 어제 행뿐
        repo.saveAndFlush(StockFinancialData.builder().stockCode("000660").stockName("SK하이닉스").market("KOSPI")
                .reportDate(TODAY.minusDays(1)).marketCap(new BigDecimal("8000000")).build());
        // 창(10일) 밖 · 네이버 분기 행(시총 없음) · 미래 행
        repo.saveAndFlush(StockFinancialData.builder().stockCode("111110").stockName("옛").market("KOSPI")
                .reportDate(TODAY.minusDays(30)).marketCap(new BigDecimal("50000")).build());
        repo.saveAndFlush(StockFinancialData.builder().stockCode("222220").stockName("네이버행").market("KOSPI")
                .reportDate(TODAY.minusDays(2)).build());
        repo.saveAndFlush(StockFinancialData.builder().stockCode("000660").stockName("SK하이닉스").market("KOSPI")
                .reportDate(ESTIMATE_DATE).marketCap(new BigDecimal("1")).build());

        List<Object[]> rows = repo.findLatestMarketCapPerStockSince(TODAY.minusDays(10));

        assertThat(rows).hasSize(2);
        java.util.Map<String, BigDecimal> caps = new java.util.HashMap<>();
        for (Object[] r : rows) caps.put((String) r[0], (BigDecimal) r[1]);
        assertThat(caps.get("005930")).isEqualByComparingTo("11200000");
        assertThat(caps.get("000660")).isEqualByComparingTo("8000000");
        // 종전 조회는 '가장 최근 수집일' 행만 준다 — 수집 도중이면 일부 종목만 온다(주도주 대상이 줄어드는 길)
        assertThat(repo.findLatestMarketCaps()).hasSize(1);
    }

    @Test
    @DisplayName("날짜를 골라 읽는 일별 행(저평가 목록의 20·60거래일 등락) — 물은 종목·물은 날짜만, 네이버 행(시총 없음)과 미래 행은 빼고")
    void dailyRowsOnGivenDates() {
        LocalDate then = TODAY.minusDays(30);
        for (String code : List.of("F00006", "F00007")) {
            for (LocalDate day : List.of(then, then.plusDays(1), TODAY)) {
                repo.saveAndFlush(StockFinancialData.builder().stockCode(code).stockName(code).market("KOSPI").reportDate(day)
                        .marketCap(new BigDecimal("1000")).currentPrice(new BigDecimal("5000")).build());
            }
        }
        repo.saveAndFlush(StockFinancialData.builder().stockCode("F00008").stockName("네이버").market("KOSPI").reportDate(then)
                .currentPrice(new BigDecimal("5000")).build());
        repo.saveAndFlush(StockFinancialData.builder().stockCode("F00006").stockName("미래").market("KOSPI").reportDate(ESTIMATE_DATE)
                .marketCap(new BigDecimal("1000")).currentPrice(new BigDecimal("5000")).build());

        List<StockFinancialData> rows = repo.findDailyRowsOn(List.of("F00006", "F00008"), List.of(then, ESTIMATE_DATE));

        assertThat(rows).extracting(StockFinancialData::getStockCode).containsExactly("F00006");
        assertThat(rows.get(0).getReportDate()).isEqualTo(then);
    }

    @Test
    @DisplayName("PEG — 오늘 행에 PEG 가 있으면 미래 행(PEG 없음) 때문에 빠지지 않는다")
    void lowPegKeepsStockWithFutureEstimateRow() {
        kisRow("D00004", "8.0", "12.0", "6.0", "0.8", "20.0", "20.0");
        estimateRow("D00004", null, null, null);

        List<StockFinancialData> rows = repo.findLowPegStocks(null, null);

        assertThat(rows).extracting(StockFinancialData::getStockCode).containsExactly("D00004");
        assertThat(rows.get(0).getReportDate()).isEqualTo(TODAY);
    }

    @Test
    @DisplayName("성장 데이터 — 오늘 행에 PER·성장률이 있으면 미래 행 때문에 빠지지 않는다")
    void growthDataKeepsStockWithFutureEstimateRow() {
        kisRow("E00005", "10.0", "9.0", "4.0", null, null, "15.0");
        estimateRow("E00005", null, null, null);

        List<StockFinancialData> rows = repo.findStocksWithGrowthData();

        assertThat(rows).extracting(StockFinancialData::getStockCode).containsExactly("E00005");
        assertThat(rows.get(0).getReportDate()).isEqualTo(TODAY);
    }
}
