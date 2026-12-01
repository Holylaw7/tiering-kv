import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import {
  areaGradient,
  buildTkvEchartsTheme,
  CHART_COLOR_FALLBACKS,
  CHART_COLORS,
  CHART_PALETTE,
  CHART_TOKEN_MAP,
  ensureTkvChartTheme,
  niceAxisMax,
  resetChartThemeRegistration,
  resolveChartColors,
  TKV_CHART_THEME_NAME,
  type ChartColorKey
} from './chartTheme'

function parseCssTokens(css: string): Record<string, string> {
  const out: Record<string, string> = {}
  for (const match of css.matchAll(/(--[a-z0-9-]+)\s*:\s*([^;]+);/g)) {
    out[match[1]] = match[2].trim()
  }
  return out
}

describe('chartTheme', () => {
  beforeEach(() => {
    resetChartThemeRegistration()
  })

  it('keeps CHART_COLOR_FALLBACKS 100% synchronized with src/styles/tokens.css', () => {
    const tokensPath = resolve(__dirname, '../styles/tokens.css')
    const tokens = parseCssTokens(readFileSync(tokensPath, 'utf8'))

    for (const key of Object.keys(CHART_TOKEN_MAP) as ChartColorKey[]) {
      const cssVar = CHART_TOKEN_MAP[key]
      expect(tokens[cssVar], `missing ${cssVar} in tokens.css`).toBeTruthy()
      expect(CHART_COLOR_FALLBACKS[key], `drift between chartTheme.${key} and ${cssVar}`).toBe(
        tokens[cssVar]
      )
    }
  })

  it('resolves live CSS custom properties via getComputedStyle when present and falls back otherwise', () => {
    const fakeEl = document.createElement('div')
    const spy = vi.spyOn(window, 'getComputedStyle').mockReturnValue({
      getPropertyValue: (name: string) => (name === '--accent' ? ' #123456 ' : '')
    } as CSSStyleDeclaration)

    try {
      const resolved = resolveChartColors(fakeEl)
      expect(resolved.accent).toBe('#123456')
      expect(resolved.hot).toBe(CHART_COLOR_FALLBACKS.hot)

      const theme = buildTkvEchartsTheme(resolved)
      expect((theme.color as string[])[0]).toBe('#123456')
    } finally {
      spy.mockRestore()
    }
  })

  it('registers tkv theme idempotently once per lifecycle', () => {
    const registerFn = vi.fn()
    expect(ensureTkvChartTheme(registerFn)).toBe(TKV_CHART_THEME_NAME)
    expect(ensureTkvChartTheme(registerFn)).toBe(TKV_CHART_THEME_NAME)
    expect(registerFn).toHaveBeenCalledTimes(1)
    expect(registerFn).toHaveBeenCalledWith('tkv', expect.objectContaining({ backgroundColor: 'transparent' }))
    expect(CHART_PALETTE[0]).toBe(CHART_COLORS.accent)
  })

  it('builds linear area gradients for valid hex colors and falls back safely for invalid input', () => {
    const blue = areaGradient('#2b5fd9', 0.15)
    expect(blue.type).toBe('linear')
    expect(blue.colorStops[0].color).toBe('rgba(43,95,217,0.15)')
    expect(blue.colorStops[1].color).toBe('rgba(43,95,217,0)')

    const fallback = areaGradient('not-hex')
    expect(fallback.colorStops[0].color).toBe('rgba(43,95,217,0.12)')
    expect(fallback.colorStops[1].color).toBe('rgba(43,95,217,0)')
  })

  it('computes clean 1/2/5/10 rounded axis maxima and returns undefined for empty or non-positive series', () => {
    expect(niceAxisMax([])).toBeUndefined()
    expect(niceAxisMax([0, -2])).toBeUndefined()
    expect(niceAxisMax([0.8])).toBe(1)
    expect(niceAxisMax([1.5])).toBe(2)
    expect(niceAxisMax([4.2])).toBe(5)
    expect(niceAxisMax([7.5])).toBe(10)
    expect(niceAxisMax([0.869565])).toBe(1)
  })
})
