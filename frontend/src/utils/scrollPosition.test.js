import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { scrollBehavior, rememberScrollOnLeave, KEEP_SCROLL } from './scrollPosition'

/**
 * 뒤로 왔을 때 보던 자리로(2026-12-28). 목록은 화면이 뜬 뒤에 서버에서 오는데, 예전엔 아직 짧은 화면에서 한 번 옮기고 끝이라
 * 목록이 온 뒤엔 맨 위였다.
 */
describe('스크롤 자리', () => {
  const saved = { left: 0, top: 900 }
  let height
  const settled = async (promise) => {
    let result = '기다리는 중'
    promise.then(v => { result = v })
    return { now: async (ms = 0) => { await vi.advanceTimersByTimeAsync(ms); return result } }
  }
  beforeEach(() => {
    vi.useFakeTimers()
    height = 500                                   // 화면 틀만 뜬 상태
    vi.spyOn(document.documentElement, 'scrollHeight', 'get').mockImplementation(() => height)
    window.innerHeight = 700
    window.history.replaceState(null, '')
  })
  afterEach(() => { vi.useRealTimers() })

  it('재현: 뒤로 오면 목록이 온 다음에 보던 자리로 간다', async () => {
    const wait = await settled(scrollBehavior({}, {}, saved))
    expect(await wait.now(400)).toBe('기다리는 중')   // 예전엔 여기서 이미 옮겼다 — 갈 자리가 없어 맨 위에 남았다
    height = 3000
    expect(await wait.now(60)).toEqual(saved)
  })

  it('이미 그만큼 길면 바로 간다', async () => {
    height = 3000
    expect(await (await settled(scrollBehavior({}, {}, saved))).now()).toEqual(saved)
  })

  it.each(['pointerdown', 'wheel', 'keydown'])('기다리는 사이 손을 대면(%s) 그만둔다 — 읽는 화면을 갑자기 옮기지 않는다', async (event) => {
    const wait = await settled(scrollBehavior({}, {}, saved))
    window.dispatchEvent(new Event(event))
    height = 3000
    expect(await wait.now(6000)).toBe(false)
  })

  it('목록이 줄어 그만큼 길어지지 않으면 갈 수 있는 데까지 간다', async () => {
    const wait = await settled(scrollBehavior({}, {}, saved))
    expect(await wait.now(5100)).toEqual(saved)
  })

  it('그사이 다른 화면으로 옮겼으면 앞의 기다림은 버린다', async () => {
    const wait = await settled(scrollBehavior({}, {}, saved))
    scrollBehavior({}, {}, null)
    height = 3000
    expect(await wait.now(60)).toBe(false)
  })

  it.each(['beforeunload', 'pagehide'])('재현: 새로 고칠 때(%s) 지금 자리를 적는다 — 라우터는 화면이 숨을 때만 적어 지난번 자리로 내려갔다', (event) => {
    rememberScrollOnLeave()
    window.history.replaceState({ position: 3, scroll: saved, keepScroll: true }, '')
    window.scrollX = 0; window.scrollY = 0             // 뒤로 온 뒤 맨 위로 올라가 새로 고쳤다
    window.dispatchEvent(new Event(event))
    expect(window.history.state).toEqual({ position: 3, scroll: { left: 0, top: 0 }, keepScroll: true })
  })

  it('새 화면은 맨 위로 · 보던 탭을 주소에 적기만 한 이동은 움직이지 않는다', () => {
    expect(scrollBehavior({}, {}, null)).toEqual({ top: 0, behavior: 'smooth' })
    window.history.replaceState(KEEP_SCROLL, '')
    expect(scrollBehavior({}, {}, null)).toBe(false)
  })
})
