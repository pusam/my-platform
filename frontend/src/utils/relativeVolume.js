/**
 * 거래량 배수 — 가장 새 봉의 거래량 ÷ 그 앞 20봉의 평균(2026-12-28).
 *
 * 같은 화면의 차트가 받은 KRX 일봉끼리 견준다. 예전 값은 분자가 KRX+NXT 통합, 분모가 KRX 라 평소와 똑같은 날도 보통 1.2배,
 * 많게는 2.65배로 보였다(142종목). 표시 전용 — 점수·봇에 쓰지 않는다.
 */
const WINDOW = 20
const MIN_BARS = 10

const isoDate = (d) => (/^\d{8}$/.test(d) ? `${d.slice(0, 4)}-${d.slice(4, 6)}-${d.slice(6, 8)}` : String(d).slice(0, 10))

/**
 * @param {Array<{date: string, volume: number}>|null|undefined} volumes 최신이 앞(백엔드 ChartData 순서)
 * @returns {{ratio: number, date: string}|null} 거래가 없던 날(정지)은 평균에서 빼고, 남은 날이 10일이 안 되면 모른다
 */
export function relativeVolume(volumes) {
  const [newest, ...rest] = volumes ?? []
  if (!newest?.date || !(newest.volume > 0)) return null
  const past = rest.slice(0, WINDOW).map(v => v.volume).filter(v => v > 0)
  if (past.length < MIN_BARS) return null
  return { ratio: newest.volume / (past.reduce((a, b) => a + b, 0) / past.length), date: isoDate(newest.date) }
}

/**
 * 화면 문구 — 오늘 봉은 아직 하루치가 아닐 수 있으니 '오늘 지금까지', 지난 봉은 그 날짜.
 * @param {{ratio: number, date: string}|null|undefined} rel
 * @param {string} todayIso 오늘(KST) 'YYYY-MM-DD'
 * @returns {{when: string, times: string}|null}
 */
export function relativeVolumeLabel(rel, todayIso) {
  if (!rel) return null
  const times = rel.ratio < 0.1 ? '0.1배 미만' : rel.ratio < 10 ? `${rel.ratio.toFixed(1)}배` : `${Math.round(rel.ratio)}배`
  return { when: rel.date === todayIso ? '오늘 지금까지' : `${rel.date.slice(5, 7)}/${rel.date.slice(8, 10)}`, times }
}
