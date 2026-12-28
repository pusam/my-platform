import { describe, it, expect } from 'vitest'
import { relativeVolume, relativeVolumeLabel } from './relativeVolume'

/**
 * 종목 상세 '거래량 배수'(2026-12-28).
 * 재현: 분자는 KRX+NXT 통합 거래대금, 분모는 KRX 만의 일봉이었다. 142종목으로 재 보니 통합 거래량은 KRX 의 보통 1.2배, 많게는 2.65배라
 * 평소와 똑같이 거래된 날도 '1.2x' 로 보였다. 분모는 추천 후보만 새로 받는 표라 다른 종목은 한 달 전 평균과 견주기도 했다(105630: 11/17 까지).
 * 이제 같은 화면의 차트가 받은 KRX 일봉끼리 견준다.
 */
const bars = (newest, rest) => [{ date: '20261228', volume: newest },
  ...rest.map((volume, i) => ({ date: `202612${String(24 - i).padStart(2, '0')}`, volume }))]

describe('relativeVolume', () => {
  it('가장 새 봉 ÷ 그 앞 20봉 평균 — 21번째부터는 보지 않는다', () => {
    const r = relativeVolume(bars(300, [...Array(20).fill(100), 999999]))
    expect(r).toEqual({ ratio: 3, date: '2026-12-28' })
  })

  it('거래가 없던 날(정지)은 평균에서 뺀다 — 남은 날이 10일이 안 되면 모른다', () => {
    expect(relativeVolume(bars(200, [...Array(12).fill(100), ...Array(8).fill(0)])).ratio).toBe(2)
    expect(relativeVolume(bars(200, [...Array(9).fill(100), ...Array(11).fill(0)]))).toBe(null)
  })

  it('모르면 null — 봉이 없거나 새 봉에 거래가 없다', () => {
    for (const v of [null, undefined, [], bars(0, Array(20).fill(100)), bars(null, Array(20).fill(100))]) expect(relativeVolume(v)).toBe(null)
  })
})

describe('relativeVolumeLabel', () => {
  const today = '2026-12-28'
  it('오늘 봉은 아직 하루치가 아니라고 말하고, 지난 봉은 날짜를 말한다', () => {
    expect(relativeVolumeLabel({ ratio: 0.42, date: today }, today)).toEqual({ when: '오늘 지금까지', times: '0.4배' })
    expect(relativeVolumeLabel({ ratio: 1.26, date: '2026-12-24' }, today)).toEqual({ when: '12/24', times: '1.3배' })
  })
  it('아침의 아주 작은 값을 0.0배라 하지 않는다', () => {
    expect(relativeVolumeLabel({ ratio: 0.03, date: today }, today).times).toBe('0.1배 미만')
    expect(relativeVolumeLabel({ ratio: 23.4, date: today }, today).times).toBe('23배')
    expect(relativeVolumeLabel(null, today)).toBe(null)
  })
})
