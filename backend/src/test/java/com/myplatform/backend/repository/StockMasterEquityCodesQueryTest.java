package com.myplatform.backend.repository;

import com.myplatform.backend.entity.StockMaster;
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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 재무 수집 대상 — 종목마스터의 상장 주식(2026-12-24).
 *
 * <p>운영 실측: 새로 상장한 회사는 종목코드에 글자가 든다(0091L0 엔키화이트햇 …). 이 쿼리가 숫자 6자리만 받아 79종목 중
 * 74종목이 한 번도 수집되지 않았다 — 재무 행이 없으니 저평가·주도주 목록에 나올 수 없었다(엔키화이트햇은 시가총액 1조 원대).
 */
@SpringBootTest(classes = StockMasterEquityCodesQueryTest.JpaOnly.class, webEnvironment = SpringBootTest.WebEnvironment.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:masterequity;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
        "spring.flyway.enabled=false"
})
@Transactional
class StockMasterEquityCodesQueryTest {

    @Configuration
    @ImportAutoConfiguration({DataSourceAutoConfiguration.class, DataSourceTransactionManagerAutoConfiguration.class,
            HibernateJpaAutoConfiguration.class, DataJpaRepositoriesAutoConfiguration.class})
    @EntityScan(basePackageClasses = StockMaster.class)
    @EnableJpaRepositories(basePackageClasses = StockMasterRepository.class)
    static class JpaOnly {}

    @Autowired
    StockMasterRepository repo;

    private void save(String code, String market, boolean active) {
        repo.saveAndFlush(StockMaster.builder().stockCode(code).stockName(code).market(market).isActive(active).build());
    }

    @Test
    @DisplayName("재현: 새 형식 종목코드(글자가 든 6자리)의 신규 상장사도 재무 수집 대상에 든다")
    void newFormatCodesAreIncluded() {
        save("005930", "KOSPI", true);
        save("0091L0", "KOSDAQ", true);
        save("0220W0", "KOSPI", true);

        assertThat(repo.findActiveEquityCodes()).containsExactly("005930", "0091L0", "0220W0");
    }

    @Test
    @DisplayName("ETF·KONEX·시장을 모르는 우선주·비활성·형식이 틀린 코드는 그대로 뺀다")
    void nonEquitiesStayOut() {
        save("005930", "KOSPI", true);
        save("069500", "ETF", true);
        save("0000A0", "KONEX", true);
        save("00680K", null, true);
        save("000010", "KOSPI", false);
        save("finance", "KOSPI", true);

        assertThat(repo.findActiveEquityCodes()).containsExactly("005930");
    }
}
