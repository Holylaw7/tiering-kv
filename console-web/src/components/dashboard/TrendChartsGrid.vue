<script setup lang="ts">
import { computed } from 'vue'
import type { LiveMetrics, TrendPoint } from '@/api/types'
import { formatBytes } from '@/utils/format'
import {
  areaGradient,
  CHART_AXIS_LABEL,
  CHART_AXIS_LINE,
  CHART_COLORS,
  CHART_LEGEND,
  CHART_SPLIT_LINE,
  CHART_TOOLTIP,
  niceAxisMax
} from '@/utils/chartTheme'
import ChartPanel from '@/components/ChartPanel.vue'

const props = defineProps<{
  trends: TrendPoint[]
  live?: LiveMetrics
  offline: boolean
}>()

const times = computed(() => props.trends.map((item) => item.time.slice(11, 19)))

const qpsOption = computed<Record<string, unknown>>(() => ({
  backgroundColor: 'transparent',
  grid: { left: 56, right: 16, top: 16, bottom: 26 },
  tooltip: CHART_TOOLTIP,
  xAxis: {
    type: 'category',
    data: times.value,
    boundaryGap: false,
    axisLabel: CHART_AXIS_LABEL,
    axisLine: CHART_AXIS_LINE,
    axisTick: { show: false }
  },
  yAxis: {
    type: 'value',
    max: niceAxisMax(props.trends.map((item) => Number(item.qps.toFixed(2)))),
    axisLabel: CHART_AXIS_LABEL,
    splitLine: CHART_SPLIT_LINE,
    axisLine: { show: false }
  },
  series: [
    {
      name: 'QPS',
      type: 'line',
      smooth: 0.35,
      showSymbol: false,
      data: props.trends.map((item) => Number(item.qps.toFixed(2))),
      lineStyle: { width: 2.2, color: CHART_COLORS.accent },
      itemStyle: { color: CHART_COLORS.accent },
      areaStyle: { color: areaGradient(CHART_COLORS.accent, 0.14) }
    }
  ]
}))

const latencyOption = computed<Record<string, unknown>>(() => ({
  backgroundColor: 'transparent',
  grid: { left: 48, right: 16, top: 16, bottom: 26 },
  tooltip: { ...CHART_TOOLTIP, valueFormatter: (value: number) => Number(value).toFixed(3) + ' ms' },
  xAxis: {
    type: 'category',
    data: times.value,
    boundaryGap: false,
    axisLabel: CHART_AXIS_LABEL,
    axisLine: CHART_AXIS_LINE,
    axisTick: { show: false }
  },
  yAxis: {
    type: 'value',
    max: niceAxisMax(props.trends.map((item) => Number(item.avgLatencyMs.toFixed(3)))),
    axisLabel: { ...CHART_AXIS_LABEL, formatter: (value: number) => Number(value).toFixed(2) },
    splitLine: CHART_SPLIT_LINE,
    axisLine: { show: false }
  },
  series: [
    {
      name: '平均延迟',
      type: 'line',
      smooth: 0.35,
      showSymbol: false,
      data: props.trends.map((item) => Number(item.avgLatencyMs.toFixed(3))),
      lineStyle: { width: 2.2, color: CHART_COLORS.success },
      itemStyle: { color: CHART_COLORS.success },
      areaStyle: { color: areaGradient(CHART_COLORS.success, 0.14) }
    }
  ]
}))

const memoryOption = computed<Record<string, unknown>>(() => ({
  backgroundColor: 'transparent',
  grid: { left: 66, right: 56, top: 32, bottom: 26 },
  tooltip: CHART_TOOLTIP,
  legend: CHART_LEGEND,
  xAxis: {
    type: 'category',
    data: times.value,
    boundaryGap: false,
    axisLabel: CHART_AXIS_LABEL,
    axisLine: CHART_AXIS_LINE,
    axisTick: { show: false }
  },
  yAxis: [
    {
      type: 'value',
      axisLabel: { ...CHART_AXIS_LABEL, formatter: (value: number) => formatBytes(value) },
      splitLine: CHART_SPLIT_LINE,
      axisLine: { show: false }
    },
    { type: 'value', axisLabel: CHART_AXIS_LABEL, splitLine: { show: false }, axisLine: { show: false } }
  ],
  series: [
    {
      name: '已用内存',
      type: 'line',
      smooth: 0.35,
      showSymbol: false,
      data: props.trends.map((item) => item.usedMemory),
      lineStyle: { width: 2.2, color: CHART_COLORS.hot },
      itemStyle: { color: CHART_COLORS.hot },
      areaStyle: { color: areaGradient(CHART_COLORS.hot, 0.14) }
    },
    {
      name: '键总数',
      type: 'line',
      yAxisIndex: 1,
      smooth: 0.35,
      showSymbol: false,
      data: props.trends.map((item) => item.totalKeys),
      lineStyle: { width: 2, color: CHART_COLORS.indigo, type: 'dashed' },
      itemStyle: { color: CHART_COLORS.indigo }
    }
  ]
}))

const activityOption = computed<Record<string, unknown>>(() => ({
  backgroundColor: 'transparent',
  grid: { left: 48, right: 46, top: 44, bottom: 26 },
  tooltip: CHART_TOOLTIP,
  legend: { ...CHART_LEGEND, top: 0, left: 'center', right: undefined },
  xAxis: {
    type: 'category',
    data: times.value,
    boundaryGap: false,
    axisLabel: CHART_AXIS_LABEL,
    axisLine: CHART_AXIS_LINE,
    axisTick: { show: false }
  },
  yAxis: [
    {
      type: 'value',
      name: '连接',
      nameGap: 12,
      nameTextStyle: { color: CHART_COLORS.textMuted, fontSize: 12, align: 'left' },
      minInterval: 1,
      axisLabel: CHART_AXIS_LABEL,
      splitLine: CHART_SPLIT_LINE,
      axisLine: { show: false }
    },
    {
      type: 'value',
      name: '错误',
      nameGap: 12,
      nameTextStyle: { color: CHART_COLORS.textMuted, fontSize: 12, align: 'right' },
      minInterval: 1,
      axisLabel: CHART_AXIS_LABEL,
      splitLine: { show: false },
      axisLine: { show: false }
    }
  ],
  series: [
    {
      name: '活跃连接',
      type: 'line',
      smooth: 0.35,
      showSymbol: false,
      data: props.trends.map((item) => item.connections),
      lineStyle: { width: 2.2, color: CHART_COLORS.terracotta },
      itemStyle: { color: CHART_COLORS.terracotta },
      areaStyle: { color: areaGradient(CHART_COLORS.terracotta, 0.13) }
    },
    {
      name: '累计错误',
      type: 'line',
      yAxisIndex: 1,
      smooth: false,
      showSymbol: false,
      data: props.trends.map((item) => item.errors),
      lineStyle: { width: 2, color: CHART_COLORS.danger },
      itemStyle: { color: CHART_COLORS.danger }
    }
  ]
}))
</script>

<template>
  <div class="charts">
    <ChartPanel title="吞吐趋势" hint="QPS (ops/s)" :option="qpsOption" />
    <ChartPanel
      title="响应延迟趋势"
      :hint="
        offline
          ? '平均耗时 (ms)'
          : `P50 ${(live?.p50Millis ?? 0).toFixed(2)} · P95 ${(live?.p95Millis ?? 0).toFixed(2)} · Max ${(live?.latencyMaxMillis ?? 0).toFixed(2)} ms`
      "
      :option="latencyOption"
    />
    <ChartPanel title="内存水位与键空间" hint="已用内存 / 键总数" :option="memoryOption" />
    <ChartPanel title="活跃连接与错误" hint="连接数 / 累计错误" :option="activityOption" />
  </div>
</template>

<style scoped>
.charts {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 16px;
  margin-bottom: 20px;
}

@media (max-width: 1100px) {
  .charts {
    grid-template-columns: 1fr;
  }
}
</style>
