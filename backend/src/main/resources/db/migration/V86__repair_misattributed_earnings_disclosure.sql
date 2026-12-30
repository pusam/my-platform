-- V86: 다른 회사에 붙어 있던 실적 공시 바로잡기 (2026-12-29)
--
-- earnings_disclosure.stock_code 는 2026-11-05 까지 손으로 적은 '회사코드 → 종목코드' 표에서 왔고, 그 표에 틀린 줄이 있었다
-- (docs/rules/4c-sweeps/2026-11-05-hardcoded.md ②). 그 뒤로는 DART 응답의 종목코드를 쓰지만 앞서 적힌 25건은 그대로였다(12/28 운영):
-- 삼성에스디에스 11건이 삼성SDI(006400)에, LG전자 10건이 SK(034730)에, HMM 4건이 삼성전기(009150)에. 1년 전 발표일로 다음 실적을
-- 어림하면 SK 카드에 LG전자의 날짜가 뜬다. DART 회사코드는 처음부터 맞으니 회사 표로 되찾는다. 빈 코드는 그대로 둔다
-- (읽는 쪽이 회사코드로 찾는다).
--
-- 회사 표에 회사코드 인덱스를 먼저 만든다 — 없으면 공시 한 건마다 회사 표 전체를 읽어 운영 자료 사본에서 23초가 걸렸다(그동안 서버가
-- 뜨지 못한다). 인덱스를 두면 1초 안이다(2026-12-30 사본으로 잰 값).
ALTER TABLE dart_company ADD INDEX IF NOT EXISTS idx_dart_company_corp_code (corp_code);

UPDATE earnings_disclosure e
    JOIN dart_company c ON c.corp_code = e.corp_code
SET e.stock_code = c.stock_code
WHERE e.stock_code <> '' AND e.stock_code <> c.stock_code;

-- 그 사이 틀린 회사로 읽어 둔 원문은 지운다 — 다음 회차가 맞는 회사로 다시 읽는다.
DELETE p FROM preliminary_result p
    JOIN earnings_disclosure e ON e.rcept_no = p.rcept_no
WHERE e.stock_code <> '' AND p.stock_code <> e.stock_code;
