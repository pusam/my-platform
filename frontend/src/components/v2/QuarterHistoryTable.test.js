import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import QuarterHistoryTable from './QuarterHistoryTable.vue'
import apiClient from '../../utils/api'

vi.mock('../../utils/api', () => ({ default: { get: vi.fn() } }))

const row = (periodEnd, revenueEok, operatingProfitEok, netIncomeEok, preliminaryOn = null) =>
  ({ periodEnd, revenueEok, operatingProfitEok, netIncomeEok, preliminaryOn })

const FIVE = [
  row('2026-09-30', 17230.4, -208.28, -220), row('2026-06-30', 18000, 500, 400), row('2026-03-31', 17800, null, 31.24),
  row('2025-12-31', 17900, 600, 0.05), row('2025-09-30', 18279, 844.34, 1069.26)]
const LATEST = { periodEnd: '2026-09-30', operatingProfitEok: -208.28, yearAgoOperatingProfitEok: 844.34, netIncomeEok: -220,
  yearAgoNetIncomeEok: 1069.26, preliminaryOn: null }

const answer = (data) => apiClient.get.mockResolvedValue({ data: { success: true, data } })
const open = async (stockCode = '011780') => {
  const w = mount(QuarterHistoryTable, { props: { stockCode } })
  await flushPromises()
  return w
}
const cells = (w, i) => w.findAll('tbody tr')[i].findAll('th, td').map((c) => c.text())

describe('QuarterHistoryTable — 종목 상세의 최근 다섯 분기', () => {
  beforeEach(() => { apiClient.get.mockReset() })

  it('새 분기부터 매출·영업이익·순이익을, 머리 줄엔 발굴 카드와 같은 말을 보인다', async () => {
    answer({ available: true, latest: LATEST, rows: FIVE })
    const w = await open()

    expect(apiClient.get).toHaveBeenCalledWith('/stock/011780/quarters')
    expect(w.find('.qh-head').text()).toBe('분기 실적(억 원)7~9월 영업손실 208억 · 1년 전엔 이익')
    expect(w.findAll('thead th').map((c) => c.text())).toEqual(['기간', '매출', '영업이익', '순이익'])
    expect(cells(w, 0)).toEqual(['26년 7~9월', '17,230', '-208', '-220'])
    expect(cells(w, 2)).toEqual(['26년 1~3월', '17,800', '-', '31'])
    expect(cells(w, 3)).toEqual(['25년 10~12월', '17,900', '600', '0.05'])
    expect(cells(w, 4)).toEqual(['25년 7~9월', '18,279', '844', '1,069'])
    expect(w.findAll('tbody tr')[0].findAll('td')[1].classes()).toContain('negative')
    expect(w.find('.qh-note').text()).toBe("DART 공시 · 맨 위와 맨 아래가 같은 석 달(1년 차이) · '-'는 모르는 값")
  })

  it('회사가 먼저 낸 값이면 발표일을 붙이고 바뀔 수 있다고 적는다', async () => {
    answer({ available: true, latest: null, rows: [row('2026-12-31', 800000, 200000, null, '2027-01-08'), row('2026-09-30', 860000, 121000, 122000)] })
    const w = await open('005930')

    expect(cells(w, 0)).toEqual(['26년 10~12월1/8 잠정', '800,000', '200,000', '-'])
    expect(w.find('.quarter-result').exists()).toBe(false)
    const note = w.find('.qh-note').text()
    expect(note).toContain('잠정은 그 날짜에 회사가 보고서보다 먼저 발표한 값이라 바뀔 수 있습니다')
    expect(note, '두 줄뿐이면 1년 전 줄이 없다').not.toContain('맨 아래')
  })

  it('다음 실적을 언제 내겠다고 예고했으면 머리 줄에 날짜를, 아래에 바뀔 수 있다고 적는다', async () => {
    answer({ available: true, latest: { ...LATEST, nextResultOn: '2027-02-04' }, rows: FIVE })
    const w = await open()

    expect(w.find('.quarter-result').text().replace(/\s/g, ' ')).toBe('7~9월 영업손실 208억 · 1년 전엔 이익 · 다음 실적 2/4 발표 예정')
    expect(w.find('.qh-note').text()).toContain(' · 발표 예정일은 회사가 예고한 날짜라 바뀔 수 있습니다')
  })

  it('예고가 없으면 1년 전 발표일로 어림한 날짜를, 아래에 어림이라고 적는다', async () => {
    answer({ available: true, latest: { ...LATEST, nextResultAround: '2027-02-04', nextResultYearAgoOn: '2026-02-05' }, rows: FIVE })
    const w = await open()

    expect(w.find('.quarter-result').text().replace(/\s/g, ' ')).toBe('7~9월 영업손실 208억 · 1년 전엔 이익 · 다음 실적 2/4쯤 (1년 전 2/5)')
    expect(w.find('.qh-note').text()).toContain("'쯤'은 1년 전 같은 분기 실적이 나온 날로 어림한 것입니다")
    expect(w.find('.qh-note').text()).not.toContain('예고한 날짜')
  })

  it('해를 넘는 석 달은 시작한 해로 — 1월에 끝나는 분기는 전년 11월부터다. 작은 값은 0 으로 뭉개지 않는다', async () => {
    answer({ available: true, latest: null, rows: [row('2027-01-31', 0, 9.31, -0.42)] })
    expect(cells(await open(), 0)).toEqual(['26년 11~1월', '0', '9.3', '-0.42'])
  })

  it('분기 실적이 없는 종목(ETF)은 표를 만들지 않고, 조회 실패는 그렇게 말한다', async () => {
    answer({ available: true, latest: null, rows: [] })
    expect((await open('069500')).text()).toBe('')

    answer({ available: false, latest: null, rows: [] })
    expect((await open()).text()).toBe('분기 실적(억 원)불러오지 못했습니다')

    apiClient.get.mockRejectedValue(new Error('500'))
    expect((await open()).text()).toBe('분기 실적(억 원)불러오지 못했습니다')
  })

  it('종목을 바꾸면 늦게 온 이전 종목 응답을 버린다', async () => {
    const waiting = {}
    apiClient.get.mockImplementation((url) => new Promise((done) => { waiting[url] = done }))
    const w = mount(QuarterHistoryTable, { props: { stockCode: '011780' } })
    await w.setProps({ stockCode: '005930' })
    waiting['/stock/005930/quarters']({ data: { success: true, data: { available: true, latest: null, rows: [row('2026-09-30', 860000, 121000, 122000)] } } })
    waiting['/stock/011780/quarters']({ data: { success: true, data: { available: true, latest: LATEST, rows: FIVE } } })
    await flushPromises()

    expect(w.findAll('tbody tr')).toHaveLength(1)
    expect(cells(w, 0)[2]).toBe('121,000')
  })

  it('종목 상세의 핵심 재무 칸 안에 있다', () => {
    const page = readFileSync(resolve(__dirname, '../../views/StockDetailDashboard.vue'), 'utf8')
    const section = page.slice(page.indexOf('class="financial-section"'), page.indexOf('class="news-section-left"'))
    expect(section).toContain('<QuarterHistoryTable v-if="stockCode" :stock-code="stockCode" />')
  })
})
