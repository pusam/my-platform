import { describe, it, expect } from 'vitest'
import {
  numberFrequency,
  chiSquareUniformity,
  purchaseMethodStats,
  sumBandAnalysis,
  combinationFeatures,
  crowdIndex,
  randomCombination,
  generateRecommendations,
  isOptimal,
  nextDrawInfo,
  weeklyRecommendation,
  seededRng,
  evaluateAgainstDraw,
  trackRecord,
  theoreticalRankProbabilities,
  CHI2_CRITICAL_DF44,
  CROWD_RULES,
  RULES_MEASURED,
  OPTIMAL,
  OPTIMAL_INDEX
} from './lottoAnalysis'
import draws from '../data/lottoDraws.json'
import page from '../views/LottoAnalyzerPage.vue?raw'

const draw = (n, b, extra = {}) => ({ n, d: '2020-01-01', b, bn: 1, w1: null, p1: null, s: null, ...extra })

describe('numberFrequency', () => {
  it('1~45 를 전부 키로 노출하고 미출현은 0 이다', () => {
    const freq = numberFrequency([draw(1, [1, 2, 3, 4, 5, 6])])
    expect(Object.keys(freq)).toHaveLength(45)
    expect(freq[1]).toBe(1)
    expect(freq[45]).toBe(0)
  })
})

describe('chiSquareUniformity', () => {
  it('표본이 없으면 null (결측을 위장하지 않음)', () => {
    expect(chiSquareUniformity([])).toBeNull()
    expect(chiSquareUniformity(null)).toBeNull()
  })

  it('극단적 편향은 임계값을 넘겨 편향으로 판정한다', () => {
    const biased = Array.from({ length: 200 }, (_, i) => draw(i + 1, [1, 2, 3, 4, 5, 6]))
    const r = chiSquareUniformity(biased)
    expect(r.uniform).toBe(false)
    expect(r.chi2).toBeGreaterThan(CHI2_CRITICAL_DF44)
  })

  it('실제 전 회차 데이터는 균등 판정이다 (핫/콜드 번호는 착시)', () => {
    const r = chiSquareUniformity(draws)
    expect(r.draws).toBeGreaterThan(1000)
    expect(r.uniform).toBe(true)
    expect(r.stdev).toBeLessThan(r.theoreticalStdev * 1.5)
  })
})

describe('purchaseMethodStats', () => {
  it('미집계 회차는 covered 에서 빠진다', () => {
    const r = purchaseMethodStats([draw(1, [1, 2, 3, 4, 5, 6]), draw(2, [7, 8, 9, 10, 11, 12], { ac: 3, mn: 1 })])
    expect(r.covered).toBe(1)
    expect(r.auto).toBe(3)
    expect(r.autoPct).toBeCloseTo(75, 5)
  })
})

describe('sumBandAnalysis', () => {
  it('당첨자수·판매액 결측 회차는 집계에서 제외한다', () => {
    const r = sumBandAnalysis([draw(1, [1, 2, 3, 4, 5, 6])])
    expect(r.buckets).toHaveLength(0)
    expect(r.average).toBeNull()
  })

  it('실제 데이터에서 번호합이 높을수록 1등 당첨자가 적다', () => {
    const r = sumBandAnalysis(draws)
    expect(r.buckets).toHaveLength(3)
    const low = r.buckets[0]
    const high = r.buckets[r.buckets.length - 1]
    expect(low.vsAverage).toBeGreaterThan(0)     // 합 낮음 → 분배 인원 많음
    expect(high.vsAverage).toBeLessThan(0)       // 합 높음 → 분배 인원 적음
    expect(low.avgWinners).toBeGreaterThan(high.avgWinners)
  })
})

describe('combinationFeatures', () => {
  it('합·홀짝·저고·최대연속을 계산한다', () => {
    const f = combinationFeatures([40, 10, 33, 23, 37, 29])
    expect(f.numbers).toEqual([10, 23, 29, 33, 37, 40])
    expect(f.sum).toBe(172)
    expect(f.odd).toBe(4)
    expect(f.even).toBe(2)
    expect(f.low).toBe(3)
    expect(f.high).toBe(3)
    expect(f.maxRun).toBe(1)
  })

  it('연속 구간 길이를 잡아낸다', () => {
    expect(combinationFeatures([1, 2, 3, 10, 20, 30]).maxRun).toBe(3)
    expect(combinationFeatures([5, 6, 20, 21, 40, 44]).maxRun).toBe(2)
  })
})

describe('crowdIndex', () => {
  it('검증된 규칙만 사용한다 (등차수열·용지패턴 등은 제외)', () => {
    expect(CROWD_RULES.map((r) => r.key).sort()).toEqual(['consecutive', 'sumHigh', 'sumLow'])
    for (const r of CROWD_RULES) expect(r.p).toBeLessThan(0.05)
  })

  it('합이 낮은 조합은 양수 지수 (분배 인원 많음 = 피할 대상)', () => {
    const r = crowdIndex([1, 3, 5, 7, 9, 11])    // 합 36
    expect(r.index).toBeGreaterThan(0)
    expect(r.factors.map((f) => f.key)).toContain('sumLow')
  })

  it('합이 높으면 음수 지수', () => {
    const r = crowdIndex([30, 33, 36, 39, 42, 45])  // 합 225
    expect(r.index).toBeLessThan(0)
    expect(r.factors.map((f) => f.key)).toContain('sumHigh')
  })

  it('연속수는 감점이 아니라 가점이다 (실측 방향 — 통념과 반대)', () => {
    const rule = CROWD_RULES.find((r) => r.key === 'consecutive')
    expect(rule.effect).toBeLessThan(0)
    const withRun = crowdIndex([20, 21, 33, 37, 41, 44])
    expect(withRun.factors.map((f) => f.key)).toContain('consecutive')
  })

  it('번호가 6개가 아니면 지수를 매기지 않는다', () => {
    expect(crowdIndex([1, 2, 3]).index).toBe(0)
    expect(crowdIndex([]).factors).toEqual([])
  })

  it('측정 범위 밖 조합은 extrapolated 로 표시하고 최적에서 제외한다', () => {
    // 합 255·6연속 — 점수만 보면 최적이지만 규칙이 검증된 구간 밖이다
    const extreme = crowdIndex([40, 41, 42, 43, 44, 45])
    expect(extreme.index).toBe(OPTIMAL_INDEX)      // 지수 자체는 최적처럼 보이지만
    expect(extreme.extrapolated).toBe(true)        // 믿을 수 없다고 표시하고
    expect(extreme.optimal).toBe(false)            // 최적 집합에서는 뺀다
  })
})

describe('isOptimal', () => {
  it('합 범위와 연속수 조건을 모두 만족해야 한다', () => {
    expect(isOptimal([20, 21, 33, 37, 41, 44])).toBe(true)   // 합 196, 2연속
    expect(isOptimal([1, 2, 3, 4, 5, 6])).toBe(false)        // 합 21 — 너무 낮음
    expect(isOptimal([5, 12, 23, 31, 39, 45])).toBe(false)   // 연속수 없음
    expect(isOptimal([40, 41, 42, 43, 44, 45])).toBe(false)  // 측정 범위 밖
  })
})

describe('randomCombination', () => {
  it('중복 없는 6개를 오름차순으로 반환한다', () => {
    for (let i = 0; i < 50; i++) {
      const c = randomCombination()
      expect(c).toHaveLength(6)
      expect(new Set(c).size).toBe(6)
      expect([...c].sort((a, b) => a - b)).toEqual(c)
      expect(Math.min(...c)).toBeGreaterThanOrEqual(1)
      expect(Math.max(...c)).toBeLessThanOrEqual(45)
    }
  })
})

describe('generateRecommendations', () => {
  it('요청한 개수만큼 서로 다른 조합을 낸다', () => {
    const out = generateRecommendations(5, { rng: seededRng(42) })
    expect(out).toHaveLength(5)
    expect(new Set(out.map((o) => o.numbers.join()))).toHaveLength(5)
  })

  it('모든 결과가 최적 집합에 속하고 혼잡도가 동일하다', () => {
    const out = generateRecommendations(20, { rng: seededRng(7) })
    for (const o of out) {
      expect(o.optimal).toBe(true)
      expect(o.index).toBe(OPTIMAL_INDEX)
      expect(o.extrapolated).toBe(false)
      expect(isOptimal(o.numbers)).toBe(true)
    }
  })

  it('최적 조건을 실제로 지킨다 (합 범위 + 연속수 길이)', () => {
    for (const o of generateRecommendations(30, { rng: seededRng(11) })) {
      expect(o.features.sum).toBeGreaterThanOrEqual(OPTIMAL.sumMin)
      expect(o.features.sum).toBeLessThanOrEqual(OPTIMAL.sumMax)
      expect(o.features.maxRun).toBeGreaterThanOrEqual(OPTIMAL.runMin)
      expect(o.features.maxRun).toBeLessThanOrEqual(OPTIMAL.runMax)
    }
  })

  it('순수 무작위보다 혼잡도가 낮다', () => {
    const avg = (list) => list.reduce((a, o) => a + o.index, 0) / list.length
    const plain = avg(generateRecommendations(30, { optimalOnly: false, rng: seededRng(3) }))
    expect(avg(generateRecommendations(30, { rng: seededRng(3) }))).toBeLessThan(plain)
  })

  it('결과는 항상 나온다 (실패 상태 없음)', () => {
    expect(generateRecommendations(3, { attempts: 1, rng: seededRng(9) })).toHaveLength(3)
  })
})

describe('nextDrawInfo', () => {
  const sample = [draw(1234, [1, 2, 3, 4, 5, 6], { d: '2026-07-25' }), draw(1235, [7, 8, 9, 10, 11, 12], { d: '2026-08-01' })]

  it('추첨일 사이(주중)에는 다음 회차를 가리킨다', () => {
    const r = nextDrawInfo(sample, new Date(2026, 7, 5))   // 2026-08-05 수요일
    expect(r.round).toBe(1236)
    expect(r.dateText).toBe('2026-08-08')
  })

  it('추첨 당일은 아직 그 회차로 본다', () => {
    expect(nextDrawInfo(sample, new Date(2026, 7, 8)).round).toBe(1236)
  })

  it('추첨 다음날엔 그 다음 회차로 넘어간다', () => {
    expect(nextDrawInfo(sample, new Date(2026, 7, 9)).round).toBe(1237)
  })

  it('스냅샷이 오래돼도 회차를 계속 외삽한다', () => {
    const r = nextDrawInfo(sample, new Date(2026, 9, 3))   // 약 9주 뒤
    expect(r.round).toBeGreaterThan(1240)
    expect(r.roundsAhead).toBeGreaterThan(8)
  })

  it('데이터가 없으면 null', () => {
    expect(nextDrawInfo([])).toBeNull()
  })
})

// 회차 자료는 매주 늘어난다 — 1235회(2026-08-01)까지로 잘라 날짜를 고정한다(새 회차를 더할 때마다 시험이 깨지지 않게).
const untilAug = draws.filter((d) => d.n <= 1235)

describe('weeklyRecommendation', () => {
  it('같은 주에는 항상 같은 번호가 나온다 (고정)', () => {
    const mon = weeklyRecommendation(untilAug, new Date(2026, 7, 3))
    const wed = weeklyRecommendation(untilAug, new Date(2026, 7, 5))
    const sat = weeklyRecommendation(untilAug, new Date(2026, 7, 8))
    expect(wed.numbers).toEqual(mon.numbers)
    expect(sat.numbers).toEqual(mon.numbers)
    expect(wed.round).toBe(mon.round)
  })

  it('추첨이 지나면 다른 번호로 갱신된다', () => {
    const thisWeek = weeklyRecommendation(untilAug, new Date(2026, 7, 5))
    const nextWeek = weeklyRecommendation(untilAug, new Date(2026, 7, 12))
    expect(nextWeek.round).toBe(thisWeek.round + 1)
    expect(nextWeek.numbers).not.toEqual(thisWeek.numbers)
  })

  it('회차 자료를 늘려도 그 주의 번호는 바뀌지 않는다 (시드는 회차 번호뿐)', () => {
    const day = new Date(2026, 11, 28)
    expect(weeklyRecommendation(draws, day).round).toBe(weeklyRecommendation(untilAug, day).round)
    expect(weeklyRecommendation(draws, day).numbers).toEqual(weeklyRecommendation(untilAug, day).numbers)
  })

  it('주간 추천도 최적 집합 안에 있다', () => {
    for (const day of [3, 5, 12, 19, 26]) {
      const w = weeklyRecommendation(untilAug, new Date(2026, 7, day))
      expect(w.optimal).toBe(true)
      expect(w.index).toBe(OPTIMAL_INDEX)
      expect(isOptimal(w.numbers)).toBe(true)
    }
  })
})

describe('seededRng', () => {
  it('같은 시드는 같은 수열을 낸다', () => {
    const a = seededRng(123), b = seededRng(123)
    expect([a(), a(), a()]).toEqual([b(), b(), b()])
  })

  it('다른 시드는 다른 수열을 낸다', () => {
    expect(seededRng(1)()).not.toBe(seededRng(2)())
  })
})

describe('evaluateAgainstDraw', () => {
  const row = { n: 100, d: '2020-01-01', b: [1, 2, 3, 4, 5, 6], bn: 7 }

  it('등수를 규칙대로 매긴다', () => {
    expect(evaluateAgainstDraw([1, 2, 3, 4, 5, 6], row).rank).toBe(1)
    expect(evaluateAgainstDraw([1, 2, 3, 4, 5, 7], row).rank).toBe(2)   // 5개+보너스
    expect(evaluateAgainstDraw([1, 2, 3, 4, 5, 8], row).rank).toBe(3)   // 5개
    expect(evaluateAgainstDraw([1, 2, 3, 4, 8, 9], row).rank).toBe(4)
    expect(evaluateAgainstDraw([1, 2, 3, 8, 9, 10], row).rank).toBe(5)
    expect(evaluateAgainstDraw([8, 9, 10, 11, 12, 13], row).rank).toBe(0)
  })

  it('보너스 일치를 별도로 표시한다', () => {
    const e = evaluateAgainstDraw([1, 2, 3, 4, 5, 7], row)
    expect(e.matched).toBe(5)
    expect(e.bonusMatched).toBe(true)
  })

  it('입력이 없으면 null', () => {
    expect(evaluateAgainstDraw(null, row)).toBeNull()
    expect(evaluateAgainstDraw([1, 2, 3], null)).toBeNull()
  })
})

describe('trackRecord', () => {
  const record = trackRecord(draws, 5)

  it('전 회차를 소급 평가한다', () => {
    expect(record.rounds).toBe(draws.length)
    const summed = Object.values(record.tally).reduce((a, b) => a + b, 0)
    expect(summed).toBe(record.rounds)
  })

  it('성적이 이론 확률과 같은 수준이다 (우연을 못 넘는다)', () => {
    // 평균 일치 개수는 이론값 0.8 근처여야 한다 — 벗어나면 추첨이 균등하지 않다는 뜻
    expect(record.avgMatchedTheory).toBeCloseTo(0.8, 5)
    expect(Math.abs(record.avgMatched - record.avgMatchedTheory)).toBeLessThan(0.1)
    // 1등은 기대값 자체가 0.0002 회 수준이라 나오지 않는다
    expect(record.tally[1]).toBe(0)
  })

  it('같은 회차는 항상 같은 추천으로 재현된다 (사후 조정 아님)', () => {
    const again = trackRecord(draws, 5)
    expect(again.tally).toEqual(record.tally)
    expect(again.recent[0].recommended).toEqual(record.recent[0].recommended)
  })

  it('recent 는 최신순으로 limit 만큼 준다', () => {
    expect(record.recent).toHaveLength(5)
    expect(record.recent[0].round).toBeGreaterThan(record.recent[1].round)
    expect(record.recent[0].round).toBe(draws[draws.length - 1].n)
  })

  it('데이터가 없으면 null', () => {
    expect(trackRecord([])).toBeNull()
  })
})

describe('theoreticalRankProbabilities', () => {
  it('전체 합이 1 이고 1등 확률이 1/8,145,060 이다', () => {
    const p = theoreticalRankProbabilities()
    expect(Object.values(p).reduce((a, b) => a + b, 0)).toBeCloseTo(1, 10)
    expect(1 / p[1]).toBeCloseTo(8145060, 0)
  })
})

describe('데이터셋 무결성', () => {
  it('1회차부터 결번 없이 연속이며 번호가 유효하다', () => {
    expect(draws[0].n).toBe(1)
    expect(draws[0].b).toEqual([10, 23, 29, 33, 37, 40])
    expect(draws[0].bn).toBe(16)
    for (let i = 0; i < draws.length; i++) {
      expect(draws[i].n).toBe(i + 1)
      expect(new Set(draws[i].b).size).toBe(6)
      expect(draws[i].b.every((n) => n >= 1 && n <= 45)).toBe(true)
      expect(draws[i].b.includes(draws[i].bn)).toBe(false)
    }
  })
})

describe('lottoDraws.json — 회차 자료(scripts/update-lotto-draws.py 가 더한다)', () => {
  const days = (a, b) => (Date.parse(b) - Date.parse(a)) / 86400000

  it('2026-12-19(1255회)까지 들어 있다 — 8/1 에서 멈춰 성적표 최근 10회가 다섯 달 전이었다', () => {
    const row = draws.find((d) => d.n === 1255)
    expect(row).toMatchObject({ d: '2026-12-19', b: [4, 14, 16, 23, 31, 45], bn: 27, w1: 14, p1: 2038660849 })
    expect(trackRecord(draws, 10).recent[0].round).toBe(draws.at(-1).n)
  })

  it('회차가 빠짐없이 7일 간격으로 이어지고 번호가 규칙에 맞는다', () => {
    draws.forEach((d, i) => {
      if (i > 0) {
        expect(d.n, `${d.n}회`).toBe(draws[i - 1].n + 1)
        expect(days(draws[i - 1].d, d.d), `${d.n}회`).toBe(7)
      }
      expect(new Set([...d.b, d.bn]).size, `${d.n}회`).toBe(7)
      expect(d.b.every((n, k) => n >= 1 && n <= 45 && (k === 0 || n > d.b[k - 1])), `${d.n}회`).toBe(true)
    })
  })

  it('자동·수동·반자동을 더하면 1등 인원이다', () => {
    for (const d of draws.filter((r) => r.n > 1235)) {
      expect((d.ac ?? 0) + (d.mn ?? 0) + (d.sa ?? 0), `${d.n}회`).toBe(d.w1 ?? 0)
    }
  })

  it('규칙을 잰 회차 수는 자료가 늘어도 그대로 말한다 — 새 회차로 다시 잰 것이 아니다', () => {
    expect(RULES_MEASURED).toEqual({ draws: 1221, rounds: 1235, until: '2026-08-01' })
    expect(page).toContain('RULES_MEASURED.draws')
    expect(page).not.toContain('analyzedDraws')
  })
})
