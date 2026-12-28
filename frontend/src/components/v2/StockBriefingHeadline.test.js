import { describe, it, expect } from 'vitest'
import { mount } from '@vue/test-utils'
import StockBriefingHeadline from './StockBriefingHeadline.vue'

// 백엔드 StockDiagnosisDto.SupplyDemandDto 직렬화 키 = foreignNet5Days / institutionNet5Days.
function mountHeadline(supplyDemand, over = {}) {
  return mount(StockBriefingHeadline, {
    props: {
      diagnosisData: { overallScore: 55, technicalAnalysis: { rsi14: 50 }, supplyDemand, ...over },
      aiAnalysis: { overallScore: 60, recommendation: 'HOLD' }
    }
  })
}

describe('StockBriefingHeadline — 진단 경고 칩', () => {
  it('재현: 서버 문구가 ⚠️ 로 시작해도 칩에 한 번만 붙고, 끝이 잘리지 않는다(2026-11-04)', () => {
    const w = mount(StockBriefingHeadline, {
      props: {
        diagnosisData: {
          overallScore: 55,
          technicalAnalysis: { rsi14: 50 },
          warnings: ['⚠️ 외국인 순매도 1892억 (최근 5일) - 신중히 접근!']
        },
        aiAnalysis: { overallScore: 60, recommendation: 'HOLD' }
      }
    })
    const text = w.find('.rec-cautions').text()
    expect(text).not.toContain('⚠️ ⚠️')
    expect(text).toContain('외국인 순매도 1892억 (최근 5일) - 신중히 접근!')
  })

  // 2026-11-09 재현(운영 알테오젠): 칩이 40자에서 말없이 잘려 '일회성 이익 의심: 순이익이 영업이익 대비 65.1% 높음 (자산매각,' 로
  // 괄호 중간에서 끝났다. 끝 괄호 설명을 먼저 빼고, ' — ' 앞에서 자르고, 그래도 길면 '…' 로 잘렸다는 것을 보인다.
  const chipOf = (warning) => mount(StockBriefingHeadline, {
    props: {
      diagnosisData: { overallScore: 55, technicalAnalysis: { rsi14: 50 }, warnings: [warning] },
      aiAnalysis: { overallScore: 60, recommendation: 'HOLD' }
    }
  }).find('.rec-cautions').text()

  it('재현(11/9): 끝 괄호 설명은 빼고 앞 문장을 온전히 — "(자산매각," 에서 끊기지 않는다', () => {
    const text = chipOf('⚠️ 일회성 이익 의심: 순이익이 영업이익 대비 65.1% 높음 (자산매각, 환차익 등 확인 필요)')
    expect(text).toContain('일회성 이익 의심: 순이익이 영업이익 대비 65.1% 높음')
    expect(text).not.toContain('(자산매각')
  })

  it('" — " 가 있으면 그 앞에서 자른다', () => {
    const text = chipOf('일회성 이익 의심: 영업손실인데 순이익 흑자 — 영업외 이익(자산매각·지분법·환차익 등) 확인 필요')
    expect(text).toContain('일회성 이익 의심: 영업손실인데 순이익 흑자')
    expect(text).not.toContain('영업외 이익')
  })

  it('자를 자리가 없으면 "…" 로 잘렸다는 것을 보인다', () => {
    const text = chipOf('가나다라마바사아자차카타파하가나다라마바사아자차카타파하가나다라마바사아자차카타파하')
    expect(text).toContain('…')
  })
})

describe('StockBriefingHeadline — 수급 키 정합', () => {
  it('회귀: 기관 순매도를 institutionNet5Days 키로 읽어 "외인·기관 동반 매도" 경고가 뜬다', () => {
    // 외인·기관 둘 다 순매도 → isSupplyNegative=true. 기관을 구 오타 키(instNet5Days)로 읽으면
    // instNet=null 이라 동반매도 판정이 절대 성립 안 함(경고 누락 버그).
    const w = mountHeadline({ foreignNet5Days: -50, institutionNet5Days: -30 })
    // 2026-10-07: 5일 합 기준이라고 말한다 — '동반 매도'는 지금도 판다는 말로 읽혔다(삼성전자 기관은 최근 3일 순매수였다)
    expect(w.find('.rec-cautions').text()).toContain('외인·기관 5일 누적 순매도')
    expect(w.find('.rec-cautions').text()).not.toContain('동반 매도')
  })

  it('기관만 순매수여도 supplyPos 성립(institutionNet5Days) — 동반매도 경고 없음', () => {
    const w = mountHeadline({ foreignNet5Days: -10, institutionNet5Days: 40 })
    expect(w.text()).not.toContain('외인·기관 5일 누적 순매도')
  })
})

// 자체 매수·매도 판정은 내지 않는다(2026-10-03) — 결론 카드와 다른 말을 했다. 주의 사항(관측값)만.
function mountFull({ fund = 55, rsi = 50, aiRec = 'HOLD', foreign = null, inst = null, warnings } = {}) {
  return mount(StockBriefingHeadline, {
    props: {
      diagnosisData: {
        overallScore: fund,
        technicalAnalysis: { rsi14: rsi },
        supplyDemand: { foreignNet5Days: foreign, institutionNet5Days: inst },
        ...(warnings ? { warnings } : {})
      },
      aiAnalysis: { overallScore: null, recommendation: aiRec }
    }
  })
}

describe('StockBriefingHeadline — 판정 없음, 주의 사항만', () => {
  it('재현: 펀더멘털·AI·수급이 모두 좋아 보여도 "적극 매수"를 말하지 않는다', () => {
    const w = mountFull({ fund: 80, aiRec: 'BUY', foreign: 100, inst: 50 })
    expect(w.text()).not.toMatch(/적극 매수|선별 매수|회피|관망/)
    expect(w.find('.rec-label').text()).toBe('참고')
    expect(w.text()).toContain('결론 카드')
  })

  it('관측된 주의 사항은 그대로 — RSI 과열', () => {
    const w = mountFull({ rsi: 78 })
    expect(w.find('.rec-cautions').text()).toContain('RSI 과열')
  })

  it('입력이 아무것도 없으면 분석 중', () => {
    const w = mount(StockBriefingHeadline, { props: { diagnosisData: null, aiAnalysis: null } })
    expect(w.find('.rec-label').text()).toBe('분석 중')
  })
})

// 2026-10-19: 점수가 없으면(null) 0점으로 읽지 않는다 — Number(null) 은 0 이라 '모름'이 '0점'이 됐다.
describe('StockBriefingHeadline — 점수 모름', () => {
  it('재현: 진단 점수가 null 이고 다른 근거도 없으면 "분석 중" — 0점으로 읽어 "참고"로 넘어가지 않는다', () => {
    const w = mount(StockBriefingHeadline, { props: { diagnosisData: { overallScore: null }, aiAnalysis: null } })
    expect(w.find('.rec-label').text()).toBe('분석 중')
  })
})

// 2026-12-28: Number(null) 은 0 이라 RSI 를 모르는 종목(봉이 20개 안 되는 새 상장·일봉 조회 실패)에 '⚠️ RSI 침체'가 붙었다
describe('StockBriefingHeadline — 모르는 RSI', () => {
  it('재현: RSI 가 null 이면 침체라 하지 않는다', () => {
    const w = mountHeadline({ foreignNet5Days: null, institutionNet5Days: null }, { technicalAnalysis: { rsi14: null } })
    expect(w.text()).not.toContain('RSI 침체')
    expect(w.find('.rec-cautions').exists()).toBe(false)
  })
})
