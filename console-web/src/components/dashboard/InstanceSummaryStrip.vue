<script setup lang="ts">
import { computed } from 'vue'
import { useRouter } from 'vue-router'
import type { InstanceView, LiveMetrics } from '@/api/types'
import { formatBytes, formatNumber, formatPercent, formatUptime } from '@/utils/format'

const props = defineProps<{
  selected?: InstanceView
  live?: LiveMetrics
  firingAlerts: number
  offline: boolean
}>()

const router = useRouter()

const show = (text: string) => (props.offline ? '—' : text)

const memoryRatio = computed(() => {
  const current = props.live
  if (!current || !current.maxMemory) return 0
  return Math.min(1, Math.max(0, current.usedMemory / current.maxMemory))
})

const memoryTone = computed<'normal' | 'warn' | 'danger'>(() => {
  const pct = memoryRatio.value * 100
  if (pct >= 95) return 'danger'
  if (pct >= 70) return 'warn'
  return 'normal'
})
</script>

<template>
  <div class="summary-wrap">
    <section class="identity-card">
      <div class="status-strip">
        <span class="status-item status-primary">
          <span class="dot" :class="(selected?.status ?? 'unknown').toLowerCase()"></span>
          <strong>{{ selected?.name ?? '未选择实例' }}</strong>
        </span>
        <span v-if="selected" class="status-item code-chip mono">{{ selected.host }}:{{ selected.port }}</span>
        <span class="status-item meta-pair">
          <span class="meta-k">版本</span>
          <span class="meta-v mono">{{ live?.version || selected?.version || '—' }}</span>
        </span>
        <span class="status-item meta-pair">
          <span class="meta-k">运行</span>
          <span class="meta-v num">{{ formatUptime(live?.uptimeSeconds) }}</span>
        </span>
        <span class="status-item meta-pair">
          <span class="meta-k">连接</span>
          <span class="meta-v num">{{ live?.connections ?? 0 }} · 活跃 {{ live?.activeRequests ?? 0 }}</span>
        </span>
        <span class="status-item grow"></span>
        <span class="status-item alert-chip" :class="{ 'is-alert': firingAlerts > 0 }">
          <span class="dot" :class="firingAlerts > 0 ? 'down' : 'up'"></span>
          <span class="num">未恢复告警 {{ firingAlerts }} 条</span>
        </span>
      </div>

      <div class="quick-nav">
        <span class="quick-label">快速直达</span>
        <button type="button" class="quick-chip" @click="router.push('/keyspace')">键空间维护</button>
        <button type="button" class="quick-chip" @click="router.push('/terminal')">在线终端</button>
        <button type="button" class="quick-chip" @click="router.push('/slowlog')">慢查询诊断</button>
        <button type="button" class="quick-chip" @click="router.push('/backups')">备份与 Checkpoint</button>
        <button type="button" class="quick-chip" @click="router.push('/alerts')">告警事件</button>
      </div>
    </section>

    <section class="metrics" aria-label="核心运行指标">
      <div class="metric">
        <span class="metric-label">QPS</span>
        <span class="metric-value num">{{ show(formatNumber(live?.qps, 1)) }}</span>
        <span class="metric-hint">{{ offline ? '实例离线' : '近 5 秒均摊' }}</span>
      </div>

      <div class="metric">
        <span class="metric-label">延迟 P95</span>
        <span class="metric-value num">{{ show((live?.p95Millis ?? 0).toFixed(2)) }}<small v-if="!offline">ms</small></span>
        <span class="metric-hint num" v-if="!offline">
          平均 {{ (live?.avgLatencyMs ?? 0).toFixed(2) }} · P99 {{ (live?.p99Millis ?? 0).toFixed(2) }} ms
        </span>
        <span class="metric-hint" v-else>实例离线</span>
      </div>

      <div class="metric">
        <span class="metric-label">键总数</span>
        <span class="metric-value num">{{ show(formatNumber(live?.totalKeys)) }}</span>
        <span class="metric-hint">db0 键空间</span>
      </div>

      <div class="metric">
        <span class="metric-label">引擎内存</span>
        <span class="metric-value num">{{ show(formatBytes(live?.usedMemory)) }}</span>
        <div v-if="!offline" class="mini-meter" aria-hidden="true">
          <div
            class="mini-meter-fill"
            :class="'is-' + memoryTone"
            :style="{ width: (memoryRatio * 100).toFixed(1) + '%' }"
          ></div>
        </div>
        <span class="metric-hint num">{{ offline ? '实例离线' : '水位 ' + formatPercent(memoryRatio) }}</span>
      </div>

      <div class="metric">
        <span class="metric-label">JVM 堆</span>
        <span class="metric-value num">{{ show(formatBytes(live?.usedMemoryJvm)) }}</span>
        <span class="metric-hint num">{{ offline ? '实例离线' : '上限 ' + formatBytes(live?.maxJvmHeap) }}</span>
      </div>

      <div class="metric" :class="{ warn: (live?.errors ?? 0) > 0 }">
        <span class="metric-label">错误计数</span>
        <span class="metric-value num">{{ show(formatNumber(live?.errors)) }}</span>
        <span class="metric-hint">累计命令错误</span>
      </div>
    </section>
  </div>
</template>

<style scoped>
.summary-wrap {
  display: flex;
  flex-direction: column;
  gap: 14px;
  margin-bottom: 18px;
}

/* ---------- 实例身份条卡片 ---------- */

.identity-card {
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: var(--radius);
  box-shadow: var(--shadow-card);
  overflow: hidden;
}

.status-strip {
  display: flex;
  align-items: center;
  gap: 16px;
  padding: 12px 16px;
  font-size: var(--text-sm);
  color: var(--text-2);
  flex-wrap: wrap;
}

.status-item {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  white-space: nowrap;
}

.status-primary strong {
  font-size: var(--text-base);
  font-weight: 600;
  letter-spacing: -0.01em;
  color: var(--text);
}

.meta-pair {
  gap: 5px;
}

.meta-k {
  color: var(--text-3);
  font-size: var(--text-xs);
}

.meta-v {
  color: var(--text-1);
  font-weight: 500;
}

.grow {
  flex: 1;
}

.alert-chip {
  height: 22px;
  padding: 0 9px;
  border-radius: var(--radius-pill);
  border: 1px solid var(--line-soft);
  background: var(--surface-2);
  font-size: var(--text-xs);
  font-weight: 500;
  color: var(--text-2);
}

.alert-chip.is-alert {
  background: var(--danger-soft);
  border-color: var(--danger-line);
  color: var(--danger);
  font-weight: 600;
}

.dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--text-4);
  flex: none;
}

.dot.up {
  background: var(--success);
  box-shadow: 0 0 0 2px var(--success-soft);
}

.dot.down {
  background: var(--danger);
  box-shadow: 0 0 0 2px var(--danger-soft);
}

/* ---------- 快速直达栏 ---------- */

.quick-nav {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
  padding: 9px 16px;
  background: var(--surface-2);
  border-top: 1px solid var(--line-soft);
}

.quick-label {
  font-size: var(--text-xs);
  font-weight: 600;
  color: var(--text-3);
  letter-spacing: 0.04em;
  text-transform: uppercase;
  margin-right: 4px;
}

.quick-chip {
  height: 24px;
  padding: 0 10px;
  border: 1px solid var(--line);
  border-radius: var(--radius-sm);
  background: var(--surface);
  color: var(--text-2);
  font-size: var(--text-xs);
  font-weight: 500;
  cursor: pointer;
  box-shadow: var(--shadow-card);
  transition: border-color var(--dur) var(--ease), color var(--dur) var(--ease),
    background-color var(--dur) var(--ease);
}

.quick-chip:hover {
  border-color: var(--accent-line);
  background: var(--accent-soft);
  color: var(--accent);
}

/* ---------- 6 宫格 KPI 卡片 ---------- */

.metrics {
  display: grid;
  grid-template-columns: repeat(6, minmax(0, 1fr));
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: var(--radius);
  box-shadow: var(--shadow-card);
  overflow: hidden;
}

.metric {
  position: relative;
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 15px 18px 14px;
  border-left: 1px solid var(--line-soft);
  min-width: 0;
  transition: background-color var(--dur) var(--ease);
}

.metric:first-child {
  border-left: none;
}

.metric:hover {
  background: var(--surface-2);
}

.metric-label {
  font-size: var(--text-xs);
  font-weight: 600;
  letter-spacing: 0.04em;
  text-transform: uppercase;
  color: var(--text-3);
}

.metric-value {
  font-size: 24px;
  font-weight: 600;
  letter-spacing: -0.025em;
  color: var(--text);
  line-height: 1.2;
}

.metric-value small {
  margin-left: 3px;
  font-size: 12px;
  font-weight: 500;
  color: var(--text-3);
}

.metric-hint {
  font-size: var(--text-xs);
  color: var(--text-3);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.mini-meter {
  height: 4px;
  margin: 2px 0 1px;
  border-radius: var(--radius-pill);
  background: var(--surface-3);
  overflow: hidden;
}

.mini-meter-fill {
  height: 100%;
  border-radius: var(--radius-pill);
  background: var(--tier-cold);
  transition: width 0.24s var(--ease);
}

.mini-meter-fill.is-warn {
  background: var(--tier-hot);
}

.mini-meter-fill.is-danger {
  background: var(--danger);
}

.metric.warn::before {
  content: '';
  position: absolute;
  top: 0;
  left: 0;
  right: 0;
  height: 2px;
  background: var(--danger);
}

.metric.warn .metric-value {
  color: var(--danger);
}

@media (max-width: 1280px) {
  .metrics {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }

  .metric:nth-child(4) {
    border-left: none;
  }

  .metric:nth-child(n + 4) {
    border-top: 1px solid var(--line-soft);
  }
}

@media (max-width: 720px) {
  .metrics {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .metric:nth-child(odd) {
    border-left: none;
  }

  .metric:nth-child(n + 3) {
    border-top: 1px solid var(--line-soft);
  }
}
</style>
