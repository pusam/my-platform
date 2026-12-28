-- V85: 실적 발표 예정일 (2026-12-29)
--
-- 주도주 후보 297종목 가운데 127곳이 실적을 내기 전에 '결산실적공시예고'로 날짜를 알린다(2026년 1월에도 126곳 — 삼성전기·LG씨엔에스·KB금융…).
-- 공시 목록은 이미 매일 받고 있는데 읽지 않았다. 잠정실적과 같은 자리에서 원문을 읽어 예정일만 둔다(status='NOTICE', 금액 칸은 비운다).
-- 카드와 모닝브리핑에 날짜로만 보인다 — 추천·봇·시그널은 읽지 않는다.
ALTER TABLE preliminary_result
    ADD COLUMN expected_on DATE NULL COMMENT '결산실적공시예고가 적은 발표 예정일(status=NOTICE 인 행만)' AFTER period_end;
