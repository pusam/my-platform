-- V83: '작년 같은 분기'를 최신 보고서의 비교 칸에서 읽는다 (2026-12-28)
--
-- ## 왜
--
-- 저평가·주도주 카드와 실적 판정은 최근 분기를 '작년 같은 분기'와 견준다. 지금까지 작년 값은 작년에 낸 보고서의 숫자였다. 그런데 회사가 사업을
-- 떼어 내거나(중단영업) 회계를 바꾸면 올해 보고서의 비교 칸에 작년 숫자를 다시 적는다. 12/28 운영: 3분기를 견줄 수 있는 2,469종목 중 105종목이
-- 그렇고, 18종목은 '늘었다/줄었다'가 뒤집혔다 — 한화시스템은 992억이 작년 225억의 4.4배로 보였지만 비교 칸은 1,175억(감소)이다.
--
-- OpenDART 전체 재무제표의 분·반기 손익 행은 작년 같은 3개월을 따로 준다(frmtrm_q_amount: "분/반기 보고서이면서 (포괄)손익계산서일 경우
-- [3개월] 금액"). 그 칸을 보고서 행에 두고, 분기 행에는 그 분기를 말한 보고서의 비교 값을 같이 적는다. 작년 분기 행 자체는 그대로다.
--
-- quarter_prev_parsed = 0 인 행은 21:30 회차가 종목마다 최신 보고서 한 건만 다시 받는다(있던 금액은 건드리지 않는다).
ALTER TABLE dart_controlling_financial
    ADD COLUMN operating_profit_q_prev DECIMAL(15,2) NULL COMMENT '이 보고서가 비교 칸에 적은 작년 같은 3개월 영업이익(억원) — 반기·3분기 보고서만',
    ADD COLUMN total_net_income_q_prev DECIMAL(15,2) NULL COMMENT '같은 칸의 당기순이익(억원, 비지배 포함)',
    ADD COLUMN quarter_prev_parsed TINYINT(1) NOT NULL DEFAULT 0 COMMENT '비교 3개월 칸을 읽으려 해 본 행인가';

ALTER TABLE stock_quarterly_financial
    ADD COLUMN year_ago_operating_profit DECIMAL(15,2) NULL COMMENT '이 분기를 말한 보고서가 적은 작년 같은 분기 영업이익(억원). NULL = 모름',
    ADD COLUMN year_ago_net_income DECIMAL(15,2) NULL COMMENT '이 분기를 말한 보고서가 적은 작년 같은 분기 당기순이익(억원). NULL = 모름';
