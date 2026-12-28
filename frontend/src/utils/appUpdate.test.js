import { describe, it, expect, beforeEach, vi } from 'vitest'
import { createRouter, createMemoryHistory } from 'vue-router'
import { installAppUpdate, isChunkLoadError } from './appUpdate'

/**
 * 배포 뒤에도 옛 화면이 남던 문제(2026-12-28). 서비스워커가 저장해 둔 옛 파일을 먼저 보여 주므로 배포 뒤 처음 연 화면은
 * 옛 버전이었고, 새 서비스워커가 넘겨받은 뒤에도 다시 읽을 때까지 그대로였다(헤드리스 브라우저로 재현).
 */
const Page = { template: '<div/>' }

function setup({ controlled = true, routes } = {}) {
  const sw = new EventTarget()
  sw.controller = controlled ? {} : null
  const update = vi.fn().mockResolvedValue()
  sw.getRegistration = vi.fn().mockResolvedValue({ update })
  const win = new EventTarget()
  const store = new Map()
  let time = 1_000_000
  Object.assign(win, {
    navigator: { serviceWorker: sw, onLine: true },
    location: { assign: vi.fn(), reload: vi.fn() },
    sessionStorage: { getItem: k => store.get(k) ?? null, setItem: (k, v) => store.set(k, v) },
    document: Object.assign(new EventTarget(), { visibilityState: 'visible' }),
    setTimeout: (fn) => { fn() }
  })
  const router = createRouter({ history: createMemoryHistory(), routes: routes || [
    { path: '/a', component: Page }, { path: '/b', component: Page } ] })
  installAppUpdate(router, { win, now: () => time })
  return { sw, win, router, update, tick: (ms) => { time += ms } }
}
const takeOver = (sw) => sw.dispatchEvent(new Event('controllerchange'))

describe('새 버전 따라가기', () => {
  let t
  beforeEach(async () => { t = setup(); await t.router.push('/a') })

  it('재현: 새 서비스워커가 화면을 넘겨받으면 한 번 다시 읽는다 — 예전엔 옛 화면이 그대로 남았다', () => {
    takeOver(t.sw)
    expect(t.win.location.reload).toHaveBeenCalledTimes(1)
  })

  it('처음 설치될 때(넘겨받기 전 주인이 없던 화면)는 다시 읽지 않는다 — 이미 새 버전이다', () => {
    const first = setup({ controlled: false })
    takeOver(first.sw)
    expect(first.win.location.reload).not.toHaveBeenCalled()
    first.tick(120_000)
    takeOver(first.sw)   // 그 뒤의 새 버전부터는 읽는다
    expect(first.win.location.reload).toHaveBeenCalledTimes(1)
  })

  it('그 화면에서 무언가 입력했으면 지우지 않는다 — 다음 화면 이동 때 새 버전으로 연다', async () => {
    t.win.dispatchEvent(new Event('input'))
    takeOver(t.sw)
    expect(t.win.location.reload).not.toHaveBeenCalled()
    await t.router.push('/b?tab=x')
    expect(t.win.location.assign).toHaveBeenCalledWith('/b?tab=x')
    expect(t.router.currentRoute.value.path).toBe('/a')   // 옛 화면 안에서 옮기지 않는다
  })

  it('화면을 옮기면 입력 기록은 지운다 — 앞 화면에서 쓴 글자가 다음 화면의 갱신을 막지 않는다', async () => {
    t.win.dispatchEvent(new Event('input'))
    await t.router.push('/b')
    takeOver(t.sw)
    expect(t.win.location.reload).toHaveBeenCalledTimes(1)
  })

  it('1분에 한 번만 다시 읽는다 — 되풀이해 읽는 고리를 만들지 않는다', () => {
    takeOver(t.sw); takeOver(t.sw)
    expect(t.win.location.reload).toHaveBeenCalledTimes(1)
    t.tick(61_000); takeOver(t.sw)
    expect(t.win.location.reload).toHaveBeenCalledTimes(2)
  })

  it('화면으로 돌아오면 새 버전이 있는지 물어본다 — 며칠 켜 둔 화면은 스스로 묻지 않는다. 10분 안에는 다시 묻지 않는다', async () => {
    const back = () => t.win.document.dispatchEvent(new Event('visibilitychange'))
    t.tick(11 * 60_000); back(); back()
    await Promise.resolve(); await Promise.resolve()
    expect(t.update).toHaveBeenCalledTimes(1)
    t.win.document.visibilityState = 'hidden'
    t.tick(11 * 60_000); back()
    await Promise.resolve(); await Promise.resolve()
    expect(t.update).toHaveBeenCalledTimes(1)
  })

  it('서비스워커가 없는 브라우저에서도 화면 이동은 그대로 된다', async () => {
    const win = Object.assign(new EventTarget(), { navigator: {}, location: { assign: vi.fn(), reload: vi.fn() },
      sessionStorage: null, document: new EventTarget(), setTimeout: (fn) => fn() })
    const router = createRouter({ history: createMemoryHistory(), routes: [{ path: '/a', component: Page }] })
    expect(() => installAppUpdate(router, { win })).not.toThrow()
    await router.push('/a')
    expect(router.currentRoute.value.path).toBe('/a')
  })
})

describe('배포로 사라진 화면 파일', () => {
  const missing = () => Promise.reject(new TypeError('Failed to fetch dynamically imported module: https://x/assets/Stock-OLD.js'))
  const routes = [{ path: '/a', component: Page }, { path: '/stock/:code', component: missing }]

  it('재현: 누른 화면의 파일이 배포로 없어졌으면 그 화면을 새로 연다 — 예전엔 눌러도 아무 일이 없었다', async () => {
    const t = setup({ routes })
    await t.router.push('/a')
    await t.router.push('/stock/451760').catch(() => {})
    expect(t.win.location.assign).toHaveBeenCalledWith('/stock/451760')
  })

  it('새로 열어도 또 실패하면 멈춘다 · 인터넷이 끊긴 때는 읽지 않는다(브라우저 오류 화면으로 바뀐다)', async () => {
    const t = setup({ routes })
    await t.router.push('/a')
    await t.router.push('/stock/451760').catch(() => {})
    await t.router.push('/stock/451760').catch(() => {})
    expect(t.win.location.assign).toHaveBeenCalledTimes(1)
    const off = setup({ routes }); off.win.navigator.onLine = false
    await off.router.push('/a'); await off.router.push('/stock/451760').catch(() => {})
    expect(off.win.location.assign).not.toHaveBeenCalled()
  })

  it('화면 안의 조각이 없어졌으면 그 화면을 다시 읽는다 — 입력 중이면 읽지 않는다', async () => {
    const t = setup()
    await t.router.push('/a')
    t.win.dispatchEvent(new Event('vite:preloadError'))
    expect(t.win.location.reload).toHaveBeenCalledTimes(1)
    const typing = setup(); await typing.router.push('/a')
    typing.win.dispatchEvent(new Event('input')); typing.win.dispatchEvent(new Event('vite:preloadError'))
    expect(typing.win.location.reload).not.toHaveBeenCalled()
  })

  it('파일을 못 받은 오류만 가린다 — 화면 코드의 오류로 다시 읽지 않는다', () => {
    expect(isChunkLoadError(new TypeError('Failed to fetch dynamically imported module: /assets/a.js'))).toBe(true)
    expect(isChunkLoadError(new TypeError('Importing a module script failed.'))).toBe(true)
    expect(isChunkLoadError(new TypeError('error loading dynamically imported module: /assets/a.js'))).toBe(true)
    expect(isChunkLoadError(new Error('Unable to preload CSS for /assets/a.css'))).toBe(true)
    expect(isChunkLoadError(new TypeError("Cannot read properties of undefined (reading 'data')"))).toBe(false)
    expect(isChunkLoadError(null)).toBe(false)
  })
})
