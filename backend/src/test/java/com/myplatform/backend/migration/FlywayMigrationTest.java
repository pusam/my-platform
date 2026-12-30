package com.myplatform.backend.migration;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * 실제 MariaDB 상에서 Flyway 마이그레이션 전체 적용을 검증하는 통합 테스트.
 *
 * <p><b>왜</b>: {@code ApplicationContextSmokeTest} 는 H2 + {@code flyway.enabled=false} 라
 * 마이그레이션이 CI 에서 한 번도 실행되지 않는다 — 스모크는 빈 와이어링만 가드하고 스키마는 무방비다.
 * V36(자기조인 DELETE+UNIQUE)·V37·V38 이 연달아 붙은 지금, MariaDB 전용 DDL 오류가 있으면
 * 배포 후 헬스체크에서야 드러난다. 이 테스트가 스키마를 가드한다.
 *
 * <p><b>구조</b>: 운영을 충실히 재현한다. 이 프로젝트의 마이그레이션은 <b>빈 스키마에 self-contained 하지
 * 않다</b> — {@code V1__baseline.sql} 은 no-op 이고, 베이스 테이블은 레거시 ddl-auto 시절 Hibernate 가
 * 만들었으며 운영 Flyway 는 {@code baseline-version=14} 로 V15+ 만 적용한다(§17). 그래서:
 * <ol>
 *   <li>레거시 베이스 테이블의 <b>최소 스텁</b>({@code db/testfixture/legacy_base_stub.sql})을 Flyway 실행
 *       전에 JDBC 로 심는다 → 스키마가 non-empty 가 되어 {@code baseline-on-migrate} 가 트리거된다.</li>
 *   <li>Flyway 를 {@code baselineVersion=14} 로 실행 → 운영과 동일하게 V15→V38 을 적용한다.</li>
 * </ol>
 *
 * <p>스텁은 Testcontainers 의 {@code withInitScript}(내부 {@code ScriptUtils}) 대신 직접 JDBC 로 실행한다
 * — 해당 경로가 shaded commons-io 클래스패스에 의존해 이 버전 조합에서 깨졌고, 직접 실행이 더 견고하다.
 *
 * <p>스모크(@SpringBootTest)와 역할 중복을 피하려고 <b>컨텍스트를 로드하지 않고 Flyway Core API 를 단독
 * 실행</b>한다. {@code @Tag("migration")} 이라 기본 {@code test} 태스크에서 제외되고 {@code migrationTest}
 * 태스크로만 실행된다(로컬은 Docker Desktop, CI 는 build-backend 별도 step).
 */
@Tag("migration")
@Testcontainers
class FlywayMigrationTest {

    private static final String STUB_RESOURCE = "db/testfixture/legacy_base_stub.sql";

    // 운영과 동일한 MariaDB 버전(docker-compose.yml).
    @Container
    @SuppressWarnings("resource")
    static final MariaDBContainer<?> MARIADB = new MariaDBContainer<>(DockerImageName.parse("mariadb:11.2"));

    @Test
    void migratesLegacyBaselineToLatestOnRealMariaDb() throws Exception {
        // Flyway 실행 전 레거시 베이스 스텁을 심어 스키마를 non-empty 로 만든다(baseline-on-migrate 트리거).
        applyLegacyBaseStub();
        // V62 는 데이터 마이그레이션이다 — 행이 있어야 writer 구분(KIS 만 비우고 네이버는 그대로)을 검증할 수 있다.
        seedGrowthRowsForV62();
        // V63 도 데이터 마이그레이션 — 오독 행(TTM 매출 없음)만 비우고 TTM 행·네이버 행은 그대로인지 본다.
        seedOperatingMarginRowsForV63();

        Flyway flyway = Flyway.configure()
                .dataSource(MARIADB.getJdbcUrl(), MARIADB.getUsername(), MARIADB.getPassword())
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)   // 스텁으로 non-empty 인 스키마에 baseline(v14) 자동 기록
                .baselineVersion("14")     // 운영 설정과 동일 — V1~V14 는 건너뛰고 V15+ 만 적용
                .validateOnMigrate(true)
                .load();

        // V68 은 V55·V64 표의 행으로 대상을 고른다 — 그 표가 생긴 뒤에야 심을 수 있어 67 까지 먼저 올린다.
        Flyway.configure()
                .dataSource(MARIADB.getJdbcUrl(), MARIADB.getUsername(), MARIADB.getPassword())
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .baselineVersion("14")
                .target("67")
                .load()
                .migrate();
        seedStaleFinancialRowsForV68();
        seedTallyRowForV70();
        seedEstimateRowsForV73();
        // V86 도 데이터 마이그레이션 — 잠정실적 표(V84)가 생긴 뒤에 심는다.
        Flyway.configure()
                .dataSource(MARIADB.getJdbcUrl(), MARIADB.getUsername(), MARIADB.getPassword())
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .baselineVersion("14")
                .target("85")
                .load()
                .migrate();
        seedMisattributedDisclosuresForV86();

        // --- 검증 1: 마이그레이션이 예외 없이 성공하고 실제로 무언가 적용되었다 ---
        MigrateResult result = flyway.migrate();
        assertThat(result.success).as("Flyway migrate() 성공").isTrue();
        assertThat(result.migrationsExecuted).as("V15+ 마이그레이션이 적용됨").isGreaterThan(0);

        // --- 검증 2: 최신 버전 도달 (하드코딩 대신 pending 이 없음을 확인 → 새 마이그레이션 자동 추종) ---
        MigrationInfo current = flyway.info().current();
        assertThat(current).as("적용된 마이그레이션이 존재").isNotNull();
        assertThat(flyway.info().pending()).as("미적용(pending) 마이그레이션이 없어야 최신 도달").isEmpty();

        // --- 검증 3 (V36 회귀 가드): signal_outcome 에 (signal_type, stock_code, signal_date) UNIQUE 존재 ---
        assertThat(uniqueConstraintCount("signal_outcome", "uq_so_type_code_date"))
                .as("V36 signal_outcome UNIQUE 제약(uq_so_type_code_date)이 적용되어야 함")
                .isEqualTo(1);

        // --- 검증 4 (V40 도달 확인): overnight_us_snapshot 생성 + snapshot_date UNIQUE(일 1행 UPSERT 전제) ---
        assertThat(uniqueConstraintCount("overnight_us_snapshot", "uk_ous_snapshot_date"))
                .as("V40 overnight_us_snapshot 테이블과 UNIQUE 제약(uk_ous_snapshot_date)이 적용되어야 함")
                .isEqualTo(1);

        // --- 검증 5 (V41 도달 확인): signal_outcome.rvol_at_signal 컬럼 추가(NULL=미수집 스냅샷) ---
        assertThat(columnCount("signal_outcome", "rvol_at_signal"))
                .as("V41 signal_outcome.rvol_at_signal 컬럼이 적용되어야 함")
                .isEqualTo(1);

        // --- 검증 6 (V42 도달 확인): ATR 세트 스냅샷/설정 컬럼 ---
        assertThat(columnCount("bot_trading_position", "entry_atr"))
                .as("V42 bot_trading_position.entry_atr 컬럼이 적용되어야 함")
                .isEqualTo(1);
        assertThat(columnCount("bot_config", "atr_risk_budget_krw"))
                .as("V42 bot_config.atr_risk_budget_krw 컬럼이 적용되어야 함")
                .isEqualTo(1);

        // --- 검증 7 (V47 회귀 가드): catalyst_alert_dedup UNIQUE(alert_key) — 악재경보 dedup 선점의 전제 ---
        assertThat(uniqueConstraintCount("catalyst_alert_dedup", "uq_cad_alert_key"))
                .as("V47 catalyst_alert_dedup UNIQUE 제약(uq_cad_alert_key)이 적용되어야 함")
                .isEqualTo(1);

        // --- 검증 8 (V48 도달 확인): growth/value_stability nullable 전환(NULL=NA, P3-3) ---
        assertThat(isColumnNullable("recommendation_snapshot", "growth"))
                .as("V48 recommendation_snapshot.growth 가 NULL 허용이어야 함(NULL=NA)")
                .isTrue();
        assertThat(isColumnNullable("recommendation_snapshot", "value_stability"))
                .as("V48 recommendation_snapshot.value_stability 가 NULL 허용이어야 함(NULL=NA)")
                .isTrue();

        // --- 검증 9 (V50 도달 확인): signal_outcome 에 KOSPI 지수 채널 스냅샷 3컬럼(NULL=미수집) ---
        assertThat(columnCount("signal_outcome", "index_channel_direction_at_signal"))
                .as("V50 signal_outcome.index_channel_direction_at_signal 컬럼이 적용되어야 함")
                .isEqualTo(1);
        assertThat(columnCount("signal_outcome", "index_channel_position_at_signal"))
                .as("V50 signal_outcome.index_channel_position_at_signal 컬럼이 적용되어야 함")
                .isEqualTo(1);
        assertThat(columnCount("signal_outcome", "index_channel_width_pct_at_signal"))
                .as("V50 signal_outcome.index_channel_width_pct_at_signal 컬럼이 적용되어야 함")
                .isEqualTo(1);

        // --- 검증 10 (V52 도달 확인): pattern_detection 생성 + (stock_code, pattern_type, detected_date)
        //     UNIQUE — 배치 재실행/late-data 재스캔 dedup 의 전제 ---
        assertThat(uniqueConstraintCount("pattern_detection", "uq_pd_code_type_date"))
                .as("V52 pattern_detection UNIQUE 제약(uq_pd_code_type_date)이 적용되어야 함")
                .isEqualTo(1);

        // --- 검증 11 (V61 도달 확인): 유튜브 의견 테이블 — 재등록·같은 자막·재분석이 중복을 못 만드는 UNIQUE 들 ---
        assertThat(uniqueConstraintCount("yt_video", "uq_ytv_video_id"))
                .as("V61 yt_video UNIQUE(video_id) — 같은 영상 재등록 차단").isEqualTo(1);
        assertThat(uniqueConstraintCount("yt_person", "uq_ytp_name_key"))
                .as("V61 yt_person UNIQUE(name_key) — 같은 사람이 여러 명으로 부풀지 않게").isEqualTo(1);
        assertThat(uniqueConstraintCount("yt_video_participant", "uq_ytvp_video_person"))
                .as("V61 yt_video_participant UNIQUE(video_id, person_id)").isEqualTo(1);
        assertThat(uniqueConstraintCount("yt_transcript", "uq_ytt_video_version"))
                .as("V61 yt_transcript UNIQUE(video_id, version)").isEqualTo(1);
        assertThat(uniqueConstraintCount("yt_transcript", "uq_ytt_video_hash"))
                .as("V61 yt_transcript UNIQUE(video_id, content_sha256) — 같은 자막 재등록 차단").isEqualTo(1);
        assertThat(uniqueConstraintCount("yt_opinion", "uq_yto_run_key"))
                .as("V61 yt_opinion UNIQUE(run_id, statement_key) — 한 실행 안 중복 발언 차단").isEqualTo(1);
        assertThat(columnCount("yt_analysis_run", "prompt_version"))
                .as("V61 yt_analysis_run.prompt_version — 모델·프롬프트 버전 기록").isEqualTo(1);
        assertThat(isColumnNullable("yt_opinion", "stock_code"))
                .as("V61 yt_opinion.stock_code NULL 허용 — 종목 미확인 발언은 코드 없이 검토로").isTrue();
        assertThat(isColumnNullable("yt_opinion", "target_price"))
                .as("V61 yt_opinion.target_price NULL 허용 — 원문에 없으면 비워 둔다").isTrue();

        // --- 검증 12 (V61 엔티티 ↔ 스키마): 운영은 ddl-auto: validate 라 둘이 어긋나면 배포 뒤 부팅이 실패한다.
        //     스모크 테스트(H2 create-drop)는 엔티티로 스키마를 만들어 이 불일치를 못 잡는다 — 여기서 같은 판정을 한다.
        validateEntitiesAgainstSchema("com.myplatform.backend.youtubeopinion");

        // --- 검증 13 (V62): KIS 일별 행의 성장률 4종만 백업 후 비운다 — 네이버 분기 행(market_cap NULL)은 그대로 ---
        assertThat(scalarLong("SELECT COUNT(*) FROM stock_financial_data WHERE market_cap IS NOT NULL AND stock_code <> 'F00001' "
                + "AND (eps_growth IS NOT NULL OR profit_growth IS NOT NULL OR revenue_growth IS NOT NULL OR peg IS NOT NULL)"))
                .as("V62 KIS 일별 행 성장률이 전부 NULL — 새 배치가 분기 원본으로 다시 채운다").isZero();
        assertThat(scalarString("SELECT profit_growth FROM stock_financial_data WHERE market_cap IS NULL AND stock_code = '019010'"))
                .as("V62 네이버 분기 행은 writer 가 달라 건드리지 않는다(V56→V57 사고)").isEqualTo("55.00");
        assertThat(scalarLong("SELECT COUNT(*) FROM stock_financial_growth_backup_v62"))
                .as("V62 백업은 값이 있던 KIS 행만 — 전부 NULL 인 행·네이버 행은 제외").isEqualTo(1);
        assertThat(scalarString("SELECT CONCAT(stock_code, '/', revenue_growth, '/', peg) FROM stock_financial_growth_backup_v62"))
                .as("V62 백업에 비우기 전 값이 남아 되돌릴 수 있다").isEqualTo("019010/371.00/0.80");

        // --- 검증 14 (V63): TTM 매출 없는 KIS 행의 영업이익률(재무비율 API 오독 — 실은 영업이익 증가율)만 백업 후 비운다 ---
        assertThat(scalarLong("SELECT COUNT(*) FROM stock_financial_data WHERE market_cap IS NOT NULL "
                + "AND revenue IS NULL AND operating_margin IS NOT NULL"))
                .as("V63 TTM 매출 없는 KIS 행의 영업이익률이 전부 NULL(0 도 파싱 실패라 같이)").isZero();
        assertThat(scalarString("SELECT operating_margin FROM stock_financial_data WHERE stock_code = '019180'"))
                .as("V63 TTM 매출이 있는 행의 영업이익률(영업이익÷매출)은 그대로").isEqualTo("6.98");
        assertThat(scalarString("SELECT operating_margin FROM stock_financial_data WHERE market_cap IS NULL AND stock_code = '282620'"))
                .as("V63 네이버 분기 행은 writer 가 달라 건드리지 않는다").isEqualTo("9.29");
        assertThat(scalarLong("SELECT COUNT(*) FROM stock_financial_opm_backup_v63"))
                .as("V63 백업은 비운 행만(증가율 81.65 와 파싱 실패 0)").isEqualTo(2);
        assertThat(scalarString("SELECT operating_margin FROM stock_financial_opm_backup_v63 WHERE stock_code = '282620'"))
                .as("V63 백업에 비우기 전 값이 남아 되돌릴 수 있다").isEqualTo("81.65");

        // --- 검증 15 (V64): DART 지배주주 표 — 보고서 한 건 한 행(재수집이 중복을 못 만든다) + PER 정의 칸 ---
        assertThat(uniqueConstraintCount("dart_controlling_financial", "uq_dcf_stock_report"))
                .as("V64 dart_controlling_financial UNIQUE(stock_code, bsns_year, reprt_code)").isEqualTo(1);
        assertThat(columnCount("stock_financial_data", "per_basis"))
                .as("V64 stock_financial_data.per_basis 컬럼").isEqualTo(1);
        // --- 검증 16 (V65): 결산월 표 — 지배주주 TTM 은 12월 결산만(동원모빌리티 3월 결산 오계산) ---
        assertThat(columnCount("dart_company", "fiscal_month"))
                .as("V65 dart_company.fiscal_month 컬럼").isEqualTo(1);
        // 엔티티 ↔ 스키마(dart_controlling_financial·dart_company) — 운영은 ddl-auto: validate
        validateEntitiesAgainstSchema("com.myplatform.backend.dartfinancial");

        // --- 검증 17 (V66): 유튜브 의견 분석기 선택 + Claude 로컬 작업자 상태 — 기존 실행은 GEMINI, 시도 0 ---
        for (String col : List.of("analyzer", "requested_model", "lease_token", "lease_until", "attempts",
                "next_attempt_at", "wait_reason", "worker_id")) {
            assertThat(columnCount("yt_analysis_run", col)).as("V66 yt_analysis_run." + col + " 컬럼").isEqualTo(1);
        }
        // 엔티티 ↔ 스키마(새 컬럼 포함) — 운영은 ddl-auto: validate
        validateEntitiesAgainstSchema("com.myplatform.backend.youtubeopinion");

        // --- 검증 18 (V67): 공매도 거래 비중 표(KIS 상위종목 일별 스냅샷) — 종목·기준일 한 행(재수집이 중복을 못 만든다) ---
        assertThat(uniqueConstraintCount("short_selling_trade", "uk_sst_stock_date"))
                .as("V67 short_selling_trade UNIQUE(stock_code, trade_date)").isEqualTo(1);
        assertThat(columnCount("short_selling_trade", "short_volume_share"))
                .as("V67 거래량 비중 칸 — 잔고 비율이 아니다").isEqualTo(1);
        validateEntitiesAgainstSchema("com.myplatform.backend.shortselling");

        // --- 검증 20 (V69): DART 매출·영업이익·자산·부채 칸 — 옛 행은 '안 읽음'이라 대상 종목만 다시 받는다 ---
        assertThat(scalarLong("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() "
                + "AND table_name = 'dart_controlling_financial' AND column_name IN "
                + "('revenue', 'operating_profit', 'total_assets', 'total_liabilities', 'income_parsed')"))
                .as("V69 칸 5개").isEqualTo(5);
        assertThat(scalarLong("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() "
                + "AND table_name = 'dart_controlling_financial' AND column_name IN "
                + "('revenue_prev', 'operating_profit_prev', 'total_net_income_prev')"))
                .as("V71 비교 칸 3개").isEqualTo(3);

        // --- 검증 21 (V70): 가집계 행은 통째로 백업되고 TALLY 로 표시된다, 확정치 표는 종목·날짜당 한 행 ---
        assertThat(scalarLong("SELECT COUNT(*) FROM investor_daily_trade_tally_backup_v70")).as("V70 백업").isEqualTo(1);
        assertThat(scalarString("SELECT data_basis FROM investor_daily_trade WHERE stock_code = '005930'"))
                .as("V70 옛 행은 가집계").isEqualTo("TALLY");
        assertThat(uniqueConstraintCount("investor_stock_daily", "uq_isd_stock_date"))
                .as("V70 investor_stock_daily UNIQUE").isEqualTo(1);
        // 운영은 ddl-auto: validate — 엔티티와 표가 어긋나면 부팅이 멈춘다
        validateEntityClassesAgainstSchema(com.myplatform.backend.entity.InvestorStockDaily.class,
                com.myplatform.backend.entity.InvestorDailyTrade.class,
                com.myplatform.backend.entity.StockQuarterlyFinancial.class);

        // --- 검증 22 (V73): 네이버 행 중 기준일이 아직 오지 않은 행(추정치)만 백업 후 지운다 — 지난 네이버 행·KIS 행은 그대로 ---
        assertThat(scalarLong("SELECT COUNT(*) FROM stock_financial_data WHERE stock_code = 'E00001' AND report_date > CURDATE()"))
                .as("V73 미래 날짜 네이버 행(추정치)은 지운다").isZero();
        assertThat(scalarLong("SELECT COUNT(*) FROM stock_financial_data WHERE stock_code = 'E00001' AND report_date = '2025-12-31'"))
                .as("V73 기간이 끝난 네이버 행은 그대로").isEqualTo(1);
        assertThat(scalarLong("SELECT COUNT(*) FROM stock_financial_data WHERE stock_code = 'E00001' AND market_cap IS NOT NULL"))
                .as("V73 KIS 일별 행(market_cap NOT NULL)은 건드리지 않는다(V56→V57 사고)").isEqualTo(1);
        assertThat(scalarString("SELECT CONCAT(stock_code, '/', revenue) FROM stock_financial_estimate_backup_v73"))
                .as("V73 백업은 지운 행 하나 — 되돌릴 수 있다").isEqualTo("E00001/7324732.00");

        // --- 검증 23 (V74): 부팅 기록 표 — 엔티티와 스키마가 맞아야 운영(ddl-auto: validate)이 뜬다, 시각 조회 인덱스 ---
        validateEntityClassesAgainstSchema(com.myplatform.backend.bootlog.ServerBootLog.class);
        assertThat(isColumnNullable("server_boot_log", "started_at"))
                .as("V74 started_at NOT NULL — 시각 없는 부팅 기록은 판정에 못 쓴다").isFalse();
        assertThat(isColumnNullable("server_boot_log", "revision"))
                .as("V74 revision NULL 허용 — 커밋을 모르면 비워 둔다").isTrue();
        assertThat(scalarLong("SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() "
                + "AND TABLE_NAME = 'server_boot_log' AND INDEX_NAME = 'idx_sbl_started_at'"))
                .as("V74 started_at 인덱스").isEqualTo(1);

        // --- 검증 24 (V75): stock_price.fetched_at 인덱스 — 기간 조회·보존 잡용. 종목별 최신 행 인덱스는 그대로 ---
        assertThat(scalarString("SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics "
                + "WHERE table_schema = DATABASE() AND table_name = 'stock_price' AND index_name = 'idx_stock_price_fetched_at'"))
                .as("V75 fetched_at 단독 인덱스").isEqualTo("fetched_at");
        assertThat(scalarString("SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics "
                + "WHERE table_schema = DATABASE() AND table_name = 'stock_price' AND index_name = 'idx_stock_price_code_fetched'"))
                .as("V20 (stock_code, fetched_at) — 가격 이상치 그물·DB 폴백의 최신 행 조회").isEqualTo("stock_code,fetched_at");
        verifyStockPriceRetentionOnMariaDb();

        // --- 검증 25 (V76): 외부 공개 수치 대조 표 — 엔티티와 스키마가 맞아야 운영(ddl-auto: validate)이 뜬다, 실행을 지우면 종목 행도 지워진다 ---
        validateEntityClassesAgainstSchema(com.myplatform.backend.crosscheck.ExternalCrosscheckRun.class,
                com.myplatform.backend.crosscheck.ExternalCrosscheckRow.class);
        assertThat(isColumnNullable("external_crosscheck_row", "external_value"))
                .as("V76 external_value NULL 허용 — 외부 값이 없으면 비워 둔다(0 으로 위장 금지)").isTrue();
        assertThat(isColumnNullable("external_crosscheck_run", "not_compared"))
                .as("V76 not_compared NOT NULL — '대조 못 함' 수는 늘 센다").isFalse();
        verifyCrosscheckCascadeOnMariaDb();

        // --- 검증 26 (V78): 내 사이트 바로가기 표 — 엔티티와 스키마가 맞아야 운영(ddl-auto: validate)이 뜬다, 초기 행은 넣지 않는다 ---
        validateEntityClassesAgainstSchema(com.myplatform.backend.sitelinks.SiteLink.class);
        assertThat(isColumnNullable("site_link", "user_id"))
                .as("V78 user_id NOT NULL — 주인 없는 줄은 누구 것도 아니다").isFalse();
        assertThat(isColumnNullable("site_link", "description"))
                .as("V78 description NULL 허용 — 설명은 선택").isTrue();
        assertThat(scalarLong("SELECT COUNT(*) FROM site_link"))
                .as("V78 은 표만 만든다 — 주소 목록을 마이그레이션(공개 저장소)에 넣지 않는다").isZero();

        // --- 검증 27 (V80): 주도주 목록 표 — 엔티티와 스키마가 맞아야 운영(ddl-auto: validate)이 뜬다, 기준일·종목 한 행 ---
        validateEntityClassesAgainstSchema(com.myplatform.backend.leaders.LeaderStockDaily.class);
        assertThat(uniqueConstraintCount("leader_stock_daily", "uq_lsd_basis_stock"))
                .as("V80 leader_stock_daily UNIQUE(basis_date, stock_code) — 같은 기준일에 종목이 두 번 나오지 않는다").isEqualTo(1);
        assertThat(isColumnNullable("leader_stock_daily", "return_60d"))
                .as("V80 return_60d NULL 허용 — 60거래일 전 봉이 없으면 비워 둔다(0 으로 위장 금지)").isTrue();
        assertThat(isColumnNullable("leader_stock_daily", "avg_traded_value_eok"))
                .as("V80 avg_traded_value_eok NOT NULL — 평균 거래대금을 모르는 종목은 순위에 넣지 않는다").isFalse();

        // --- 검증 28 (V81): 화면용으로만 받은 투자자 확정치 행 표시 — 이미 있는 행은 전부 순위 회차가 받은 것이라 0 이다 ---
        validateEntityClassesAgainstSchema(com.myplatform.backend.entity.InvestorStockDaily.class);
        assertThat(isColumnNullable("investor_stock_daily", "display_only"))
                .as("V81 display_only NOT NULL — 모르는 행이 순위에 끼거나 빠지지 않는다").isFalse();

        // --- 검증 29 (V82): 저평가 순위 종목의 지난 날 '하루 거래' — 같은 날 같은 종목은 한 행, 봉이 모자라면 비워 둔다 ---
        validateEntityClassesAgainstSchema(com.myplatform.backend.entity.ValueTradedAverage.class);
        assertThat(uniqueConstraintCount("value_traded_average", "uq_vta_basis_stock"))
                .as("V82 value_traded_average UNIQUE(basis_date, stock_code)").isEqualTo(1);
        assertThat(isColumnNullable("value_traded_average", "avg_eok"))
                .as("V82 avg_eok NULL 허용 — 모르는 값을 0 으로 적지 않는다").isTrue();

        // --- 검증 30 (V84·V85): 잠정실적 공시에서 읽은 분기 실적과 예고한 발표일 — 접수번호 하나에 한 행, 공시가 적지 않은 칸은 비워 둔다 ---
        validateEntityClassesAgainstSchema(com.myplatform.backend.preliminaryresult.PreliminaryResult.class);

        // --- 검증 31 (V86): 다른 회사에 붙은 공시만 DART 회사코드로 되찾고, 틀린 회사로 읽어 둔 원문만 지운다(다음 회차가 다시 읽는다) ---
        assertThat(scalarString("SELECT GROUP_CONCAT(CONCAT(rcept_no, '=', IFNULL(stock_code, 'null')) ORDER BY rcept_no) FROM earnings_disclosure"))
                .as("V86 LG전자는 SK 에서 되찾고, SK 것·빈 코드·회사 표에 없는 회사는 그대로")
                .isEqualTo("R1=066570,R2=034730,R3=null,R4=999990");
        assertThat(scalarString("SELECT GROUP_CONCAT(CONCAT(rcept_no, '=', stock_code) ORDER BY rcept_no) FROM preliminary_result"))
                .as("V86 틀린 회사로 읽은 행만 지운다").isEqualTo("R2=034730,R3=066570");
        assertThat(scalarString("SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics "
                + "WHERE table_schema = DATABASE() AND table_name = 'dart_company' AND index_name = 'idx_dart_company_corp_code'"))
                .as("V86 회사코드 인덱스 — 없으면 운영 자료에서 정정 한 번에 23초가 걸린다").isEqualTo("corp_code");

        // --- 검증 32 (V87): 종목표의 회사명 칸 — 시드가 만든 행(KRX)만 지금 이름으로 채운다, 매일 도는 시드의 저장문도 이 표에서 돈다 ---
        validateEntityClassesAgainstSchema(com.myplatform.backend.entity.StockMaster.class);
        assertThat(scalarString("SELECT GROUP_CONCAT(CONCAT(stock_code, '=', stock_name, '/', IFNULL(company_name, 'null')) ORDER BY stock_code) "
                + "FROM stock_master WHERE stock_code IN ('005380', '005385')"))
                .as("V87 회사명 채우기").isEqualTo("005380=현대자동차/현대자동차,005385=현대차우/null");
        verifyStockMasterSeedOnMariaDb();

        // --- 검증 19 (V68): 끊긴 KIS 분기로 만든 값만 비운다 — 그날엔 최신이던 행·정상 종목·네이버 행은 그대로 ---
        assertThat(scalarLong("SELECT COUNT(*) FROM stock_financial_data WHERE stock_code = 'S00001' AND report_date = '2026-11-04' "
                + "AND revenue IS NULL AND operating_profit IS NULL AND net_income IS NULL AND operating_margin IS NULL "
                + "AND total_assets IS NULL AND total_equity IS NULL AND total_debt IS NULL AND debt_ratio IS NULL"))
                .as("V68 묵은 종목의 손익·재무상태표 칸이 전부 NULL").isEqualTo(1);
        assertThat(scalarString("SELECT revenue FROM stock_financial_data WHERE stock_code = 'S00001' AND report_date = '2025-03-01'"))
                .as("V68 그 날짜엔 최신 분기가 200일 안이던 행은 그대로").isEqualTo("3000.00");
        assertThat(scalarString("SELECT revenue FROM stock_financial_data WHERE stock_code = 'S00001' AND market_cap IS NULL"))
                .as("V68 네이버 분기 행은 writer 가 달라 건드리지 않는다(V56→V57 사고)").isEqualTo("3731.00");
        assertThat(scalarString("SELECT COUNT(*) FROM stock_financial_data WHERE stock_code = 'B00001' AND total_equity IS NULL AND debt_ratio IS NULL"))
                .as("V68 분기가 전부 빈 행인 종목의 묵은 재무상태표도 비운다(리노공업형)").isEqualTo("1");
        assertThat(scalarString("SELECT CONCAT(IFNULL(revenue, 'null'), '/', IFNULL(net_income, 'null'), '/', IFNULL(revenue_growth, 'null'), '/', total_equity) "
                + "FROM stock_financial_data WHERE stock_code = 'H00012'"))
                .as("V68 최근 4분기가 끊긴 종목 — 손익·성장률만 비우고 재무상태표는 그대로(한화엔진형)").isEqualTo("null/null/null/9000.00");
        assertThat(scalarString("SELECT CONCAT(revenue, '/', IFNULL(revenue_growth, 'null'), '/', IFNULL(peg, 'null')) "
                + "FROM stock_financial_data WHERE stock_code = 'H00024'"))
                .as("V68 1년 전 기준만 끊긴 종목 — 손익은 맞고 성장률만 비운다(플레이디형)").isEqualTo("500.00/null/null");
        assertThat(scalarString("SELECT CONCAT(revenue, '/', revenue_growth, '/', total_equity) FROM stock_financial_data WHERE stock_code = 'F00001'"))
                .as("V68 빈 행이 없는 최신 종목은 그대로").isEqualTo("2000.00/12.00/1500.00");
        assertThat(scalarLong("SELECT COUNT(*) FROM stock_financial_stale_backup_v68"))
                .as("V68 백업은 비운 행만").isEqualTo(4);
        assertThat(scalarString("SELECT CONCAT(reason, '/', revenue, '/', net_income, '/', total_equity) FROM stock_financial_stale_backup_v68 WHERE stock_code = 'S00001'"))
                .as("V68 백업에 비우기 전 값이 남아 되돌릴 수 있다").isEqualTo("STALE/828.00/4.00/5000.00");
        assertThat(scalarString("SELECT status FROM dart_controlling_financial WHERE stock_code = '241560'"))
                .as("V68 외화 재무제표 행은 PER·PBR 에 쓰지 않는다(두산밥캣 PER 12,312)").isEqualTo("NON_KRW");
        assertThat(scalarString("SELECT status FROM dart_controlling_financial WHERE stock_code = '005930'"))
                .as("V68 원화 재무제표는 그대로").isEqualTo("OK");
    }

    /**
     * V68 검증용 행 — 묵은 종목(S00001)·빈 행뿐인 종목(B00001)·최근 4분기가 끊긴 종목(H00012)·1년 전 기준만 끊긴 종목(H00024)·
     * 정상 종목(F00001). V55·V64 표가 있어야 하므로 V67 까지 올린 뒤 심는다.
     */
    /**
     * 검증 24 후반 — 보존 잡(StockPriceRetentionService)의 SQL 을 실제 MariaDB 드라이버로 한 번 돌린다(단위 테스트는 H2).
     * LIMIT 바인딩·IN 목록·DATETIME(6) 마이크로초 커서·종목별 최신 행 보호·보존 기간 상한 거절을 본다.
     * 스텁의 fetched_at 은 DATETIME 이라 운영처럼 마이크로초를 담도록 바꾼 뒤 심는다(이 테스트 DB 안에서만).
     */
    private void verifyStockPriceRetentionOnMariaDb() throws Exception {
        try (Connection conn = DriverManager.getConnection(
                        MARIADB.getJdbcUrl(), MARIADB.getUsername(), MARIADB.getPassword());
                Statement stmt = conn.createStatement()) {
            stmt.execute("ALTER TABLE stock_price MODIFY fetched_at DATETIME(6) NULL");
            stmt.execute("INSERT INTO stock_price (stock_code, fetched_at) VALUES "
                    + "('R00001', '2026-03-02 10:00:00.000001'), ('R00001', '2026-03-02 10:00:00.000002'), "
                    + "('R00001', '2026-03-02 10:00:00.000003'), ('R00001', '2026-11-13 15:00:00.500000'), "
                    + "('R00002', '2026-03-02 10:00:00.000002'), ('R00002', '2026-04-01 09:00:00.000000')");
        }
        org.springframework.jdbc.datasource.DriverManagerDataSource ds = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                MARIADB.getJdbcUrl(), MARIADB.getUsername(), MARIADB.getPassword());
        java.time.ZoneId kst = java.time.ZoneId.of("Asia/Seoul");
        // 2026-11-14 토요일 05:10 KST — 장이 닫힌 날. 보존 90일 → 기준 2026-08-16 05:10.
        java.time.Clock saturday = java.time.Clock.fixed(
                java.time.LocalDateTime.of(2026, 11, 14, 5, 10).atZone(kst).toInstant(), kst);
        var jdbc = new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(ds);
        var calendar = new com.myplatform.backend.service.MarketCalendarService();

        var refused = new com.myplatform.backend.service.StockPriceRetentionService(
                jdbc, calendar, saturday, true, 2_000_000, 2, 1000).run();
        assertThat(refused.deleted()).as("보존 기간 상한 밖(2,000,000일)은 지우지 않는다 — 기준일이 기원전이면 모든 행이 대상").isZero();
        assertThat(scalarLong("SELECT COUNT(*) FROM stock_price WHERE stock_code IN ('R00001', 'R00002')")).isEqualTo(6);

        var report = new com.myplatform.backend.service.StockPriceRetentionService(
                jdbc, calendar, saturday, true, 90, 2, 1000).run();
        assertThat(report.deleted()).as("보존 잡 — 기준일 이전 행 4개(같은 초 마이크로초 3개 포함)").isEqualTo(4);
        assertThat(scalarString("SELECT GROUP_CONCAT(CONCAT(stock_code, '@', fetched_at) ORDER BY stock_code SEPARATOR ',') "
                + "FROM stock_price WHERE stock_code IN ('R00001', 'R00002')"))
                .as("남는 행 — 최근 행, 그리고 거래정지 종목처럼 오래 시세가 없는 종목의 최신 행(기간과 무관)")
                .isEqualTo("R00001@2026-11-13 15:00:00.500000,R00002@2026-04-01 09:00:00.000000");
    }

    /** 검증 25 — 보존 정리가 실행을 지우면 FK CASCADE 로 종목 행도 지워진다(실제 MariaDB). */
    private void verifyCrosscheckCascadeOnMariaDb() throws Exception {
        try (Connection conn = DriverManager.getConnection(
                        MARIADB.getJdbcUrl(), MARIADB.getUsername(), MARIADB.getPassword());
                Statement stmt = conn.createStatement()) {
            stmt.execute("INSERT INTO external_crosscheck_run (id, run_date, target_bar_date, source, trigger_type, status, "
                    + "planned, attempted, matched, mismatched, not_compared, started_at) VALUES "
                    + "(900001, '2025-01-02', '2024-12-30', 'NAVER_INTEGRATION', 'CRON', 'COMPLETE', 1, 1, 0, 1, 0, NOW())");
            stmt.execute("INSERT INTO external_crosscheck_row (run_id, stock_code, sample_reason, item, our_value, external_value, "
                    + "external_raw, status) VALUES (900001, '005930', 'MCAP', 'CLOSE', 222000, 219500, '219,500', 'MISMATCH')");
            stmt.execute("DELETE FROM external_crosscheck_run WHERE id = 900001");
        }
        assertThat(scalarLong("SELECT COUNT(*) FROM external_crosscheck_row WHERE run_id = 900001"))
                .as("V76 실행을 지우면 종목 행도 지워진다(ON DELETE CASCADE)").isZero();
    }

    /**
     * 검증 32 — 시드·검색의 SQL 을 실제 MariaDB 로 돌린다(단위 테스트는 H2). 시드는 행마다 실패를 삼키므로 문장이 틀리면 종목표가 조용히 멈춘다.
     */
    private void verifyStockMasterSeedOnMariaDb() throws Exception {
        var jdbc = new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(
                new DriverManagerDataSource(MARIADB.getJdbcUrl(), MARIADB.getUsername(), MARIADB.getPassword()));
        Map<String, String> sql = new java.util.HashMap<>();
        for (var m : com.myplatform.backend.repository.StockMasterRepository.class.getDeclaredMethods()) {
            var q = m.getAnnotation(org.springframework.data.jpa.repository.Query.class);
            if (q != null) sql.put(m.getName(), q.value());
        }
        Map<String, Object> seed = new java.util.HashMap<>(Map.of("stockCode", "005380", "stockName", "현대차", "companyName", "현대자동차",
                "market", "KOSPI", "sector", "자동차", "source", "KRX"));
        seed.put("listedDate", null);
        jdbc.update(sql.get("upsert"), seed);
        seed.put("stockCode", "030200");
        seed.put("stockName", "KT");
        seed.put("companyName", "케이티");
        jdbc.update(sql.get("upsert"), seed);
        assertThat(jdbc.update(sql.get("rename"), Map.of("stockCode", "005385", "stockName", "현대차1우"))).isEqualTo(1);

        assertThat(jdbc.query(sql.get("search"), Map.of("kw", "현대차", "limit", 5), (rs, i) -> rs.getString("stock_name")))
                .containsExactly("현대차", "현대차1우");
        assertThat(jdbc.query(sql.get("search"), Map.of("kw", "현대자동차", "limit", 5), (rs, i) -> rs.getString("stock_name")))
                .containsExactly("현대차");
        assertThat(jdbc.query(sql.get("search"), Map.of("kw", "kt", "limit", 5), (rs, i) -> rs.getString("company_name")))
                .containsExactly("케이티");
    }

    /** V86 검증용 — 회사코드는 LG전자인데 SK 로 적힌 공시(R1), 맞는 공시(R2), 코드가 빈 공시(R3), 회사 표에 없는 회사(R4). */
    private void seedMisattributedDisclosuresForV86() throws Exception {
        try (Connection conn = DriverManager.getConnection(
                        MARIADB.getJdbcUrl(), MARIADB.getUsername(), MARIADB.getPassword());
                Statement stmt = conn.createStatement()) {
            stmt.execute("INSERT INTO dart_company (stock_code, corp_code, fiscal_month, collected_at) VALUES "
                    + "('066570', '00401731', '12', NOW()), ('034730', '00181712', '12', NOW())");
            stmt.execute("INSERT INTO earnings_disclosure (corp_code, corp_name, stock_code, report_nm, rcept_no, rcept_dt, disclosure_type) VALUES "
                    + "('00401731', 'LG전자', '034730', '영업(잠정)실적', 'R1', '20260109', 'PRELIMINARY'), "
                    + "('00181712', 'SK', '034730', '영업(잠정)실적', 'R2', '20260206', 'PRELIMINARY'), "
                    + "('00401731', 'LG전자', NULL, '영업(잠정)실적', 'R3', '20260428', 'PRELIMINARY'), "
                    + "('77777777', '모르는회사', '999990', '영업(잠정)실적', 'R4', '20260301', 'PRELIMINARY')");
            stmt.execute("INSERT INTO stock_master (stock_code, stock_name, market, source) VALUES "   // V87 — KIND 회사명이 종목명을 덮은 행과 KIS 가 준 우선주
                    + "('005380', '현대자동차', 'KOSPI', 'KRX'), ('005385', '현대차우', NULL, 'KIS')");
            stmt.execute("INSERT INTO preliminary_result (rcept_no, stock_code, announced_on, status, collected_at) VALUES "
                    + "('R1', '034730', '2026-01-09', 'MISMATCH', NOW()), ('R2', '034730', '2026-02-06', 'OK', NOW()), "
                    + "('R3', '066570', '2026-04-28', 'OK', NOW())");
        }
    }

    /** V73 검증용 — 기준일이 아직 오지 않은 네이버 행(추정치)·기간이 끝난 네이버 행·KIS 일별 행. */
    private void seedEstimateRowsForV73() throws Exception {
        try (Connection conn = DriverManager.getConnection(
                        MARIADB.getJdbcUrl(), MARIADB.getUsername(), MARIADB.getPassword());
                Statement stmt = conn.createStatement()) {
            stmt.execute("INSERT INTO stock_financial_data (stock_code, report_date, market_cap, revenue) VALUES "
                    + "('E00001', DATE_ADD(CURDATE(), INTERVAL 60 DAY), NULL, 7324732.00), "
                    + "('E00001', '2025-12-31', NULL, 3000000.00), "
                    + "('E00001', CURDATE(), 1000.00, 3000000.00)");
        }
    }

    /** V70 은 가집계 행을 통째로 복사해 둔다 — 행이 있어야 백업을 볼 수 있다. */
    private void seedTallyRowForV70() throws Exception {
        try (Connection conn = DriverManager.getConnection(
                        MARIADB.getJdbcUrl(), MARIADB.getUsername(), MARIADB.getPassword());
                Statement stmt = conn.createStatement()) {
            stmt.execute("INSERT INTO investor_daily_trade (market_type, trade_date, investor_type, trade_type, rank_num, "
                    + "stock_code, stock_name, net_buy_amount, created_at) VALUES "
                    + "('KOSPI', '2026-10-30', 'FOREIGN', 'BUY', 1, '005930', '삼성전자', 1210.00, NOW())");
        }
    }

    private void seedStaleFinancialRowsForV68() throws Exception {
        try (Connection conn = DriverManager.getConnection(
                        MARIADB.getJdbcUrl(), MARIADB.getUsername(), MARIADB.getPassword());
                Statement stmt = conn.createStatement()) {
            stmt.execute("INSERT INTO stock_quarterly_financial (stock_code, fiscal_period, period_end, cumulative, "
                    + "revenue, operating_profit, net_income, source, collected_at) VALUES "
                    + "('S00001', '202412', '2024-12-31', 1, 3731, 379, 368, 'KIS_INCOME_STMT', NOW()), "
                    + "('S00001', '202503', '2025-03-31', 1, 0, 0, 0, 'KIS_INCOME_STMT', NOW()), "
                    + "('B00001', '202509', '2025-09-30', 0, 0, 0, 0, 'KIS_INCOME_STMT', NOW()), "
                    + "('H00012', '202606', '2026-06-30', 1, 7075, 893, 861, 'KIS_INCOME_STMT', NOW()), "
                    + "('H00012', '202509', '2025-09-30', 1, 0, 0, 0, 'KIS_INCOME_STMT', NOW()), "
                    + "('H00024', '202606', '2026-06-30', 1, 400, 40, 30, 'KIS_INCOME_STMT', NOW()), "
                    + "('H00024', '202503', '2025-03-31', 1, 0, 0, 0, 'KIS_INCOME_STMT', NOW()), "
                    + "('F00001', '202606', '2026-06-30', 1, 1000, 100, 80, 'KIS_INCOME_STMT', NOW()), "
                    + "('F00001', '202603', '2026-03-31', 1, 500, 50, 40, 'KIS_INCOME_STMT', NOW())");
            stmt.execute("INSERT INTO stock_financial_data (stock_code, report_date, market_cap, revenue, operating_profit, "
                    + "net_income, operating_margin, total_assets, total_equity, total_debt, debt_ratio, revenue_growth, peg) VALUES "
                    + "('S00001', '2026-11-04', 1000, 828, -12, 4, -1.45, 9000, 5000, 4000, 80.00, NULL, NULL), "
                    + "('S00001', '2025-03-01', 1000, 3000, 300, 200, 10.00, 9000, 5000, 4000, 80.00, NULL, NULL), "
                    + "('S00001', '2024-12-31', NULL, 3731, 379, 368, NULL, NULL, NULL, NULL, NULL, NULL, NULL), "
                    + "('B00001', '2026-11-04', 5000, NULL, NULL, NULL, NULL, 1000, 700, 300, 42.00, NULL, NULL), "
                    + "('H00012', '2026-11-04', 2000, 20786, 2194, 2599, 10.56, 20000, 9000, 11000, 122.00, 104.31, NULL), "
                    + "('H00024', '2026-11-04', 3000, 500, 50, 40, 10.00, 1600, 800, 800, 100.00, 758.48, 0.07), "
                    + "('F00001', '2026-11-04', 4000, 2000, 200, 160, 10.00, 3000, 1500, 1500, 100.00, 12.00, 1.10)");
            stmt.execute("INSERT INTO dart_controlling_financial (stock_code, corp_code, bsns_year, reprt_code, fs_div, status, "
                    + "ctrl_equity, total_equity, collected_at) VALUES "
                    + "('241560', '01234567', 2026, '11012', 'CFS', 'OK', 51.00, 51.00, NOW()), "
                    + "('005930', '00126380', 2026, '11012', 'CFS', 'OK', 4000000.00, 4100000.00, NOW())");
        }
    }

    /** V63 검증용 행 — 오독 행(증가율·파싱 실패 0), TTM 행, 네이버 분기 행. */
    private void seedOperatingMarginRowsForV63() throws Exception {
        try (Connection conn = DriverManager.getConnection(
                        MARIADB.getJdbcUrl(), MARIADB.getUsername(), MARIADB.getPassword());
                Statement stmt = conn.createStatement()) {
            stmt.execute("INSERT INTO stock_financial_data (stock_code, report_date, market_cap, revenue, operating_margin) VALUES "
                    + "('282620', '2026-09-29', 718.00, NULL, 81.65), "
                    + "('007370', '2026-09-29', 565.00, NULL, 0.00), "
                    + "('019180', '2026-09-29', 896.00, 11302.00, 6.98), "
                    + "('282620', '2026-06-30', NULL, NULL, 9.29)");
        }
    }

    /** V62 검증용 행 — KIS 행(값 있음·전부 NULL) 둘과 네이버 분기 행 하나. */
    private void seedGrowthRowsForV62() throws Exception {
        try (Connection conn = DriverManager.getConnection(
                        MARIADB.getJdbcUrl(), MARIADB.getUsername(), MARIADB.getPassword());
                Statement stmt = conn.createStatement()) {
            stmt.execute("INSERT INTO stock_financial_data (stock_code, report_date, market_cap, "
                    + "eps_growth, profit_growth, revenue_growth, peg) VALUES "
                    + "('019010', '2026-09-28', 1000.00, 12.00, 12.00, 371.00, 0.80), "
                    + "('005930', '2026-09-28', 5000.00, NULL, NULL, NULL, NULL), "
                    + "('019010', '2026-06-30', NULL, NULL, 55.00, NULL, NULL)");
        }
    }

    private long scalarLong(String sql) throws Exception {
        return Long.parseLong(scalarString(sql));
    }

    private String scalarString(String sql) throws Exception {
        try (Connection conn = DriverManager.getConnection(
                        MARIADB.getJdbcUrl(), MARIADB.getUsername(), MARIADB.getPassword());
                Statement stmt = conn.createStatement();
                ResultSet rs = stmt.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    /**
     * 지정 패키지의 엔티티를 마이그레이션된 실제 스키마에 Hibernate {@code validate} 로 대조한다(운영 설정과 같은 방언·명명 규칙).
     * 맞지 않으면 {@code afterPropertiesSet} 이 예외를 던진다. 레거시 베이스 테이블은 스텁이라 전 엔티티가 아니라
     * 마이그레이션이 온전히 만든 패키지만 넘긴다.
     */
    /** 패키지째 돌리면 스텁에 없는 옛 표에서 깨지는 엔티티 패키지용 — 클래스를 골라 대조한다. */
    private void validateEntityClassesAgainstSchema(Class<?>... classes) {
        LocalContainerEntityManagerFactoryBean emf = new LocalContainerEntityManagerFactoryBean();
        emf.setDataSource(new DriverManagerDataSource(MARIADB.getJdbcUrl(), MARIADB.getUsername(), MARIADB.getPassword()));
        emf.setPackagesToScan("com.myplatform.backend.migration.noentities");
        emf.setPersistenceUnitPostProcessors(unit -> {
            for (Class<?> c : classes) unit.addManagedClassName(c.getName());
        });
        emf.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
        emf.setJpaPropertyMap(Map.of(
                "hibernate.hbm2ddl.auto", "validate",
                "hibernate.dialect", "org.hibernate.dialect.MariaDBDialect",
                "hibernate.physical_naming_strategy",
                "org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy"));
        try {
            emf.afterPropertiesSet();
        } finally {
            emf.destroy();
        }
    }

    private void validateEntitiesAgainstSchema(String... packages) {
        LocalContainerEntityManagerFactoryBean emf = new LocalContainerEntityManagerFactoryBean();
        emf.setDataSource(new DriverManagerDataSource(MARIADB.getJdbcUrl(), MARIADB.getUsername(), MARIADB.getPassword()));
        emf.setPackagesToScan(packages);
        emf.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
        emf.setJpaPropertyMap(Map.of(
                "hibernate.hbm2ddl.auto", "validate",
                "hibernate.dialect", "org.hibernate.dialect.MariaDBDialect",
                "hibernate.physical_naming_strategy",
                "org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy"));
        try {
            emf.afterPropertiesSet();
        } finally {
            emf.destroy();
        }
    }

    /**
     * 스텁 SQL 을 클래스패스에서 읽어 문장 단위로 JDBC 실행한다.
     * 스텁은 단순 CREATE TABLE 뿐이라 {@code --} 라인 주석 제거 후 {@code ;} 로 분리하면 충분하다.
     */
    private void applyLegacyBaseStub() throws Exception {
        String script;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(STUB_RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("스텁 리소스를 찾을 수 없음: " + STUB_RESOURCE);
            }
            script = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }

        StringBuilder cleaned = new StringBuilder();
        for (String line : script.split("\n")) {
            int comment = line.indexOf("--");
            cleaned.append(comment >= 0 ? line.substring(0, comment) : line).append('\n');
        }

        try (Connection conn = DriverManager.getConnection(
                        MARIADB.getJdbcUrl(), MARIADB.getUsername(), MARIADB.getPassword());
                Statement stmt = conn.createStatement()) {
            for (String raw : cleaned.toString().split(";")) {
                String sql = raw.trim();
                if (!sql.isEmpty()) {
                    stmt.execute(sql);
                }
            }
        }
    }

    /** information_schema 로 특정 테이블의 컬럼 존재 여부(개수)를 센다 — 컬럼 추가형 마이그레이션 가드용. */
    private long columnCount(String table, String column) throws Exception {
        String sql = "SELECT COUNT(*) FROM information_schema.COLUMNS "
                + "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? AND COLUMN_NAME = ?";
        try (Connection conn = DriverManager.getConnection(
                        MARIADB.getJdbcUrl(), MARIADB.getUsername(), MARIADB.getPassword());
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, MARIADB.getDatabaseName());
            ps.setString(2, table);
            ps.setString(3, column);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    /** information_schema 로 특정 컬럼의 NULL 허용 여부를 확인한다 — nullable 전환형 마이그레이션 가드용. */
    private boolean isColumnNullable(String table, String column) throws Exception {
        String sql = "SELECT IS_NULLABLE FROM information_schema.COLUMNS "
                + "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? AND COLUMN_NAME = ?";
        try (Connection conn = DriverManager.getConnection(
                        MARIADB.getJdbcUrl(), MARIADB.getUsername(), MARIADB.getPassword());
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, MARIADB.getDatabaseName());
            ps.setString(2, table);
            ps.setString(3, column);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && "YES".equalsIgnoreCase(rs.getString(1));
            }
        }
    }

    /** information_schema 로 특정 테이블의 명명 UNIQUE 제약 개수를 센다. */
    private long uniqueConstraintCount(String table, String constraintName) throws Exception {
        String sql = "SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS "
                + "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? "
                + "AND CONSTRAINT_TYPE = 'UNIQUE' AND CONSTRAINT_NAME = ?";
        try (Connection conn = DriverManager.getConnection(
                        MARIADB.getJdbcUrl(), MARIADB.getUsername(), MARIADB.getPassword());
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, MARIADB.getDatabaseName());
            ps.setString(2, table);
            ps.setString(3, constraintName);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }
}
