import { describe, it, expect } from 'vitest'
import { mount } from '@vue/test-utils'
import QuarterResultLine from './QuarterResultLine.vue'
import { quarterResultNote } from '../../utils/marketDataLabels'

const q = (op, opAgo, net, netAgo, periodEnd = '2026-09-30') => ({
  available: true,
  byCode: { A: { periodEnd, operatingProfitEok: op, yearAgoOperatingProfitEok: opAgo, netIncomeEok: net, yearAgoNetIncomeEok: netAgo } }
})
const line = (quarters, stockCode = 'A') => mount(QuarterResultLine, { props: { stockCode, quarters } })
const text = (...args) => line(q(...args)).text().replace(/\s+/g, ' ')

/**
 * 저평가·주도주 카드의 최근 분기 이익(2026-12-28). PER 은 지난 네 분기 이익으로 나눈 값이라 방금 적자로 돌아선 회사도 싸 보인다 —
 * 12/28 목록의 1조 이상 4위 금호석유화학은 7~9월 영업손실이었는데 카드엔 그 말이 없었다.
 */
describe('QuarterResultLine — 최근 분기 이익을 1년 전 같은 분기와', () => {
  it('재현: 적자로 돌아선 회사는 손실이라고 말한다', () => {
    expect(text(-208.28, 844.34, -220, 1069.26)).toBe('7~9월 영업손실 208억 · 1년 전엔 이익')
    expect(text(-28, -90, -30, -80)).toBe('7~9월 영업손실 28억 · 1년 전에도 손실')
    expect(line(q(-208.28, 844.34, -220, 1069.26)).find('b').classes()).toContain('negative')
  })

  it('이익이면 1년 전보다 몇 % 인지 — 색은 부호를 따른다', () => {
    expect(text(665.01, 1370.75, 465, 1297)).toBe('7~9월 영업이익 1년 전보다 -51%')
    expect(text(18182.86, 14622.51, 12855, 14224)).toBe('7~9월 영업이익 1년 전보다 +24%')
    expect(text(113.06, 9.22, 26.5, 11.4)).toBe('7~9월 영업이익 1년 전보다 +1,126%')
    expect(line(q(665, 1370, 465, 1297)).find('b').classes()).toContain('negative')
    expect(line(q(200, 100, 5, 5)).find('b').classes()).toContain('positive')
    expect(line(q(100, 100, 5, 5)).find('b').exists()).toBe(false)
  })

  it('1년 전이 손실이거나 모르면 % 를 지어내지 않는다 — 금액으로', () => {
    expect(text(43.95, -11.92, 37.6, -20)).toBe('7~9월 영업이익 44억 · 1년 전엔 손실')
    expect(text(12, null, null, null)).toBe('7~9월 영업이익 12억')
    expect(text(-5, null, null, null)).toBe('7~9월 영업손실 5억')
  })

  it('영업이익은 났는데 순손실이면 같이 적는다 — PER 은 순이익으로 나눈 값이다', () => {
    expect(text(96.4, 77.94, -301.3, 194.39)).toBe('7~9월 영업이익 1년 전보다 +24% · 순손실 301억')
    expect(text(7.35, 17.87, -0.15, 8.5)).toBe('7~9월 영업이익 1년 전보다 -59% · 순손실 1,500만원')
  })

  it('영업이익이 없는 회사는 순이익으로 말한다', () => {
    expect(text(null, null, 389.05, 618.44)).toBe('7~9월 순이익 1년 전보다 -37%')
    expect(text(null, null, -12, 30)).toBe('7~9월 순손실 12억 · 1년 전엔 이익')
  })

  it('석 달은 달로 말한다 — 결산월이 회사마다 달라 3분기라 하지 않는다', () => {
    expect(text(2, 1, 1, 1, '2026-12-31')).toContain('10~12월')
    expect(text(2, 1, 1, 1, '2027-03-31')).toContain('1~3월')
    expect(text(2, 1, 1, 1, '2027-01-31')).toContain('11~1월')
  })

  it('보고서보다 먼저 나온 잠정실적은 발표한 날과 함께 (1/8 잠정)이라 적는다 — 순이익을 아직 내지 않았어도 읽힌다', () => {
    const early = (op, opAgo, net = null) => {
      const quarters = q(op, opAgo, net, null, '2026-12-31')
      quarters.byCode.A.preliminaryOn = '2027-01-08'
      return quarters
    }
    expect(line(early(200, 100)).text()).toBe('10~12월(1/8 잠정) 영업이익 1년 전보다 +100%')
    expect(line(early(-30, 100)).text().replace(/\s+/g, ' ')).toBe('10~12월(1/8 잠정) 영업손실 30억 · 1년 전엔 이익')
    expect(quarterResultNote(early(200, 100))).toBe('분기 이익은 최근 분기를 1년 전 같은 분기와 견준 값(공시) · 잠정은 그 날짜에 회사가 보고서보다 먼저 발표한 값이라 바뀔 수 있습니다')
  })

  it('회사가 다음 실적을 언제 내겠다고 예고했으면 그 날짜를 끝에 적는다 — 예고라 바뀔 수 있다고 목록 아래에 말한다', () => {
    const noticed = (net) => {
      const quarters = q(200, 100, net, 5)
      quarters.byCode.A.nextResultOn = '2027-01-22'
      return quarters
    }
    expect(line(noticed(5)).text()).toBe('7~9월 영업이익 1년 전보다 +100% · 다음\u00a0실적\u00a01/22\u00a0발표\u00a0예정')   // 줄이 갈라지지 않게
    expect(line(noticed(-30)).text().replace(/\s+/g, ' ')).toBe('7~9월 영업이익 1년 전보다 +100% · 순손실 30억 · 다음 실적 1/22 발표 예정')
    expect(quarterResultNote(noticed(5))).toBe('분기 이익은 최근 분기를 1년 전 같은 분기와 견준 값(공시) · 발표 예정일은 회사가 예고한 날짜라 바뀔 수 있습니다')
  })

  it('예고를 내지 않는 회사는 1년 전 같은 분기가 나온 날로 어림하고 근거를 적는다 — 회사가 날짜를 말했으면 그 날짜만', () => {
    const quarters = q(200, 100, 5, 5)
    Object.assign(quarters.byCode.A, { nextResultAround: '2027-01-07', nextResultYearAgoOn: '2026-01-08' })
    expect(line(quarters).text()).toBe('7~9월 영업이익 1년 전보다 +100% · 다음\u00a0실적\u00a01/7쯤 (1년\u00a0전\u00a01/8)')
    expect(quarterResultNote(quarters)).toBe("분기 이익은 최근 분기를 1년 전 같은 분기와 견준 값(공시) · '쯤'은 1년 전 같은 분기 실적이 나온 날로 어림한 것입니다(같은 요일)")

    quarters.byCode.A.nextResultOn = '2027-01-28'
    expect(line(quarters).text().replace(/\s+/g, ' ')).toBe('7~9월 영업이익 1년 전보다 +100% · 다음 실적 1/28 발표 예정')
  })

  it('모르는 종목·조회 실패·옛 응답은 줄을 만들지 않는다', () => {
    for (const quarters of [q(1, 1, 1, 1), { available: false, byCode: {} }, null, undefined, {}]) {
      expect(line(quarters, 'B').find('.quarter-result').exists()).toBe(false)
    }
    expect(line(q(null, null, null, null)).find('.quarter-result').exists()).toBe(false)
  })

  it('목록 아래에 무엇과 견준 값인지 적는다 — 보이는 값이 없으면 적지 않는다', () => {
    expect(quarterResultNote(q(1, 1, 1, 1))).toBe('분기 이익은 최근 분기를 1년 전 같은 분기와 견준 값(공시)')
    expect(quarterResultNote({ available: true, byCode: {} })).toBe('')
    expect(quarterResultNote({ available: false, byCode: {} })).toBe('분기 이익은 조회하지 못했습니다')
    expect(quarterResultNote(null)).toBe('')
  })
})
