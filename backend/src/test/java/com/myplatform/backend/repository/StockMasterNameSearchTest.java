package com.myplatform.backend.repository;

import com.myplatform.backend.entity.StockMaster;
import org.junit.jupiter.api.BeforeEach;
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

import jakarta.persistence.EntityManager;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 종목 검색(2026-12-30) — 거래소 이름으로도, 회사명으로도 찾는다.
 *
 * <p>재현(운영): '현대차'를 치면 현대차증권·현대차우·현대차2우B 만 나오고 현대차가 없었다 — 종목표에 '현대자동차'로 적혀 있었다. KT·KT&G·SK바이오팜도 같다.
 */
@SpringBootTest(classes = StockMasterNameSearchTest.JpaOnly.class, webEnvironment = SpringBootTest.WebEnvironment.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:mastername;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
        "spring.flyway.enabled=false"
})
@Transactional
class StockMasterNameSearchTest {

    @Configuration
    @ImportAutoConfiguration({DataSourceAutoConfiguration.class, DataSourceTransactionManagerAutoConfiguration.class,
            HibernateJpaAutoConfiguration.class, DataJpaRepositoriesAutoConfiguration.class})
    @EntityScan(basePackageClasses = StockMaster.class)
    @EnableJpaRepositories(basePackageClasses = StockMasterRepository.class)
    static class JpaOnly {}

    @Autowired
    StockMasterRepository repo;
    @Autowired
    EntityManager em;

    private void save(String code, String name, String companyName, String source) {
        repo.save(StockMaster.builder().stockCode(code).stockName(name).companyName(companyName).market("KOSPI").source(source).build());
    }

    private List<String> found(String keyword) {
        return repo.search(keyword, 20).stream().map(StockMaster::getStockName).toList();
    }

    @BeforeEach
    void rows() {
        save("005380", "현대차", "현대자동차", "KRX");
        save("001500", "현대차증권", "현대차증권", "KRX");
        save("005385", "현대차우", null, "KIS");
        save("030200", "KT", "케이티", "KRX");
        save("033780", "KT&G", "케이티앤지", "KRX");
        save("036030", "케이티알파", "케이티알파", "KRX");
        save("043610", "KT지니뮤직", "케이티지니뮤직", "KRX");
        em.flush();
    }

    @Test
    @DisplayName("재현: '현대차'를 치면 현대차가 맨 앞이다 — '현대자동차'로 쳐도 같은 회사가 나온다")
    void bothNamesFindTheCompany() {
        assertThat(found("현대차")).containsExactly("현대차", "현대차우", "현대차증권");
        assertThat(found("현대자동차")).containsExactly("현대차");
        assertThat(found("KT")).containsExactly("KT", "KT&G", "KT지니뮤직");
        assertThat(found("케이티")).containsExactly("KT", "KT&G", "케이티알파", "KT지니뮤직");
        assertThat(found("케이티앤지")).containsExactly("KT&G");
        assertThat(found("005380")).containsExactly("현대차");
        assertThat(found("없는회사")).isEmpty();
    }

    @Test
    @DisplayName("종목명만 고친다 — 손으로 넣은 행은 그대로, 회사명·시장도 그대로")
    void renameKeepsTheRest() {
        save("010120", "엘에스일렉트릭", "엘에스일렉트릭", "KRX");
        save("999990", "내가 적은 이름", null, "MANUAL");
        em.flush();

        assertThat(repo.rename("010120", "LS ELECTRIC")).isEqualTo(1);
        assertThat(repo.rename("999990", "다른 이름")).isZero();
        assertThat(repo.rename("069500", "KODEX 200")).as("없는 종목은 만들지 않는다").isZero();
        em.clear();

        StockMaster ls = repo.findById("010120").orElseThrow();
        assertThat(ls.getStockName()).isEqualTo("LS ELECTRIC");
        assertThat(ls.getCompanyName()).isEqualTo("엘에스일렉트릭");
        assertThat(ls.getMarket()).isEqualTo("KOSPI");
        assertThat(repo.findById("999990").orElseThrow().getStockName()).isEqualTo("내가 적은 이름");
        assertThat(repo.existsById("069500")).isFalse();
    }
}
