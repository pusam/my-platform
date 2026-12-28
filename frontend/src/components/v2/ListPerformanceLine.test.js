import { describe, it, expect } from 'vitest'
import { mount } from '@vue/test-utils'
import ListPerformanceLine from './ListPerformanceLine.vue'

// '이 목록대로 샀다면'(2026-12-28) — 서버가 잰 지난 성적을 사실만 보인다. 좋다·나쁘다 판정은 하지 않는다.
const month = {
  holdingDays: 20, startDays: 26, aheadDays: 15, separateTests: 2,
  listPct: 0.28, peerPct: -0.58, kospiPct: -4.97, firstDay: '2026-10-13', lastDay: '2026-11-25', firstResultDay: '2026-11-11'
}
const pending = {
  holdingDays: 60, startDays: 0, aheadDays: 0, separateTests: 0,
  listPct: null, peerPct: null, kospiPct: null, firstDay: null, lastDay: null, firstResultDay: '2027-01-11'
}

function line(props) {
  return mount(ListPerformanceLine, { props: { peerLabel: '전 종목', ...props } })
}
const text = w => w.text().replace(/\s+/g, ' ')

describe('ListPerformanceLine', () => {
  it('접힌 한 줄에 결과가 있는 가장 짧은 기간의 목록·비교 대상·코스피를 나란히 말한다', () => {
    const w = line({ performance: { through: '2026-12-28', horizons: [month, pending] } })
    expect(w.find('summary').text().replace(/\s+/g, ' '))
      .toBe('이 목록대로 샀다면 20거래일 뒤 평균 +0.3% · 전 종목 -0.6% · 코스피 -5.0%')
  })

  it('펼치면 기간별 표와, 어떻게 잰 값인지·겹치지 않는 시험이 몇 번인지·비용을 말한다', () => {
    const t = text(line({ performance: { through: '2026-12-28', horizons: [month, pending] }, note: '위험 공시 감점은 넣지 못했습니다' }))
    expect(t).toContain('26일 중 15일')
    expect(t).toContain('10/13~11/25에 나온 목록 26개')
    expect(t).toContain('다음 거래일 종가')
    expect(t).toContain('따로 시험한 것은 2번뿐')
    expect(t).toContain('왕복 약 0.23%')
    expect(t).toContain('참고만 하세요. 위험 공시 감점은 넣지 못했습니다')   // 문장 사이 빈칸이 사라져 '하세요.위험' 으로 붙었다
  })

  it('아직 결과가 없는 기간은 숫자 대신 첫 결과가 나오는 날을 말한다 — 0% 로 보이지 않는다', () => {
    const w = line({ performance: { through: '2026-12-28', horizons: [month, pending] } })
    const row = w.findAll('tbody tr')[1].text().replace(/\s+/g, ' ')
    expect(row).toContain('60거래일')
    expect(row).toContain('1/11')
    expect(row).not.toContain('%')
  })

  it('결과가 하나도 없으면 첫 결과가 나오는 날만 말하고 표는 만들지 않는다', () => {
    const w = line({ performance: { through: '2026-12-28', horizons: [{ ...pending, holdingDays: 20, firstResultDay: '2027-02-02' }, pending] } })
    expect(text(w)).toBe('이 목록대로 샀을 때의 성적은 2/2부터 나옵니다')
    expect(w.find('details').exists()).toBe(false)
  })

  it('받지 못했으면 아무것도 그리지 않고, 재지 않은 보기라면 그렇다고 말한다', () => {
    expect(line({ performance: null }).text()).toBe('')
    expect(line({ performance: { through: null, horizons: [] } }).text()).toBe('')
    expect(line({ performance: null, unmeasured: '이 보기의 지난 성적은 아직 재지 못했습니다' }).text()).toBe('이 보기의 지난 성적은 아직 재지 못했습니다')
  })

  it('한 번뿐이어도 말이 된다 — 시작일이 하나면 기간 대신 그날을 적는다', () => {
    const one = { ...month, startDays: 1, aheadDays: 0, separateTests: 1, firstDay: '2026-11-18', lastDay: '2026-11-18' }
    const t = text(line({ performance: { through: '2026-12-28', horizons: [one] } }))
    expect(t).toContain('11/18에 나온 목록을')
    expect(t).toContain('따로 시험한 것은 1번뿐')
  })
})
