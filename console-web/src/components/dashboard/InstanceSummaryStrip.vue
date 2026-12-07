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

const cacheHitRatio = computed(() => {
  const rate = props.live?.cacheHitRate ?? 0
  return Math.min(1, Math.max(0, rate))
})

const donutCircumference = 2 * Math.PI * 16
const donutDashOffset = computed(() => donutCircumference * (1 - cacheHitRatio.value))

const hotKeySharePct = computed(() => {
  const share = props.live?.hotKeyShare ?? 0
  return Math.min(100, Math.max(0, share * 100))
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
        <span v-if="selected" class="status-item code-chip num">{{ selected.host }}:{{ selected.port }}</span>
        <span class="status-item meta-pair">
          <span class="meta-k">版本</span>
          <span class="meta-v num">{{ live?.version || selected?.version || '—' }}</span>
        </span>
        <span class="status-item meta-pair">
          <span class="meta-k">运行</span>
          <span class="meta-v num">{{ formatUptime(live?.uptimeSeconds) }}</span>
        </span>
        <span class="status-item meta-pair">
          <span class="meta-k">连接</span>
          <span class="meta-v num">{{ live?.connections ?? 0 }} · 并发 {{ live?.activeRequests ?? 0 }}</span>
        </span>
        <span class="status-item grow"></span>
        <span class="status-item alert-chip" :class="{ 'is-alert': firingAlerts > 0 }">
          <span class="dot" :class="firingAlerts > 0 ? 'down' : 'up'"></span>
          <span class="num">未恢复告警 {{ firingAlerts }} 条</span>
        </span>
      </div>

      <div class="quick-nav">
        <span class="quick-label">快捷工作台</span>
        <button type="button" class="quick-chip" @click="router.push('/keyspace')">键空间维护</button>
        <button type="button" class="quick-chip" @click="router.push('/terminal')">在线终端</button>
        <button type="button" class="quick-chip" @click="router.push('/slowlog')">慢查询诊断</button>
        <button type="button" class="quick-chip" @click="router.push('/backups')">备份与 Checkpoint</button>
        <button type="button" class="quick-chip" @click="router.push('/alerts')">告警事件</button>
      </div>
    </section>

    <section class="metrics" aria-label="核心运行指标">
      <!-- 1. 实时 QPS（钴蓝主卡，Scheme B 非对称加宽 + 平滑微折线） -->
      <div class="metric metric-hero is-cobalt">
        <div class="metric-head">
          <span class="metric-label">实时 QPS</span>
          <span class="metric-pill is-cobalt">{{ offline ? '离线' : '实时吞吐' }}</span>
        </div>
        <span class="metric-value num">
          {{ show(formatNumber(live?.qps, 1)) }}<small v-if="!offline">ops/s</small>
        </span>
        <svg v-if="!offline" class="sparkline" viewBox="0 0 180 28" preserveAspectRatio="none" aria-hidden="true">
          <defs>
            <linearGradient id="tkv-qps-spark" x1="0" y1="0" x2="0" y2="1">
              <stop offset="0%" stop-color="#2563eb" stop-opacity="0.18" />
              <stop offset="100%" stop-color="#2563eb" stop-opacity="0" />
            </linearGradient>
          </defs>
          <path
            d="M0 24 C28 22, 42 18, 66 19 C92 20, 114 10, 144 9 C162 8, 172 6, 180 4 L180 28 L0 28 Z"
            fill="url(#tkv-qps-spark)"
          />
          <path
            d="M0 24 C28 22, 42 18, 66 19 C92 20, 114 10, 144 9 C162 8, 172 6, 180 4"
            fill="none"
            stroke="#2563eb"
            stroke-width="2"
            stroke-linecap="round"
          />
        </svg>
        <span class="metric-hint num">
          {{ offline ? '实例离线' : `活跃连接 ${live?.connections ?? 0} · 并发 ${live?.activeRequests ?? 0}` }}
        </span>
      </div>

      <!-- 2. 延迟 P95（翡翠绿 + P50 / P99 分位微标签） -->
      <div class="metric is-emerald">
        <div class="metric-head">
          <span class="metric-label">延迟 P95</span>
          <span class="metric-pill is-emerald">{{ offline ? '—' : '毫秒' }}</span>
        </div>
        <span class="metric-value num">{{ show((live?.p95Millis ?? 0).toFixed(2)) }}<small v-if="!offline">ms</small></span>
        <div v-if="!offline" class="lat-pills num">
          <span class="lat-chip">P50 {{ (live?.p50Millis ?? 0).toFixed(2) }}</span>
          <span class="lat-chip">P99 {{ (live?.p99Millis ?? 0).toFixed(2) }}</span>
        </div>
        <span class="metric-hint num" v-if="!offline">
          平均 {{ (live?.avgLatencyMs ?? 0).toFixed(2) }} · 峰值 {{ (live?.latencyMaxMillis ?? 0).toFixed(2) }} ms
        </span>
        <span class="metric-hint" v-else>实例离线</span>
      </div>

      <!-- 3. 引擎内存水位（暖琥珀 + 柔和圆角进度条） -->
      <div class="metric is-amber">
        <div class="metric-head">
          <span class="metric-label">引擎内存</span>
          <span class="metric-pill is-amber num">{{ offline ? '—' : formatPercent(memoryRatio) }}</span>
        </div>
        <span class="metric-value num">{{ show(formatBytes(live?.usedMemory)) }}</span>
        <div v-if="!offline" class="mini-meter" aria-hidden="true">
          <div
            class="mini-meter-fill"
            :class="'is-' + memoryTone"
            :style="{ width: (memoryRatio * 100).toFixed(1) + '%' }"
          ></div>
        </div>
        <span class="metric-hint num">
          {{ offline ? '实例离线' : `上限 ${formatBytes(live?.maxMemory)} · 堆 ${formatBytes(live?.usedMemoryJvm)}` }}
        </span>
      </div>

      <!-- 4. 缓存命中率（陶土橙环形仪 · Scheme B 标志性设计） -->
      <div class="metric is-terracotta">
        <div class="metric-donut-row">
          <div class="metric-donut-text">
            <span class="metric-label">缓存命中率</span>
            <span class="metric-value num">{{ show(formatPercent(cacheHitRatio)) }}</span>
          </div>
          <svg v-if="!offline" class="donut" viewBox="0 0 40 40" aria-hidden="true">
            <circle cx="20" cy="20" r="16" fill="none" stroke="#f0efea" stroke-width="4" />
            <circle
              cx="20"
              cy="20"
              r="16"
              fill="none"
              stroke="#c2410c"
              stroke-width="4"
              stroke-linecap="round"
              :stroke-dasharray="donutCircumference"
              :stroke-dashoffset="donutDashOffset"
              transform="rotate(-90 20 20)"
            />
          </svg>
        </div>
        <span class="metric-hint num">
          {{
            offline
              ? '实例离线'
              : `命中 ${formatNumber(live?.cacheHits)} · 淘汰 ${formatNumber(live?.cacheEvictions)}`
          }}
        </span>
      </div>

      <!-- 5. 键总数（靛蓝 + 热冷堆叠微条） -->
      <div class="metric is-indigo">
        <div class="metric-head">
          <span class="metric-label">键总数</span>
          <span v-if="!offline" class="metric-pill is-indigo num">热 {{ hotKeySharePct.toFixed(0) }}%</span>
        </div>
        <span class="metric-value num">{{ show(formatNumber(live?.totalKeys)) }}</span>
        <div v-if="!offline" class="split-meter" aria-hidden="true">
          <div class="split-hot" :style="{ width: Math.max(4, hotKeySharePct) + '%' }"></div>
          <div class="split-cold" :style="{ width: Math.max(4, 100 - hotKeySharePct) + '%' }"></div>
        </div>
        <span class="metric-hint num">
          {{
            offline
              ? 'db0 键空间'
              : `热 ${formatNumber(live?.hotKeys)} · 冷 ${formatNumber(live?.coldEntries)}`
          }}
        </span>
      </div>

      <!-- 6. 错误计数与 JVM 堆（异常自动亮朱红 .warn） -->
      <div class="metric is-slate" :class="{ warn: (live?.errors ?? 0) > 0 }">
        <div class="metric-head">
          <span class="metric-label">错误计数</span>
          <span class="metric-pill" :class="(live?.errors ?? 0) > 0 ? 'is-danger' : 'is-emerald'">
            {{ offline ? '—' : (live?.errors ?? 0) > 0 ? '需关注' : '零错误' }}
          </span>
        </div>
        <span class="metric-value num">{{ show(formatNumber(live?.errors)) }}</span>
        <span class="metric-hint num">
          {{ offline ? '累计命令错误' : `JVM 堆上限 ${formatBytes(live?.maxJvmHeap)}` }}
        </span>
      </div>
    </section>
  </div>
</template>

<style scoped>
.summary-wrap {
  display: flex;
  flex-direction: column;
  gap: 16px;
  margin-bottom: 20px;
}

/* ---------- 实例身份与快捷入口（轻盈暖白卡） ---------- */

.identity-card {
  background: var(--surface);
  border: 1px solid var(--line-card);
  border-radius: var(--radius);
  box-shadow: var(--shadow-card);
  overflow: hidden;
}

.status-strip {
  display: flex;
  align-items: center;
  gap: 16px;
  padding: 13px 20px;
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
  height: 26px;
  padding: 0 11px;
  border-radius: var(--radius-pill);
  background: var(--success-soft);
  font-size: var(--text-xs);
  font-weight: 600;
  color: var(--success);
}

.alert-chip.is-alert {
  background: var(--danger-soft);
  color: var(--danger);
}

.dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--text-4);
  flex: none;
}

.dot.up {
  background: var(--success);
}

.dot.down {
  background: var(--danger);
}

.quick-nav {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  padding: 10px 20px;
  background: var(--surface-2);
  border-top: 1px solid var(--line-soft);
}

.quick-label {
  font-size: var(--text-xs);
  font-weight: 600;
  color: var(--text-3);
  margin-right: 4px;
}

.quick-chip {
  height: 26px;
  padding: 0 12px;
  border: 1px solid var(--line-card);
  border-radius: var(--radius-pill);
  background: var(--surface);
  color: var(--text-2);
  font-size: var(--text-xs);
  font-weight: 500;
  cursor: pointer;
  box-shadow: 0 1px 2px rgba(28, 25, 23, 0.03);
  transition: border-color var(--dur) var(--ease), color var(--dur) var(--ease),
    background-color var(--dur) var(--ease), transform var(--dur) var(--ease);
}

.quick-chip:hover {
  border-color: var(--accent-line);
  background: var(--accent-soft);
  color: var(--accent);
  transform: translateY(-1px);
}

/* ---------- 独立雕塑感 Bento 多色 KPI 卡片组（Scheme B） ---------- */

.metrics {
  display: grid;
  grid-template-columns: 1.38fr 1fr 1fr 1fr 1.08fr 0.92fr;
  gap: 14px;
}

.metric {
  position: relative;
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  gap: 8px;
  padding: 18px 18px 16px;
  background: var(--surface);
  border: 1px solid var(--line-card);
  border-radius: var(--radius);
  box-shadow: var(--shadow-card);
  min-width: 0;
  transition: box-shadow 0.2s var(--ease), transform 0.2s var(--ease);
}

.metric:hover {
  box-shadow: var(--shadow-raised);
  transform: translateY(-1px);
}

.metric-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
}

.metric-label {
  font-size: var(--text-xs);
  font-weight: 600;
  color: var(--text-2);
  white-space: nowrap;
}

.metric-pill {
  display: inline-flex;
  align-items: center;
  height: 20px;
  padding: 0 8px;
  border-radius: var(--radius-pill);
  font-size: var(--text-xs);
  font-weight: 600;
  white-space: nowrap;
}

.metric-pill.is-cobalt {
  background: var(--accent-soft);
  color: var(--accent);
}

.metric-pill.is-emerald {
  background: var(--success-soft);
  color: var(--success);
}

.metric-pill.is-amber {
  background: var(--tier-hot-soft);
  color: var(--tier-hot-text);
}

.metric-pill.is-indigo {
  background: var(--metric-indigo-soft);
  color: var(--metric-indigo);
}

.metric-pill.is-danger {
  background: var(--danger-soft);
  color: var(--danger);
}

.metric-value {
  font-size: clamp(20px, 1.5vw, 25px);
  font-weight: 700;
  letter-spacing: -0.025em;
  color: var(--text);
  line-height: 1.18;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.metric-hero .metric-value {
  font-size: clamp(22px, 1.75vw, 28px);
}

.metric.is-cobalt .metric-value {
  color: var(--accent);
}

.metric.is-emerald .metric-value {
  color: var(--success);
}

.metric.is-amber .metric-value {
  color: var(--tier-hot-text);
}

.metric.is-terracotta .metric-value {
  color: var(--metric-terracotta);
}

.metric.is-indigo .metric-value {
  color: var(--metric-indigo);
}

.metric-value small {
  margin-left: 4px;
  font-size: 12px;
  font-weight: 500;
  color: var(--text-3);
}

.sparkline {
  width: 100%;
  height: 26px;
  display: block;
}

.lat-pills {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.lat-chip {
  display: inline-flex;
  align-items: center;
  height: 20px;
  padding: 0 7px;
  border-radius: var(--radius-xs);
  background: var(--success-soft);
  color: var(--success);
  font-size: var(--text-xs);
  font-weight: 500;
}

.metric-donut-row {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 8px;
}

.metric-donut-text {
  display: flex;
  flex-direction: column;
  gap: 8px;
  min-width: 0;
}

.donut {
  width: 40px;
  height: 40px;
  flex: none;
}

.mini-meter {
  height: 6px;
  border-radius: var(--radius-pill);
  background: var(--surface-3);
  overflow: hidden;
}

.mini-meter-fill {
  height: 100%;
  border-radius: var(--radius-pill);
  background: var(--tier-hot);
  transition: width 0.28s var(--ease);
}

.mini-meter-fill.is-warn {
  background: var(--tier-hot);
}

.mini-meter-fill.is-danger {
  background: var(--danger);
}

.split-meter {
  display: flex;
  gap: 2px;
  height: 6px;
  border-radius: var(--radius-pill);
  overflow: hidden;
  background: var(--surface-3);
}

.split-hot {
  background: var(--metric-indigo);
  border-radius: var(--radius-pill) 0 0 var(--radius-pill);
}

.split-cold {
  background: #bfdbfe;
  border-radius: 0 var(--radius-pill) var(--radius-pill) 0;
}

.metric-hint {
  font-size: var(--text-xs);
  color: var(--text-3);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.metric.warn {
  border-color: var(--danger-line);
  background: linear-gradient(180deg, rgba(254, 242, 242, 0.45) 0%, #ffffff 42%);
}

.metric.warn .metric-value {
  color: var(--danger);
}

@media (max-width: 1560px) {
  .metrics {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
}

@media (max-width: 760px) {
  .metrics {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
</style>
