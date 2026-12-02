<script setup lang="ts">
import { computed } from 'vue'
import { Refresh } from '@element-plus/icons-vue'
import type { BackupRecord } from '@/api/types'
import { formatBytes } from '@/utils/format'
import { restorePercent, shortHash, verifyBadgeLabel, verifyBadgeTone } from '@/utils/backupFormat'
import EmptyState from '@/components/EmptyState.vue'
import PageToolbar from '@/components/PageToolbar.vue'
import StatusBadge from '@/components/StatusBadge.vue'

const props = defineProps<{
  rows: BackupRecord[]
  filteredRows: BackupRecord[]
  statusFilter: string
  canOperate: boolean
  isAdmin: boolean
  verifyingId: number | null
}>()

const emit = defineEmits<{
  (e: 'update:statusFilter', value: string): void
  (e: 'refresh'): void
  (e: 'verify', row: BackupRecord): void
  (e: 'download', row: BackupRecord): void
  (e: 'restore', row: BackupRecord): void
  (e: 'remove', row: BackupRecord): void
}>()

const filterModel = computed({
  get: () => props.statusFilter,
  set: (val: string) => emit('update:statusFilter', val)
})

function splitDateTime(ts?: string): [string, string] {
  if (!ts) return ['—', '']
  const parts = ts.trim().split(/[ T]/)
  return parts.length >= 2 ? [parts[0], parts[1].slice(0, 8)] : [ts, '']
}
</script>

<template>
  <div class="panel">
    <PageToolbar :meta="`展示 ${filteredRows.length} / ${rows.length} 条 · 恢复采用合并式幂等回放`">
      <el-select v-model="filterModel" placeholder="全部状态" clearable style="width: 144px">
        <el-option value="SUCCESS" label="SUCCESS（成功）" />
        <el-option value="RUNNING" label="RUNNING（进行中）" />
        <el-option value="FAILED" label="FAILED（失败）" />
      </el-select>
      <el-button size="small" @click="emit('refresh')">
        <el-icon><Refresh /></el-icon> 刷新列表
      </el-button>
    </PageToolbar>

    <div class="table-frame">
      <el-table :data="filteredRows" size="small">
        <template #empty>
          <div class="empty-pad">
            <EmptyState title="还没有备份" description="点击右上角「立即备份」为该实例创建第一份快照。" />
          </div>
        </template>
        <el-table-column prop="fileName" label="快照归档" min-width="148">
          <template #default="{ row }">
            <div class="archive-cell">
              <el-tooltip :content="row.fileName" placement="top" :trigger="['hover', 'focus']" :show-after="200">
                <span class="mono name-strong file-name-ellipsis" tabindex="0">{{ row.fileName }}</span>
              </el-tooltip>
              <div class="archive-sub">
                <StatusBadge
                  :label="row.fileName.endsWith('.gz') ? 'GZIP' : 'JSONL'"
                  :tone="row.fileName.endsWith('.gz') ? 'accent' : 'neutral'"
                  mono
                />
                <span class="mono muted">实例 #{{ row.instanceId }}</span>
              </div>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="规模" width="96" align="right">
          <template #default="{ row }">
            <div class="metric-stack">
              <span class="num size-primary">{{ row.keyCount }} 键</span>
              <span class="num muted">{{ formatBytes(row.sizeBytes) }}</span>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="116">
          <template #default="{ row }">
            <StatusBadge
              :label="row.status"
              :tone="row.status === 'SUCCESS' ? 'success' : row.status === 'FAILED' ? 'danger' : 'warn'"
              dot
              mono
            />
            <div v-if="row.status === 'RUNNING'" class="progress-hint mono num">
              已导出 {{ row.processedKeys ?? 0 }} 键
            </div>
          </template>
        </el-table-column>
        <el-table-column label="完整性" width="106">
          <template #default="{ row }">
            <el-tooltip
              v-if="row.sha256"
              :content="`SHA-256: ${row.sha256}${row.verifiedAt ? ' · 校验于 ' + row.verifiedAt : ''}`"
              placement="top"
              :trigger="['hover', 'focus']"
            >
              <div tabindex="0" class="tip-focusable">
                <StatusBadge
                  :label="verifyBadgeLabel(row.verifyStatus)"
                  :tone="verifyBadgeTone(row.verifyStatus)"
                  dot
                />
                <div class="progress-hint mono">{{ shortHash(row.sha256) }}</div>
              </div>
            </el-tooltip>
            <StatusBadge
              v-else
              :label="verifyBadgeLabel(row.verifyStatus)"
              :tone="verifyBadgeTone(row.verifyStatus)"
              dot
            />
          </template>
        </el-table-column>
        <el-table-column label="恢复进度" width="160">
          <template #default="{ row }">
            <div v-if="row.restoreStatus === 'RESTORING'" class="restore-progress">
              <el-progress :percentage="restorePercent(row as BackupRecord)" :stroke-width="6" />
              <span class="progress-hint mono num">{{ row.restoredKeys ?? 0 }} / {{ row.keyCount }}</span>
            </div>
            <div v-else-if="row.restoreStatus === 'SUCCEEDED'">
              <StatusBadge :label="`已恢复 ${row.restoredKeys ?? 0} 键`" tone="success" dot />
              <div v-if="row.preRestoreBackupId" class="progress-hint mono">
                保护快照 #{{ row.preRestoreBackupId }}
              </div>
            </div>
            <el-tooltip
              v-else-if="row.restoreStatus === 'FAILED'"
              :content="row.restoreMessage || '恢复中断'"
              placement="top"
              :trigger="['hover', 'focus']"
            >
              <span tabindex="0" class="tip-focusable">
                <StatusBadge :label="`失败 (${row.restoredKeys ?? 0}/${row.keyCount})`" tone="danger" dot />
              </span>
            </el-tooltip>
            <span v-else class="muted">—</span>
          </template>
        </el-table-column>
        <el-table-column prop="createdAt" label="创建时间" width="108">
          <template #default="{ row }">
            <div class="time-stack mono num">
              <span class="time-date">{{ splitDateTime(row.createdAt)[0] }}</span>
              <span v-if="splitDateTime(row.createdAt)[1]" class="time-clock">{{ splitDateTime(row.createdAt)[1] }}</span>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="214" align="right">
          <template #default="{ row }">
            <div class="action-bar">
              <el-button
                v-if="canOperate"
                link
                type="primary"
                size="small"
                :loading="verifyingId === row.id"
                :disabled="row.status !== 'SUCCESS'"
                @click="emit('verify', row as BackupRecord)"
              >
                校验
              </el-button>
              <el-button
                v-if="canOperate"
                link
                type="primary"
                size="small"
                :disabled="row.status !== 'SUCCESS'"
                @click="emit('download', row as BackupRecord)"
              >
                下载
              </el-button>
              <span v-if="canOperate && isAdmin" class="action-sep" aria-hidden="true"></span>
              <el-button
                v-if="isAdmin"
                link
                type="warning"
                size="small"
                :disabled="row.status !== 'SUCCESS' || row.restoreStatus === 'RESTORING'"
                @click="emit('restore', row as BackupRecord)"
              >
                恢复
              </el-button>
              <span v-if="canOperate" class="action-sep" aria-hidden="true"></span>
              <el-button
                v-if="canOperate"
                link
                type="danger"
                size="small"
                :disabled="row.status === 'RUNNING' || row.restoreStatus === 'RESTORING'"
                @click="emit('remove', row as BackupRecord)"
              >
                删除
              </el-button>
            </div>
          </template>
        </el-table-column>
      </el-table>
    </div>
  </div>
</template>

<style scoped>
.table-frame {
  border: 1px solid var(--line);
  border-radius: var(--radius);
  overflow: hidden;
}

.empty-pad {
  padding: 10px 16px;
}

.archive-cell {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
}

.file-name-ellipsis {
  display: block;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  border-radius: var(--radius-xs);
}

.archive-sub {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.name-strong {
  color: var(--text);
  font-weight: 500;
}

.metric-stack,
.time-stack {
  display: flex;
  flex-direction: column;
  line-height: 1.4;
}

.size-primary {
  color: var(--text-1);
  font-weight: 500;
}

.time-date {
  font-size: var(--text-xs);
  color: var(--text-2);
  white-space: nowrap;
}

.time-clock {
  font-size: var(--text-xs);
  color: var(--text-3);
  white-space: nowrap;
}

.muted {
  font-size: var(--text-xs);
  color: var(--text-3);
}

.progress-hint {
  margin-top: 3px;
  font-size: var(--text-xs);
  color: var(--text-3);
}

.restore-progress {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.tip-focusable {
  display: inline-block;
  border-radius: var(--radius-xs);
}

.action-bar {
  display: inline-flex;
  align-items: center;
  justify-content: flex-end;
  gap: 4px;
  white-space: nowrap;
}

.action-bar :deep(.el-button + .el-button) {
  margin-left: 0;
}

.action-sep {
  display: inline-block;
  width: 1px;
  height: 12px;
  margin: 0 4px;
  background: var(--line);
  flex: none;
}
</style>
