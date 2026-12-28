package com.myplatform.backend.preliminaryresult;

import com.myplatform.backend.entity.EarningsDisclosure;
import com.myplatform.backend.repository.EarningsDisclosureRepository;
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

import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** 어느 공시를 읽을지 고르는 조회를 실제 DB(H2, MySQL 모드)에서 돌린다 — 제목 조건이 곧 규칙이라 목(mock)으로는 볼 수 없다. */
@SpringBootTest(classes = PreliminaryResultRepositoryTest.JpaOnly.class, webEnvironment = SpringBootTest.WebEnvironment.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:prelim;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
        "spring.flyway.enabled=false"
})
@Transactional
class PreliminaryResultRepositoryTest {

    @Configuration
    @ImportAutoConfiguration({DataSourceAutoConfiguration.class, DataSourceTransactionManagerAutoConfiguration.class,
            HibernateJpaAutoConfiguration.class, DataJpaRepositoriesAutoConfiguration.class})
    @EntityScan(basePackageClasses = {PreliminaryResult.class, EarningsDisclosure.class})
    @EnableJpaRepositories(basePackageClasses = {PreliminaryResultRepository.class, EarningsDisclosureRepository.class})
    static class JpaOnly {}

    @Autowired
    EarningsDisclosureRepository disclosures;
    @Autowired
    PreliminaryResultRepository results;

    private void filed(String rceptNo, String title) {
        disclosures.saveAndFlush(EarningsDisclosure.builder().rceptNo(rceptNo).rceptDt(rceptNo.substring(0, 8)).reportNm(title)
                .corpCode("00126380").corpName("삼성전자").disclosureType("PRELIMINARY").build());
    }

    @Test
    @DisplayName("1년 전 같은 철은 처음 낸 실적만, 오래된 것부터 — 정정·자회사·예고와 창 밖의 것은 뺀다")
    void firstResultsOfTheSameSeason() {
        filed("20260418000001", "연결재무제표기준영업(잠정)실적(공정공시)              ");
        filed("20260210000001", "매출액또는손익구조30%(대규모법인은15%)이상변동              ");
        filed("20260108000001", "영업(잠정)실적(공정공시)              ");
        filed("20251225000001", "연결재무제표기준영업(잠정)실적(공정공시)");
        filed("20260109000001", "[기재정정]연결재무제표기준영업(잠정)실적(공정공시)");
        filed("20260110000001", "연결재무제표기준영업(잠정)실적(공정공시)(자회사의 주요경영사항)");
        filed("20260111000001", "결산실적공시예고(안내공시)");
        filed("20260315000001", "사업보고서 (2025.12)");
        filed("20251224000001", "연결재무제표기준영업(잠정)실적(공정공시)");
        filed("20260419000001", "연결재무제표기준영업(잠정)실적(공정공시)");

        assertThat(disclosures.findFirstResultsBetween("20251225", "20260418")).extracting(EarningsDisclosure::getRceptNo)
                .containsExactly("20251225000001", "20260108000001", "20260210000001", "20260418000001");
        assertThat(disclosures.findPreliminaryResultsSince("20260111")).extracting(EarningsDisclosure::getRceptNo)
                .as("새 공시는 예고·정정까지, 최근 것부터")
                .containsExactly("20260419000001", "20260418000001", "20260210000001", "20260111000001");
    }

    @Test
    @DisplayName("실적이 나온 날을 찾을 땐 그 종목·그 상태·그 기간의 행만 본다")
    void rowsOfTheSamePeriod() {
        LocalDate dec = LocalDate.of(2025, 12, 31);
        read("1", "005930", PreliminaryResult.PAST, dec);
        read("2", "005930", PreliminaryResult.NOT_QUARTER, dec);
        read("3", "005930", PreliminaryResult.PAST, LocalDate.of(2025, 6, 30));
        read("4", "000660", PreliminaryResult.PAST, dec);
        read("5", "005930", PreliminaryResult.OK, LocalDate.of(2026, 3, 31));
        read("6", "005930", PreliminaryResult.UNREADABLE, null);

        assertThat(results.findByStockCodeInAndStatusInAndPeriodEndBetween(List.of("005930"),
                Set.of(PreliminaryResult.PAST, PreliminaryResult.OK), LocalDate.of(2025, 7, 28), LocalDate.of(2026, 4, 28)))
                .extracting(PreliminaryResult::getRceptNo).containsExactlyInAnyOrder("1", "5");
    }

    private void read(String rceptNo, String code, String status, LocalDate periodEnd) {
        results.saveAndFlush(PreliminaryResult.builder().rceptNo(rceptNo).stockCode(code).status(status).periodEnd(periodEnd)
                .announcedOn(LocalDate.of(2026, 1, 8)).collectedAt(LocalDate.of(2026, 12, 30).atTime(8, 10)).build());
    }
}
