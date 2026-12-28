-- V81: 화면용으로만 받은 투자자 확정치 행을 표시한다 (2026-12-28)
--
-- ## 왜
--
-- investor_stock_daily 는 추천 후보와 최근 순위에 든 종목만 받아서, 저평가 목록 83종목 중 56종목 · 주도주 297종목 중 49종목은 수급이 통째로
-- 비어 있었다. 순위 회차가 끝난 뒤 화면 목록의 종목도 같은 표에 받는다(InvestorFinalDataService.collectForScreens).
--
-- investor_daily_trade 의 순위는 이 표의 그날 행으로 다시 만들고 종합추천의 수급 축이 그 순위를 읽는다 — 화면용 행이 순위에 끼면 추천 입력이
-- 바뀐다. 그래서 행마다 화면용인지 적어 두고 순위에서는 뺀다. 그 종목이 추천 후보·순위에 들어오면 순위 회차가 0 으로 바꾸고 그날들의 순위를
-- 다시 만든다 — 처음부터 화면용으로 받지 않았을 때와 같은 순위가 된다.
--
-- 이미 있는 행은 전부 순위 회차가 받은 것이라 0 이다.
--
-- ## 되돌리기
--   옛 코드는 이 칸을 모른다(기본값 0 이라 저장은 된다). 화면용 행이 순위에 끼지 않게 먼저 지운다:
--     DELETE FROM investor_stock_daily WHERE display_only = 1;
ALTER TABLE investor_stock_daily
    ADD COLUMN display_only TINYINT(1) NOT NULL DEFAULT 0 COMMENT '화면용으로만 받은 행 — 순위(investor_daily_trade)에 넣지 않는다';
