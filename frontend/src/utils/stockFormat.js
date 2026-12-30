
/**
 * 20일선 위치 라벨 — **3분기다**(위 / 아래 / 판정 불가).
 *
 * 2026-08-27 표시층 감사 C-2·C-3: 삼항 `isAboveMa20 ? '위' : '아래'` 로 쓰면
 * null(미산출 — 20봉 미만·캐시 미스)이 **false 분기로 떨어져 "20일선 아래"라는
 * 약세 신호로 뒤집힌다.** 결측은 '없음'이지 '아래'가 아니다(§4c).
 *
 * 같은 값을 `QuickSummaryBar` 는 이미 `-` 로 그린다. 두 화면이 어긋나면
 * 사용자가 어느 쪽을 믿어야 할지 알 수 없으므로 이 함수로 통일한다.
 *
 * @param {boolean|null|undefined} isAbove 백엔드 technicalAnalysis.isAboveMa20
 * @param {boolean} withIcon ✅/❌ 아이콘을 붙일지(스크리너 화면 규약)
 */
export function ma20PositionLabel(isAbove, withIcon = false) {
  if (isAbove === true) return withIcon ? '✅ 20일선 위' : '20일선 위'
  if (isAbove === false) return withIcon ? '❌ 20일선 아래' : '20일선 아래'
  return '판정 불가'   // null/undefined — 미산출을 방향성 있는 신호로 바꾸지 않는다
}

/**
 * 순매수 표시 — 결측은 **방향이 없다**(2026-08-27 표시층 감사 A-3~A-6).
 *
 * 기존 패턴 `v >= 0 ? 'positive' : 'negative'` + `v?.toFixed(0) || 0` 은
 * `undefined >= 0` 이 **false** 라 결측을 '순매도 색'으로 칠하고, `|| 0` 이 "0억"을 만들어
 * **"외국인 순매도 0억"이라는 틀린 방향의 사실**을 그렸다.
 *
 * 실측 0(그날 데이터가 있고 순매수가 정확히 0)은 '+0억'으로 그대로 나간다 — 구분되는 상태다.
 */
export function netBuyClass(v) {
  return v == null ? '' : (v >= 0 ? 'positive' : 'negative')
}

export function netBuyText(v) {
  if (v == null) return '-'
  const rounded = Number(v).toFixed(0)
  // 반올림해 0 이면 부호를 붙이지 않는다 — '-0억'·'+0억'은 방향이 있는 것처럼 읽힌다(2026-11-11, 한일화학 프로그램 '-0억')
  if (Number(rounded) === 0) return '0억'
  return (v >= 0 ? '+' : '') + rounded + '억'
}

/**
 * 표 칸용 순매수(억원) — 단위는 표 머리에 한 번만 적는다(2026-12-28). 큰 값은 소수를 버리고, 1억이 안 되면 둘째 자리까지.
 * 모르면 '-', 실제 0 은 '0'(부호 없음).
 */
export function eokCell(v) {
  const num = Number(v)
  if (v == null || Number.isNaN(num)) return '-'
  const digits = Math.abs(num) >= 100 ? 0 : Math.abs(num) >= 1 ? 1 : 2
  const text = Math.abs(num).toLocaleString('ko-KR', { minimumFractionDigits: digits, maximumFractionDigits: digits })
  if (Number(text.replace(/,/g, '')) === 0) return '0'
  return (num > 0 ? '+' : '-') + text
}

/** KRX 호가 단위(2023-01-25~) — 계산으로 나온 가격(매물대 가운데 값 등)을 실제로 있는 가격으로 맞출 때 쓴다. */
export function tickSize(price) {
  const p = Number(price)
  if (p < 2000) return 1
  if (p < 5000) return 5
  if (p < 20000) return 10
  if (p < 50000) return 50
  if (p < 200000) return 100
  return p < 500000 ? 500 : 1000
}

/** 호가 단위로 맞춘 가격 — '7,570'. 숫자가 아니면 '-'. */
export function priceAtTick(price) {
  const p = Number(price)
  if (price == null || price === '' || !Number.isFinite(p)) return '-'
  const t = tickSize(p)
  return (Math.round(p / t) * t).toLocaleString('ko-KR')
}

/**
 * 지표 기준 종가 라벨 — 'MM/DD 종가'(2026-10-07). 종목 진단의 RSI·20일선은 마감이 확정된 봉까지로 계산하므로(장중엔 직전 거래일)
 * 같은 화면의 차트 해설(오늘 시세 기준)과 값이 다를 수 있다 — 그 기준을 칸에 적는다. 모르면 ''(줄을 숨긴다).
 * @param {string|null|undefined} basisDate 백엔드 technicalAnalysis.basisDate('YYYY-MM-DD')
 * @param {boolean|null|undefined} closeFinal false 면 아직 저녁 값이다 — 'MM/DD 저녁 시세'(2026-12-30)
 */
export function closeBasisLabel(basisDate, closeFinal) {
  if (typeof basisDate !== 'string' || !/^\d{4}-\d{2}-\d{2}/.test(basisDate)) return ''
  return `${basisDate.slice(5, 7)}/${basisDate.slice(8, 10)} ${closeFinal === false ? '저녁 시세' : '종가'}`
}

/**
 * 위 라벨의 설명(툴팁) — 기준일이 오늘이면 그 종가에 오늘 움직임이 이미 들어 있다(2026-10-07). 마감이 확정된 봉만 저장하므로
 * 오늘 날짜 봉은 장 마감 뒤에 받은 확정 종가다. 예전엔 늘 '오늘 움직임은 들어 있지 않습니다'라 해 저녁에 틀린 말이 됐다.
 * @param {string|null|undefined} basisDate 'YYYY-MM-DD'
 * @param {string} todayIso 오늘(KST) 'YYYY-MM-DD'
 */
export function closeBasisTitle(basisDate, todayIso, closeFinal) {
  const label = closeBasisLabel(basisDate, closeFinal)
  if (!label) return null
  if (basisDate.slice(0, 10) === todayIso) {
    return `${label} 기준 — 오늘 ${closeFinal === false ? '움직임' : '장 마감 종가'}까지 들어 있습니다(차트 해설은 실시간 시세 기준)`
  }
  return `${label} 기준 — 오늘 움직임은 들어 있지 않습니다(차트 해설은 오늘 시세 기준)`
}

/** 오늘 날짜(KST) 'YYYY-MM-DD' — 기기 시간대와 무관하게. */
export function todayKstIso(now = new Date()) {
  return now.toLocaleDateString('sv-SE', { timeZone: 'Asia/Seoul' })
}

/** 경고 꼬리표인가 — 서버가 '⚠' 로 시작하는 이름을 붙인다(⚠리스크공시·⚠RSI78과열 등). */
export function isWarnTag(tag) {
  return typeof tag === 'string' && tag.startsWith('⚠')
}

/**
 * 종목 카드 꼬리표 — 경고(⚠)는 앞에 놓고 하나도 자르지 않는다. 나머지로 max 개까지 채운다(2026-12-24).
 *
 * 재현: 💎저평가 카드는 앞의 네 개만 그렸는데 만점 종목은 꼬리표가 이미 넷이라, 맨 뒤에 붙는 '⚠리스크공시'가 늘 잘렸다.
 * '오늘' 카드도 셋까지만 그려 과열 경고가 셋이면 위험 공시가 밀려났다.
 */
export function cardTags(tags, max) {
  const all = (tags || []).filter(t => typeof t === 'string' && t)
  const warn = all.filter(isWarnTag)
  const rest = all.filter(t => !isWarnTag(t))
  return [...warn, ...rest.slice(0, Math.max(0, max - warn.length))]
}
