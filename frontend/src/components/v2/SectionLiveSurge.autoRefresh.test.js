import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mount } from '@vue/test-utils'

vi.mock('../../utils/api', () => ({
  investorAPI: { getAllSurgeStocks: vi.fn() }
}))

import { investorAPI } from '../../utils/api'
import SectionLiveSurge from './SectionLiveSurge.vue'

/**
 * 장중 수급 급증 카드의 30초 갱신은 장이 열리기 전에 연 화면에서도 시작돼야 한다 (2026-12-10).
 *
 * 재현: 갱신 타이머를 '화면을 연 순간 장이 열려 있을 때만' 만들었다. 이 카드는 08:00 부터 보이는데(장중 구간 = 08:00~20:00)
 * 08시대에 열면 타이머가 만들어지지 않았고, 그 뒤로 타이머를 다시 만드는 곳이 없어 09:00 을 넘겨도 하루 종일 갱신되지 않았다 —
 * 화면엔 '오늘 장중 수집 전입니다 — 아래는 직전 거래일 가집계입니다'와 어제 목록이 그대로 남았다.
 *
 * 시각은 브라우저 시계(컴포넌트가 쓰는 것과 같다)로 만든다 — 테스트가 도는 시간대와 무관하다.
 */
describe('SectionLiveSurge — 장 시작 전에 열어 둔 화면', () => {
  const at = (h, m) => new Date(2026, 11, 10, h, m, 0) // 2026-12-10 은 목요일

  beforeEach(() => {
    vi.useFakeTimers()
    investorAPI.getAllSurgeStocks.mockReset()
    investorAPI.getAllSurgeStocks.mockResolvedValue({ data: { success: true, data: {} } })
  })

  afterEach(() => {
    vi.useRealTimers()
  })

  it('재현: 08:30 에 열어 09:00 을 넘기면 30초 갱신이 시작된다', async () => {
    vi.setSystemTime(at(8, 30))
    const w = mount(SectionLiveSurge, { props: { active: true } })
    await vi.advanceTimersByTimeAsync(0)
    expect(investorAPI.getAllSurgeStocks).toHaveBeenCalledTimes(1) // 열 때 한 번
    expect(w.text()).toContain('장 외')

    await vi.advanceTimersByTimeAsync(29 * 60 * 1000) // 08:59 — 아직 장 전
    expect(investorAPI.getAllSurgeStocks).toHaveBeenCalledTimes(1)

    await vi.advanceTimersByTimeAsync(2 * 60 * 1000) // 09:01
    expect(investorAPI.getAllSurgeStocks.mock.calls.length).toBeGreaterThan(1)
    expect(w.text()).toContain('자동 갱신')
    w.unmount()
  })

  it('장이 끝나면 갱신을 멈추고 "장 외"로 돌아간다 — 타이머는 남아 다음 장에 다시 돈다', async () => {
    vi.setSystemTime(at(15, 29))
    const w = mount(SectionLiveSurge, { props: { active: true } })
    await vi.advanceTimersByTimeAsync(0)
    expect(w.text()).toContain('자동 갱신')

    await vi.advanceTimersByTimeAsync(3 * 60 * 1000) // 15:32
    const afterClose = investorAPI.getAllSurgeStocks.mock.calls.length
    expect(w.text()).toContain('장 외')

    await vi.advanceTimersByTimeAsync(10 * 60 * 1000) // 15:42 — 장 밖에서는 부르지 않는다
    expect(investorAPI.getAllSurgeStocks.mock.calls.length).toBe(afterClose)
    w.unmount()
  })

  it('장중에 열면 종전대로 30초마다 갱신한다', async () => {
    vi.setSystemTime(at(10, 0))
    const w = mount(SectionLiveSurge, { props: { active: true } })
    await vi.advanceTimersByTimeAsync(0)
    expect(w.text()).toContain('자동 갱신')

    await vi.advanceTimersByTimeAsync(61 * 1000)
    expect(investorAPI.getAllSurgeStocks).toHaveBeenCalledTimes(3) // 열 때 1 + 30초·60초
    w.unmount()
  })

  it('보이지 않게 되면(active=false) 타이머를 지운다', async () => {
    vi.setSystemTime(at(10, 0))
    const w = mount(SectionLiveSurge, { props: { active: true } })
    await vi.advanceTimersByTimeAsync(0)
    await w.setProps({ active: false })
    const before = investorAPI.getAllSurgeStocks.mock.calls.length

    await vi.advanceTimersByTimeAsync(5 * 60 * 1000)
    expect(investorAPI.getAllSurgeStocks.mock.calls.length).toBe(before)
    w.unmount()
  })
})
