import { describe, it, expect } from 'vitest'
import { ma20PositionLabel, netBuyClass, netBuyText, closeBasisLabel, closeBasisTitle, todayKstIso, cardTags, isWarnTag } from './stockFormat'

/**
 * 종목상세 표시층 정직성 — 2026-08-27 감사 수정분 회귀.
 *
 * 감사에서 가장 위험하다고 본 것은 "결측이 안 보이는 것"이 아니라
 * **결측이 틀린 방향의 사실로 뒤집히는 것**이었다. 그 경계를 여기서 못 박는다.
 */
describe('ma20PositionLabel — 3분기(위/아래/판정 불가)', () => {
  it('true/false 는 그대로', () => {
    expect(ma20PositionLabel(true)).toBe('20일선 위')
    expect(ma20PositionLabel(false)).toBe('20일선 아래')
  })

  it('결측을 "20일선 아래"로 뒤집지 않는다 — 삼항이 만들던 결함', () => {
    // 기존 `isAboveMa20 ? '위' : '아래'` 는 null 을 false 분기로 떨어뜨려
    // 미산출(20봉 미만·캐시 미스)을 약세 신호로 확정했다.
    expect(ma20PositionLabel(null)).toBe('판정 불가')
    expect(ma20PositionLabel(undefined)).toBe('판정 불가')
  })

  it('아이콘 판도 결측엔 ❌ 를 붙이지 않는다 — 스크리너 화면', () => {
    expect(ma20PositionLabel(true, true)).toBe('✅ 20일선 위')
    expect(ma20PositionLabel(false, true)).toBe('❌ 20일선 아래')
    expect(ma20PositionLabel(null, true)).toBe('판정 불가')
    expect(ma20PositionLabel(null, true)).not.toContain('❌')
  })
})

describe('netBuyText / netBuyClass — 결측은 방향이 없다', () => {
  it('결측은 "-" 이고 색이 없다 — "0억"을 순매도 색으로 칠하던 결함', () => {
    // 기존: `undefined >= 0` → false → negative 색, `undefined?.toFixed(0) || 0` → "0억"
    // 결과적으로 미수집이 "외국인 순매도 0억"이라는 틀린 방향의 사실로 그려졌다.
    expect(netBuyText(null)).toBe('-')
    expect(netBuyText(undefined)).toBe('-')
    expect(netBuyClass(null)).toBe('')
    expect(netBuyClass(undefined)).toBe('')
  })

  it('실측 0 은 결측과 구분된다 — 데이터가 있고 순매수가 정확히 0인 경우', () => {
    // 반올림해 0 이면 부호를 붙이지 않는다(2026-11-11 — '+0억'·'-0억'은 방향이 있는 것처럼 읽힌다)
    expect(netBuyText(0)).toBe('0억')
    expect(netBuyClass(0)).toBe('positive')
  })

  it('반올림해 0 이 되는 값은 부호 없이 "0억" — 한일화학 프로그램 "-0억"(2026-11-11)', () => {
    // 쓰는 곳: 종목 상세 '투자자별 수급 당일'(외국인·기관·프로그램) · 펀더멘털 진단 패널(외국인·기관 5일 누적)
    expect(netBuyText(-0.3)).toBe('0억')
    expect(netBuyText(-0.49)).toBe('0억')
    expect(netBuyText(0.4)).toBe('0억')
    expect(netBuyText(-0.5)).toBe('-1억')
    expect(netBuyText(0.5)).toBe('+1억')
  })

  it('양수·음수는 부호와 색을 갖는다', () => {
    expect(netBuyText(211)).toBe('+211억')
    expect(netBuyClass(211)).toBe('positive')
    expect(netBuyText(-58.7)).toBe('-59억')
    expect(netBuyClass(-58.7)).toBe('negative')
  })
})


describe('closeBasisLabel', () => {
  it('YYYY-MM-DD → MM/DD 종가, 모르면 빈 문자열', () => {
    expect(closeBasisLabel('2026-10-06')).toBe('10/06 종가')
    expect(closeBasisLabel(null)).toBe('')
    expect(closeBasisLabel(undefined)).toBe('')
    expect(closeBasisLabel('10/06')).toBe('')
  })
})

describe('closeBasisTitle', () => {
  it('재현: 기준일이 오늘이면 오늘 움직임이 들어 있다고 말한다 — 예전엔 늘 "들어 있지 않습니다"', () => {
    expect(closeBasisTitle('2026-10-07', '2026-10-07')).toContain('오늘 장 마감 종가까지 들어 있습니다')
    expect(closeBasisTitle('2026-10-07', '2026-10-07')).not.toContain('들어 있지 않습니다')
    expect(closeBasisTitle('2026-10-06', '2026-10-07')).toContain('오늘 움직임은 들어 있지 않습니다')
    expect(closeBasisTitle(null, '2026-10-07')).toBeNull()
  })
  it('오늘 날짜는 KST — 기기 시간대와 무관', () => {
    expect(todayKstIso(new Date('2026-10-07T16:30:00Z'))).toBe('2026-10-08')   // UTC 16:30 = KST 다음 날 01:30
    expect(todayKstIso(new Date('2026-10-07T08:30:00Z'))).toBe('2026-10-07')
  })
})

describe('cardTags', () => {
  it('경고(⚠)는 앞에 놓고 하나도 자르지 않는다 — 나머지는 max 개까지', () => {
    expect(cardTags(['골든크로스', '흑자전환', '⚠리스크공시'], 2)).toEqual(['⚠리스크공시', '골든크로스'])
    // 재현: '오늘' 카드는 셋까지만 그려, 과열 경고가 셋이면 그 뒤에 붙는 위험 공시가 잘렸다
    const hot = ['⚠RSI78과열', '⚠볼린저상단돌파', '⚠5일+22%과열', '⚠리스크공시', '골든크로스']
    expect(cardTags(hot, 3)).toEqual(['⚠RSI78과열', '⚠볼린저상단돌파', '⚠5일+22%과열', '⚠리스크공시'])
  })
  it('꼬리표가 없거나 이상한 값이 섞여도 터지지 않는다', () => {
    expect(cardTags(null, 4)).toEqual([])
    expect(cardTags(['저부채', null, 3], 4)).toEqual(['저부채'])
    expect(isWarnTag('⚠리스크공시')).toBe(true)
    expect(isWarnTag('저부채')).toBe(false)
    expect(isWarnTag(null)).toBe(false)
  })
})
