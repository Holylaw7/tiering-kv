import { readdirSync, readFileSync, statSync } from 'node:fs'
import { join, relative, resolve } from 'node:path'
import { describe, expect, it } from 'vitest'

const SRC_ROOT = resolve(__dirname, '..')
const TOKENS_CSS = readFileSync(resolve(__dirname, 'tokens.css'), 'utf8')

function walkFiles(dir: string, exts: string[]): string[] {
  const results: string[] = []
  for (const entry of readdirSync(dir)) {
    const full = join(dir, entry)
    const st = statSync(full)
    if (st.isDirectory()) {
      results.push(...walkFiles(full, exts))
    } else if (exts.some((ext) => full.endsWith(ext))) {
      results.push(full)
    }
  }
  return results
}

function parseDefinedTokens(css: string): Record<string, string> {
  const map: Record<string, string> = {}
  for (const m of css.matchAll(/(--[a-z0-9-]+)\s*:\s*([^;]+);/g)) {
    map[m[1]] = m[2].trim()
  }
  return map
}

function relativeLuminance(hex: string): number {
  const [r, g, b] = [1, 3, 5].map((i) => {
    const c = parseInt(hex.slice(i, i + 2), 16) / 255
    return c <= 0.03928 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4)
  })
  return 0.2126 * r + 0.7152 * g + 0.0722 * b
}

function contrastRatio(fgHex: string, bgHex: string): number {
  const l1 = relativeLuminance(fgHex)
  const l2 = relativeLuminance(bgHex)
  return (Math.max(l1, l2) + 0.05) / (Math.min(l1, l2) + 0.05)
}

describe('design system token & accessibility integrity', () => {
  const globalTokens = parseDefinedTokens(TOKENS_CSS)

  it('has zero undefined CSS custom properties across all Vue and CSS files', () => {
    const files = walkFiles(SRC_ROOT, ['.vue', '.css'])
    const unknownRefs: string[] = []

    for (const file of files) {
      const content = readFileSync(file, 'utf8')
      const localDefs = new Set(Object.keys(parseDefinedTokens(content)))
      for (const match of content.matchAll(/var\(\s*(--[a-z0-9-]+)\s*(?:,[^)]+)?\)/g)) {
        const name = match[1]
        if (name.startsWith('--el-')) continue
        if (!(name in globalTokens) && !localDefs.has(name)) {
          unknownRefs.push(`${relative(SRC_ROOT, file)}: ${name}`)
        }
      }
    }

    expect(unknownRefs).toEqual([])
  })

  it('enforces WCAG 2.1 AA contrast (>= 4.5:1) for all semantic, secondary, tier-text, and terminal text pairs', () => {
    const textPairs: Array<[string, string]> = [
      ['--text', '--surface'],
      ['--text-1', '--surface'],
      ['--text-2', '--surface'],
      ['--text-2', '--surface-2'],
      ['--text-2', '--surface-3'],
      ['--text-3', '--surface'],
      ['--text-3', '--surface-2'],
      ['--text-3', '--surface-3'],
      ['--accent', '--surface'],
      ['--accent', '--accent-soft'],
      ['--success', '--surface'],
      ['--success', '--success-soft'],
      ['--text-inverse', '--success'],
      ['--warn', '--surface'],
      ['--warn', '--warn-soft'],
      ['--text-inverse', '--warn'],
      ['--danger', '--surface'],
      ['--danger', '--danger-soft'],
      ['--text-inverse', '--danger'],
      ['--text-inverse', '--ink'],
      ['--tier-hot-text', '--surface'],
      ['--tier-hot-text', '--tier-hot-soft'],
      ['--tier-cold-text', '--surface'],
      ['--tier-cold-text', '--tier-cold-soft'],
      ['--tier-cache-text', '--surface'],
      ['--tier-cache-text', '--tier-cache-soft'],
      ['--term-text', '--term-bg'],
      ['--term-text-strong', '--term-bg'],
      ['--term-text-dim', '--term-surface'],
      ['--term-muted', '--term-bg'],
      ['--term-muted', '--term-surface'],
      ['--term-placeholder', '--term-surface'],
      ['--term-prompt', '--term-bg'],
      ['--term-error', '--term-bg'],
      ['--term-success', '--term-bg']
    ]

    for (const [fg, bg] of textPairs) {
      const fgHex = globalTokens[fg]
      const bgHex = globalTokens[bg]
      expect(fgHex, `missing hex token ${fg}`).toMatch(/^#[0-9a-fA-F]{6}$/)
      expect(bgHex, `missing hex token ${bg}`).toMatch(/^#[0-9a-fA-F]{6}$/)
      const ratio = contrastRatio(fgHex, bgHex)
      expect(ratio, `${fg} (${fgHex}) on ${bg} (${bgHex}) = ${ratio.toFixed(2)}:1`).toBeGreaterThanOrEqual(4.5)
    }
  })

  it('enforces a 12px minimum typography floor across tokens and styles', () => {
    const files = walkFiles(SRC_ROOT, ['.vue', '.css'])
    const sub12: string[] = []

    for (const file of files) {
      const content = readFileSync(file, 'utf8')
      for (const m of content.matchAll(/font-size\s*:\s*(\d+(?:\.\d+)?)px/g)) {
        const px = parseFloat(m[1])
        if (px < 12) {
          sub12.push(`${relative(SRC_ROOT, file)}: ${m[0]}`)
        }
      }
      for (const m of content.matchAll(/--(?:el-font-size-[a-z-]+|text-(?:xs|sm|base|md|lg|xl|2xl))\s*:\s*(\d+(?:\.\d+)?)px/g)) {
        const px = parseFloat(m[1])
        if (px < 12) {
          sub12.push(`${relative(SRC_ROOT, file)}: ${m[0]}`)
        }
      }
    }

    expect(sub12).toEqual([])
  })
})
