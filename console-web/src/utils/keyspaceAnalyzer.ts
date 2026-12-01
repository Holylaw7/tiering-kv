/** 键空间诊断纯函数工具（v6.4.0 D2）：大键尺寸格式化与统一浅色主题 ECharts 柱图构建。 */
import type { EChartsOption } from 'echarts'
import type { PrefixStat, TtlDistribution } from '@/api/types'
import {
  CHART_AXIS_LABEL,
  CHART_AXIS_LINE,
  CHART_COLORS,
  CHART_SPLIT_LINE,
  CHART_TOOLTIP
} from './chartTheme'
import { formatBytes } from './format'

export function formatBigKeySize(sizeUnits: number, unitLabel: string): string {
  if (unitLabel === 'bytes') {
    return formatBytes(sizeUnits)
  }
  return `${sizeUnits.toLocaleString('zh-CN')} ${unitLabel}`
}

export function buildPrefixChartOption(prefixes: PrefixStat[]): EChartsOption {
  const ordered = [...prefixes].slice(0, 10).reverse()
  return {
    backgroundColor: 'transparent',
    tooltip: { ...CHART_TOOLTIP, axisPointer: { type: 'shadow' } },
    grid: { left: 112, right: 24, top: 12, bottom: 24 },
    xAxis: {
      type: 'value',
      minInterval: 1,
      axisLabel: CHART_AXIS_LABEL,
      splitLine: CHART_SPLIT_LINE,
      axisLine: { show: false }
    },
    yAxis: {
      type: 'category',
      data: ordered.map((p) => p.prefix),
      axisLabel: CHART_AXIS_LABEL,
      axisLine: CHART_AXIS_LINE,
      axisTick: { show: false }
    },
    series: [
      {
        name: '键数',
        type: 'bar',
        data: ordered.map((p) => p.keyCount),
        barMaxWidth: 18,
        itemStyle: { color: CHART_COLORS.accent, borderRadius: [0, 4, 4, 0] }
      }
    ]
  }
}

export function buildTtlChartOption(ttl: TtlDistribution): EChartsOption {
  return {
    backgroundColor: 'transparent',
    tooltip: { ...CHART_TOOLTIP, axisPointer: { type: 'shadow' } },
    grid: { left: 48, right: 16, top: 16, bottom: 30 },
    xAxis: {
      type: 'category',
      data: ['永久未设 TTL', '< 1 小时', '1–24 小时', '> 24 小时'],
      axisLabel: CHART_AXIS_LABEL,
      axisLine: CHART_AXIS_LINE,
      axisTick: { show: false }
    },
    yAxis: {
      type: 'value',
      minInterval: 1,
      axisLabel: CHART_AXIS_LABEL,
      splitLine: CHART_SPLIT_LINE,
      axisLine: { show: false }
    },
    series: [
      {
        name: '键数',
        type: 'bar',
        barMaxWidth: 36,
        itemStyle: { borderRadius: [4, 4, 0, 0] },
        data: [
          { value: ttl.noExpire, itemStyle: { color: CHART_COLORS.ttlNone } },
          { value: ttl.under1h, itemStyle: { color: CHART_COLORS.ttlShort } },
          { value: ttl.between1hAnd24h, itemStyle: { color: CHART_COLORS.ttlMid } },
          { value: ttl.over24h, itemStyle: { color: CHART_COLORS.ttlLong } }
        ]
      }
    ]
  }
}
