import { stockAPI } from './api'
import { todayKstIso } from './stockFormat'

/**
 * 발굴 목록(💎저평가·👑주도주) 카드의 지금 시세(2026-12-30). 장중에 열어도 어제 종가만 보여 종목을 하나씩 눌러야 했다.
 *
 * - 종목 화면과 같은 한 경로(/api/stock/{코드})만 부른다(§1). 서버가 받아 둔 값(15분 안)이 올 수 있어 시각을 같이 보인다.
 * - 네 종목씩 부르고 받는 대로 넘긴다 — 서버가 KIS 를 한 줄로 세워, 한꺼번에 부르면 뒤쪽이 제한 시간에 걸린다.
 * - 못 받은 종목과 오늘 거래가 없는 종목(거래량 0 — 장전 자리값·거래정지)은 넘기지 않는다. 그 카드엔 저장된 종가가 그대로 남는다.
 */
export const QUOTE_REREAD_MS = 5 * 60 * 1000
const LANES = 4

export function quoteReader(onQuote, { get = (code) => stockAPI.getStockPrice(code), now = Date.now } = {}) {
  let turn = 0
  let readKey = ''
  let readAt = 0
  return {
    /** 목록의 시세를 읽는다. 같은 목록은 5분 안에 다시 부르지 않는다. */
    async read(codes) {
      const key = codes.join()
      if (!key || (key === readKey && now() - readAt < QUOTE_REREAD_MS)) return
      const mine = ++turn
      readKey = key
      readAt = now()
      const queue = [...codes]
      const lane = async () => {
        while (queue.length && mine === turn) {
          const code = queue.shift()
          const quote = await get(code).then(toQuote, () => null)
          if (quote && mine === turn) onQuote(code, quote)
        }
      }
      await Promise.all(Array.from({ length: LANES }, lane))
    },
    /** 화면을 떠났다 — 남은 종목은 부르지 않고 늦게 온 답은 버린다. */
    stop() {
      turn++
      readKey = ''
    }
  }
}

function toQuote(res) {
  const d = res?.data?.data
  if (!(Number(d?.currentPrice) > 0) || !(Number(d.volume) > 0) || !d.fetchedAt) return null
  return { price: Number(d.currentPrice), change: d.changeRate ?? null, at: String(d.fetchedAt) }
}

/** 카드에 보일 지금 시세(시각 포함) — 없거나 오늘 받은 것이 아니면 null. */
export function liveQuote(quote, now = new Date()) {
  return quote && quote.at.slice(0, 10) === todayKstIso(now) ? { ...quote, basis: quote.at.slice(11, 16) } : null
}
