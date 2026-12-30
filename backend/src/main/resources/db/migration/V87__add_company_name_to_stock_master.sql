-- V87: 종목표에 회사명 — 검색용 (2026-12-30)
--
-- 매일 06:20 시드가 종목명을 KIND 의 회사명으로 덮었다 — 현대차는 '현대자동차', KT 는 '케이티', KT&G 는 '케이티앤지'(45종목). 목록·알림에 두 이름이
-- 섞여 나왔고 검색창에 '현대차'를 치면 현대차증권만 나왔다. 종목명은 이제 거래소 이름(KIS 종목마스터 — 서버가 뜰 때와 평일 08:30)이고,
-- 회사명은 여기 따로 두어 '현대자동차'로 쳐도 찾는다.
ALTER TABLE stock_master
    ADD COLUMN company_name VARCHAR(200) NULL COMMENT 'KIND 회사명 — 검색용. 종목명과 다른 종목이 있다(현대차 / 현대자동차)' AFTER stock_name;

-- 시드가 만든 행의 이름은 지금 회사명이다 — 다음 시드를 기다리지 않고 채운다.
UPDATE stock_master SET company_name = stock_name WHERE source = 'KRX';
