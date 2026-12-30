import { describe, it, expect } from 'vitest'
import { readFileSync, readdirSync } from 'node:fs'
import { join } from 'node:path'

/**
 * 운영 빌드의 Vue 엔 템플릿 컴파일러가 없다(runtime-only) — 컴포넌트를 `template: '…'` 문자열로 적으면 화면에 아무것도 안 그려지고
 * 경고는 개발 서버에서만 뜬다. vitest 는 컴파일러가 든 Vue 를 써서 화면 시험으로는 잡히지 않는다(2026-12-30, 마법의 공식 표의
 * 점수 고리·정렬 화살표가 만들어진 뒤로 한 번도 보인 적이 없었다). 그래서 소스를 본다.
 */
function sources(dir) {
  return readdirSync(dir, { withFileTypes: true }).flatMap((e) => {
    const p = join(dir, e.name)
    if (e.isDirectory()) return sources(p)
    return /\.(vue|js)$/.test(e.name) && !/\.(test|spec)\.js$/.test(e.name) ? [p] : []
  })
}

describe('컴포넌트 템플릿은 .vue 의 <template> 으로만', () => {
  it('재현: template 문자열로 적은 컴포넌트가 없다 — 운영 화면에서 빈칸이 된다', () => {
    const files = sources(join(process.cwd(), 'src'))
    expect(files.length).toBeGreaterThan(100)   // 훑는 범위가 비면 헛통과다
    expect(files.filter((f) => /\btemplate\s*:\s*[`'"]/.test(readFileSync(f, 'utf8')))).toEqual([])
  })
})
