-- V82: 저평가 순위 종목의 '하루 거래'(20거래일 평균 거래대금)를 날마다 남긴다 (2026-12-28)
--
-- ## 왜
--
-- 저평가 목록의 '이 목록대로 샀다면'은 40거래일 +3.8%(전 종목 −1.6%)로 앞섰는데(10/13~10/29 시작), 하루 5억 원 이상 거래되는 종목만 골라 같은
-- 방식으로 재면 −4.8% 로 뒤졌다. 앞선 만큼은 화면 가격으로 살 수 없는 종목에서 나왔다. '거래되는 종목만' 보기의 성적을 재려면 지난 날의
-- 거래대금이 있어야 하는데 저장된 일봉은 추천 후보 풀에만 있다(이 종목들엔 거의 없다).
--
-- 08:52 측정(ValueTradedValueService)이 그날 잰 값을 남기고, 지난 날의 빈칸은 성적을 잴 때 KIS 일봉으로 한 번만 채운다(ValueTradedHistory).
--
-- ## 칸의 뜻 (§4c)
--   avg_eok : basis_date 까지 20거래일의 (종가 × 거래량) 평균, 억 원(정의는 LiquidityFloor). NULL = 재 봤지만 봉이 모자라 모른다(0 아님).
--             행이 없으면 아직 재지 않은 것이다.
--
-- 표시·지난 성적 전용 — 추천·봇·시그널이 읽지 않는다. 지워도 다음 회차가 다시 채운다.
CREATE TABLE IF NOT EXISTS value_traded_average (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    basis_date DATE NOT NULL COMMENT '평균의 마지막 날(값이 굳은 거래일)',
    stock_code VARCHAR(10) NOT NULL COMMENT '종목코드',
    avg_eok DECIMAL(14,4) COMMENT '20거래일 평균 거래대금(억 원). NULL=봉이 모자라 모른다(0 아님)',
    created_at DATETIME NOT NULL COMMENT '잰 시각',
    UNIQUE KEY uq_vta_basis_stock (basis_date, stock_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='저평가 순위 종목의 20거래일 평균 거래대금 — 표시·지난 성적 전용';
