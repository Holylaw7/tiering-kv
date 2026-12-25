<script setup lang="ts">
import { computed } from 'vue'
import { ElMessage } from 'element-plus'
import { CopyDocument, Refresh, Timer } from '@element-plus/icons-vue'
import type { PitrPlanView, PitrWindowView } from '@/api/types'
import EmptyState from '@/components/EmptyState.vue'
import PageToolbar from '@/components/PageToolbar.vue'
import StatusBadge from '@/components/StatusBadge.vue'

const props = defineProps<{
  window: PitrWindowView | null
  windowError: string
  plans: PitrPlanView[]
  loading: boolean
  verifyingSnapshotId: string | null
  canOperate: boolean
}>()

const emit = defineEmits<{
  (e: 'refresh'): void
  (e: 'verify-snapshot', snapshotId?: string): void
  (e: 'open-wizard', snapshotId?: string): void
}>()

const backendBadge = computed(() => {
  const w = props.window
  if (!w) return { label: '未读取', tone: 'neutral' as const }
  if (!w.supported) return { label: '旧版不支持', tone: 'neutral' as const }
  if (!w.archiveEnabled) return { label: '归档未启用', tone: 'warn' as const }
  const b = (w.archiveBackend || 'local').toUpperCase()
  return { label: b === 'S3' ? 'S3 异地归档' : `${b} 归档`, tone: b === 'S3' ? ('success' as const) : ('accent' as const) }
})

function formatEpochMs(ms: number): string {
  if (!ms || ms <= 0) return '—'
  return new Date(ms).toLocaleString('zh-CN', { hour12: false })
}

async function copyCli(cmd: string) {
  if (!cmd) return
  try {
    await navigator.clipboard.writeText(cmd)
    ElMessage.success('已复制脱敏离线恢复 CLI 命令，执行前请人工核对目标目录与归档参数')
  } catch {
    ElMessage.warning('剪贴板不可用，请手动选中命令复制')
  }
}

function snapshotLocationLabel(localAvailable: boolean, archivedInStore: boolean): string {
  if (localAvailable && archivedInStore) return '本地 + 归档'
  if (archivedInStore) return '仅异地归档'
  return '仅本地'
}
</script>

<template>
  <div class="panel pitr-panel" v-loading="loading">
    <PageToolbar>
      <span class="panel-title">PITR 时间点恢复（隔离目录离线恢复）</span>
      <StatusBadge :label="backendBadge.label" :tone="backendBadge.tone" dot />
      <span v-if="window?.supported && window.archiveEnabled && window.archiveLocation" class="pitr-loc mono">
        {{ window.archiveLocation }}
      </span>
      <template #right>
        <el-button size="small" @click="emit('refresh')">
          <el-icon><Refresh /></el-icon> 刷新窗口
        </el-button>
        <el-button
          v-if="canOperate"
          size="small"
          type="primary"
          :disabled="!window?.supported || !window.archiveEnabled"
          @click="emit('open-wizard')"
        >
          <el-icon><Timer /></el-icon> Dry-Run 预演 / 恢复计划
        </el-button>
      </template>
    </PageToolbar>

    <el-alert
      v-if="windowError"
      type="warning"
      :title="windowError"
      :closable="false"
      show-icon
      class="pitr-alert"
    />

    <div v-else-if="window && !window.supported" class="pitr-note">
      当前数据面版本不支持 <span class="code-chip">PITR.WINDOW</span>，请升级至 Wave 4 K3-3+ 后启用时间点恢复观测。
    </div>

    <template v-else-if="window">
      <div class="window-summary">
        <div class="window-metric tone-cobalt">
          <span class="window-label">最早可用基线</span>
          <strong class="window-val num">{{ formatEpochMs(window.earliestTimestampMillis) }}</strong>
        </div>
        <div class="window-metric tone-emerald">
          <span class="window-label">最新已归档位点</span>
          <strong class="window-val num">{{ formatEpochMs(window.latestTimestampMillis) }}</strong>
        </div>
        <div class="window-metric tone-indigo">
          <span class="window-label">可用一致快照</span>
          <strong class="window-val num">{{ window.snapshots.length }} 份</strong>
        </div>
        <div class="window-metric tone-amber">
          <span class="window-label">向量回放边界</span>
          <strong class="window-val window-scope" :title="window.vectorScope">{{ window.vectorScope }}</strong>
        </div>
      </div>

      <div class="section-block">
        <div class="section-head">
          <span class="section-title">一致物理快照基线（本地 / 远端归档）</span>
          <el-button
            v-if="canOperate && window.snapshots.length > 0"
            link
            type="primary"
            size="small"
            :loading="verifyingSnapshotId === 'LATEST'"
            @click="emit('verify-snapshot')"
          >
            校验 LATEST 快照
          </el-button>
        </div>

        <el-table :data="window.snapshots" size="small" style="width: 100%">
          <template #empty>
            <EmptyState
              title="暂无已提交一致物理快照"
              description="先点击上方「触发物理 Checkpoint」生成首份基线快照；开启 wal.archive 后将自动同步上传至归档后端。"
            />
          </template>
          <el-table-column prop="snapshotId" label="快照 ID" min-width="210">
            <template #default="{ row }">
              <span class="code-chip mono">{{ row.snapshotId }}</span>
            </template>
          </el-table-column>
          <el-table-column label="切面时间" min-width="165">
            <template #default="{ row }">
              <span class="mono num">{{ formatEpochMs(row.createdAtEpochMillis) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="存储分布" width="136">
            <template #default="{ row }">
              <StatusBadge
                :label="snapshotLocationLabel(row.localAvailable, row.archivedInStore)"
                :tone="row.archivedInStore ? 'success' : 'neutral'"
                dot
              />
            </template>
          </el-table-column>
          <el-table-column label="热键 / 冷表 / 纪元" min-width="165">
            <template #default="{ row }">
              <span class="mono num">
                {{ row.memTableEntries }} 热 / {{ row.coldTableCount }} SST / E{{ row.clearEpoch }}
              </span>
            </template>
          </el-table-column>
          <el-table-column v-if="canOperate" label="操作" width="160" align="right">
            <template #default="{ row }">
              <el-button
                v-if="row.localAvailable"
                link
                size="small"
                :loading="verifyingSnapshotId === row.snapshotId"
                @click="emit('verify-snapshot', row.snapshotId)"
              >
                校验
              </el-button>
              <el-button
                link
                type="primary"
                size="small"
                :disabled="!window.archiveEnabled"
                @click="emit('open-wizard', row.snapshotId)"
              >
                预演
              </el-button>
            </template>
          </el-table-column>
        </el-table>
      </div>

      <div class="section-block" v-if="plans.length > 0">
        <div class="section-head">
          <span class="section-title">已审批离线 PITR 恢复计划台账（Flyway V14 审计）</span>
          <span class="section-hint">严禁在线覆写运行中实例，请在运维机隔离空目录执行</span>
        </div>
        <el-table :data="plans" size="small" style="width: 100%">
          <el-table-column prop="id" label="#" width="64" />
          <el-table-column prop="baseSnapshotId" label="基线快照" min-width="195">
            <template #default="{ row }">
              <span class="code-chip mono">{{ row.baseSnapshotId }}</span>
            </template>
          </el-table-column>
          <el-table-column label="目标位点" min-width="165">
            <template #default="{ row }">
              <StatusBadge :label="row.targetMode" tone="accent" mono />
              <span class="mono num plan-ts">{{ formatEpochMs(row.targetTimestampMillis) }}</span>
            </template>
          </el-table-column>
          <el-table-column v-if="canOperate" prop="targetDataDir" label="隔离目标目录" min-width="190">
            <template #default="{ row }">
              <span class="mono">{{ row.targetDataDir || '—' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="审批人 / 段数" width="145">
            <template #default="{ row }">
              <span class="mono num">{{ row.approvedBy }} · {{ row.segmentsToReplay }} 段</span>
            </template>
          </el-table-column>
          <el-table-column v-if="canOperate" label="离线命令" width="120" align="right">
            <template #default="{ row }">
              <el-button v-if="row.cliCommand" link type="primary" size="small" @click="copyCli(row.cliCommand)">
                <el-icon><CopyDocument /></el-icon> 复制 CLI
              </el-button>
              <span v-else class="muted">—</span>
            </template>
          </el-table-column>
        </el-table>
      </div>
    </template>
  </div>
</template>

<style scoped>
.pitr-panel {
  padding: 20px 22px;
  margin-bottom: 18px;
}

.panel-title {
  font-size: var(--text-md);
  font-weight: 600;
  color: var(--text);
}

.pitr-loc {
  font-size: var(--text-xs);
  color: var(--text-3);
  max-width: 360px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.pitr-alert {
  margin-top: 10px;
}

.pitr-note {
  margin-top: 10px;
  font-size: var(--text-sm);
  color: var(--text-2);
}

.window-summary {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px;
  margin-top: 14px;
}

.window-metric {
  padding: 13px 16px;
  border-radius: 12px;
  background: var(--surface-2);
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.window-metric.tone-cobalt {
  background: var(--accent-soft);
}
.window-metric.tone-cobalt .window-val {
  color: var(--accent);
}

.window-metric.tone-emerald {
  background: var(--success-soft);
}
.window-metric.tone-emerald .window-val {
  color: var(--success);
}

.window-metric.tone-indigo {
  background: var(--metric-indigo-soft);
}
.window-metric.tone-indigo .window-val {
  color: var(--metric-indigo);
}

.window-metric.tone-amber {
  background: var(--tier-hot-soft);
}
.window-metric.tone-amber .window-val {
  color: var(--tier-hot-text);
}

.window-label {
  font-size: var(--text-xs);
  font-weight: 500;
  color: var(--text-2);
}

.window-val {
  font-size: var(--text-base);
  font-weight: 600;
  color: var(--text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.window-scope {
  font-size: var(--text-xs);
  font-weight: 600;
}

.section-block {
  margin-top: 16px;
}

.section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-bottom: 8px;
}

.section-title {
  font-size: var(--text-sm);
  font-weight: 600;
  color: var(--text-1);
}

.section-hint {
  font-size: var(--text-xs);
  color: var(--text-3);
}

.plan-ts {
  margin-left: 6px;
  font-size: var(--text-xs);
  color: var(--text-2);
}
</style>
