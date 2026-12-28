import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import NextDividendLine from './NextDividendLine.vue'
import apiClient from '../../utils/api'

vi.mock('../../utils/api', () => ({ default: { get: vi.fn() } }))

const NEXT = { recordDate: '2027-02-26', buyBy: '2027-02-24', cashPerShare: 1200, payDate: '2027-04-16' }

describe('NextDividendLine — 종목 상세의 다음 배당(2026-12-29)', () => {
  beforeEach(() => { apiClient.get.mockReset() })

  it('얼마를 언제까지 사야 받는지 적고, 그 뒤엔 주가가 배당만큼 낮게 시작한다고 말한다', async () => {
    apiClient.get.mockResolvedValue({ data: { success: true, data: NEXT } })
    const w = mount(NextDividendLine, { props: { stockCode: '003800' } })
    await flushPromises()

    expect(apiClient.get).toHaveBeenCalledWith('/stock/003800/dividend')
    expect(w.text()).toContain('배당 1주 1,200원 — 2/24까지 산 사람이 받습니다(기준일 2/26)')
    expect(w.text()).toContain('배당만큼 낮게 시작합니다(배당락)')
  })

  it('모르거나 조회하지 못하면 아무 말도 하지 않는다', async () => {
    apiClient.get.mockResolvedValueOnce({ data: { success: true, data: null } }).mockRejectedValueOnce(new Error('x'))
    for (const stockCode of ['225590', '000270']) {
      const w = mount(NextDividendLine, { props: { stockCode } })
      await flushPromises()
      expect(w.text()).toBe('')
    }
  })

  it('종목을 바꾸면 늦게 온 이전 종목의 배당은 버린다', async () => {
    const waiting = {}
    apiClient.get.mockImplementation((url) => new Promise((done) => { waiting[url] = done }))
    const w = mount(NextDividendLine, { props: { stockCode: '003800' } })
    await w.setProps({ stockCode: '225590' })
    waiting['/stock/225590/dividend']({ data: { success: true, data: null } })
    waiting['/stock/003800/dividend']({ data: { success: true, data: NEXT } })
    await flushPromises()
    expect(w.text()).toBe('')
  })

  it('종목 상세의 재무 칸 아래에 있다', () => {
    const src = readFileSync(resolve(process.cwd(), 'src/views/StockDetailDashboard.vue'), 'utf8')
    expect(src).toContain('<NextDividendLine v-if="stockCode" :stock-code="stockCode" />')
  })
})
