/** AI 의견 이름 — 서버(StockDetailService)가 쓰는 말과 같게. 요약 줄·AI 카드·머리글이 함께 쓴다(2026-12-28). */
const LABELS = { BUY: '매수', TRADING_BUY: '단기 매수', WAIT_AND_BUY: '조정 대기', HOLD: '중립', SELL: '매도' }

export const aiOpinionLabel = (rec) => LABELS[rec] || rec || '-'
