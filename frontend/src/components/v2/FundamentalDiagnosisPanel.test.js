import { describe, it, expect } from 'vitest'
import { mount } from '@vue/test-utils'
import FundamentalDiagnosisPanel from './FundamentalDiagnosisPanel.vue'

// 실제 API 응답 형태(StockDiagnosisDto): rsiStatus 는 technicalAnalysis 안에만 있다 — 최상위엔 없음.
const baseDiag = {
  overallScore: 75,
  verdict: '매수 추천',
  verdictLevel: 'BUY',
  warnings: ['부채비율 높음'],
  positives: ['영업이익 증가'],
  financialHealth: {
    score: 80, operatingProfit: 1000, netIncome: 800,
    operatingMargin: 12.5, roe: 15.2, assessment: '재무 양호'
  },
  supplyDemand: {
    score: 70, foreignNet5Days: 120, foreignBuyDays: 3,
    institutionNet5Days: -50, institutionBuyDays: 0,
    basis: 'FINAL', fromDate: '2026-12-18', toDate: '2026-12-24', days: 5,
    bothBuying: false, bothSelling: false, assessment: '외국인 매수 우위'
  },
  technicalAnalysis: {
    score: 65, rsiStatus: '정상', rsi14: 55,
    isArrangedUp: true, isAboveMa20: true,
    signalDescription: '상승 추세', assessment: '기술적 양호', mfiScore: null
  }
}

function mountPanel(diag = baseDiag, supplyDemand = null) {
  return mount(FundamentalDiagnosisPanel, {
    props: { diagnosisData: diag, supplyDemand }
  })
}

describe('FundamentalDiagnosisPanel (P-IA ③-2차 분리)', () => {
  it('종합 의견: verdict 라벨/점수 + 등급 클래스 + 경고/긍정 렌더', () => {
    const w = mountPanel()
    expect(w.find('.verdict-label').text()).toBe('매수 추천')
    expect(w.find('.verdict-section').classes()).toContain('verdict-buy')
    expect(w.find('.verdict-score').text()).toContain('75점')
    expect(w.find('.alert-box.warning').text()).toContain('부채비율 높음')
    expect(w.find('.alert-box.positive').text()).toContain('영업이익 증가')
  })

  it('기본 탭=재무 건전성: 점수 + formatBillion 영업이익 렌더', () => {
    const w = mountPanel()
    expect(w.find('.card-score').text()).toContain('80점')
    expect(w.text()).toContain('1,000억')   // formatBillion(1000)
    expect(w.find('.card-assessment').text()).toBe('재무 양호')
  })

  it('수급 탭 전환: 외국인 순매수 라벨 + 금액(formatBillionAbs)', async () => {
    const w = mountPanel()
    await w.findAll('.fund-tab-btn')[1].trigger('click')  // 최근 5일 누적 수급
    const rows = w.findAll('.supply-row')
    expect(rows[0].text()).toContain('순매수')
    expect(rows[0].text()).toContain('120억')
    expect(rows[1].text()).toContain('순매도')  // 기관 -50
  })

  it('기술적 탭 전환: RSI/정배열 지표 렌더', async () => {
    const w = mountPanel()
    await w.findAll('.fund-tab-btn')[2].trigger('click')  // 기술적 분석
    expect(w.text()).toContain('55')         // formatNumber(rsi14,1)
    expect(w.text()).toContain('정배열')
  })

  it('RSI 과열 + STRONG_BUY → 관망 강등(getAdjustedVerdict) + caution 클래스/태그', () => {
    // 실제 API 형태: rsiStatus 는 technicalAnalysis 안에 nested (최상위 X)
    const w = mountPanel({
      ...baseDiag, verdict: '적극 매수', verdictLevel: 'STRONG_BUY',
      technicalAnalysis: { ...baseDiag.technicalAnalysis, rsiStatus: '과열' }
    })
    expect(w.find('.verdict-label').text()).toBe('관망')
    expect(w.find('.verdict-section').classes()).toContain('verdict-caution')
    expect(w.find('.verdict-caution-tag').exists()).toBe(true)
  })

  it('supplyDemand prop 있으면 금일 수급 미니바 노출', async () => {
    const w = mountPanel(baseDiag, { dataSource: '실시간', foreignNetBuy: 30, instNetBuy: -10 })
    await w.findAll('.fund-tab-btn')[1].trigger('click')
    expect(w.find('.today-supply-mini').exists()).toBe(true)
    expect(w.find('.today-supply-mini').text()).toContain('외국인 +30')
  })

  it('supplyDemand 없으면 금일 수급 미니바 미노출', async () => {
    const w = mountPanel()
    await w.findAll('.fund-tab-btn')[1].trigger('click')
    expect(w.find('.today-supply-mini').exists()).toBe(false)
  })

  // AUDIT #3 — 종합 신호(MA/RSI 폴백) vs assessment(MFI·볼린저) 소스 분리 → 근거 병기로 표시 정합
  it('기술 종합신호: signalDescription 있으면 그대로 + MA/RSI 폴백 근거표기 없음', async () => {
    const w = mountPanel()
    await w.findAll('.fund-tab-btn')[2].trigger('click')  // 기술적 분석 탭
    expect(w.find('.tech-signal .signal-value').text()).toBe('상승 추세')
    expect(w.find('.signal-basis').exists()).toBe(false)     // 폴백 아님 → 근거표기 없음
    expect(w.find('.assessment-basis').exists()).toBe(true)  // 종합평가엔 항상 근거 병기
    expect(w.find('.assessment-basis').text()).toContain('MFI·볼린저')
  })

  it('기술 종합신호: signalDescription 없으면 overallSignal + "MA/RSI 추세 기준" 병기(모순 방지)', async () => {
    // signalDescription 없이 overallSignal(MA/RSI '강력 매수') 이 종합평가(MFI·볼린저 '매도 신호')와 모순되는 케이스
    const w = mountPanel({
      ...baseDiag,
      technicalAnalysis: {
        ...baseDiag.technicalAnalysis,
        signalDescription: undefined, overallSignal: '강력 매수', assessment: '매도 신호'
      }
    })
    await w.findAll('.fund-tab-btn')[2].trigger('click')
    expect(w.find('.tech-signal .signal-value').text()).toBe('강력 매수')
    expect(w.find('.signal-basis').exists()).toBe(true)
    expect(w.find('.signal-basis').text()).toContain('이동평균·RSI')
    expect(w.find('.assessment-basis').text()).toContain('MFI·볼린저')
  })
})

// 2026-10-07: 5일 합이 음수면 무조건 '(연속 순매도 주의!)'였다 — 삼성전자 기관은 최근 3일 연속 순매수였다
describe('FundamentalDiagnosisPanel — 5일 수급 일수', () => {
  it('재현: 합이 음수여도 연속 순매도라 하지 않고 순매수·순매도 일수를 말한다', async () => {
    const diag = { ...baseDiag, supplyDemand: {
      score: 0, foreignNet5Days: -13980.92, foreignBuyDays: 0, foreignSellDays: 5,
      institutionNet5Days: -1248.9, institutionBuyDays: 3, institutionSellDays: 2,
      bothBuying: false, bothSelling: true, assessment: '⚠️ 외국인·기관 매도 우위 (5일 누적)'
    } }
    const w = mountPanel(diag)
    await w.findAll('.fund-tab-btn')[1].trigger('click')
    const rows = w.findAll('.supply-row')
    expect(rows[0].text()).toContain('(순매도 5일)')
    expect(rows[1].text()).toContain('(순매수 3일 · 순매도 2일)')
    expect(w.text()).not.toContain('연속 순매도')
    expect(w.find('.supply-summary').text()).toContain('5일 누적')
  })
})

// 2026-10-19: 백엔드 원시 boolean isBothBuying/isBothSelling 은 JSON 에서 bothBuying/bothSelling 이다(Lombok getter isX() — BooleanJsonKeyContractTest).
// 화면이 isBothSelling 으로 읽어 '동반 순매수·순매도' 문구가 한 번도 보이지 않았다 — 위 테스트들도 실제 응답에 없는 isX 로 통과하고 있었다.
describe('FundamentalDiagnosisPanel — 동반 순매수·순매도 요약(실제 응답 이름)', () => {
  it('재현: bothBuying=true 면 동반 순매수 문구', async () => {
    const diag = { ...baseDiag, supplyDemand: { ...baseDiag.supplyDemand, bothBuying: true, bothSelling: false } }
    const w = mountPanel(diag)
    await w.findAll('.fund-tab-btn')[1].trigger('click')
    expect(w.find('.supply-summary').text()).toContain('동반 순매수')
  })

  it('재현: bothSelling=true 면 동반 순매도 문구', async () => {
    const diag = { ...baseDiag, supplyDemand: { ...baseDiag.supplyDemand, bothBuying: false, bothSelling: true } }
    const w = mountPanel(diag)
    await w.findAll('.fund-tab-btn')[1].trigger('click')
    expect(w.find('.supply-summary').text()).toContain('동반 순매도')
  })
})

// 2026-10-19: 재무 데이터가 없어 '분석 불가'인 진단은 종합점수가 모름(null)이다 — 예전 백엔드는 0 을 줬고('종합 점수: 0점'),
// null 이 오면 '종합 점수: 점'이 됐다.
describe('FundamentalDiagnosisPanel — 분석 불가(점수 모름)', () => {
  it('재현: 종합점수가 없으면 점수 줄을 만들지 않는다 — "점"·"null"·0점 없음', () => {
    const w = mountPanel({ overallScore: null, verdict: '분석 불가', verdictLevel: 'NEUTRAL',
      warnings: ['재무 데이터가 없습니다. 먼저 데이터를 수집해주세요.'], positives: [] })
    expect(w.text()).not.toContain('종합 점수: 점')
    expect(w.text()).not.toContain('null')
    expect(w.text()).toContain('분석 불가')
  })
})

// 2026-12-28: '일별 순위(상위 30종목)에 든 날만 더한 값'이라는 안내가 확정치로 다섯 거래일을 다 더한 종목에도 그대로 붙어 있었고(11/6 부터 틀린 말),
// 수급을 받은 적이 없는 종목은 '집계 중 · 혼조 (5일 누적) · 50점'이었다 — 저평가 목록 83종목 중 56종목이 그랬다.
describe('FundamentalDiagnosisPanel — 5일 수급을 무엇으로 더했나', () => {
  const supplyTab = async (supplyDemand, today = null) => {
    const w = mountPanel({ ...baseDiag, supplyDemand }, today)
    await w.findAll('.fund-tab-btn')[1].trigger('click')
    return w
  }

  it('재현: 확정치로 더한 종목은 언제부터 언제까지 며칠인지 말한다 — 순위 이야기를 하지 않는다', async () => {
    const w = await supplyTab(baseDiag.supplyDemand)
    expect(w.find('.supply-basis').text()).toContain('12/18~12/24 5거래일')
    expect(w.find('.supply-basis').text()).toContain('확정치')
    expect(w.find('.supply-basis').text()).not.toContain('순위')
  })

  it('순위 행뿐인 종목은 순위 밖이었던 날이 빠졌다고 말한다', async () => {
    const w = await supplyTab({ ...baseDiag.supplyDemand, basis: 'RANK', fromDate: '2026-12-22', toDate: '2026-12-24', days: 2 })
    expect(w.find('.supply-basis').text()).toContain('순위')
    expect(w.find('.supply-basis').text()).toContain('2일')
  })

  it('재현: 모으지 않은 종목은 모른다고 한다 — 집계 중·혼조·50점이 아니다', async () => {
    const w = await supplyTab({ score: 50, basis: null, fromDate: null, toDate: null, days: 0, foreignNet5Days: null, institutionNet5Days: null,
      foreignBuyDays: 0, institutionBuyDays: 0, bothBuying: false, bothSelling: false, assessment: '일별 수급을 아직 모으지 않은 종목이라 모릅니다' })
    expect(w.text()).toContain('아직 모으지 않은 종목')
    expect(w.text()).not.toContain('집계 중')
    expect(w.text()).not.toContain('50점')
    expect(w.findAll('.supply-row')).toHaveLength(0)
  })

  it('합이 정확히 0 인 것은 값이다 — 작은 종목은 외국인이 닷새 내내 안 살 수 있다. 1억이 안 되는 금액도 억으로', async () => {
    const w = await supplyTab({ ...baseDiag.supplyDemand, foreignNet5Days: 0, foreignBuyDays: 0, foreignSellDays: 0, institutionNet5Days: -0.33, institutionSellDays: 2 })
    const rows = w.findAll('.supply-row')
    expect(rows[0].text()).toContain('0억')
    expect(rows[1].text()).toContain('순매도')
    expect(rows[1].text()).toContain('0.33억')
  })
})

describe('FundamentalDiagnosisPanel — 모르는 칸과 문구', () => {
  const techTab = async (technicalAnalysis) => {
    const w = mountPanel({ ...baseDiag, technicalAnalysis })
    await w.findAll('.fund-tab-btn')[2].trigger('click')
    return w
  }

  it('재현: 봉이 모자라 지표가 없으면 점수·RSI 상태·정배열을 말하지 않는다 — 50점·중립·아님이 아니다', async () => {
    const w = await techTab({ score: 50, assessment: '데이터 부족 (3/20)', rsi14: null, rsiStatus: null, isArrangedUp: null, isAboveMa20: null, mfiScore: null })
    expect(w.find('.card-score').text()).toBe('-')
    expect(w.text()).not.toContain('중립')
    expect(w.text()).not.toContain('아님')
    expect(w.text()).toContain('데이터 부족 (3/20)')
  })

  it('재현: RSI 침체를 "매수 기회", MFI 침체를 "진짜 바닥"이라 하지 않는다', async () => {
    const w = await techTab({ ...baseDiag.technicalAnalysis, rsi14: 24, rsiStatus: '침체', mfiScore: 12, mfiStatus: '침체',
      upperBand: 1100, middleBand: 1000, lowerBand: 900, bandWidth: 5.2, isSqueeze: true, isBreakout: true })
    expect(w.text()).toContain('과매도')
    for (const claim of ['매수 기회', '진짜 바닥', '에너지 응축', '돌파!']) expect(w.text()).not.toContain(claim)
  })
})
