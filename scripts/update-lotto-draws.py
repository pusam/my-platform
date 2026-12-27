#!/usr/bin/env python3
"""로또 회차 자료(frontend/src/data/lottoDraws.json)에 새 회차를 더한다.

동행복권 공식 API 는 없어졌다 — 화면은 공개 아카이브(smok95/lotto)를 받아 둔 정적 자료를 읽는다. 2026-08 에 한 번 받고
갱신하지 않아 성적표의 '최근 10회'가 다섯 달 전에 멈춰 있었다(2026-12-28). 회차별 JSON 을 하나씩 읽어 검사를 통과한 것만
붙이고, 아직 없는 회차(404)에서 멈춘다. 이미 있는 회차는 고치지 않는다.

사용: python -I -X utf8 scripts/update-lotto-draws.py          (끝나면 frontend 의 lottoAnalysis 시험을 돌린다)
"""
import datetime as dt
import json
import pathlib
import sys
import urllib.error
import urllib.request

DATA = pathlib.Path(__file__).resolve().parent.parent / 'frontend' / 'src' / 'data' / 'lottoDraws.json'
SOURCE = 'https://smok95.github.io/lotto/results/{}.json'
MAX_NEW = 120  # 한 번에 더하는 상한 — 끝없이 돌지 않게


def to_row(prev, raw):
    """아카이브의 한 회차 → 우리 행. 하나라도 어긋나면 ValueError(그 회차부터 더하지 않는다)."""
    n, date = raw['draw_no'], raw['date'][:10]
    numbers, bonus = sorted(raw['numbers']), raw['bonus_no']
    if n != prev['n'] + 1:
        raise ValueError(f'회차가 이어지지 않는다: {prev["n"]} 다음이 {n}')
    if dt.date.fromisoformat(date) - dt.date.fromisoformat(prev['d']) != dt.timedelta(days=7):
        raise ValueError(f'{n}회 추첨일이 7일 뒤가 아니다: {prev["d"]} → {date}')
    if len({*numbers, bonus}) != 7 or len(numbers) != 6 or not all(1 <= x <= 45 for x in [*numbers, bonus]):
        raise ValueError(f'{n}회 번호가 이상하다: {numbers} + {bonus}')
    first = (raw.get('divisions') or [{}])[0]
    how = raw.get('winners_combination') or {}
    winners = first.get('winners') or None
    counts = {k: how.get(k) or None for k in ('auto', 'manual', 'semi_auto')}
    if how and sum(v or 0 for v in counts.values()) != (winners or 0):
        raise ValueError(f'{n}회 1등 {winners}명과 구매 방식 합이 다르다: {how}')
    return {'n': n, 'd': date, 'b': numbers, 'bn': bonus, 'w1': winners,
            'p1': (first.get('prize') or None) if winners else None, 's': raw.get('total_sales_amount') or None,
            'ac': counts['auto'], 'mn': counts['manual'], 'sa': counts['semi_auto']}


def fetch(n):
    try:
        with urllib.request.urlopen(SOURCE.format(n), timeout=20) as r:
            return json.load(r)
    except urllib.error.HTTPError as e:
        if e.code == 404:
            return None
        raise


def main():
    draws = json.loads(DATA.read_text(encoding='utf-8'))
    before = len(draws)
    for _ in range(MAX_NEW):
        raw = fetch(draws[-1]['n'] + 1)
        if raw is None:
            break
        try:
            draws.append(to_row(draws[-1], raw))
        except (KeyError, ValueError) as e:
            print(f'멈춤 — {e}', file=sys.stderr)
            break
    added = len(draws) - before
    if added:
        DATA.write_bytes(json.dumps(draws, ensure_ascii=False, separators=(',', ':')).encode('utf-8'))
    print(f'{added}회 추가 — 마지막 {draws[-1]["n"]}회({draws[-1]["d"]})')


if __name__ == '__main__':
    main()
