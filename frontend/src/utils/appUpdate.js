/**
 * 배포한 새 버전을 열려 있는 화면이 따라가게 한다(2026-12-28).
 *
 * 서비스워커가 앱 파일을 저장해 두고 먼저 보여 주므로 배포 뒤 처음 연 화면은 **옛 버전**이다. 새 서비스워커는 몇 초 뒤 준비돼
 * 화면을 넘겨받지만(skipWaiting·clientsClaim), 화면은 다시 읽을 때까지 옛 코드 그대로였다 — 휴대폰에 앱처럼 깔아 두면 며칠씩.
 * 그 사이 다른 화면을 누르면 배포로 사라진 파일을 찾다 아무 일도 일어나지 않을 수 있다.
 *
 * - 새 서비스워커가 넘겨받으면 한 번 다시 읽는다. 이미 만지고 있는 화면은 그대로 두고, 다음 화면 이동 때나 화면을 껐을 때 새로 읽는다
 *   (쓰던 글이 있으면 화면을 꺼도 읽지 않는다). 보던 탭은 주소에 남아 다시 읽어도 그 자리다.
 * - 화면으로 돌아왔을 때 새 버전이 있는지 묻는다(주소 이동이 없는 앱은 브라우저가 스스로 묻지 않는다).
 * - 누른 화면의 파일이 없으면 그 화면 주소를 새로 연다.
 */
const RELOADED_AT = 'appUpdate.reloadedAt'
const RELOAD_GAP_MS = 60_000        // 되풀이해 읽는 고리를 막는다
const CHECK_GAP_MS = 10 * 60_000
const CHUNK_ERROR = /dynamically imported module|importing a module script failed|unable to preload css/i

export function isChunkLoadError(err) {
  return CHUNK_ERROR.test(String(err?.message ?? err ?? ''))
}

export function installAppUpdate(router, { win = window, now = Date.now } = {}) {
  const sw = win.navigator?.serviceWorker
  let pending = false   // 새 버전이 준비됐는데 아직 다시 읽지 않았다
  let touched = false   // 이 화면을 만졌다 — 펼친 줄·열린 설명이 있을 수 있다
  let typed = false     // 이 화면에서 입력했다

  /** href 가 있으면 그 주소로, 없으면 지금 화면을. 다시 읽기를 시작했으면 true. */
  const reload = (href) => {
    if (win.navigator?.onLine === false) return false
    try {
      const store = win.sessionStorage
      if (!store || now() - (Number(store.getItem(RELOADED_AT)) || 0) < RELOAD_GAP_MS) return false
      store.setItem(RELOADED_AT, String(now()))
    } catch { return false /* 기억하지 못하면 되풀이를 막을 수 없다 — 읽지 않는다 */ }
    if (href) win.location.assign(href)
    else win.location.reload()
    return true
  }

  for (const e of ['pointerdown', 'wheel', 'keydown']) win.addEventListener(e, () => { touched = true }, { capture: true, passive: true })
  win.addEventListener('input', () => { typed = touched = true }, true)
  router.beforeEach((to, from) => {
    // 이동을 취소(false)하지 않고 멈춰 둔다 — 취소하면 라우터가 뒤로 가기를 앞으로 되돌리면서 새로 여는 것까지 취소됐다
    if (pending && to.path !== from.path && reload(router.resolve(to.fullPath).href)) return new Promise(() => {})
  })
  router.afterEach((to, from, failure) => { if (!failure && to.path !== from.path) typed = touched = false })
  router.onError((err, to) => {
    if (to && isChunkLoadError(err)) reload(router.resolve(to.fullPath).href)
  })
  // 화면 안에서 늦게 읽는 조각 — 화면 이동이 실패한 것이면 위 onError 가 먼저 그 주소로 읽는다(그래서 한 박자 늦춘다)
  win.addEventListener('vite:preloadError', () => { win.setTimeout(() => { if (!typed) reload() }, 0) })

  if (!sw) return
  let controlled = !!sw.controller   // 처음 설치될 때 넘겨받는 것은 새 버전이 아니다
  sw.addEventListener('controllerchange', () => {
    if (!controlled) { controlled = true; return }
    pending = true
    if (!touched) reload()
  })
  let checkedAt = now()              // 화면을 읽을 때는 브라우저가 묻는다
  win.document.addEventListener('visibilitychange', () => {
    if (win.document.visibilityState !== 'visible') {
      if (pending && !typed) reload()   // 보지 않는 사이에
      return
    }
    if (now() - checkedAt < CHECK_GAP_MS) return
    checkedAt = now()
    sw.getRegistration().then(r => r?.update()).catch(() => { /* 다음에 돌아올 때 다시 묻는다 */ })
  })
}
