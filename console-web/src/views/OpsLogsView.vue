<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { Download, Refresh, Setting } from '@element-plus/icons-vue'
import { opsApi } from '@/api'
import type { LogLevelStateView, OpsLogEntry, OpsLogPageView } from '@/api/types'
import { useAuthStore } from '@/stores/auth'
import { useInstanceStore } from '@/stores/instance'
import EmptyState from '@/components/EmptyState.vue'
import PageToolbar from '@/components/PageToolbar.vue'
import StatusBadge from '@/components/StatusBadge.vue'

const DEFAULT_EVENT_CODES = [
  'GENERAL',
  'STORAGE_WAL_ROTATE_FAIL',
  'STORAGE_FSYNC_SLOW',
  'STORAGE_MANIFEST_COMMIT_FAIL',
  'STORAGE_COMPACTION_FAIL',
  'NET_BUDGET_SOFT_EXCEEDED',
  'NET_BUDGET_HARD_KICK',
  'NET_BACKPRESSURE_STATE_CHANGE',
  'NET_SLOW_CMD',
  'AUTH_LOGIN_FAIL',
  'AUTH_APIKEY_DENIED',
  'AUTH_PATH_BLOCKED',
  'LIFECYCLE_BOOT_GUARD_FAIL',
  'LIFECYCLE_SHUTDOWN_DRAIN_START',
  'LIFECYCLE_SHUTDOWN_DRAIN_TIMEOUT'
]

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const instanceStore = useInstanceStore()

const loading = ref(false)
const exporting = ref(false)
const requestId = ref('')
const level = ref('')
const eventCode = ref('')
const page = ref(1)
const size = ref(50)
const view = ref<OpsLogPageView | null>(null)

const rows = computed<OpsLogEntry[]>(() => view.value?.items ?? [])
const total = computed(() => view.value?.total ?? 0)
const eventCodeOptions = computed(() =>
  view.value?.eventCodes?.length ? view.value.eventCodes : DEFAULT_EVENT_CODES
)

function levelTone(lv: string): 'danger' | 'warn' | 'accent' | 'neutral' {
  const upper = (lv || '').toUpperCase()
  if (upper === 'ERROR') return 'danger'
  if (upper === 'WARN') return 'warn'
  if (upper === 'INFO') return 'accent'
  return 'neutral'
}

function formatCtx(ctx: Record<string, unknown> | undefined): string {
  try {
    return JSON.stringify(ctx ?? {}, null, 2)
  } catch {
    return '{}'
  }
}

async function copyId(id: string) {
  try {
    await navigator.clipboard.writeText(id)
    ElMessage.success('已复制 Request ID')
  } catch {
    requestId.value = id
    ElMessage.info('已填入 Request ID 筛选框')
  }
}

function filterByRequestId(id: string) {
  requestId.value = id
  page.value = 1
  load()
}

async function load() {
  loading.value = true
  try {
    view.value = await opsApi.logs({
      requestId: requestId.value.trim() || undefined,
      level: level.value || undefined,
      eventCode: eventCode.value || undefined,
      page: page.value,
      size: size.value
    })
  } finally {
    loading.value = false
  }
}

function reset() {
  requestId.value = ''
  level.value = ''
  eventCode.value = ''
  page.value = 1
  if (route.query.requestId) {
    router.replace({ path: '/ops-logs' })
  }
  load()
}

async function downloadDiagBundle() {
  exporting.value = true
  try {
    const blob = await opsApi.diagBundle({
      instanceId: instanceStore.selectedId ?? undefined
    })
    const url = URL.createObjectURL(blob)
    const link = document.createElement('a')
    const stamp = new Date().toISOString().slice(0, 19).replace(/[:T]/g, '-')
    link.href = url
    link.download = `tiering-kv-diag-${stamp}.zip`
    document.body.appendChild(link)
    link.click()
    document.body.removeChild(link)
    URL.revokeObjectURL(url)
    ElMessage.success('脱敏诊断包已导出（已记录审计日志）')
  } finally {
    exporting.value = false
  }
}

// 仅 ADMIN 可见的动态日志调级弹窗
const logLevelVisible = ref(false)
const logLevelLoading = ref(false)
const logLevelSaving = ref(false)
const logLevelState = ref<LogLevelStateView | null>(null)
const logLevelForm = reactive({
  logger: 'io.tieringkv.webconsole.service.RespGateway',
  level: 'DEBUG',
  ttlMinutes: 15
})

async function openLogLevelDialog() {
  logLevelVisible.value = true
  await loadLogLevelState()
}

async function loadLogLevelState() {
  logLevelLoading.value = true
  try {
    logLevelState.value = await opsApi.logLevels()
    if (logLevelState.value) {
      logLevelForm.ttlMinutes = logLevelState.value.defaultTtlMinutes
    }
  } finally {
    logLevelLoading.value = false
  }
}

async function submitLogLevel() {
  if (!logLevelForm.logger.trim()) {
    ElMessage.warning('请填写白名单 Logger 名称（io.tieringkv.*）')
    return
  }
  logLevelSaving.value = true
  try {
    await opsApi.updateLogLevel({
      logger: logLevelForm.logger.trim(),
      level: logLevelForm.level,
      ttlMinutes: logLevelForm.ttlMinutes
    })
    ElMessage.success(`已调整 ${logLevelForm.logger.trim()} 为 ${logLevelForm.level}（到期自动回落）`)
    await loadLogLevelState()
  } finally {
    logLevelSaving.value = false
  }
}

async function revertLogLevel(loggerName: string) {
  await opsApi.revertLogLevel(loggerName)
  ElMessage.success(`已恢复 ${loggerName} 原始日志级别`)
  await loadLogLevelState()
}

function syncFromRoute() {
  const qReq = typeof route.query.requestId === 'string' ? route.query.requestId.trim() : ''
  if (qReq) {
    requestId.value = qReq
    page.value = 1
  }
}

watch(
  () => route.query.requestId,
  () => {
    syncFromRoute()
    load()
  }
)

onMounted(() => {
  syncFromRoute()
  load()
})
</script>

<template>
  <div class="page" v-loading="loading">
    <div class="page-header">
      <div>
        <h2 class="page-title">运维日志</h2>
        <p class="page-subtitle">
          统一结构化 JSONL 运维日志检索与全链路 Request ID 追踪；支持一键导出脱敏诊断包与双账本快照。
        </p>
      </div>
      <div class="header-actions">
        <el-button size="small" @click="load">
          <el-icon><Refresh /></el-icon> 刷新
        </el-button>
        <el-button size="small" type="primary" plain :loading="exporting" @click="downloadDiagBundle">
          <el-icon><Download /></el-icon> 导出脱敏诊断包
        </el-button>
        <el-button v-if="auth.isAdmin" size="small" @click="openLogLevelDialog">
          <el-icon><Setting /></el-icon> 动态调级
        </el-button>
      </div>
    </div>

    <el-alert
      v-if="view?.truncated"
      type="warning"
      show-icon
      :closable="false"
      class="gap-bottom"
      :title="`已触达安全扫描上限（已扫描 ${view.scannedLines} 行），请补充 Request ID 或事件码缩小检索范围。`"
    />

    <div class="panel">
      <PageToolbar :meta="`匹配 ${total} 条 · 已扫描 ${view?.scannedLines ?? 0} 行`">
        <el-input
          v-model="requestId"
          placeholder="Request ID"
          clearable
          class="f-req mono"
          @keyup.enter="page = 1; load()"
        />
        <el-select v-model="level" placeholder="级别" clearable class="f-level" @change="page = 1; load()">
          <el-option label="ERROR" value="ERROR" />
          <el-option label="WARN" value="WARN" />
          <el-option label="INFO" value="INFO" />
          <el-option label="DEBUG" value="DEBUG" />
        </el-select>
        <el-select
          v-model="eventCode"
          placeholder="事件码"
          clearable
          filterable
          class="f-code mono"
          @change="page = 1; load()"
        >
          <el-option v-for="code in eventCodeOptions" :key="code" :label="code" :value="code" />
        </el-select>
        <el-button type="primary" size="small" @click="page = 1; load()">查询</el-button>
        <el-button size="small" @click="reset">重置</el-button>
      </PageToolbar>

      <div class="table-frame">
        <el-table :data="rows" size="small">
          <template #empty>
            <div class="empty-pad">
              <EmptyState title="暂无匹配的运维日志" description="请调整 Request ID、级别或事件码筛选条件。" />
            </div>
          </template>
          <el-table-column type="expand" width="42">
            <template #default="{ row }">
              <div class="ctx-box">
                <div class="ctx-meta mono">
                  <span>service={{ row.service || '—' }}</span>
                  <span v-if="row.connId">connId={{ row.connId }}</span>
                  <span v-if="row.shardId !== null && row.shardId !== undefined">shardId={{ row.shardId }}</span>
                </div>
                <pre class="ctx-json mono">{{ formatCtx(row.ctx) }}</pre>
              </div>
            </template>
          </el-table-column>
          <el-table-column prop="ts" label="时间 (UTC)" width="194">
            <template #default="{ row }">
              <span class="mono num muted">{{ row.ts || '—' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="级别" width="90">
            <template #default="{ row }">
              <StatusBadge :label="row.level" :tone="levelTone(row.level)" dot mono />
            </template>
          </el-table-column>
          <el-table-column label="事件码" width="224">
            <template #default="{ row }">
              <StatusBadge :label="row.eventCode || 'GENERAL'" tone="neutral" mono />
            </template>
          </el-table-column>
          <el-table-column prop="module" label="模块" width="94">
            <template #default="{ row }">
              <span class="mono muted">{{ row.module || '—' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="Request ID" width="166">
            <template #default="{ row }">
              <div v-if="row.requestId" class="req-ops">
                <el-button link size="small" class="mono req-btn" @click="filterByRequestId(row.requestId)">
                  {{ row.requestId.length > 14 ? `${row.requestId.slice(0, 14)}…` : row.requestId }}
                </el-button>
                <el-button link type="primary" size="small" class="req-btn" @click="copyId(row.requestId)">
                  复制
                </el-button>
              </div>
              <span v-else class="muted">—</span>
            </template>
          </el-table-column>
          <el-table-column prop="msg" label="消息（已脱敏）" min-width="260" show-overflow-tooltip>
            <template #default="{ row }">
              <span class="msg-text">{{ row.msg }}</span>
            </template>
          </el-table-column>
        </el-table>
      </div>

      <el-pagination
        v-model:current-page="page"
        :page-size="size"
        :total="total"
        layout="prev, pager, next, total"
        class="pager"
        @current-change="load"
      />
    </div>

    <el-dialog v-model="logLevelVisible" title="动态日志级别调节（仅 ADMIN · TTL 自动回落）" width="600px" append-to-body>
      <div v-loading="logLevelLoading">
        <el-form label-width="104px" size="small" @submit.prevent>
          <el-form-item label="Logger 名称">
            <el-input
              v-model="logLevelForm.logger"
              class="mono"
              placeholder="仅限 io.tieringkv.* 白名单"
            />
          </el-form-item>
          <el-form-item label="目标级别">
            <el-select v-model="logLevelForm.level" style="width: 160px">
              <el-option label="DEBUG" value="DEBUG" />
              <el-option label="INFO" value="INFO" />
              <el-option label="WARN" value="WARN" />
              <el-option label="ERROR" value="ERROR" />
              <el-option label="TRACE" value="TRACE" />
            </el-select>
          </el-form-item>
          <el-form-item label="自动回落 TTL">
            <el-input-number
              v-model="logLevelForm.ttlMinutes"
              :min="1"
              :max="logLevelState?.maxTtlMinutes ?? 60"
            />
            <span class="ttl-hint">分钟（到期自动恢复原级别）</span>
          </el-form-item>
          <el-form-item>
            <el-button type="primary" :loading="logLevelSaving" @click="submitLogLevel">应用并留痕</el-button>
          </el-form-item>
        </el-form>

        <div class="override-head">当前生效中的临时调级</div>
        <el-table :data="logLevelState?.activeOverrides ?? []" size="small" empty-text="当前无临时覆盖">
          <el-table-column prop="logger" label="Logger" min-width="200" show-overflow-tooltip>
            <template #default="{ row }"><span class="mono">{{ row.logger }}</span></template>
          </el-table-column>
          <el-table-column label="级别变更" width="136">
            <template #default="{ row }">
              <span class="mono">{{ row.originalLevel }} → {{ row.activeLevel }}</span>
            </template>
          </el-table-column>
          <el-table-column label="剩余" width="84">
            <template #default="{ row }"><span class="mono num">{{ row.remainingSeconds }}s</span></template>
          </el-table-column>
          <el-table-column label="操作" width="76" align="right">
            <template #default="{ row }">
              <el-button link type="danger" size="small" @click="revertLogLevel(row.logger)">恢复</el-button>
            </template>
          </el-table-column>
        </el-table>
      </div>
    </el-dialog>
  </div>
</template>

<style scoped>
.header-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.gap-bottom {
  margin-bottom: 14px;
}

.table-frame {
  border: 1px solid var(--line);
  border-radius: var(--radius);
  overflow: hidden;
}

.empty-pad {
  padding: 10px 16px;
}

.f-req {
  width: 196px;
}

.f-level {
  width: 112px;
}

.f-code {
  width: 248px;
}

.req-ops {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.req-btn {
  padding: 0;
  font-size: var(--text-xs);
}

.msg-text {
  color: var(--text-1);
}

.muted {
  color: var(--text-3);
  font-size: var(--text-xs);
}

.ctx-box {
  padding: 10px 16px;
  background: var(--surface-2);
  border-top: 1px solid var(--line-soft);
}

.ctx-meta {
  display: flex;
  gap: 14px;
  font-size: var(--text-xs);
  color: var(--text-3);
  margin-bottom: 6px;
}

.ctx-json {
  margin: 0;
  padding: 8px 10px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--line);
  background: var(--surface);
  font-size: var(--text-xs);
  color: var(--text-1);
  overflow-x: auto;
}

.pager {
  margin-top: 14px;
  justify-content: flex-end;
}

.ttl-hint {
  margin-left: 8px;
  font-size: var(--text-xs);
  color: var(--text-3);
}

.override-head {
  font-size: var(--text-sm);
  font-weight: 600;
  margin: 12px 0 8px;
  color: var(--text);
}
</style>
