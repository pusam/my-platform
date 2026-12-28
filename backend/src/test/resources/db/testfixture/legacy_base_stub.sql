-- ============================================================================
-- FlywayMigrationTest 전용 레거시 베이스 스텁 (Testcontainers MariaDB init script)
-- ============================================================================
-- 이 스텁은 ddl-auto가 소유한 베이스 테이블의 **최소 재현**이다 — 운영 엔티티와
-- 컬럼이 다를 수 있으며, **마이그레이션이 참조하는 컬럼만** 포함한다.
-- 새 마이그레이션이 스텁에 없는 기존 컬럼을 참조하면 이 테스트가 깨지는데,
-- 그건 **스텁에 컬럼을 추가하라는 신호**다(테스트 결함 아님).
--
-- 배경: V1__baseline.sql 은 no-op(SELECT 1) 이고, 운영 Flyway 는 baseline-version=14
--       + baseline-on-migrate=true 로 V15+ 만 적용한다(§17). 베이스 테이블은 레거시
--       ddl-auto: update 시절 Hibernate 가 만들었고 어떤 마이그레이션도 CREATE 하지
--       않는다. 이 스텁이 그 테이블들을 최소 형태로 심어(스키마 non-empty 화 →
--       baseline-on-migrate 트리거), V15→V38 이 실제 MariaDB 에서 적용되는지 검증한다.
--
-- 각 테이블 옆 주석 = 이 스텁이 필요한 마이그레이션 근거.
-- ============================================================================

-- V15(fk_diet_user)·V17(fk_webauthn_user): `FOREIGN KEY (user_id) REFERENCES users(id)`
--   → 참조 대상 users(id) 가 존재해야 FK 생성 성공. (users 는 엔티티 소유, 마이그레이션 CREATE 안 함)
CREATE TABLE users (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY
);

-- V16: `RENAME TABLE stock_short_data TO ...` (IF EXISTS 가드 없음 → 반드시 존재해야 함)
CREATE TABLE stock_short_data (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY
);

-- V21: ADD COLUMN version / V23: `DROP INDEX uk_strategy_stock` + 재생성(strategy,stock_code,trading_mode)
--      → 스텁에 uk_strategy_stock 명명 유니크 인덱스와 strategy/stock_code 컬럼이 있어야 함.
--      (V14 가 만들지만 baseline=14 가 건너뜀)
CREATE TABLE bot_trading_position (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    strategy VARCHAR(30) NOT NULL,
    stock_code VARCHAR(20) NOT NULL,
    UNIQUE KEY uk_strategy_stock (strategy, stock_code)
);

-- V22: ADD value_stability / V29: ADD growth (V12 가 만들지만 baseline=14 가 건너뜀)
CREATE TABLE recommendation_snapshot (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY
);

-- V20: 인덱스 idx_vth_account_date(account_id,trade_date), idx_vth_account_type_date(account_id,trade_type,trade_date)
CREATE TABLE virtual_trade_history (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    account_id BIGINT NULL,
    trade_type VARCHAR(10) NULL,
    trade_date DATE NULL
);

-- V20: 인덱스 idx_stock_price_code_fetched(stock_code,fetched_at)
-- V51: ADD COLUMN ... AFTER market_cap — 운영 실테이블(레거시 ddl-auto 산물)에 있는 market_cap 이
--      스텁에도 있어야 V51 이 적용된다(스텁 최소주의 예외: AFTER 앵커 컬럼은 포함 필수).
CREATE TABLE stock_price (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    stock_code VARCHAR(20) NULL,
    market_cap DECIMAL(20,0) NULL,
    fetched_at DATETIME NULL
);

-- V25: 인덱스 idx_user_asset_user_id(user_id) — 테이블 존재는 미가드(인덱스 존재만 체크)
CREATE TABLE user_asset (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NULL
);

-- V25: 인덱스 idx_finance_tx_user_date(username,transaction_date) — 테이블 존재 미가드
CREATE TABLE finance_transactions (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    username VARCHAR(50) NULL,
    transaction_date DATE NULL
);

-- V25: 인덱스 idx_board_author_created(author_name,created_at) — column-guard 有(선택적)이나 충실성 위해 포함
CREATE TABLE board (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    author_name VARCHAR(50) NULL,
    created_at DATETIME NULL
);

-- V33/V34/V38: ALTER bot_config ADD COLUMN (엔티티 소유, 어떤 마이그레이션도 CREATE 안 함)
CREATE TABLE bot_config (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY
);

-- V56: `UPDATE stock_financial_data SET revenue = revenue * 100, ...` (재무 금액 100배 보정)
--   → 이 테이블은 레거시 ddl-auto 소유라 어떤 마이그레이션도 CREATE 하지 않는다.
--     V56 이 처음으로 이 테이블을 건드리면서 스텁 부재가 드러났다(2026-08-28).
--     V56 이 실제로 갱신하는 6개 금액 컬럼만 넣는다.
-- V57 은 writer 구분에 report_date·market_cap 을 쓴다(네이버 크롤 행만 되돌리기).
-- V62 는 KIS 일별 행(market_cap NOT NULL)의 성장률 4종을 백업(stock_code 포함) 후 비운다.
CREATE TABLE investor_daily_trade (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    market_type VARCHAR(10) NOT NULL,
    trade_date DATE NOT NULL,
    investor_type VARCHAR(20) NOT NULL,
    trade_type VARCHAR(10) NOT NULL,
    rank_num INT NOT NULL,
    stock_code VARCHAR(20) NOT NULL,
    stock_name VARCHAR(100) NOT NULL,
    net_buy_amount DECIMAL(15,2),
    buy_amount DECIMAL(15,2),
    sell_amount DECIMAL(15,2),
    current_price DECIMAL(15,0),
    change_rate DECIMAL(8,2),
    trade_volume BIGINT,
    created_at DATETIME
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE stock_financial_data (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    stock_code VARCHAR(10),
    report_date DATE,
    market_cap DECIMAL(15,2),
    revenue DECIMAL(15,2),
    operating_profit DECIMAL(15,2),
    net_income DECIMAL(15,2),
    operating_margin DECIMAL(10,2),
    total_assets DECIMAL(15,2),
    total_equity DECIMAL(15,2),
    total_debt DECIMAL(15,2),
    debt_ratio DECIMAL(10,2),
    eps_growth DECIMAL(10,2),
    profit_growth DECIMAL(10,2),
    revenue_growth DECIMAL(10,2),
    peg DECIMAL(10,2)
) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;  -- 운영과 같게(V68 이 V55 표와 조인한다)

-- V86: 다른 회사에 붙은 종목코드를 DART 회사코드로 되찾는다(V9 가 만든 표 — baseline 앞이라 여기 심는다).
CREATE TABLE earnings_disclosure (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    corp_code VARCHAR(20),
    corp_name VARCHAR(100) NOT NULL,
    stock_code VARCHAR(20),
    report_nm VARCHAR(500) NOT NULL,
    rcept_no VARCHAR(20) NOT NULL,
    rcept_dt VARCHAR(8) NOT NULL,
    disclosure_type VARCHAR(30) NOT NULL,
    UNIQUE KEY uk_rcept_no (rcept_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
