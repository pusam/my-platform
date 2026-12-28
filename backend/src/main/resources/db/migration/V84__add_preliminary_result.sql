-- V84: 잠정실적 공시에서 읽은 분기 실적 (2026-12-29)
--
-- ## 왜
--
-- 저평가·주도주 카드의 분기 이익은 정기보고서(DART 재무제표)에서 온다. 4분기는 사업보고서 기한이 3월 말이라 1~3월 내내 카드는 7~9월
-- 실적을 말하는데, 큰 회사들은 1월 초부터 거래소에 '영업(잠정)실적(공정공시)'을, 작은 회사들은 2월에 '매출액또는손익구조 30% 이상
-- 변동'을 낸다 — 이미 나온 실적 충격을 카드가 모르는 동안이 가장 길다. 공시 목록은 이미 매일 받고 있다(earnings_disclosure). 원문의 표를
-- 읽어 석 달 값으로 여기 둔다(한 해 값은 3분기 누적을 뺀 4분기).
--
-- 표시 전용이다 — 추천·봇·시그널·실적 판정은 정기보고서 값만 쓴다. 금액은 억원, 공시가 적지 않은 칸은 NULL.
CREATE TABLE preliminary_result (
    rcept_no                  VARCHAR(20)   NOT NULL COMMENT 'DART 접수번호',
    stock_code                VARCHAR(10)   NOT NULL,
    announced_on              DATE          NOT NULL COMMENT '접수일',
    consolidated              TINYINT(1)    NULL COMMENT '연결 기준 공시인가(NULL=읽지 못했다)',
    status                    VARCHAR(20)   NOT NULL COMMENT 'OK 만 화면이 읽는다',
    period_end                DATE          NULL COMMENT '실적 기간의 마지막 날',
    revenue                   DECIMAL(15,2) NULL,
    revenue_year_ago          DECIMAL(15,2) NULL,
    operating_profit          DECIMAL(15,2) NULL,
    operating_profit_year_ago DECIMAL(15,2) NULL,
    net_income                DECIMAL(15,2) NULL,
    net_income_year_ago       DECIMAL(15,2) NULL,
    collected_at              DATETIME(6)   NOT NULL,
    PRIMARY KEY (rcept_no),
    KEY idx_pr_stock_end (stock_code, period_end)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='정기보고서보다 먼저 나온 실적 공시에서 읽은 분기 실적 — 표시 전용';
