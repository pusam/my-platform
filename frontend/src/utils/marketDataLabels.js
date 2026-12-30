/**
 * 화면 점검(2026-10-02)에서 나온 "값은 맞는데 이름표가 틀린" 표시들을 한곳에서 — 전부 순수 함수.
 *
 * 공통 원칙: 날짜·시점은 브라우저 시계가 아니라 **데이터가 가진 날짜**로 말한다. 저장된 과거 가격을 "현재가"라고
 * 부르면 실시간 시세 화면(오늘 탭·종목 상세)과 값이 갈려 보인다(CLAUDE.md §1 시세 단일 경로가 막으려던 불일치).
 */

/** 'YYYY-MM-DD' → 'MM.DD'. 못 읽으면 null. */
export function toMonthDay(iso) {
  if (typeof iso !== 'string' || !/^\d{4}-\d{2}-\d{2}/.test(iso)) return null
  return `${iso.slice(5, 7)}.${iso.slice(8, 10)}`
}

/**
 * 투자자 순매수 순위의 정체(2026-11-04) — KIS 매매종목가집계는 확정치가 아니라 증권사 직원이 장중에 입력한 잠정 집계다(공식 샘플 주석).
 * 15:50 에 받아도 14:30 입력값이다. 10/28~11/3 600행을 네이버 확정치와 대조하면 부호 일치 91%, 크기 ±50% 안 33%,
 * 순위 1위도 뒤집혔다(10/30 외국인 순매수 1위 삼성전자 +1,210억 vs 확정 −2,366억).
 */
export const SUPPLY_TALLY_BASIS = '가집계(14:30 기준)'
export const SUPPLY_TALLY_NOTE = '증권사 직원이 장중에 입력한 잠정 집계입니다(외국인 09:30·11:20·13:20·14:30, 기관 10:00·11:20·13:20·14:30). 장 마감 확정치와 다르고, 드물게 방향도 다릅니다.'

/**
 * 장 마감 뒤에는 종목별 확정치로 순위를 다시 만든다(2026-11-05, 서버 InvestorFinalDataService · data_basis=FINAL). 그 재구성이
 * 실패한 날의 행은 가집계 그대로라 이름표는 데이터의 기준을 따른다 — 시각으로 짐작하지 않는다.
 */
export const SUPPLY_FINAL_BASIS = '장 마감 확정치'
export const SUPPLY_FINAL_NOTE = '장 마감 뒤 종목별 확정치로 다시 만든 순위입니다. 추천 후보와 최근 순위에 든 종목 안에서 매겼습니다 — 시장 전체 순위가 아닐 수 있습니다.'

const isFinalRow = (r) => !!r && r.dataBasis === 'FINAL'

/** 가장 최근 거래일의 행이 전부 확정치인가 — 행이 없으면 false. */
function latestRowsAreFinal(rows) {
  const dated = (rows || []).filter((r) => r && typeof r.tradeDate === 'string' && r.tradeDate.length >= 10)
  if (dated.length === 0) return false
  const latest = dated.map((r) => r.tradeDate).sort().pop()
  return dated.filter((r) => r.tradeDate === latest).every(isFinalRow)
}

/**
 * 매매 동향(투자자별 순매수 상위) 머리말 — 데이터의 거래일로.
 *
 * 서버는 그날 마지막 입력이 끝난 뒤(15:50)의 값만 저장한다(InvestorDailyConfirmation). 예전 화면은 브라우저 시계로
 * "오늘 HH:mm (잠정)"을 붙여, 장중엔 어제 값이 오늘 잠정치처럼 보였고 16:00~16:29 엔 아무 표시도 맞지 않았다.
 *
 * @param {Object<string, Array<{tradeDate?: string, dataBasis?: string}>>} tradesByInvestor 응답 data(투자자 유형 → 행 목록)
 * @returns {{ text: string, status: 'status-final' | 'status-tally' | 'status-unknown' }}
 */
export function tradeDataLabel(tradesByInvestor) {
  const dates = Object.values(tradesByInvestor || {})
    .flat()
    .map((r) => r && r.tradeDate)
    .filter((d) => typeof d === 'string' && d.length >= 10)
    .sort()
  if (dates.length === 0) return { text: '-', status: 'status-unknown' }
  const latest = toMonthDay(dates[dates.length - 1])
  if (latestRowsAreFinal(Object.values(tradesByInvestor).flat())) {
    return { text: `${latest} ${SUPPLY_FINAL_BASIS}`, status: 'status-final' }
  }
  return { text: `${latest} ${SUPPLY_TALLY_BASIS}`, status: 'status-tally' }
}

const numOrNull = (v) => (v === null || v === undefined || v === '' || !Number.isFinite(Number(v)) ? null : Number(v))

/**
 * 원자재 카드 한 칸 — 응답 모양 차이를 흡수한다.
 *
 * - 유가(/oil/price): { success, data: { pricePerBarrel, changeRate } } — 예전 화면은 없는 `price` 를 읽어 "$-"였다.
 * 값이 없으면 null(칸을 만들지 않는다). 등락률이 없으면 0 이 아니라 null.
 *
 * @param {object} body axios response.data
 * @param {'OIL'} kind
 */
export function commodityFromResponse(body, kind) {
  if (!body || body.success === false) return null
  const d = body.data && typeof body.data === 'object' ? body.data : body
  const changeRate = numOrNull(d.changeRate)
  if (kind === 'OIL') {
    const price = numOrNull(d.pricePerBarrel ?? d.price)
    return price == null ? null : { symbol: 'OIL', name: 'WTI 원유', currentPrice: price, changeRate, unit: '$' }
  }
  return null
}

/**
 * USD/KRW 칸 — 글로벌 시세 한 건(GlobalFuturesService 의 KRW, Yahoo KRW=X)에서 읽는다(2026-10-02).
 *
 * 예전 출처 /exchange-rate(수출입은행)는 키가 설정된 적이 없고 네이버 폴백도 죽어 늘 비어 있었다(시장 타이밍 카드에서
 * 항목이 빠지고 홈 위젯은 '데이터 지연'). 같은 화면의 "원/달러 1357원" 요약 문장은 이미 이 시세를 쓴다 — 출처가 둘이면
 * 한 화면에 서로 다른 환율이 뜬다(수출입은행 매매기준율은 하루 한 번 고시, 이쪽은 실시간).
 *
 * @param {object} quote 시세 한 건({ currentPrice, changeRate, success })
 */
export function krwFromFuturesQuote(quote) {
  if (!quote || quote.success === false) return null
  const price = numOrNull(quote.currentPrice)
  return price == null ? null : { symbol: 'KRW', name: 'USD/KRW', currentPrice: price, changeRate: numOrNull(quote.changeRate), unit: '원' }
}

/**
 * 저장된 가격(수급 기록 등)의 이름표 — "현재가"가 아니라 그날 종가다.
 *
 * @param {string} isoDate 그 가격의 거래일(YYYY-MM-DD)
 */
export function storedPriceLabel(isoDate) {
  const md = toMonthDay(isoDate)
  return md ? `종가(${md})` : '종가'
}

/**
 * 등락률 칸 — 값이 없으면 '-'(단위 없이). 금·은 시세는 출처가 등락률을 주지 않아 예전엔 0 으로 채워 늘 "0.00%"(보합)였고,
 * null 을 그대로 그리면 "%"만 남는다(2026-10-02).
 */
export function signedPercentOrDash(v) {
  if (v === null || v === undefined || v === '' || !Number.isFinite(Number(v))) return '-'
  const n = Number(v)
  return `${n > 0 ? '+' : ''}${n.toFixed(2)}%`
}

/**
 * 섹터 거래대금 '총 거래대금' — 백엔드가 종목 단위로 한 번만 센 marketTotalTradingValue 를 쓴다(2026-10-02).
 * 섹터 합계를 더하면 여러 섹터에 속한 종목이 섹터 수만큼 더해진다(통신에 들어 있던 삼성전자·SK하이닉스 → 23.58조).
 * 그 필드가 없는 옛 응답만 합산으로 폴백한다.
 */
export function marketTotalOf(sectors) {
  const list = Array.isArray(sectors) ? sectors : []
  const withTotal = list.find((s) => s && s.marketTotalTradingValue != null && Number.isFinite(Number(s.marketTotalTradingValue)))
  if (withTotal) return Number(withTotal.marketTotalTradingValue)
  return list.reduce((sum, s) => sum + (parseFloat(s && s.totalTradingValue) || 0), 0)
}

/** 종목 이름 칸 — 이름이 비었거나 코드와 같으면 한 번만(예전엔 "003490003490"). */
export function stockNameOnce(name, code) {
  const n = typeof name === 'string' ? name.trim() : ''
  if (!n || n === code) return code || '-'
  return n
}

/**
 * '종합 시장 방향성' 등급 → 화면 문구. 백엔드 alertLevel 단일 출처 — 화면이 점수로 다시 나누지 않는다(2026-10-03).
 * 예전엔 시장 타이밍 미니 배너가 점수 60/40 으로 따로 나눠 같은 58점이 글로벌 화면에선 '소폭 강세', 여기선 '중립'이었다.
 * UNKNOWN(해외 시세를 못 받음)은 '판단 보류' — 50점·'보합 예상'으로 보이지 않게.
 */
export function impactLabel(alertLevel) {
  switch (alertLevel) {
    case 'CRISIS': return '폭락 경계'
    case 'EXTREME_NEGATIVE': return '극심한 약세'
    case 'NEGATIVE': return '약세 주의'
    case 'WEAK_NEGATIVE': return '소폭 약세'
    case 'NEUTRAL': return '보합 예상'
    case 'WEAK_POSITIVE': return '소폭 강세'
    case 'POSITIVE': return '강세 예상'
    case 'EXTREME_POSITIVE': return '강한 강세'
    default: return '판단 보류'
  }
}

/** 방향성 색 — positive / negative / neutral / unknown. */
export function impactTone(alertLevel) {
  if (alertLevel === 'CRISIS' || alertLevel === 'EXTREME_NEGATIVE' || alertLevel === 'NEGATIVE' || alertLevel === 'WEAK_NEGATIVE') return 'negative'
  if (alertLevel === 'EXTREME_POSITIVE' || alertLevel === 'POSITIVE' || alertLevel === 'WEAK_POSITIVE') return 'positive'
  if (alertLevel === 'NEUTRAL') return 'neutral'
  return 'unknown'
}

/**
 * 시장 상태(ADR 진단) 문구. 백엔드 MarketTimingDto.MarketCondition 은 JSON 에서 이름 문자열('NORMAL')로 온다 —
 * 예전 화면은 `overallCondition.emoji` 를 읽어 늘 undefined 라 '종합 시장 상태'·시장별 상태 칸이 비었다(2026-10-03).
 * 문구는 그 enum 의 emoji 필드와 같다(바꾸면 함께). 급락일(CRASH)도 포함 — 모르는 값은 null.
 */
const MARKET_CONDITION_TEXT = {
  OVERHEATED: '🔥 과열 (현금 확보 필요)',
  NORMAL: '☁️ 보통',
  OVERSOLD: '💧 침체 (저점 매수 기회)',
  EXTREME_FEAR: '🥶 극심한 공포 (적극 매수 검토)',
  CRASH: '🚨 폭락/패닉 (관망 필수)'
}

export function marketConditionText(condition) {
  if (condition == null) return null
  const key = typeof condition === 'string' ? condition : condition.name
  return MARKET_CONDITION_TEXT[key] ?? null
}

/**
 * 순매수 상위 N종목의 합(억원) — 조회 실패·빈 응답·값 없음은 null(2026-10-03). 예전 시장 탭 수급 패널은 0 에서 더해
 * 실패해도 "+0억"(균형처럼)으로 보였다.
 */
export function topNetSum(rows) {
  if (!Array.isArray(rows) || rows.length === 0) return null
  const nums = rows.map((r) => numOrNull(r && r.netBuyAmount)).filter((v) => v !== null)
  if (nums.length === 0) return null
  return nums.reduce((a, b) => a + b, 0)
}

/** 행들의 가장 최근 거래일 'MM.DD' — 없으면 null. 브라우저 시계가 아니라 데이터의 날짜. */
export function latestTradeDay(rows) {
  if (!Array.isArray(rows)) return null
  const dates = rows.map((r) => r && r.tradeDate).filter((d) => typeof d === 'string' && d.length >= 10).sort()
  return dates.length ? toMonthDay(dates[dates.length - 1]) : null
}

/**
 * PER·PBR 같은 배수 표시 — 없거나 0 이하이면 '-'(2026-10-03). 재무 테이블은 파싱 실패를 0 으로 적어 PER·PBR 의 0 은 결측이다
 * (CLAUDE.md §4c). 예전 화면은 값이 없으면 '-배', 0 이면 '0.0배'였다.
 */
export function multipleOrDash(v, digits = 1) {
  if (v === null || v === undefined || v === '') return '-'
  const n = Number(v)
  if (!Number.isFinite(n) || n <= 0) return '-'
  return `${n.toFixed(digits)}배`
}

/**
 * 💎저평가 카드의 'PER 1.3배 · PBR 0.18배'(2026-11-10). 상위 10 이 전부 만점이라 순서는 PER → PBR 로 정해지는데(VALUE_LIST_BASIS)
 * 카드엔 그 값이 없어 왜 1위인지 알 수 없었다. 둘 다 모르면 null — 줄을 만들지 않는다.
 * dividend(선택) = 서버가 아침에 받아 둔 배당수익률 { basisDate, yieldPct }(2026-12-28, 표시 전용). 배당이 없거나 모르는 종목은 말하지 않는다.
 */
export function valueMultiplesLine(rec, dividend) {
  const per = multipleOrDash(rec?.valuePer, 1)
  const pbr = multipleOrDash(rec?.valuePbr, 2)
  // 시가총액(2026-11-19) — 작은 회사인지 큰 회사인지 카드에서 보이게. 모르면 붙이지 않는다.
  const cap = eokLabel(rec?.valueMarketCapEok)
  const yieldPct = Number(dividend?.yieldPct?.[rec?.stockCode])
  const parts = [
    per === '-' && pbr === '-' ? null : `PER ${per} · PBR ${pbr}`,
    yieldPct > 0 ? `배당 ${yieldPct.toFixed(1)}%` : null,
    cap === '-' ? null : `시총 ${cap}`
  ].filter(Boolean)
  return parts.length ? parts.join(' · ') : null
}

/**
 * 다음 현금배당 한 줄(2026-12-29, 표시 전용) — '배당 1주 1,200원 — 2/24까지 산 사람이 받습니다(기준일 2/26)'. 모르면 null.
 * upcoming = 서버가 준 { recordDate, buyBy, cashPerShare }. 금액이 정해졌고 아직 살 수 있는 것만 온다.
 */
export function dividendDeadlineLine(upcoming) {
  const cash = Number(upcoming?.cashPerShare)
  if (!(cash > 0) || typeof upcoming.buyBy !== 'string' || typeof upcoming.recordDate !== 'string') return null
  return `배당 1주 ${cash.toLocaleString('ko-KR')}원 — ${shortDay(upcoming.buyBy)}까지 산 사람이 받습니다(기준일 ${shortDay(upcoming.recordDate)})`
}

/** 배당만 보고 사지 않게 — 받을 수 있는 마지막 날이 지나면 주가가 그만큼 낮게 시작한다. */
export const EX_DIVIDEND_NOTE = '배당을 받는 마지막 날의 다음 거래일엔 주가가 배당만큼 낮게 시작합니다(배당락)'

/** 목록 아래 한 줄 — 배당수익률이 무엇을 무엇으로 나눈 값인지. 보이는 배당이 하나도 없으면 빈 문자열. 배당수익률과 일정은 한쪽만 올 수 있다. */
export function valueDividendNote(dividend) {
  if (!dividend) return ''
  const iso = dividend.basisDate
  return [
    typeof iso === 'string' && Object.keys(dividend.yieldPct || {}).length ? `배당은 최근 1년 배당 ÷ ${shortDay(iso)} 종가(네이버 증권)` : null,
    Object.values(dividend.upcoming || {}).some(dividendDeadlineLine) ? EX_DIVIDEND_NOTE : null
  ].filter(Boolean).join(' · ')
}

/** '2027-01-08' → '1/8'. */
function shortDay(iso) {
  return `${Number(iso.slice(5, 7))}/${Number(iso.slice(8, 10))}`
}

/** 분기 말일 → 그 석 달 '7~9월' — 결산월이 회사마다 달라 '3분기'라 하지 않는다. 못 읽으면 null. */
function quarterMonths(iso) {
  const end = typeof iso === 'string' ? Number(iso.slice(5, 7)) : NaN
  return end >= 1 && end <= 12 ? `${((end + 9) % 12) + 1}~${end}월` : null
}

/**
 * 카드의 최근 분기 이익 — '7~9월 영업이익 1년 전보다 -51%'(2026-12-28). PER 은 지난 네 분기 이익으로 나눈 값이라 방금 적자로 돌아선
 * 회사도 싸 보인다. 사실만 보인다(점수·순서와 무관). 1년 전이 손실이거나 모르면 % 를 만들지 않고 금액으로 말한다.
 * @param quarters 서버 응답의 quarter { byCode } — 금액은 억 원
 * @returns {{ text: string, sign: string }[] | null} 이어 붙일 조각들. 모르면 null(줄을 만들지 않는다)
 */
export function quarterResultParts(stockCode, quarters) {
  const q = quarters?.byCode?.[stockCode]
  const period = quarterMonths(q?.periodEnd)
  if (!period) return null
  // 정기보고서보다 먼저 회사가 발표한 값 — 언제 나온 소식인지 발표일을 같이(2026-12-29)
  const months = q.preliminaryOn ? `${period}(${shortDay(q.preliminaryOn)} 잠정)` : period
  const num = (v) => (v == null || v === '' || !Number.isFinite(Number(v)) ? null : Number(v))
  const operating = num(q.operatingProfitEok)
  const net = num(q.netIncomeEok)
  // 영업이익을 모르면 순이익으로
  const [kind, now, ago] = operating != null
    ? ['영업', operating, num(q.yearAgoOperatingProfitEok)]
    : ['순', net, num(q.yearAgoNetIncomeEok)]
  if (now == null) return null

  const parts = []
  const say = (text, sign = '') => parts.push({ text, sign })
  if (now < 0) {
    say(`${months} `)
    say(`${kind}손실 ${tradedEokText(-now)}`, 'negative')
    if (ago) say(ago > 0 ? ' · 1년 전엔 이익' : ' · 1년 전에도 손실')
  } else if (ago > 0) {
    const pct = Math.round((now / ago - 1) * 100)
    say(`${months} ${kind}이익 1년 전보다 `)
    say(`${pct > 0 ? '+' : ''}${pct.toLocaleString('ko-KR')}%`, signClass(pct))
  } else {
    say(`${months} ${kind}이익 ${now === 0 ? '0원' : tradedEokText(now)}`)
    if (ago < 0) say(' · 1년 전엔 손실')
  }
  // PER 은 순이익으로 나눈 값이라, 영업이익이 나도 순손실이면 그 말이 있어야 한다
  if (operating >= 0 && operating != null && net < 0) {
    say(' · ')
    say(`순손실 ${tradedEokText(-net)}`, 'negative')
  }
  // '결산실적공시예고'를 낸 회사만(2026-12-29) — 폰에서 줄이 바뀌어도 날짜와 말이 갈라지지 않게 붙여 쓴다
  if (q.nextResultOn) say(` · ${`다음 실적 ${shortDay(q.nextResultOn)} 발표 예정`.replaceAll(' ', '\u00a0')}`)
  // 예고를 내지 않는 회사(삼성전자·SK하이닉스·현대차 …)는 1년 전 같은 분기가 나온 날로 어림한다(서버가 요일을 맞춘 52주 뒤) — 근거를 같이 적는다
  else if (q.nextResultAround && q.nextResultYearAgoOn) {
    say(` · 다음\u00a0실적\u00a0${shortDay(q.nextResultAround)}쯤 (1년\u00a0전\u00a0${shortDay(q.nextResultYearAgoOn)})`)
  }
  return parts
}

const PRELIMINARY_NOTE = '잠정은 그 날짜에 회사가 보고서보다 먼저 발표한 값이라 바뀔 수 있습니다'
const NEXT_RESULT_NOTE = '발표 예정일은 회사가 예고한 날짜라 바뀔 수 있습니다'
const YEAR_AGO_RESULT_NOTE = "'쯤'은 1년 전 같은 분기 실적이 나온 날로 어림한 것입니다(같은 요일)"

/**
 * 목록 아래 한 줄 — 분기 이익을 무엇과 견준 값인지. 못 읽었으면 그렇게 말하고, 보이는 값이 없으면 빈 문자열.
 * '1/8 잠정'·'다음 실적 1/22 발표 예정'이 하나라도 보이면 그 뜻도 적는다(2026-12-29).
 */
export function quarterResultNote(quarters) {
  if (!quarters) return ''
  if (quarters.available === false) return '분기 이익은 조회하지 못했습니다'
  const shown = Object.values(quarters.byCode || {})
  if (!shown.length) return ''
  return '분기 이익은 최근 분기를 1년 전 같은 분기와 견준 값(공시)'
    + (shown.some((q) => q?.preliminaryOn) ? ` · ${PRELIMINARY_NOTE}` : '')
    + (shown.some((q) => q?.nextResultOn) ? ` · ${NEXT_RESULT_NOTE}` : '')
    + (shown.some((q) => q?.nextResultAround) ? ` · ${YEAR_AGO_RESULT_NOTE}` : '')
}

/** 표 안의 억 원 숫자 — 단위를 섞지 않는다(위아래로 견주는 표). 10 미만은 소수로, 모르면 '-'. */
function eokCell(v) {
  const n = v == null || v === '' ? NaN : Number(v)
  if (!Number.isFinite(n)) return { text: '-', sign: '' }
  const size = Math.abs(n)
  const text = n.toLocaleString('ko-KR', { maximumFractionDigits: size >= 10 ? 0 : size >= 1 ? 1 : 2 })
  return { text: text === '-0' ? '0' : text, sign: n < 0 ? 'negative' : '' }
}

/**
 * 종목 상세 분기 실적 표의 줄(2026-12-29) — 기간은 '26년 7~9월'(결산월이 회사마다 달라 '3분기'라 하지 않는다. 해를 넘는 석 달은 시작한
 * 해로). 회사가 보고서보다 먼저 낸 값이면 early '1/8 잠정'.
 * @param history 서버 응답 { rows: [{ periodEnd, revenueEok, operatingProfitEok, netIncomeEok, preliminaryOn }] } — 억 원, 새 분기부터
 */
export function quarterHistoryRows(history) {
  return (history?.rows || []).filter((r) => quarterMonths(r?.periodEnd)).map((r) => {
    const month = Number(r.periodEnd.slice(5, 7))
    const year = Number(r.periodEnd.slice(0, 4)) - (month < 3 ? 1 : 0)
    return {
      key: r.periodEnd,
      period: `${String(year).slice(2)}년 ${quarterMonths(r.periodEnd)}`,
      early: r.preliminaryOn ? `${shortDay(r.preliminaryOn)} 잠정` : '',
      cells: [eokCell(r.revenueEok), eokCell(r.operatingProfitEok), eokCell(r.netIncomeEok)]
    }
  })
}

/** 표 아래 한 줄 — 어디서 온 값이고 무엇과 견주면 되는지. 줄이 없으면 빈 문자열. */
export function quarterHistoryNote(history) {
  const rows = quarterHistoryRows(history)
  if (!rows.length) return ''
  return ['DART 공시',
    rows.length === 5 && '맨 위와 맨 아래가 같은 석 달(1년 차이)',
    rows.some((r) => r.early) && PRELIMINARY_NOTE,
    history.latest?.nextResultOn && NEXT_RESULT_NOTE,
    history.latest?.nextResultAround && YEAR_AGO_RESULT_NOTE,
    rows.some((r) => r.cells.some((c) => c.text === '-')) && "'-'는 모르는 값"].filter(Boolean).join(' · ')
}

/** 하루 평균 거래대금(억 원) → '3,300만원'·'4.96억'·'12.3억'·'909억'(2026-12-28). 작은 값이 '0억'으로 뭉개지지 않게 — 모르면 '-'. */
export function tradedEokText(eok) {
  if (eok == null || eok === '') return '-'
  const n = Number(eok)
  if (!Number.isFinite(n) || n < 0) return '-'
  if (n < 1) return Math.round(n * 10000).toLocaleString('ko-KR') + '만원'
  if (n >= 100) return eokLabel(n)
  return n.toLocaleString('ko-KR', { maximumFractionDigits: n >= 10 ? 1 : 2 }) + '억'
}

/**
 * 💎저평가 카드의 '하루 거래 3,300만원 · 거래 적음'(2026-12-28). 전체 목록 상위 10 이 전부 하루 5억 원도 거래되지 않는데(12/24) 카드엔 그 말이
 * 없었다. traded = 서버가 말한 하한·기준일. 아직 재지 않았으면 null(줄을 만들지 않는다), 쟀는데 이 종목만 모르면 '확인 불가'.
 */
export function valueTradedLine(rec, traded) {
  if (!traded?.basisDate) return null
  const v = rec?.avgTradedValueEok
  const text = tradedEokText(v)
  if (text === '-') return { text: '하루 거래 확인 불가', thin: false }
  const thin = isThinTraded(rec, traded)
  return { text: `하루 거래 ${text}` + (thin ? ' · 거래 적음' : ''), thin }
}

/** 부호 있는 금액(억 원) → '+3,300만원'·'-1.25억'·'+909억'·'0원'(2026-12-28). 작은 회사의 순매수가 '0억'으로 뭉개지지 않게 — 모르면 '-'. */
export function signedTradedText(eok) {
  if (eok == null || eok === '') return '-'
  const n = Number(eok)
  if (!Number.isFinite(n)) return '-'
  return n === 0 ? '0원' : (n > 0 ? '+' : '-') + tradedEokText(Math.abs(n))
}

/**
 * 💎저평가·'오늘' 후보 카드의 '외국인+기관 20일 +3,300만원'(2026-12-28). netBuy = 서버가 확정치 표에서 더한 값(표시 전용 — 점수·순서와 무관).
 * 표에 없는 종목·조회 실패는 null(줄을 만들지 않는다), 스무 날을 다 채우지 못했으면 며칠치인지 적는다.
 */
export function valueNetLine(rec, netBuy) {
  const own = netBuy?.byCode?.[rec?.stockCode]
  if (own?.sumEok == null) return null
  const window = Number(netBuy.windowDays) || 20
  const days = Number(own.days)
  const partial = Number.isFinite(days) && days > 0 && days < window ? ` (${days}일치)` : ''
  return { label: `외국인+기관 ${window}일`, amount: signedTradedText(own.sumEok) + partial, sign: signClass(own.sumEok) }
}

/** 목록 아래 한 줄 — 그 순매수를 언제까지 더했는지. 못 읽었으면 그렇게 말하고, 표에 아무 종목도 없으면 빈 문자열. */
export function valueNetNote(netBuy) {
  if (!netBuy) return ''
  if (netBuy.available === false) return '외국인+기관 순매수는 조회하지 못했습니다'
  const iso = netBuy.through
  if (typeof iso !== 'string' || !/^\d{4}-\d{2}-\d{2}/.test(iso)) return ''
  const day = `${Number(iso.slice(5, 7))}/${Number(iso.slice(8, 10))}`
  return `외국인+기관은 ${Number(netBuy.windowDays) || 20}거래일 순매수 합(장 마감 확정치, ${day}까지)`
}

/** 하루 평균 거래대금이 하한보다 적은 것이 확인됐는가 — 모르면 false(모르는 것을 '적다'고 하지 않는다). */
export function isThinTraded(rec, traded) {
  const v = rec?.avgTradedValueEok
  return traded?.floor != null && v != null && v !== '' && Number(v) < Number(traded.floor)
}

/**
 * 억 원 → '1.2조'·'5,240억'(2026-11-19). 1조 이상은 조 단위(100조 미만은 소수 한 자리). 모르면(null·0·음수·숫자 아님) '-' —
 * 시가총액·거래대금처럼 0 이 값일 수 없는 칸에 쓴다(부호가 있는 값은 {@link signedEokLabel}).
 */
export function eokLabel(eok) {
  if (eok == null || eok === '') return '-'
  const n = Number(eok)
  if (!Number.isFinite(n) || n <= 0) return '-'
  if (n >= 10000) {
    const jo = n / 10000
    return (jo >= 100 ? Math.round(jo).toLocaleString('ko-KR') : jo.toFixed(1)) + '조'
  }
  return Math.round(n).toLocaleString('ko-KR') + '억'
}

/**
 * 부호 있는 억 원(순매수) → '+1,234억'·'-6.4조'·'0억'(2026-11-19). 모르면(null·숫자 아님) '-' — 0 은 실재 값이라 '0억'.
 * 반올림해 0 이면 부호를 붙이지 않는다(방향이 있는 것처럼 읽히지 않게 — stockFormat.netBuyText 와 같은 규칙).
 */
export function signedEokLabel(eok) {
  if (eok == null || eok === '') return '-'
  const n = Number(eok)
  if (!Number.isFinite(n)) return '-'
  const abs = Math.abs(n)
  if (Math.round(abs) === 0) return '0억'
  return (n > 0 ? '+' : '-') + eokLabel(abs)
}

/** 등락률 → '+12.3%'·'-8.0%'·'0.0%'(소수 한 자리). 모르면 '-'(0 으로 채우지 않는다). */
export function signedPctLabel(pct) {
  if (pct == null || pct === '') return '-'
  const n = Number(pct)
  if (!Number.isFinite(n)) return '-'
  const fixed = n.toFixed(1)
  if (Number(fixed) === 0) return '0.0%'
  return (n > 0 ? '+' : '') + fixed + '%'
}

/** 저평가 카드의 20·60거래일 등락(2026-12-30) — 아는 것만. 주도주 목록과 같은 이름·같은 자릿수. */
export function valueMoves(item) {
  return [['20거래일', item?.return20d], ['60거래일', item?.return60d]]
    .filter(([, v]) => v != null && v !== '' && Number.isFinite(Number(v)))
    .map(([label, v]) => ({ label, text: signedPctLabel(v), sign: signClass(v) }))
}

/** 오른 값·내린 값의 색 클래스 — 모르거나 0 이면 ''(색을 입히지 않는다). */
export function signClass(v) {
  if (v == null || v === '') return ''
  const n = Number(v)
  if (!Number.isFinite(n) || n === 0) return ''
  return n > 0 ? 'positive' : 'negative'
}

/**
 * 💎저평가 목록의 시가총액 하한 선택지(억 원, 2026-11-19) — 백엔드 RecommendationService.VALUE_MIN_CAP_CHOICES_EOK 와 같다.
 * 전체 목록은 만점 동점이 160여 종목이고 그 90% 가 시가총액 3천억 원 미만이라 상위 10 이 거의 작은 회사다 — 큰 회사만 따로 본다.
 * 점수·순서 규칙은 같고 대상만 줄인다.
 */
export const VALUE_SIZE_CHOICES = [
  { minCapEok: 0, label: '전체' },
  { minCapEok: 3000, label: '시총 3천억 이상' },
  { minCapEok: 10000, label: '시총 1조 이상' }
]

/** 저장된 하한이 선택지에 있으면 그 값, 아니면 0(전체). */
export function normalizeValueSize(raw) {
  const n = Number(raw)
  return VALUE_SIZE_CHOICES.some(c => c.minCapEok === n) ? n : 0
}

/**
 * 👑주도주 목록 머리말(2026-11-19) — 무엇으로 세웠는지·무엇이 아닌지. 거래가 많이 몰리는 큰 회사를 보여 줄 뿐 '사라'는 신호가 아니고,
 * 이 목록대로 샀을 때의 성과는 재 본 적이 없다.
 */
export const LEADERS_LIST_BASIS = '시가총액 1조 원 이상을 20거래일 평균 거래대금이 큰 순서로 · 사라는 신호가 아니며 실제 성과는 아직 검증 전입니다'

/**
 * 주도주 목록의 기준 — '11.18 종가 기준'. 갱신이 이틀 넘게 밀리면 '· 갱신 지연'. 기준일을 모르면 ''.
 * 주말·휴장일에 보는 직전 거래일 값은 아직 저녁 시세(대체거래소 포함)라 '종가'라 하지 않는다(서버 closeFinal=false).
 * @param {string|null|undefined} basisDate 'YYYY-MM-DD'
 */
export function leadersBasisLabel(basisDate, stale = false, closeFinal = true) {
  const md = toMonthDay(basisDate)
  if (!md) return ''
  return `${md} ${closeFinal === false ? '저녁 시세' : '종가'} 기준` + (stale ? ' · 갱신 지연' : '')
}

/**
 * 주도주 목록 수급 칸의 머리말 — '외국인+기관 20거래일'. 수급 표가 기준일보다 앞에서 끝나면 '(MM.DD까지)'를 붙인다.
 * 표를 못 읽었으면 '외국인+기관(조회 실패)'.
 */
export function leadersNetHeader(list) {
  if (!list || list.netAvailable === false) return '외국인+기관(조회 실패)'
  const days = Number(list.windowDays) || 20
  const base = `외국인+기관 ${days}거래일`
  const through = toMonthDay(list.netThrough)
  return through && list.netThrough !== list.basisDate ? `${base}(${through}까지)` : base
}

/**
 * 주도주 목록의 'PER · PBR' 칸 — '4.4배 · 2.70배'(2026-12-28). 거래가 몰리는 큰 회사가 싼지 비싼지 목록에서 바로 보이게.
 * PER 이 음수면 최근 4분기 적자라 배수가 뜻이 없다 — '적자'. 모르면 '-'. 💎저평가 카드와 같은 재무 행·같은 자릿수다.
 */
export function leadersMultiplesCell(item) {
  const raw = item?.per
  const per = raw != null && raw !== '' && Number(raw) < 0 ? '적자' : multipleOrDash(raw, 1)
  return `${per} · ${multipleOrDash(item?.pbr, 2)}`
}

/** 순매수 칸 — '+1,234억', 창(20거래일)보다 적은 날만 있으면 '+1,234억 (12일치)', 모르면 '-'. */
export function leadersNetCell(item, windowDays = 20) {
  if (!item || item.netBuyEok == null) return '-'
  const text = signedEokLabel(item.netBuyEok)
  const days = Number(item.netBuyDays)
  return Number.isFinite(days) && days > 0 && days < windowDays ? `${text} (${days}일치)` : text
}


/**
 * 종목 상세 PER·PBR 아래 '최근 실적 기준' 줄(2026-10-07). 큰 숫자는 KIS 최근 결산(연간) EPS·BPS 기준이고, 이 줄은 점수·목록
 * (저평가·AI 스윙·마법의 공식)이 쓰는 재무 행 — 최근 4분기 이익·최근 분기 자본 — 을 지금 주가로 다시 나눈 값이다(백엔드 단일
 * 출처 StockDetailService.recentMultiples). 이익이 크게 변한 해엔 몇 배씩 다르다(삼성전자 10/7: 결산 41.4 · 최근 4분기 10.6).
 * 모르면 null(줄을 숨긴다). 비지배 포함 연결(CONSOL)이면 그렇게 적는다.
 */
export function recentMultipleLine(financial, kind) {
  if (!financial) return null
  const isPbr = kind === 'pbr'
  const v = isPbr ? financial.pbrRecent : financial.perRecent
  if (v === null || v === undefined || v === '') return null
  const n = Number(v)
  if (!Number.isFinite(n) || n <= 0) return null
  const main = Number(isPbr ? financial.pbr : financial.per)
  const prefix = Number.isFinite(main) && main > 0 ? '결산 기준 · ' : ''
  // recentBasis 는 PER(순이익) 정의다 — PBR 줄엔 붙이지 않는다(BPS 기준은 따로 정해진다, 2026-10-19)
  const consol = !isPbr && financial.recentBasis === 'CONSOL' ? ' · 연결' : ''
  return `${prefix}${isPbr ? '최근 분기' : '최근 4분기'} ${n.toFixed(isPbr ? 2 : 1)}배${consol}`
}

/**
 * 위 줄의 설명(툴팁) — 어떤 정의·언제 수집한 재무인지. 줄이 없으면 null. PER 은 순이익 기준(recentBasis)을 말하고, PBR 은
 * 자본 규칙을 그대로 말한다 — 그 종목의 자본이 지배지분이었는지 연결이었는지는 행에 남지 않는다(2026-10-19).
 */
export function recentMultipleTitle(financial, kind = 'per') {
  if (!financial || recentMultipleLine(financial, kind) === null) return null
  const asOf = financial.recentAsOf ? ` · ${financial.recentAsOf} 수집 재무` : ''
  if (kind === 'pbr') {
    return `점수·목록이 쓰는 값: 최근 분기 자본을 지금 주가로 나눴습니다 — 지배지분 자본(DART)이 있으면 그것, 없으면 연결 자본총계(비지배지분 포함)${asOf}`
  }
  const basis = financial.recentBasis === 'CONSOL' ? 'KIS 연결 — 비지배지분 포함' : 'DART 지배주주'
  return `점수·목록이 쓰는 값: 최근 4분기 이익(${basis})을 지금 주가로 나눴습니다${asOf}`
}

/**
 * 종목 상세 EPS·BPS 칸(2026-11-11). 결산(KIS 현재가 API) EPS·BPS 가 있으면 그 값, 0·없음(별도재무제표 회사 — 파세코·디씨엠)이면
 * 같은 재무 행의 EPS·BPS(백엔드 epsRecent·bpsRecent — 최근 4분기 이익·최근 분기 자본, recentMultiples 와 같은 조건)를 보인다.
 * 둘 다 없으면 '-'(예전 '-원'). 0 은 결측이다(KIS 가 모를 때 0 을 준다). 적자 EPS 는 음수 그대로.
 */
const perShareNumber = (v) => {
  if (v === null || v === undefined || v === '') return null
  const n = Number(v)
  return Number.isFinite(n) && n !== 0 ? n : null
}
const perShareSource = (financial, kind) => {
  if (!financial) return null
  const isBps = kind === 'bps'
  const annual = perShareNumber(isBps ? financial.bps : financial.eps)
  if (annual !== null) return { value: annual, recent: false }
  const recent = perShareNumber(isBps ? financial.bpsRecent : financial.epsRecent)
  return recent !== null ? { value: recent, recent: true } : null
}

export function perShareText(financial, kind) {
  const src = perShareSource(financial, kind)
  return src ? `${src.value.toLocaleString('ko-KR')}원` : '-'
}

/** 결산 값이 없어 최근 실적 값을 보일 때만 그 기준 줄 — PER·PBR 줄과 같은 규칙(BPS 줄엔 순이익 기준 recentBasis 를 붙이지 않는다). */
export function perShareRecentLine(financial, kind) {
  const src = perShareSource(financial, kind)
  if (!src || !src.recent) return null
  if (kind === 'bps') return '최근 분기 BPS'
  return `최근 4분기 EPS${financial.recentBasis === 'CONSOL' ? ' · 연결' : ''}`
}

export function perShareRecentTitle(financial, kind) {
  if (perShareRecentLine(financial, kind) === null) return null
  const asOf = financial.recentAsOf ? ` · ${financial.recentAsOf} 수집 재무` : ''
  if (kind === 'bps') {
    return `결산 BPS 가 없어 점수·목록이 쓰는 재무 행의 값을 보입니다: 최근 분기 자본 기준 — 지배지분 자본(DART)이 있으면 그것, 없으면 연결 자본총계(비지배지분 포함)${asOf}`
  }
  const basis = financial.recentBasis === 'CONSOL' ? 'KIS 연결 — 비지배지분 포함' : 'DART 지배주주'
  return `결산 EPS 가 없어 점수·목록이 쓰는 재무 행의 값을 보입니다: 최근 4분기 이익(${basis}) 기준${asOf}`
}

/**
 * 해외 시세 숫자(가격·차액) — 크기에 맞춘 자릿수(2026-10-06). 10 미만(유로/달러 1.1218·구리 6.65)은 소수 넷째 자리까지,
 * 나머지는 둘째 자리. 예전엔 전부 둘째 자리로 잘라 유로/달러 등락 −0.0005 가 '0.00'이었다. 모르면 '-'.
 */
export function quoteNumberText(v, { signed = false } = {}) {
  if (v === null || v === undefined || v === '' || !Number.isFinite(Number(v))) return '-'
  const n = Number(v)
  const text = n.toLocaleString('en-US', {
    minimumFractionDigits: 2,
    maximumFractionDigits: Math.abs(n) < 10 ? 4 : 2
  })
  return signed && n > 0 ? '+' + text : text
}

/**
 * 간밤 미국장 tilt 이름표 — 오늘 탭·종합판단 보드 공용(2026-10-19, 두 화면에 같은 표가 따로 있었다). UNKNOWN 은 서버가 세 지수
 * 등락을 하나도 간밤 세션 값으로 받지 못했고(미국 휴장 다음 날·조회 실패) VIX 규칙에도 안 걸릴 때 준다 — 예전엔 그 경우가 '중립'이었다.
 * 모르는 코드는 그대로.
 */
export function overnightTiltLabel(tilt) {
  return { BULL: '강세', NEUTRAL: '중립', BEAR: '약세', UNKNOWN: '판단 보류' }[tilt] || tilt
}

/**
 * 시세 기준 시각 '오전 9:41 기준' — 분까지(2026-10-06). 예전 금·은·원유 화면은 시(時)만 남겨 60초마다 갱신되는 원유가
 * 09:41 에도 '오전 9시 기준'이었다. 모르면 빈 문자열.
 */
export function asOfTimeText(dateTime) {
  if (!dateTime) return ''
  const d = new Date(dateTime)
  if (Number.isNaN(d.getTime())) return ''
  const h = d.getHours()
  const h12 = h % 12 === 0 ? 12 : h % 12
  return `${h < 12 ? '오전' : '오후'} ${h12}:${String(d.getMinutes()).padStart(2, '0')} 기준`
}

/**
 * 시장 폭 등락비 이름표 — 그 값의 거래일로(2026-10-07). 등락 수는 장 마감 뒤(16:30) 확정치라 장 시작 전·장중엔 직전 거래일
 * 값이다 — '당일 등락비'라 부르면 어제 값이 오늘 값처럼 읽힌다(서버 진단 문장 dailyRatioNote 와 같은 'MM/DD' 표기).
 * @param {string|null} analysisDate 시장 상태 응답의 analysisDate(ISO)
 */
export function dailyRatioLabel(analysisDate) {
  if (typeof analysisDate !== 'string' || !/^\d{4}-\d{2}-\d{2}/.test(analysisDate)) return '등락비'
  return `등락비(${analysisDate.slice(5, 7)}/${analysisDate.slice(8, 10)})`
}

/**
 * 지난 시간 — '10분 전'·'5시간 전'·'4일 전'(2026-12-30). 추천 스냅샷은 거래일에만 나와서 연휴 뒤 아침의 결론 카드가 '7059분 전'이었다.
 * 두 시간까지는 분으로, 이틀까지는 시간으로 — 하루 안팎의 차이는 남긴다. 모르거나 음수면 빈 문자열.
 */
export function elapsedText(minutes) {
  if (minutes === null || minutes === undefined || !Number.isFinite(Number(minutes)) || Number(minutes) < 0) return ''
  const m = Math.floor(Number(minutes))
  if (m < 120) return `${m}분 전`
  const hours = Math.floor(m / 60)
  return hours < 48 ? `${hours}시간 전` : `${Math.floor(hours / 24)}일 전`
}

/**
 * 지난 시세 표시 — '5시간 전 값'(2026-10-07). 해외 시세는 서버가 마지막 거래가 30분 넘게 지났으면 stale·dataAgeMinutes 를 준다
 * (Yahoo regularMarketTime 기준). 한국 낮에는 미국 현물 지수(VIX·SOX)·국채 금리가 닫혀 있어 그 등락은 지난밤 것인데,
 * 화면은 실시간 선물과 같은 모양으로 그려 오늘 움직임처럼 읽혔다. 실시간이거나 실패·나이를 모르면 빈 문자열.
 */
export function staleQuoteNote(quote) {
  if (!quote || !quote.success || !quote.stale) return ''
  const minutes = Number(quote.dataAgeMinutes)
  if (!Number.isFinite(minutes) || minutes <= 0) return ''
  if (minutes < 60) return `${Math.floor(minutes)}분 전 값`
  const hours = Math.floor(minutes / 60)
  if (hours < 24) return `${hours}시간 전 값`
  return `${Math.floor(hours / 24)}일 전 값`
}

/**
 * 시장 탭 수급 패널 한 줄의 시점(2026-10-07). KIS 순위로 받은 값(asOf = 조회 시각)이면 15:50 전에 받은 것은
 * 'MM.DD HH:mm 장중 가집계', 그 뒤에 받은 것은 'MM.DD 가집계(14:30 기준)'. DB 행(asOf 없음)은 행의 기준(dataBasis)대로 —
 * 확정치로 다시 만든 날은 'MM.DD 장 마감 확정치', 재구성 전이면 가집계다(2026-11-05). 예전엔 패널 전체를 '10.07 기준' 하나로 적어
 * 장중 값이 하루치처럼 읽혔고, 10시 전 기관 줄(DB 전일)과 외국인 줄(오늘 장중)의 날짜가 섞였다. 행이 없으면 null.
 */
export function supplyBasisLabel(rows) {
  if (!Array.isArray(rows) || rows.length === 0) return null
  const fetched = rows
    .map((r) => r && r.asOf)
    .filter((s) => typeof s === 'string' && /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}/.test(s))
    .sort()
  if (fetched.length) {
    const last = fetched[fetched.length - 1]
    const hm = last.slice(11, 16)
    // 장중인가는 서버가 달력으로 정한 intraday(2026-11-10 — 수능일은 16:50 까지 장중). 칸이 없는 옛 캐시 행만 종전 15:50 경계
    const row = rows.find((r) => r && r.asOf === last)
    const intraday = row && typeof row.intraday === 'boolean' ? row.intraday : hm < '15:50'
    return intraday ? `${toMonthDay(last)} ${hm} 장중 가집계` : `${toMonthDay(last)} ${SUPPLY_TALLY_BASIS}`
  }
  const day = latestTradeDay(rows)
  if (!day) return null
  return `${day} ${latestRowsAreFinal(rows) ? SUPPLY_FINAL_BASIS : SUPPLY_TALLY_BASIS}`
}

/** 합계 줄의 설명 — 확정치로 다시 만든 순위면 '시장 전체가 아니다'만, 가집계가 섞였으면 그 말까지(2026-11-05). */
export function supplyTotalNote(rowLists) {
  const allFinal = (rowLists || []).every((rows) => latestRowsAreFinal(rows))
  return allFinal
    ? '순매수 상위 10종목의 합 — 시장 전체 순매수가 아닙니다'
    : '가집계 순매수 상위 10종목의 합 — 시장 전체도, 장 마감 확정치도 아닙니다'
}

/** 연속 순매수 목록이 어느 날까지인지 'MM.DD까지 확정치' — 마지막 endDate 와 그 행의 기준. 없으면 null(2026-10-07). */
export function consecutiveThroughLabel(items) {
  if (!Array.isArray(items)) return null
  const dated = items.filter((i) => i && typeof i.endDate === 'string' && /^\d{4}-\d{2}-\d{2}/.test(i.endDate))
  if (dated.length === 0) return null
  const last = dated.map((i) => i.endDate).sort().pop()
  const allFinal = dated.filter((i) => i.endDate === last).every(isFinalRow)
  return `${toMonthDay(last)}까지 ${allFinal ? '확정치' : '가집계'}`
}

/**
 * 5일 수급의 날짜 수 — '(순매수 3일 · 순매도 2일)'(2026-10-07). 예전 화면은 5일 합이 음수면 무조건 '(연속 순매도 주의!)'라
 * 했다 — 삼성전자 기관은 최근 3일 연속 순매수인데도 그랬다. 모르는 쪽(옛 응답엔 매도일이 없다)은 빼고, 둘 다 없으면 빈 문자열.
 */
export function supplyDaysNote(buyDays, sellDays) {
  const count = (v) => (v === null || v === undefined || !Number.isFinite(Number(v)) ? 0 : Number(v))
  const parts = []
  if (count(buyDays) > 0) parts.push(`순매수 ${count(buyDays)}일`)
  if (count(sellDays) > 0) parts.push(`순매도 ${count(sellDays)}일`)
  return parts.length ? `(${parts.join(' · ')})` : ''
}

/**
 * '최근 5일 누적 수급'을 무엇으로 언제까지 며칠 더했나(2026-12-28) — 서버 SupplyDemandDto.basis·fromDate·toDate·days.
 * 확정치(FINAL)는 모든 거래일, 순위(RANK)는 그날 상위 30 에 든 날만이라 같은 말로 설명하면 둘 중 하나는 틀린다.
 */
export function supplySumNote(supply) {
  if (!supply?.basis) return '외국인·기관 일별 수급을 아직 모으지 않은 종목입니다. 열어 본 종목은 장이 끝난 뒤 저녁에 받습니다.'
  const from = toMonthDay(supply.fromDate)?.replace('.', '/')
  const to = toMonthDay(supply.toDate)?.replace('.', '/')
  const range = from && to ? (from === to ? from : `${from}~${to}`) : ''
  if (supply.basis === 'FINAL') return `${range} ${supply.days}거래일의 종목별 확정치를 더한 값입니다.`.trim()
  return `순위(하루 상위 30)에 든 ${supply.days}일만 더한 값입니다${range ? `(${range})` : ''} — 순위 밖이었던 날은 빠져 있습니다.`
}

/**
 * 턴어라운드 카드의 순이익 변화율(2026-10-07). 이전 분기 순이익이 적자면 %가 아니라 '적자→흑자' — 적자를 분모로 한 변화율은
 * 성장률이 아니다(CLAUDE.md 실적 서프라이즈 규칙, 'FSN −1억 → 49억 · +5000%'). 이전이 0 이거나 값을 모르면 '-'.
 */
export function netIncomeChangeLabel(previous, rate) {
  const p = previous === null || previous === undefined || previous === '' ? null : Number(previous)
  if (p !== null && Number.isFinite(p) && p < 0) return '적자→흑자'
  if (p === 0) return '-'
  const r = rate === null || rate === undefined || rate === '' ? null : Number(rate)
  if (r === null || !Number.isFinite(r)) return '-'
  return `${r > 0 ? '+' : ''}${r.toFixed(2)}%`
}

/**
 * 💎저평가 목록이 무엇을 재는지(2026-10-07) — 화면 문구 단일 출처. 규칙 점수(PBR·이익 대비 주가·부채비율·흑자)이고, 동점은
 * PER 낮은 순, 순이익이 영업이익으로 설명되지 않는 종목은 뺀다(RecommendationService.VALUE_ORDER·EarningsQuality). 실제 성과는
 * 재 본 적이 없다 — '매수 추천'으로 읽히지 않게 그렇게 적는다.
 */
export const VALUE_LIST_BASIS = 'PBR·PER·부채비율·흑자로 매긴 규칙 점수 순서 · 실제 성과는 아직 검증 전입니다'
/** 목록 아래에 적는 나머지 규칙(2026-12-28) — 위에 다 적으니 폰 첫 화면에 종목이 하나도 안 보였다. */
export const VALUE_LIST_RULES = '같은 점수는 PER 낮은 순 · 순이익이 영업이익으로 설명되지 않는(일회성 이익) 종목은 뺐습니다'
