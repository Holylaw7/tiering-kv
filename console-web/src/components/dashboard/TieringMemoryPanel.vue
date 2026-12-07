<script setup lang="ts">
import { computed } from 'vue'
import type { LiveMetrics } from '@/api/types'
import { formatBytes, formatNumber, formatPercent } from '@/utils/format'

const props = defineProps<{
  live?: LiveMetrics
  instanceOffline: boolean
}>()

const emit = defineEmits<{
  (e: 'open-tables'): void
}>()

const tiering = computed(() => {
  const current = props.live
  const hot = current?.memtableUsedBytes ?? 0
  const cold = current?.coldDiskUsageBytes ?? 0
  const total = hot + cold
  return {
    hot,
    cold,
    total,
    hotShare: total ? hot / total : 0,
    coldShare: total ? cold / total : 0,
    entries: current?.memtableEntries ?? 0,
    sstables: current?.coldSstableCount ?? 0,
    flushCount: current?.flushCount ?? 0,
    flushBytes: current?.flushBytes ?? 0,
    pending: current?.migrationPending ?? 0,
    migrated: current?.migrationSuccess ?? 0,
    failed: current?.migrationFailed ?? 0,
    cacheHitRate: current?.cacheHitRate ?? 0,
    cacheHits: current?.cacheHits ?? 0,
    cacheMisses: current?.cacheMisses ?? 0,
    cacheEvictions: current?.cacheEvictions ?? 0,
    hotKeys: current?.hotKeys ?? 0,
    coldEntries: current?.coldEntries ?? 0,
    hotKeyShare: current?.hotKeyShare ?? 0,
    compactionCount: current?.compactionCount ?? 0,
    compactionLatencyMs: current?.compactionLatencyMs ?? 0
  }
})

const tieringReported = computed(() => props.live?.tieringReported === true)
const tieringBusy = computed(
  () => (props.live?.flushInProgress ?? 0) > 0 || (props.live?.compactionInProgress ?? 0) > 0
)
const memtableRatio = computed(() => {
  const current = props.live
  if (!current || !current.memtableMaxBytes) return 0
  return Math.min(1, Math.max(0, current.memtableUsedBytes / current.memtableMaxBytes))
})
const memtableRatioTone = computed<'normal' | 'warn' | 'danger'>(() => {
  const pct = memtableRatio.value * 100
  if (pct >= 95) return 'danger'
  if (pct >= 70) return 'warn'
  return 'normal'
})
</script>

<template>
  <section class="tiering">
    <div class="tiering-shell">
      <div class="tiering-head">
        <div class="head-left">
          <h3>冷热分层存储引擎</h3>
          <span class="hint num">
            总占用 {{ formatBytes(tiering.total) }} · 内核 INFO # Tiering 实时采集
          </span>
        </div>
        <div class="head-right">
          <span v-if="tieringBusy" class="busy">
            <span class="busy-dot"></span>
            {{ (live?.compactionInProgress ?? 0) > 0 ? 'Compaction 进行中' : 'Flush 进行中' }}
          </span>
          <button v-if="tieringReported" class="action-link" type="button" @click="emit('open-tables')">
            查看 SSTable 清单 →
          </button>
        </div>
      </div>

      <div v-if="instanceOffline && !live" class="tiering-empty is-error">
        实例不可达：未取到 INFO，分层指标不可用。请检查实例状态后重试。
      </div>
      <div v-else-if="!tieringReported" class="tiering-empty">
        当前内核未上报分层指标（INFO 中无 <span class="code-chip"># Tiering</span> 段），此处不展示推算值。
      </div>

      <template v-else>
        <div class="tiering-body">
          <!-- 三张柔和色块无框内卡（Scheme B 标志性设计） -->
          <div class="pipeline">
            <div class="stage is-hot">
              <div class="stage-head">
                <span class="stage-name">热层 · MemTable</span>
                <span class="stage-tag hot num">{{ formatPercent(memtableRatio) }}</span>
              </div>
              <div class="stage-value num">{{ formatBytes(tiering.hot) }}</div>
              <div class="stage-meta num">
                {{ formatNumber(tiering.entries) }} 条目 · 上限 {{ formatBytes(live?.memtableMaxBytes) }}
              </div>
            </div>

            <div class="stage is-cold">
              <div class="stage-head">
                <span class="stage-name">冷层 · SSTable</span>
                <span class="stage-tag cold num">占比 {{ formatPercent(tiering.coldShare) }}</span>
              </div>
              <div class="stage-value num">{{ formatBytes(tiering.cold) }}</div>
              <div class="stage-meta num">
                <button class="link-btn" type="button" @click="emit('open-tables')">
                  {{ formatNumber(tiering.sstables) }} 个表
                </button>
                · 归档磁盘冷存储
              </div>
            </div>

            <div class="stage is-cache">
              <div class="stage-head">
                <span class="stage-name">读缓存 · BlockCache</span>
                <span class="stage-tag cache">冷读加速</span>
              </div>
              <div class="stage-value num">{{ formatPercent(tiering.cacheHitRate) }}</div>
              <div class="stage-meta num">
                命中 {{ formatNumber(tiering.cacheHits) }} · 未命中 {{ formatNumber(tiering.cacheMisses) }} · 淘汰
                {{ formatNumber(tiering.cacheEvictions) }}
              </div>
            </div>
          </div>

          <!-- 后台任务轻底条（暖石色） -->
          <div class="bg-tasks num">
            <div class="task-item">
              <span class="task-k">Flush 刷盘</span>
              <strong class="task-v">{{ formatNumber(tiering.flushCount) }} 次</strong>
              <span class="task-sub">{{ formatBytes(tiering.flushBytes) }}</span>
            </div>
            <div class="task-item">
              <span class="task-k">冷迁调度</span>
              <strong class="task-v">成功 {{ formatNumber(tiering.migrated) }}</strong>
              <span class="task-sub">待处理 {{ tiering.pending }} · 失败 {{ tiering.failed }}</span>
            </div>
            <div class="task-item">
              <span class="task-k">Compaction 合并</span>
              <strong class="task-v">{{ formatNumber(tiering.compactionCount) }} 次</strong>
              <span class="task-sub">平均耗时 {{ tiering.compactionLatencyMs.toFixed(1) }} ms</span>
            </div>
          </div>

          <!-- 水位阈值与热冷分布 -->
          <div class="composition">
            <div class="comp-row watermark-row">
              <span class="comp-label">热层水位</span>
              <div class="watermark-track">
                <div
                  class="watermark-fill"
                  :class="'is-' + memtableRatioTone"
                  :style="{ width: (memtableRatio * 100).toFixed(1) + '%' }"
                ></div>
                <span class="wm-tick" style="left: 70%" title="70% 触发 Flush"><i>70% 刷盘</i></span>
                <span class="wm-tick" style="left: 85%" title="85% 异步迁移"><i>85% 迁移</i></span>
                <span class="wm-tick is-crit" style="left: 95%" title="95% 写背压"><i>95% 背压</i></span>
              </div>
              <span class="comp-value num">
                <strong>{{ formatPercent(memtableRatio) }}</strong>
                <span class="dim">·</span>
                {{ formatBytes(tiering.hot) }} / {{ formatBytes(live?.memtableMaxBytes) }}
              </span>
            </div>

            <div class="bars-pair">
              <div class="comp-row">
                <span class="comp-label">容量占比</span>
                <div class="comp-bar" :class="{ empty: tiering.total === 0 }">
                  <template v-if="tiering.total > 0">
                    <div
                      v-if="tiering.hot > 0"
                      class="comp-hot"
                      :style="{ width: Math.max(2, tiering.hotShare * 100) + '%' }"
                    ></div>
                    <div
                      class="comp-cold"
                      :style="{ width: Math.max(2, tiering.coldShare * 100) + '%' }"
                    ></div>
                  </template>
                </div>
                <span class="comp-value num">
                  <i class="dot hot"></i>{{ formatBytes(tiering.hot) }}
                  <i class="dot cold"></i>{{ formatBytes(tiering.cold) }}
                </span>
              </div>

              <div class="comp-row">
                <span class="comp-label">键数分布</span>
                <div class="comp-bar" :class="{ empty: tiering.hotKeys + tiering.coldEntries === 0 }">
                  <template v-if="tiering.hotKeys + tiering.coldEntries > 0">
                    <div
                      v-if="tiering.hotKeys > 0"
                      class="comp-hot"
                      :style="{ width: Math.max(2, tiering.hotKeyShare * 100) + '%' }"
                    ></div>
                    <div
                      class="comp-cold"
                      :style="{ width: Math.max(2, (1 - tiering.hotKeyShare) * 100) + '%' }"
                    ></div>
                  </template>
                </div>
                <span class="comp-value num">
                  <i class="dot hot"></i>{{ formatNumber(tiering.hotKeys) }}
                  <i class="dot cold"></i>{{ formatNumber(tiering.coldEntries) }}
                </span>
              </div>
            </div>

            <div class="comp-foot num">
              <span>总占用 {{ formatBytes(tiering.total) }}</span>
              <span v-if="tiering.total === 0">实例为空，尚无分层数据</span>
              <span v-else>
                热层占容量 {{ formatPercent(tiering.hotShare) }} · 键总数（去重）{{ formatNumber(live?.totalKeys) }}
              </span>
              <span>键分布取 SSTable 条目累加，非精确去重</span>
            </div>
          </div>
        </div>
      </template>
    </div>
  </section>
</template>

<style scoped>
.tiering {
  margin-bottom: 20px;
}

.tiering-shell {
  background: var(--surface);
  border: 1px solid var(--line-card);
  border-radius: var(--radius);
  box-shadow: var(--shadow-card);
  overflow: hidden;
}

.tiering-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 18px 22px 14px;
  flex-wrap: wrap;
}

.head-left {
  display: flex;
  align-items: baseline;
  gap: 12px;
  flex-wrap: wrap;
}

.head-right {
  display: flex;
  align-items: center;
  gap: 12px;
}

.tiering-head h3 {
  margin: 0;
  font-size: var(--text-md);
  font-weight: 600;
  color: var(--text);
}

.tiering-head .hint {
  font-size: var(--text-xs);
  color: var(--text-3);
}

.action-link {
  border: 0;
  background: transparent;
  padding: 0;
  font-size: var(--text-xs);
  font-weight: 600;
  color: var(--accent);
  cursor: pointer;
}

.action-link:hover {
  color: var(--accent-hover);
  text-decoration: underline;
}

.busy {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 24px;
  padding: 0 10px;
  border-radius: var(--radius-pill);
  background: var(--warn-soft);
  font-size: var(--text-xs);
  font-weight: 600;
  color: var(--warn);
}

.busy-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--warn);
  animation: pulse 1.4s ease-in-out infinite;
}

@keyframes pulse {
  0%,
  100% {
    opacity: 0.35;
  }
  50% {
    opacity: 1;
  }
}

.tiering-empty {
  margin: 0 22px 20px;
  padding: 16px 18px;
  border: 1px dashed var(--line);
  border-radius: 10px;
  font-size: var(--text-sm);
  color: var(--text-2);
  background: var(--surface-2);
}

.tiering-empty.is-error {
  border-style: solid;
  border-color: var(--danger-line);
  background: var(--danger-soft);
  color: var(--danger);
}

.tiering-body {
  padding: 0 22px 20px;
  display: flex;
  flex-direction: column;
  gap: 14px;
}

/* ---------- 三张柔和语义色块内卡（零硬框线） ---------- */

.pipeline {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 14px;
}

.stage {
  padding: 16px 18px;
  border-radius: 12px;
  min-width: 0;
  transition: transform 0.18s var(--ease);
}

.stage:hover {
  transform: translateY(-1px);
}

.stage.is-hot {
  background: var(--tier-hot-soft);
}

.stage.is-cold {
  background: var(--tier-cold-soft);
}

.stage.is-cache {
  background: var(--tier-cache-soft);
}

.stage-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 10px;
}

.stage-name {
  font-size: var(--text-xs);
  font-weight: 600;
}

.stage.is-hot .stage-name {
  color: var(--tier-hot-text);
}

.stage.is-cold .stage-name {
  color: var(--tier-cold-text);
}

.stage.is-cache .stage-name {
  color: var(--tier-cache-text);
}

.stage-tag {
  padding: 2px 8px;
  border-radius: var(--radius-pill);
  font-size: var(--text-xs);
  font-weight: 600;
  background: rgba(255, 255, 255, 0.78);
}

.stage-tag.hot {
  color: var(--tier-hot-text);
}

.stage-tag.cold {
  color: var(--tier-cold-text);
}

.stage-tag.cache {
  color: var(--tier-cache-text);
}

.stage-value {
  font-size: 24px;
  font-weight: 700;
  letter-spacing: -0.02em;
  color: var(--text);
  line-height: 1.2;
}

.stage-meta {
  margin-top: 6px;
  font-size: var(--text-xs);
  color: var(--text-2);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* ---------- 后台任务摘要条 ---------- */

.bg-tasks {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
  padding: 12px 16px;
  border-radius: 10px;
  background: var(--surface-2);
}

.task-item {
  display: flex;
  align-items: baseline;
  gap: 8px;
  flex-wrap: wrap;
  font-size: var(--text-xs);
}

.task-k {
  color: var(--text-3);
}

.task-v {
  color: var(--text);
  font-weight: 600;
}

.task-sub {
  color: var(--text-3);
}

/* ---------- 水位与分布 ---------- */

.composition {
  padding-top: 4px;
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.comp-row {
  display: grid;
  grid-template-columns: 60px minmax(0, 1fr) 208px;
  align-items: center;
  gap: 14px;
}

.comp-label {
  font-size: var(--text-xs);
  font-weight: 500;
  color: var(--text-2);
  white-space: nowrap;
}

.bars-pair {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 18px;
}

.bars-pair .comp-row {
  grid-template-columns: 60px minmax(0, 1fr) auto;
}

.comp-bar {
  display: flex;
  height: 8px;
  border-radius: var(--radius-pill);
  overflow: hidden;
  background: var(--surface-3);
}

.comp-bar.empty {
  background: repeating-linear-gradient(90deg, var(--surface-3) 0 6px, transparent 6px 12px);
}

.comp-hot {
  background: var(--tier-hot);
}

.comp-cold {
  background: var(--tier-cold);
}

.comp-value {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 6px;
  font-size: var(--text-xs);
  color: var(--text-2);
  white-space: nowrap;
}

.comp-value strong {
  color: var(--tier-hot-text);
  font-weight: 700;
}

.comp-value .dot {
  display: inline-block;
  width: 7px;
  height: 7px;
  border-radius: 50%;
}

.comp-value .dot.hot {
  background: var(--tier-hot);
  margin-left: 4px;
}

.comp-value .dot.hot:first-child {
  margin-left: 0;
}

.comp-value .dot.cold {
  background: var(--tier-cold);
  margin-left: 8px;
}

.watermark-row {
  padding-bottom: 22px;
  border-bottom: 1px solid var(--line-soft);
}

.watermark-track {
  position: relative;
  height: 10px;
  border-radius: var(--radius-pill);
  background: var(--surface-3);
}

.watermark-fill {
  height: 100%;
  border-radius: var(--radius-pill);
  background: var(--tier-hot);
  transition: width 0.28s var(--ease);
}

.watermark-fill.is-warn {
  background: var(--metric-terracotta);
}

.watermark-fill.is-danger {
  background: var(--danger);
}

.wm-tick {
  position: absolute;
  top: -2px;
  bottom: -2px;
  width: 1px;
  background: var(--line-strong);
}

.wm-tick.is-crit {
  background: var(--danger);
}

.wm-tick i {
  position: absolute;
  top: 13px;
  left: 50%;
  transform: translateX(-50%);
  font-style: normal;
  font-size: var(--text-xs);
  color: var(--text-3);
  white-space: nowrap;
}

.wm-tick.is-crit i {
  color: var(--danger);
  font-weight: 600;
}

.link-btn {
  border: 0;
  padding: 0;
  background: transparent;
  color: var(--accent);
  font-size: inherit;
  font-weight: 600;
  cursor: pointer;
}

.link-btn:hover {
  color: var(--accent-hover);
  text-decoration: underline;
}

.comp-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding-top: 10px;
  border-top: 1px solid var(--line-soft);
  font-size: var(--text-xs);
  color: var(--text-3);
}

@media (max-width: 1040px) {
  .pipeline,
  .bg-tasks,
  .bars-pair {
    grid-template-columns: 1fr;
  }

  .comp-row {
    grid-template-columns: 1fr;
    gap: 8px;
  }

  .comp-value {
    justify-content: flex-start;
  }
}
</style>
