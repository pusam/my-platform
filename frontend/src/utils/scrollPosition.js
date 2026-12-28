/**
 * 화면을 옮길 때의 스크롤 자리(2026-12-28).
 *
 * - 뒤로 오거나 새로 고치면 보던 자리로. 목록은 화면이 뜬 뒤에 서버에서 오므로 길어지는 만큼 따라 내려간다 — 예전엔 아직 짧은 화면에서
 *   한 번 옮기고 끝이라 목록이 온 뒤엔 맨 위였다. 그 사이 사용자가 움직이거나 다른 화면으로 가면 그만둔다.
 * - 보던 탭을 주소에 적기만 한 이동(KEEP_SCROLL)은 움직이지 않는다.
 * - 그 밖엔 맨 위로.
 */
export const KEEP_SCROLL = { keepScroll: true }
const WAIT_MS = 5000
const STEP_MS = 50
const MOVES = ['pointerdown', 'wheel', 'keydown']
let turn = 0

export function scrollBehavior(to, from, saved) {
  turn++
  if (saved) return whenTallEnough(saved, turn)
  if (window.history.state?.keepScroll) return false
  return { top: 0, behavior: 'smooth' }
}

/**
 * 새로 고칠 때의 자리를 적는다 — 라우터는 화면이 숨을 때만 적어, 보이는 화면을 새로 고치면 지난번 자리가 남아 있었다.
 * 기록 칸이 보고 있는 화면의 것일 때만이다. 새 버전이 준비된 채 뒤로 가면 그 화면에서 새로 읽는데(appUpdate), 그때 기록 칸은 이미 앞 화면 것이다.
 */
export function rememberScrollOnLeave(router) {
  const save = () => {
    const { history, scrollX, scrollY } = window
    if (!history.state || (router && history.state.current !== router.currentRoute.value.fullPath)) return
    history.replaceState({ ...history.state, scroll: { left: scrollX, top: scrollY } }, '')
  }
  window.addEventListener('beforeunload', save)
  window.addEventListener('pagehide', save)   // iOS 는 beforeunload 를 부르지 않는다
}

function whenTallEnough(position, mine) {
  return new Promise((resolve) => {
    const started = Date.now()
    let reached = 0
    let timer = null
    const finish = (value) => {
      clearTimeout(timer)
      MOVES.forEach(e => window.removeEventListener(e, stop, true))
      resolve(value)
    }
    const stop = () => finish(false)
    const check = () => {
      if (mine !== turn) return stop()
      const room = document.documentElement.scrollHeight - window.innerHeight
      if (room >= position.top) return finish(position)
      if (room > reached) window.scrollTo(position.left, reached = room)
      if (Date.now() - started >= WAIT_MS) return stop()   // 펼쳤던 줄이 접혀 전보다 짧다 — 갈 수 있는 데까지는 이미 와 있다
      timer = setTimeout(check, STEP_MS)
    }
    MOVES.forEach(e => window.addEventListener(e, stop, true))
    check()
  })
}
