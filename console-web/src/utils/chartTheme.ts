/**
 * Tiering-KV 控制台统一 ECharts 暖调现代工程主题（Stitch Scheme B · 运行时读取 CSS 令牌）。
 *
 * 与 src/styles/tokens.css 保持单源一致：
 *   - 浏览器环境通过 getComputedStyle(document.documentElement) 动态读取 CSS 变量；
 *   - SSR / 测试环境回退至 CHART_COLOR_FALLBACKS，且由 Vitest 单测强制校验二者与 tokens.css 逐项一致；
 *   - 坐标轴与图例统一采用标准无衬线字体（CHART_FONT_SANS），彻底去除代码等宽体与斜杠零。
 */

export const TKV_CHART_THEME_NAME = 'tkv'

export const CHART_TOKEN_MAP = {
  accent: '--accent',
  cold: '--tier-cold',
  hot: '--tier-hot',
  cache: '--tier-cache',
  success: '--success',
  warn: '--warn',
  danger: '--danger',
  terracotta: '--metric-terracotta',
  indigo: '--metric-indigo',
  text: '--text-1',
  textSecondary: '--text-2',
  textMuted: '--text-3',
  axisLine: '--line',
  splitLine: '--line-soft',
  surface: '--surface',
  pointer: '--line-strong',
  ttlNone: '--chart-ttl-none',
  ttlShort: '--chart-ttl-short',
  ttlMid: '--chart-ttl-mid',
  ttlLong: '--chart-ttl-long'
} as const

export type ChartColorKey = keyof typeof CHART_TOKEN_MAP

export const CHART_COLOR_FALLBACKS: Record<ChartColorKey, string> = {
  accent: '#2563eb',
  cold: '#2563eb',
  hot: '#d97706',
  cache: '#059669',
  success: '#047857',
  warn: '#9a440a',
  danger: '#be2a25',
  terracotta: '#c2410c',
  indigo: '#4338ca',
  text: '#1c1917',
  textSecondary: '#57534e',
  textMuted: '#615c56',
  axisLine: '#e7e5e4',
  splitLine: '#f0efea',
  surface: '#ffffff',
  pointer: '#d6d3d1',
  ttlNone: '#57534e',
  ttlShort: '#93c5fd',
  ttlMid: '#4f46e5',
  ttlLong: '#2563eb'
}

/** 运行时从根元素 CSS 自定义属性解析图表色板；未挂载样式表时回退至静态默认令牌 */
export function resolveChartColors(root?: Element | null): Record<ChartColorKey, string> {
  const target = root ?? (typeof document !== 'undefined' ? document.documentElement : null)
  const style =
    target && typeof window !== 'undefined' && typeof window.getComputedStyle === 'function'
      ? window.getComputedStyle(target)
      : null

  const resolved = { ...CHART_COLOR_FALLBACKS }
  if (!style) return resolved

  for (const key of Object.keys(CHART_TOKEN_MAP) as ChartColorKey[]) {
    const value = style.getPropertyValue(CHART_TOKEN_MAP[key]).trim()
    if (value) {
      resolved[key] = value
    }
  }
  return resolved
}

export const CHART_COLORS: Readonly<Record<ChartColorKey, string>> = resolveChartColors()

export const CHART_PALETTE = [
  CHART_COLORS.accent,
  CHART_COLORS.success,
  CHART_COLORS.hot,
  CHART_COLORS.terracotta,
  CHART_COLORS.indigo,
  CHART_COLORS.danger,
  '#0284c7'
] as const

export const CHART_FONT_SANS =
  "Inter, -apple-system, BlinkMacSystemFont, 'PingFang SC', 'Microsoft YaHei UI', 'Microsoft YaHei', 'Segoe UI', 'Noto Sans SC', sans-serif"

export const CHART_FONT_MONO =
  "'JetBrains Mono', 'SF Mono', ui-monospace, Menlo, Consolas, monospace"

export const CHART_AXIS_LABEL = {
  fontSize: 12,
  fontFamily: CHART_FONT_SANS,
  color: CHART_COLORS.textMuted,
  hideOverlap: true
} as const

export const CHART_AXIS_LINE = {
  lineStyle: { color: CHART_COLORS.axisLine, width: 1 }
} as const

export const CHART_SPLIT_LINE = {
  lineStyle: { color: CHART_COLORS.splitLine, type: 'dashed' as const, width: 1 }
} as const

export const CHART_TOOLTIP = {
  trigger: 'axis' as const,
  backgroundColor: CHART_COLORS.surface,
  borderColor: CHART_COLORS.axisLine,
  borderWidth: 1,
  padding: [10, 14] as number[],
  textStyle: {
    color: CHART_COLORS.text,
    fontSize: 12,
    fontFamily: CHART_FONT_SANS
  },
  axisPointer: {
    lineStyle: {
      color: CHART_COLORS.pointer,
      width: 1,
      type: 'dashed' as const
    }
  },
  extraCssText:
    'box-shadow: 0 2px 6px rgba(28,25,23,.05), 0 12px 28px -6px rgba(28,25,23,.12); border-radius: 10px;'
}

export const CHART_LEGEND = {
  top: 0,
  right: 4,
  icon: 'circle',
  itemWidth: 8,
  itemHeight: 8,
  itemGap: 16,
  textStyle: {
    color: CHART_COLORS.textSecondary,
    fontSize: 12,
    fontFamily: CHART_FONT_SANS
  }
} as const

/** 基于当前解析色板生成 ECharts 主题配置 */
export function buildTkvEchartsTheme(
  colors: Readonly<Record<ChartColorKey, string>> = resolveChartColors()
): Record<string, unknown> {
  return {
    color: [
      colors.accent,
      colors.success,
      colors.hot,
      colors.terracotta,
      colors.indigo,
      colors.danger,
      '#0284c7'
    ],
    backgroundColor: 'transparent',
    textStyle: {
      color: colors.text,
      fontFamily: CHART_FONT_SANS
    },
    title: {
      textStyle: { color: colors.text, fontWeight: 600, fontSize: 14 },
      subtextStyle: { color: colors.textMuted, fontSize: 12 }
    },
    line: {
      smooth: 0.35,
      symbol: 'circle',
      symbolSize: 6,
      lineStyle: { width: 2 }
    },
    bar: {
      itemStyle: { borderRadius: [6, 6, 0, 0] }
    },
    categoryAxis: {
      axisLine: { show: true, lineStyle: { color: colors.axisLine } },
      axisTick: { show: false },
      axisLabel: { color: colors.textMuted, fontSize: 12, fontFamily: CHART_FONT_SANS },
      splitLine: { show: false }
    },
    valueAxis: {
      axisLine: { show: false },
      axisTick: { show: false },
      axisLabel: { color: colors.textMuted, fontSize: 12, fontFamily: CHART_FONT_SANS },
      splitLine: { show: true, lineStyle: { color: colors.splitLine, type: 'dashed' } }
    },
    legend: {
      textStyle: { color: colors.textSecondary, fontSize: 12, fontFamily: CHART_FONT_SANS }
    },
    tooltip: {
      backgroundColor: colors.surface,
      borderColor: colors.axisLine,
      borderWidth: 1,
      textStyle: { color: colors.text, fontSize: 12, fontFamily: CHART_FONT_SANS }
    }
  }
}

/** ECharts registerTheme('tkv', ...) 预设，兜底所有未显式声明样式的图表组件 */
export const TKV_ECHARTS_THEME: Record<string, unknown> = buildTkvEchartsTheme(CHART_COLORS)

let themeRegistered = false

/** 幂等注册统一浅色主题（避免重复注册开销），测试可通过 resetChartThemeRegistration 复位 */
export function ensureTkvChartTheme(
  registerFn: (name: string, theme: Record<string, unknown>) => void
): string {
  if (!themeRegistered) {
    registerFn(TKV_CHART_THEME_NAME, buildTkvEchartsTheme(resolveChartColors()))
    themeRegistered = true
  }
  return TKV_CHART_THEME_NAME
}

/** 测试辅助：复位主题注册标记 */
export function resetChartThemeRegistration(): void {
  themeRegistered = false
}

/** 将 #rrggbb 转为低饱和垂直区域填充渐变 */
export function areaGradient(hex: string, topOpacity = 0.14) {
  const clean = hex.replace('#', '')
  const r = parseInt(clean.slice(0, 2), 16)
  const g = parseInt(clean.slice(2, 4), 16)
  const b = parseInt(clean.slice(4, 6), 16)
  const valid = !Number.isNaN(r) && !Number.isNaN(g) && !Number.isNaN(b)
  const top = valid ? `rgba(${r},${g},${b},${topOpacity})` : 'rgba(43,95,217,0.12)'
  const bottom = valid ? `rgba(${r},${g},${b},0)` : 'rgba(43,95,217,0)'
  return {
    type: 'linear' as const,
    x: 0,
    y: 0,
    x2: 0,
    y2: 1,
    colorStops: [
      { offset: 0, color: top },
      { offset: 1, color: bottom }
    ]
  }
}

/** 按 1 / 2 / 5 / 10 刻度对齐纵轴上限，避免折线贴顶或刻度琐碎 */
export function niceAxisMax(values: number[]): number | undefined {
  const max = Math.max(...values, 0)
  if (!Number.isFinite(max) || max <= 0) return undefined
  const target = max * 1.15
  const magnitude = Math.pow(10, Math.floor(Math.log10(target)))
  const normalized = target / magnitude
  const step = normalized <= 1 ? 1 : normalized <= 2 ? 2 : normalized <= 5 ? 5 : 10
  return step * magnitude
}
