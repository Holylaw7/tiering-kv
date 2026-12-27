<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { auditApi } from '@/api'
import type { OpLog } from '@/api/types'
import EmptyState from '@/components/EmptyState.vue'
import StatusBadge from '@/components/StatusBadge.vue'
import PageToolbar from '@/components/PageToolbar.vue'

const AUDIT_ACTIONS = [
  'LOGIN',
  'LOGOUT',
  'PASSWORD_CHANGE',
  'INSTANCE_CREATE',
  'KEY_SET',
  'KEY_DELETE',
  'KEY_EXPIRE',
  'KEY_HSET',
  'TERMINAL_BLOCKED',
  'SLOWLOG_RESET',
  'CREATE_BACKUP',
  'VERIFY_BACKUP',
  'CREATE_SAFETY_SNAPSHOT',
  'RESTORE_BACKUP',
  'DOWNLOAD_BACKUP',
  'BACKUP_CHECKPOINT',
  'ALERT_RULE_CREATE',
  'ALERT_RESOLVE',
  'USER_CREATE',
  'USER_UPDATE',
  'USER_DELETE'
]

function suggestActions(queryString: string, cb: (results: Array<{ value: string }>) => void) {
  const q = queryString.trim().toUpperCase()
  const matched = q ? AUDIT_ACTIONS.filter((a) => a.includes(q)) : AUDIT_ACTIONS
  cb(matched.map((value) => ({ value })))
}

const router = useRouter()
const rows = ref<OpLog[]>([])
const total = ref(0)
const page = ref(1)
const size = ref(20)
const action = ref('')
const username = ref('')
const requestId = ref('')
const result = ref<string>('')
const range = ref<[string, string] | null>(null)
const loading = ref(false)
const exporting = ref(false)

function query(pageNo = page.value) {
  return {
    action: action.value || undefined,
    username: username.value || undefined,
    requestId: requestId.value.trim() || undefined,
    success: result.value === '' ? undefined : result.value === 'true',
    from: range.value?.[0] ? `${range.value[0]}T00:00:00` : undefined,
    to: range.value?.[1] ? `${range.value[1]}T23:59:59` : undefined,
    page: pageNo,
    size: size.value
  }
}

async function copyRequestId(id: string) {
  try {
    await navigator.clipboard.writeText(id)
    ElMessage.success('已复制 Request ID')
  } catch {
    requestId.value = id
    ElMessage.info('已填入筛选框')
  }
}

function openOpsLogs(id: string) {
  router.push({ path: '/ops-logs', query: { requestId: id } })
}

async function load() {
  loading.value = true
  try {
    const data = await auditApi.page(query())
    rows.value = data.items
    total.value = data.total
  } finally {
    loading.value = false
  }
}

function reset() {
  action.value = ''
  username.value = ''
  requestId.value = ''
  result.value = ''
  range.value = null
  page.value = 1
  load()
}

async function exportCsv() {
  exporting.value = true
  try {
    const blob = await auditApi.exportCsv(query(1))
    const url = URL.createObjectURL(blob)
    const link = document.createElement('a')
    const stamp = new Date().toISOString().slice(0, 19).replace(/[:T]/g, '-')
    link.href = url
    link.download = `audit-logs-${stamp}.csv`
    document.body.appendChild(link)
    link.click()
    document.body.removeChild(link)
    URL.revokeObjectURL(url)
    ElMessage.success('已导出当前筛选结果')
  } finally {
    exporting.value = false
  }
}

function splitDateTime(ts?: string | null): [string, string] {
  if (!ts) return ['—', '']
  const parts = ts.trim().split(/[ T]/)
  return parts.length >= 2 ? [parts[0], parts[1].slice(0, 8)] : [ts, '']
}

onMounted(load)
</script>

<template>
  <div class="page" v-loading="loading">
    <div class="page-header">
      <div>
        <h2 class="page-title">审计日志</h2>
        <p class="page-subtitle">所有写操作、登录行为与危险命令均留痕；支持按动作、操作人、Request ID 与时间区间筛选。</p>
      </div>
      <div class="header-actions">
        <el-button size="small" :loading="exporting" @click="exportCsv">导出 CSV</el-button>
      </div>
    </div>

    <div class="panel">
      <PageToolbar :meta="`共 ${total} 条审计记录`">
        <el-autocomplete
          v-model="action"
          :fetch-suggestions="suggestActions"
          placeholder="动作，如 KEY_DELETE"
          clearable
          class="f-action mono"
          @keyup.enter="load"
        />
        <el-input v-model="username" placeholder="操作人" clearable class="f-user" @keyup.enter="load" />
        <el-input v-model="requestId" placeholder="Request ID" clearable class="f-req mono" @keyup.enter="load" />
        <el-select v-model="result" placeholder="结果" clearable class="f-result">
          <el-option label="成功" value="true" />
          <el-option label="失败" value="false" />
        </el-select>
        <el-date-picker
          v-model="range"
          type="daterange"
          value-format="YYYY-MM-DD"
          start-placeholder="开始日期"
          end-placeholder="结束日期"
          class="f-range"
        />
        <el-button type="primary" size="small" @click="page = 1; load()">查询</el-button>
        <el-button size="small" @click="reset">重置</el-button>
      </PageToolbar>

      <div class="table-frame">
        <el-table :data="rows" size="small">
          <template #empty>
            <div class="empty-pad">
              <EmptyState title="没有匹配的审计记录" description="调整筛选条件，或清空筛选查看全部操作。" />
            </div>
          </template>
          <el-table-column prop="createdAt" label="时间" width="104">
            <template #default="{ row }">
              <div class="time-stack mono num">
                <span class="time-date">{{ splitDateTime(row.createdAt)[0] }}</span>
                <span v-if="splitDateTime(row.createdAt)[1]" class="time-clock">{{ splitDateTime(row.createdAt)[1] }}</span>
              </div>
            </template>
          </el-table-column>
          <el-table-column prop="username" label="操作人" width="102" show-overflow-tooltip>
            <template #default="{ row }"><span class="name-strong">{{ row.username }}</span></template>
          </el-table-column>
          <el-table-column label="动作" width="166">
            <template #default="{ row }">
              <StatusBadge :label="row.action" tone="neutral" mono />
            </template>
          </el-table-column>
          <el-table-column prop="target" label="对象" min-width="148" show-overflow-tooltip>
            <template #default="{ row }"><span class="mono">{{ row.target || '—' }}</span></template>
          </el-table-column>
          <el-table-column prop="detail" label="详情" min-width="156" show-overflow-tooltip />
          <el-table-column prop="ip" label="来源 IP" width="112">
            <template #default="{ row }"><span class="mono num muted">{{ row.ip || '—' }}</span></template>
          </el-table-column>
          <el-table-column label="Request ID" width="186">
            <template #default="{ row }">
              <div v-if="row.requestId" class="req-cell">
                <el-tooltip :content="`${row.requestId}（点击复制）`" placement="top" :trigger="['hover', 'focus']">
                  <el-button
                    link
                    size="small"
                    class="mono req-link"
                    @click="copyRequestId(row.requestId)"
                  >
                    {{ row.requestId.length > 14 ? `${row.requestId.slice(0, 14)}…` : row.requestId }}
                  </el-button>
                </el-tooltip>
                <el-button
                  link
                  type="primary"
                  size="small"
                  class="req-jump"
                  @click="openOpsLogs(row.requestId)"
                >
                  查日志
                </el-button>
              </div>
              <span v-else class="muted">—</span>
            </template>
          </el-table-column>
          <el-table-column label="结果" width="90" align="right">
            <template #default="{ row }">
              <StatusBadge
                :label="row.success ? '成功' : '失败'"
                :tone="row.success ? 'success' : 'danger'"
                dot
              />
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
  </div>
</template>

<style scoped>
.header-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.table-frame {
  border: 1px solid var(--line);
  border-radius: var(--radius);
  overflow: hidden;
}

.empty-pad {
  padding: 10px 16px;
}

.name-strong {
  font-weight: 500;
  color: var(--text);
}

.pager {
  margin-top: 14px;
  justify-content: flex-end;
}

.f-action {
  width: 184px;
}

.f-user {
  width: 120px;
}

.f-req {
  width: 152px;
}

.f-result {
  width: 104px;
}

.f-range {
  width: 240px;
}

.req-cell {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.req-link {
  font-size: var(--text-xs);
  padding: 0;
}

.req-jump {
  font-size: var(--text-xs);
  padding: 0;
}

.muted {
  color: var(--text-3);
  font-size: var(--text-xs);
}

.time-stack {
  display: flex;
  flex-direction: column;
  line-height: 1.4;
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
</style>
