package com.myplatform.backend.dartfinancial;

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
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 최근 4분기의 짝이 특이한 종목 질의(§4c.67) — 기동 때 오늘 행을 다시 계산할 후보다. 실제 DB(H2, MySQL 모드)에서 돌린다.
 */
@SpringBootTest(classes = DartUnusualPairQueryTest.JpaOnly.class, webEnvironment = SpringBootTest.WebEnvironment.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:dartpair;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
        "spring.flyway.enabled=false"
})
@Transactional
class DartUnusualPairQueryTest {

    @Configuration
    @ImportAutoConfiguration({DataSourceAutoConfiguration.class, DataSourceTransactionManagerAutoConfiguration.class,
            HibernateJpaAutoConfiguration.class, DataJpaRepositoriesAutoConfiguration.class})
    @EntityScan(basePackageClasses = DartControllingFinancial.class)
    @EnableJpaRepositories(basePackageClasses = DartControllingFinancialRepository.class)
    static class JpaOnly {}

    @Autowired
    DartControllingFinancialRepository reports;

    private void pair(String code, LocalDate filedOn, String latestFs, String annualFs, String annualRevenue, String comparativeRevenue) {
        reports.save(row(code, 2025, "11011", annualFs, LocalDate.of(2026, 3, 18), annualRevenue, null));
        reports.save(row(code, 2026, "11014", latestFs, filedOn, "100", comparativeRevenue));
    }

    private static DartControllingFinancial row(String code, int year, String reprt, String fs, LocalDate filedOn, String revenue, String comparative) {
        return DartControllingFinancial.builder().stockCode(code).corpCode("00000000").bsnsYear(year).reprtCode(reprt).fsDiv(fs)
                .status(DartControllingFinancial.STATUS_OK).filedOn(filedOn).incomeParsed(true).quarterParsed(true)
                .revenue(new BigDecimal(revenue)).revenuePrev(comparative == null ? null : new BigDecimal(comparative))
                .collectedAt(LocalDateTime.of(2026, 11, 16, 21, 30)).build();
    }

    @Test
    @DisplayName("연결/별도가 다르거나 직전 연간 매출이 비교 칸보다 작은 종목만 — 평범한 짝과 묵은 보고서는 뺀다")
    void findsOnlyUnusualPairs() {
        LocalDate november = LocalDate.of(2026, 11, 12);
        pair("092600", november, "OFS", "OFS", "630.13", "754.15");
        pair("200670", november, "CFS", "OFS", "1700.53", "1240.32");
        pair("005930", november, "CFS", "CFS", "3000", "2200");
        pair("111111", LocalDate.of(2026, 5, 15), "CFS", "OFS", "1000", "700");

        assertThat(reports.findCodesWithUnusualPair(LocalDate.of(2026, 6, 7))).containsExactlyInAnyOrder("092600", "200670");
    }
}
