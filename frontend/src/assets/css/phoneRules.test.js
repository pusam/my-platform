import { describe, it, expect } from 'vitest'

// 폰 화면용 규칙(@media max-width)이 같은 선택자의 기본 규칙보다 **앞에** 있으면 조용히 진다(특정성이 같으면 뒤가 이긴다).
// 종목 상세의 탭 글자(12px 로 줄여 둔 것이 16px)·'오늘·발굴' 칸 간격이 그렇게 죽어 있었다(2026-12-28).
const files = import.meta.glob('/src/**/*.vue', { query: '?raw', import: 'default', eager: true })

/** 맨 바깥 규칙들 — [선택자, 본문, 위치] */
function rulesOf(css, base = 0) {
  const out = []
  for (let i = 0; i < css.length;) {
    const open = css.indexOf('{', i)
    if (open < 0) break
    let end = open + 1
    for (let depth = 1; end < css.length && depth > 0; end++) depth += css[end] === '{' ? 1 : css[end] === '}' ? -1 : 0
    out.push([css.slice(i, open).trim(), css.slice(open + 1, end - 1), base + i])
    i = end
  }
  return out
}
const selectors = (s) => s.split(',').map(x => x.trim())
const props = (body) => Object.fromEntries(body.split(';').map(d => d.split(':')).filter(p => p.length > 1)
  .map(([k, ...v]) => [k.trim(), v.join(':').trim()]))

export function deadPhoneRules(css) {
  const top = rulesOf(css.replace(/\/\*[\s\S]*?\*\//g, ''))
  const dead = []
  for (const [media, body, at] of top.filter(([s]) => s.startsWith('@media') && s.includes('max-width'))) {
    for (const [phoneSel, phoneBody] of rulesOf(body)) {
      for (const one of selectors(phoneSel)) {
        const later = top.filter(([s, , p]) => p > at && !s.startsWith('@') && selectors(s).includes(one)).map(([, b]) => props(b))
        for (const [k, v] of Object.entries(props(phoneBody))) {
          if (!v.includes('!important') && later.some(l => k in l && l[k] !== v)) dead.push(`${media} ${one} { ${k}: ${v} }`)
        }
      }
    }
  }
  return dead
}

describe('폰 화면 규칙은 기본 규칙 뒤에 있어야 이긴다', () => {
  it('검사기가 실제로 잡는다', () => {
    const phone = '@media (max-width: 480px) { .a { font-size: 12px; } }'
    expect(deadPhoneRules(`${phone} .a { font-size: 16px; }`)).toHaveLength(1)
    expect(deadPhoneRules(`.a { font-size: 16px; } ${phone}`)).toEqual([])
  })

  it('재현: 화면 파일 전체에 죽은 폰 규칙이 없다', () => {
    const found = Object.entries(files).flatMap(([file, src]) =>
      [...src.matchAll(/<style[^>]*>([\s\S]*?)<\/style>/g)].flatMap(m => deadPhoneRules(m[1]).map(d => `${file} ${d}`)))
    expect(Object.keys(files).length).toBeGreaterThan(50)
    expect(found).toEqual([])
  })
})
