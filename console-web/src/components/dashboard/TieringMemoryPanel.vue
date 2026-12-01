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
    cacheHitRate: current?.cacheHitRate ?? 0,
    cacheHits: current?.cacheHits ?? 0,
    cacheMisses: current?.cacheMisses ?? 0,
    cacheEvictions: current?.cacheEvictions ?? 0,
    hotKeys: current?.hotKeys ?? 0,
    coldEntries: current?.coldEntries ?? 0,
    hotKeyShare: current?.hotKeyShare ?? 0,
    compactionCount: current?.compactionCount ?? 0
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
          <h3>存储分层</h3>
          <span class="hint">
            MemTable → Flush → SSTable · 来自内核 <span class="code-chip">INFO # Tiering</span>
          </span>
        </div>
        <span v-if="tieringBusy" class="busy">
          <span class="busy-dot"></span>
          {{ (live?.compactionInProgress ?? 0) > 0 ? 'Compaction 进行中' : 'Flush 进行中' }}
        </span>
      </div>

      <div v-if="instanceOffline && !live" class="tiering-empty is-error">
        实例不可达：未取到 INFO，分层指标不可用。请检查实例状态后重试。
      </div>
      <div v-else-if="!tieringReported" class="tiering-empty">
        当前内核未上报分层指标（INFO 中无 <span class="mono"># Tiering</span> 段），此处不展示推算值。
      </div>

      <template v-else>
        <div class="pipeline">
          <div class="stage is-hot">
            <div class="stage-head">
              <span class="stage-name">MemTable</span>
              <span class="stage-tag hot">热层</span>
            </div>
            <div class="stage-value num">{{ formatBytes(tiering.hot) }}</div>
            <div class="stage-meta num">
              {{ formatNumber(tiering.entries) }} 个条目 · 上限 {{ formatBytes(live?.memtableMaxBytes) }}
            </div>
          </div>

          <div class="stage-arrow">
            <span class="arrow-label num">Flush {{ formatNumber(tiering.flushCount) }} 次</span>
            <span class="arrow"></span>
            <span class="arrow-sub num">{{ formatBytes(tiering.flushBytes) }}</span>
          </div>

          <div class="stage is-cold">
            <div class="stage-head">
              <span class="stage-name">SSTable</span>
              <span class="stage-tag cold">冷层</span>
            </div>
            <div class="stage-value num">{{ formatBytes(tiering.cold) }}</div>
            <div class="stage-meta num">
              <button class="link-btn" type="button" @click="emit('open-tables')">
                {{ formatNumber(tiering.sstables) }} 个表
              </button>
              · 占存储 {{ formatPercent(tiering.coldShare) }}
            </div>
          </div>

          <div class="stage-arrow stage-arrow-mig">
            <span class="arrow-label num">迁移 {{ formatNumber(tiering.migrated) }} 次</span>
            <span class="arrow"></span>
            <span class="arrow-sub num">待处理 {{ tiering.pending }}</span>
          </div>

          <div class="stage is-cache stage-cache">
            <div class="stage-head">
              <span class="stage-name">BlockCache</span>
              <span class="stage-tag cache">读缓存</span>
            </div>
            <div class="stage-value num">{{ formatPercent(tiering.cacheHitRate) }}</div>
            <div class="stage-meta num">
              命中 {{ formatNumber(tiering.cacheHits) }} · 未命中 {{ formatNumber(tiering.cacheMisses) }}
            </div>
          </div>
        </div>

        <div class="composition">
          <div class="comp-head">
            <span class="comp-title">热层内存水位与存储构成</span>
            <span class="comp-note">
              键分布取 SSTable 表条目累加（含历史版本），非去重精确值
            </span>
          </div>

          <div class="comp-row watermark-row">
            <span class="comp-label">热水位</span>
            <div class="watermark-track">
              <div
                class="watermark-fill"
                :class="'is-' + memtableRatioTone"
                :style="{ width: (memtableRatio * 100).toFixed(1) + '%' }"
              ></div>
              <span class="wm-tick" style="left: 70%" title="70% 触发 Flush"><i>70%</i></span>
              <span class="wm-tick" style="left: 85%" title="85% 异步迁移"><i>85%</i></span>
              <span class="wm-tick is-crit" style="left: 95%" title="95% 写背压"><i>95%</i></span>
            </div>
            <span class="comp-value num">
              <strong>{{ formatPercent(memtableRatio) }}</strong>
              <span class="dim">·</span>
              {{ formatBytes(tiering.hot) }} / {{ formatBytes(live?.memtableMaxBytes) }}
            </span>
          </div>

          <div class="comp-row">
            <span class="comp-label">容量</span>
            <div class="comp-bar" :class="{ empty: tiering.total === 0 }">
              <template v-if="tiering.total > 0">
                <div
                  v-if="tiering.hot > 0"
                  class="comp-hot"
                  :style="{ width: Math.max(1, tiering.hotShare * 100) + '%' }"
                ></div>
                <div
                  class="comp-cold"
                  :style="{ width: Math.max(1, tiering.coldShare * 100) + '%' }"
                ></div>
              </template>
            </div>
            <span class="comp-value num">
              <i class="dot hot"></i>{{ formatBytes(tiering.hot) }}
              <i class="dot cold"></i>{{ formatBytes(tiering.cold) }}
            </span>
          </div>

          <div class="comp-row">
            <span class="comp-label">键</span>
            <div class="comp-bar" :class="{ empty: tiering.hotKeys + tiering.coldEntries === 0 }">
              <template v-if="tiering.hotKeys + tiering.coldEntries > 0">
                <div
                  v-if="tiering.hotKeys > 0"
                  class="comp-hot"
                  :style="{ width: Math.max(1, tiering.hotKeyShare * 100) + '%' }"
                ></div>
                <div
                  class="comp-cold"
                  :style="{ width: Math.max(1, (1 - tiering.hotKeyShare) * 100) + '%' }"
                ></div>
              </template>
            </div>
            <span class="comp-value num">
              <i class="dot hot"></i>{{ formatNumber(tiering.hotKeys) }}
              <i class="dot cold"></i>{{ formatNumber(tiering.coldEntries) }}
            </span>
          </div>

          <div class="comp-foot num">
            <span>总占用 {{ formatBytes(tiering.total) }}</span>
            <span v-if="tiering.total === 0">实例为空，尚无分层数据</span>
            <span v-else>
              热层占容量 {{ formatPercent(tiering.hotShare) }} · 键总数（去重）{{ formatNumber(live?.totalKeys) }}
            </span>
            <span>Compaction {{ formatNumber(tiering.compactionCount) }} 次 · 淘汰 {{ formatNumber(tiering.cacheEvictions) }}</span>
          </div>
        </div>
      </template>
    </div>
  </section>
</template>

<style scoped>
.tiering {
  margin-bottom: 18px;
}

.tiering-shell {
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: var(--radius);
  box-shadow: var(--shadow-card);
  overflow: hidden;
}

.tiering-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 13px 18px;
  border-bottom: 1px solid var(--line-soft);
  flex-wrap: wrap;
}

.head-left {
  display: flex;
  align-items: baseline;
  gap: 10px;
  flex-wrap: wrap;
}

.tiering-head h3 {
  margin: 0;
  font-size: var(--text-base);
  font-weight: 600;
  letter-spacing: -0.01em;
  color: var(--text);
}

.tiering-head .hint {
  font-size: var(--text-xs);
  color: var(--text-3);
}

.busy {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 22px;
  padding: 0 9px;
  border-radius: var(--radius-pill);
  background: var(--warn-soft);
  border: 1px solid var(--warn-line);
  font-size: var(--text-xs);
  font-weight: 500;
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

@media (prefers-reduced-motion: reduce) {
  .busy-dot {
    animation: none;
    opacity: 1;
  }
}

.tiering-empty {
  margin: 14px 18px;
  padding: 14px 16px;
  border: 1px dashed var(--line);
  border-radius: var(--radius-sm);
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

/* ---------- 三级存储管线 ---------- */

.pipeline {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 128px minmax(0, 1fr) 128px minmax(0, 1fr);
  align-items: stretch;
  border-bottom: 1px solid var(--line-soft);
}

.stage {
  position: relative;
  padding: 15px 18px 16px;
  min-width: 0;
}

.stage::before {
  content: '';
  position: absolute;
  top: 0;
  left: 0;
  right: 0;
  height: 2px;
  opacity: 0.72;
}

.stage.is-hot::before {
  background: var(--tier-hot);
}

.stage.is-cold::before {
  background: var(--tier-cold);
}

.stage.is-cache::before {
  background: var(--tier-cache);
}

.stage-head {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 7px;
}

.stage-name {
  font-size: var(--text-sm);
  font-weight: 600;
  color: var(--text);
}

.stage-tag {
  padding: 0 7px;
  height: 20px;
  line-height: 18px;
  border-radius: var(--radius-pill);
  border: 1px solid transparent;
  font-size: var(--text-xs);
  font-weight: 500;
  letter-spacing: 0.01em;
}

.stage-tag.hot {
  background: var(--tier-hot-soft);
  border-color: var(--tier-hot-line);
  color: var(--tier-hot-text);
}

.stage-tag.cold {
  background: var(--tier-cold-soft);
  border-color: var(--tier-cold-line);
  color: var(--tier-cold-text);
}

.stage-tag.cache {
  background: var(--tier-cache-soft);
  border-color: var(--tier-cache-line);
  color: var(--tier-cache-text);
}

.stage-value {
  font-size: 21px;
  font-weight: 600;
  letter-spacing: -0.02em;
  color: var(--text);
  line-height: 1.2;
}

.stage-meta {
  margin-top: 4px;
  font-size: var(--text-xs);
  color: var(--text-3);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.stage-arrow {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 5px;
  padding: 0 8px;
  border-left: 1px solid var(--line-soft);
  border-right: 1px solid var(--line-soft);
  background: var(--surface-2);
}

.arrow-label {
  font-size: var(--text-xs);
  font-weight: 500;
  color: var(--text-2);
  white-space: nowrap;
}

.arrow-sub {
  font-size: var(--text-xs);
  color: var(--text-3);
  white-space: nowrap;
}

.arrow {
  position: relative;
  width: 54px;
  height: 1px;
  background: var(--line-strong);
}

.arrow::after {
  content: '';
  position: absolute;
  right: -1px;
  top: -4px;
  border-left: 5px solid var(--line-strong);
  border-top: 4px solid transparent;
  border-bottom: 4px solid transparent;
}

/* ---------- 水位与构成区 ---------- */

.composition {
  padding: 14px 18px 13px;
  background: var(--surface-2);
}

.comp-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 12px;
  flex-wrap: wrap;
}

.comp-title {
  font-size: var(--text-sm);
  font-weight: 600;
  color: var(--text);
}

.comp-note {
  font-size: var(--text-xs);
  color: var(--text-3);
}

.comp-row {
  display: grid;
  grid-template-columns: 46px minmax(0, 1fr) 232px;
  align-items: center;
  gap: 14px;
}

.comp-row + .comp-row {
  margin-top: 9px;
}

.comp-label {
  font-size: var(--text-xs);
  font-weight: 500;
  color: var(--text-3);
}

.comp-bar {
  display: flex;
  height: 7px;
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
  color: var(--text);
  font-weight: 600;
}

.comp-value .dot {
  display: inline-block;
  width: 6px;
  height: 6px;
  border-radius: 50%;
}

.comp-value .dot.hot {
  background: var(--tier-hot);
  margin-left: 8px;
}

.comp-value .dot.hot:first-child {
  margin-left: 0;
}

.comp-value .dot.cold {
  background: var(--tier-cold);
  margin-left: 8px;
}

.watermark-row {
  margin-bottom: 14px;
  padding-bottom: 20px;
  border-bottom: 1px dashed var(--line);
}

.watermark-track {
  position: relative;
  height: 9px;
  border-radius: var(--radius-pill);
  background: var(--surface-3);
}

.watermark-fill {
  height: 100%;
  border-radius: var(--radius-pill);
  background: var(--tier-cold);
  transition: width 0.25s var(--ease);
}

.watermark-fill.is-warn {
  background: var(--tier-hot);
}

.watermark-fill.is-danger {
  background: var(--danger);
}

.wm-tick {
  position: absolute;
  top: -2px;
  bottom: -2px;
  width: 1px;
  background: var(--text-4);
}

.wm-tick.is-crit {
  background: var(--danger);
}

.wm-tick i {
  position: absolute;
  top: 12px;
  left: 50%;
  transform: translateX(-50%);
  font-style: normal;
  font-size: var(--text-xs);
  color: var(--text-3);
  font-family: var(--font-mono);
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
  font-weight: 500;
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
  margin-top: 11px;
  padding-top: 10px;
  border-top: 1px dashed var(--line);
  font-size: var(--text-xs);
  color: var(--text-3);
}

@media (max-width: 1320px) {
  .pipeline {
    grid-template-columns: minmax(0, 1fr) 98px minmax(0, 1fr) 98px minmax(0, 1fr);
  }

  .arrow {
    width: 38px;
  }
}

@media (max-width: 1120px) {
  .pipeline {
    grid-template-columns: minmax(0, 1fr) 96px minmax(0, 1fr);
  }

  .stage-arrow-mig {
    display: none;
  }

  .stage-cache {
    grid-column: 1 / -1;
    border-top: 1px solid var(--line-soft);
  }
}

@media (max-width: 720px) {
  .pipeline {
    grid-template-columns: 1fr;
  }

  .stage-arrow {
    display: none;
  }

  .stage + .stage {
    border-top: 1px solid var(--line-soft);
  }

  .comp-row {
    grid-template-columns: 1fr;
    gap: 6px;
  }

  .comp-value {
    justify-content: flex-start;
  }
}
</style>
