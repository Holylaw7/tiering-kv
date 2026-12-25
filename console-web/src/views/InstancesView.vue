<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox, type FormInstance } from 'element-plus'
import { Plus, Refresh } from '@element-plus/icons-vue'
import { instanceApi } from '@/api'
import type { InstanceView } from '@/api/types'
import { useInstanceStore } from '@/stores/instance'
import { useAuthStore } from '@/stores/auth'
import EmptyState from '@/components/EmptyState.vue'
import StatCard from '@/components/StatCard.vue'
import StatusBadge from '@/components/StatusBadge.vue'
import PageToolbar from '@/components/PageToolbar.vue'

const store = useInstanceStore()
const auth = useAuthStore()
const rows = ref<InstanceView[]>([])
const onlineCount = computed(() => rows.value.filter((row) => row.status === 'UP').length)
const passwordCount = computed(() => rows.value.filter((row) => row.hasPassword).length)
const loading = ref(false)
const dialogVisible = ref(false)
const editingId = ref<number | null>(null)
const formRef = ref<FormInstance>()
const form = reactive({
  name: '',
  host: '127.0.0.1',
  port: 6379,
  password: '',
  remark: '',
  enabled: true,
  tlsEnabled: false,
  tlsVerifyHostname: true,
  tlsCaCert: ''
})

const rules = {
  name: [{ required: true, message: '请输入实例名称', trigger: 'blur' }],
  host: [{ required: true, message: '请输入主机地址', trigger: 'blur' }],
  port: [{ required: true, message: '请输入端口', trigger: 'blur' }]
}

async function load() {
  loading.value = true
  try {
    rows.value = await instanceApi.list()
  } finally {
    loading.value = false
  }
}

const editingOriginal = reactive({ host: '', port: 6379, hasPassword: false })

const endpointChangedWithSavedPassword = computed(() =>
  editingId.value !== null &&
  editingOriginal.hasPassword &&
  (form.host.trim() !== editingOriginal.host || form.port !== editingOriginal.port) &&
  !form.password.trim()
)

function openCreate() {
  editingId.value = null
  editingOriginal.host = ''
  editingOriginal.port = 6379
  editingOriginal.hasPassword = false
  Object.assign(form, {
    name: '',
    host: '127.0.0.1',
    port: 6379,
    password: '',
    remark: '',
    enabled: true,
    tlsEnabled: false,
    tlsVerifyHostname: true,
    tlsCaCert: ''
  })
  dialogVisible.value = true
}

function openEdit(row: InstanceView) {
  editingId.value = row.id
  editingOriginal.host = row.host
  editingOriginal.port = row.port
  editingOriginal.hasPassword = Boolean(row.hasPassword)
  Object.assign(form, {
    name: row.name,
    host: row.host,
    port: row.port,
    password: '',
    remark: row.remark ?? '',
    enabled: row.enabled,
    tlsEnabled: Boolean(row.tlsEnabled),
    tlsVerifyHostname: row.tlsVerifyHostname !== false,
    tlsCaCert: ''
  })
  dialogVisible.value = true
}

async function submit() {
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return
  const payload = { ...form }
  if (editingId.value) {
    await instanceApi.update(editingId.value, payload)
    ElMessage.success('实例已更新')
  } else {
    await instanceApi.create(payload)
    ElMessage.success('实例已纳管')
  }
  dialogVisible.value = false
  await Promise.all([load(), store.load()])
}

async function probe(row: InstanceView) {
  await instanceApi.probe(row.id)
  ElMessage.success('探测完成')
  await Promise.all([load(), store.load()])
}

async function remove(row: InstanceView) {
  await ElMessageBox.confirm(`确认删除实例 ${row.name}？该操作仅移除纳管关系`, '警告', { type: 'warning' })
  await instanceApi.remove(row.id)
  ElMessage.success('已删除')
  await Promise.all([load(), store.load()])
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
        <h2 class="page-title">实例管理</h2>
        <p class="page-subtitle">纳管 Tiering-KV 实例，控制面通过 RESP 协议访问，不依赖内核进程内 API。</p>
      </div>
      <div class="header-actions">
        <el-button v-if="auth.canOperate" type="primary" @click="openCreate">
          <el-icon><Plus /></el-icon> 纳管实例
        </el-button>
      </div>
    </div>

    <div class="kpi-grid">
      <StatCard label="纳管实例总数" :value="rows.length" tone="accent" hint="RESP 协议直连" />
      <StatCard label="在线 (UP)" :value="onlineCount" tone="success" hint="最近探测可达" />
      <StatCard
        label="离线 / 异常"
        :value="rows.length - onlineCount"
        :tone="rows.length - onlineCount > 0 ? 'danger' : 'terracotta'"
        hint="请检查网络或口令"
      />
      <StatCard label="已配置认证口令" :value="passwordCount" tone="indigo" hint="控制台加密托管" />
    </div>

    <div class="panel">
      <PageToolbar meta="控制面通过独立 RESP 连接池访问，不共享存储引擎进程">
        <el-button size="small" @click="load">
          <el-icon><Refresh /></el-icon> 刷新列表
        </el-button>
      </PageToolbar>

      <div class="table-frame">
        <el-table :data="rows" size="small">
          <template #empty>
            <div class="empty-pad">
              <EmptyState title="尚未纳管实例" description="点击右上角「纳管实例」添加第一个 Tiering-KV 节点。" />
            </div>
          </template>
          <el-table-column prop="name" label="名称" min-width="124" show-overflow-tooltip>
            <template #default="{ row }">
              <span class="name-strong">{{ row.name }}</span>
            </template>
          </el-table-column>
          <el-table-column label="地址" min-width="184">
            <template #default="{ row }">
              <div class="addr-cell">
                <span class="mono addr-text">{{ row.host }}:{{ row.port }}</span>
                <StatusBadge v-if="row.tlsEnabled" label="TLS" tone="accent" mono />
              </div>
            </template>
          </el-table-column>
          <el-table-column label="状态" width="94">
            <template #default="{ row }">
              <StatusBadge
                :label="row.status"
                :tone="row.status === 'UP' ? 'success' : row.status === 'DOWN' ? 'danger' : 'neutral'"
                dot
                mono
              />
            </template>
          </el-table-column>
          <el-table-column label="版本" width="76">
            <template #default="{ row }">
              <span class="mono muted">{{ row.version || '—' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="口令" width="84">
            <template #default="{ row }">
              <StatusBadge v-if="row.hasPassword" label="已配置" tone="accent" />
              <span v-else class="muted">无</span>
            </template>
          </el-table-column>
          <el-table-column prop="remark" label="备注" min-width="112" show-overflow-tooltip>
            <template #default="{ row }">
              <span class="muted">{{ row.remark || '—' }}</span>
            </template>
          </el-table-column>
          <el-table-column prop="lastProbeAt" label="最近探测" width="108">
            <template #default="{ row }">
              <div class="time-stack mono num">
                <span class="time-date">{{ splitDateTime(row.lastProbeAt)[0] }}</span>
                <span v-if="splitDateTime(row.lastProbeAt)[1]" class="time-clock">{{ splitDateTime(row.lastProbeAt)[1] }}</span>
              </div>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="166" align="right">
            <template #default="{ row }">
              <div class="action-bar">
                <el-button link type="primary" size="small" @click="probe(row as InstanceView)">探测</el-button>
                <el-button v-if="auth.canOperate" link type="primary" size="small" @click="openEdit(row as InstanceView)">编辑</el-button>
                <el-button v-if="auth.isAdmin" link type="danger" size="small" @click="remove(row as InstanceView)">删除</el-button>
              </div>
            </template>
          </el-table-column>
        </el-table>
      </div>
    </div>

    <el-dialog v-model="dialogVisible" :title="editingId ? '编辑实例' : '纳管实例'" width="480px" append-to-body>
      <el-form ref="formRef" :model="form" :rules="rules" label-width="92px">
        <el-form-item label="名称" prop="name">
          <el-input v-model="form.name" placeholder="如 local-6379" />
        </el-form-item>
        <el-form-item label="主机" prop="host">
          <el-input v-model="form.host" class="mono" placeholder="127.0.0.1" />
        </el-form-item>
        <el-form-item label="端口" prop="port">
          <el-input-number v-model="form.port" :min="1" :max="65535" controls-position="right" />
        </el-form-item>
        <el-form-item label="口令">
          <el-input
            v-model="form.password"
            type="password"
            show-password
            :placeholder="endpointChangedWithSavedPassword ? '主机/端口已变更，需重新输入新节点口令（留空将清除原口令）' : '未设置 AUTH 时留空'"
          />
          <div v-if="endpointChangedWithSavedPassword" class="muted" style="font-size: 12px; margin-top: 4px; color: var(--el-color-warning)">
            安全提示：变更主机或端口后将自动清除原托管口令以防凭据泄露；如新节点需认证请重新输入。
          </div>
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="form.remark" placeholder="可选" />
        </el-form-item>
        <el-form-item label="启用">
          <el-switch v-model="form.enabled" />
        </el-form-item>
        <el-form-item label="启用 TLS">
          <el-switch v-model="form.tlsEnabled" />
        </el-form-item>
        <el-form-item v-if="form.tlsEnabled" label="校验主机名">
          <el-switch v-model="form.tlsVerifyHostname" />
        </el-form-item>
        <el-form-item v-if="form.tlsEnabled" label="CA 证书">
          <el-input
            v-model="form.tlsCaCert"
            type="textarea"
            :rows="4"
            class="mono"
            placeholder="可选 PEM 格式根证书（留空使用系统信任库或保留已存证书）"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" @click="submit">保存</el-button>
      </template>
    </el-dialog>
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

.addr-cell {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}

.addr-text {
  color: var(--text-2);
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

.action-bar {
  display: inline-flex;
  align-items: center;
  justify-content: flex-end;
  gap: 8px;
  white-space: nowrap;
}

.action-bar :deep(.el-button + .el-button) {
  margin-left: 0;
}
</style>
