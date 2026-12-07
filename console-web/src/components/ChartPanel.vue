<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import * as echarts from 'echarts/core'
import { BarChart, LineChart } from 'echarts/charts'
import { GridComponent, LegendComponent, TooltipComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import type { EChartsOption } from 'echarts'
import { ensureTkvChartTheme } from '@/utils/chartTheme'
import { observeElementResize } from '@/utils/resizeObserver'

echarts.use([LineChart, BarChart, GridComponent, TooltipComponent, LegendComponent, CanvasRenderer])

const props = defineProps<{
  title?: string
  hint?: string
  option: EChartsOption
  height?: string
}>()

const container = ref<HTMLDivElement | null>(null)
let chart: echarts.ECharts | null = null
let stopResizeObserver: (() => void) | null = null

function render() {
  if (!chart) return
  chart.setOption(props.option, true)
}

onMounted(() => {
  if (container.value) {
    const themeName = ensureTkvChartTheme((name, theme) => echarts.registerTheme(name, theme))
    chart = echarts.init(container.value, themeName, { renderer: 'canvas' })
    render()
    stopResizeObserver = observeElementResize(container.value, () => chart?.resize(), 50)
  }
})

// O4-B：调用侧 computed 返回新 option 引用，使用浅监听避免大对象深度递归比对
watch(() => props.option, render)

onBeforeUnmount(() => {
  stopResizeObserver?.()
  stopResizeObserver = null
  chart?.dispose()
  chart = null
})
</script>

<template>
  <section class="panel chart">
    <header class="head">
      <div class="head-left">
        <h3 class="title">{{ title }}</h3>
        <span v-if="hint" class="hint num">{{ hint }}</span>
      </div>
      <div class="head-extra">
        <slot name="extra" />
      </div>
    </header>
    <div ref="container" class="canvas" :style="{ height: height || '240px' }"></div>
  </section>
</template>

<style scoped>
.chart {
  padding: 20px 22px 14px;
  transition: box-shadow 0.2s var(--ease), transform 0.2s var(--ease);
}

.chart:hover {
  box-shadow: var(--shadow-raised);
}

.head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 12px;
}

.head-left {
  display: flex;
  align-items: baseline;
  gap: 10px;
  min-width: 0;
  flex-wrap: wrap;
}

.head-extra:empty {
  display: none;
}

.title {
  margin: 0;
  font-size: var(--text-md);
  font-weight: 600;
  letter-spacing: -0.01em;
  color: var(--text);
}

.hint {
  font-size: var(--text-xs);
  color: var(--text-3);
}

.canvas {
  width: 100%;
}
</style>
