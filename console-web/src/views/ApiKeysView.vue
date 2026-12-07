<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox, type FormInstance } from 'element-plus'
import { CopyDocument, Plus } from '@element-plus/icons-vue'
import { apiKeyApi } from '@/api'
import type { ApiKeyScopeView, ApiKeyView } from '@/api/types'
import { useAuthStore } from '@/stores/auth'
import EmptyState from '@/components/EmptyState.vue'
import PageToolbar from '@/components/PageToolbar.vue'
import StatusBadge from '@/components/StatusBadge.vue'

const auth = useAuthStore()
const loading = ref(false)
const rows = ref<ApiKeyView[]>([])
const scopes = ref<ApiKeyScopeView[]>([])
const keyword = ref('')
const statusFilter = ref<'ALL' | 'ACTIVE' | 'INACTIVE'>('ALL')

const createVisible = ref(false)
const creating = ref(false)
const formRef = ref<FormInstance>()
const form = reactive({
  name: '',
  description: '',
  scopes: [] as string[],
  expiresInDays: 90 as number | undefined
})

const createdPlaintextVisible = ref(false)
const createdPlaintext = ref('')
const createdKeyName = ref('')

const rules = {
  name: [{ required: true, message: '请输入 API Key 名称', trigger: 'blur' }],
  scopes: [
    {
      validator: (_rule: unknown, value: string[], callback: (err?: Error) => void) => {
        if (!Array.isArray(value) || value.length === 0) {
          callback(new Error('请至少选择一个最小权限 Scope'))
        } else {
          callback()
        }
      },
      trigger: 'change'
    }
  ]
}

const filteredRows = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  return rows.value.filter((item) => {
    const active = item.status === 1 && !item.expired
    if (statusFilter.value === 'ACTIVE' && !active) return false
    if (statusFilter.value === 'INACTIVE' && active) return false
    if (!kw) return true
    return (
      item.name.toLowerCase().includes(kw) ||
      item.keyPrefix.toLowerCase().includes(kw) ||
      item.ownerUsername.toLowerCase().includes(kw) ||
      item.scopes.some((s) => s.toLowerCase().includes(kw))
    )
  })
})

const activeCount = computed(() => rows.value.filter((item) => item.status === 1 && !item.expired).length)

async function load() {
  loading.value = true
  try {
    const [list, scopeList] = await Promise.all([apiKeyApi.list(), apiKeyApi.scopes()])
    rows.value = list
    scopes.value = scopeList
  } finally {
    loading.value = false
  }
}

function openCreate() {
  form.name = ''
  form.description = ''
  form.scopes = scopes.value.some((s) => s.code === 'metrics:read' && s.allowedForCurrentUser)
    ? ['metrics:read']
    : []
  form.expiresInDays = 90
  createVisible.value = true
}

async function submitCreate() {
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return
  creating.value = true
  try {
    const res = await apiKeyApi.create({
      name: form.name.trim(),
      description: form.description.trim() || undefined,
      scopes: [...form.scopes],
      expiresInDays: form.expiresInDays || undefined
    })
    createVisible.value = false
    createdKeyName.value = res.key.name
    createdPlaintext.value = res.plaintextKey
    createdPlaintextVisible.value = true
    await load()
  } finally {
    creating.value = false
  }
}

async function copyText(text: string, label: string) {
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success(`${label}已复制到剪贴板`)
  } catch {
    ElMessage.warning('浏览器未授权剪贴板访问，请手动选中复制')
  }
}

async function revoke(row: ApiKeyView) {
  await ElMessageBox.confirm(
    `确认立即吊销 API Key「${row.name}」（${row.keyPrefix}…）？吊销后所有使用该密钥的自动化客户端将立刻收到 401。`,
    '吊销 API Key',
    { type: 'warning', confirmButtonText: '确认吊销', cancelButtonText: '取消' }
  )
  await apiKeyApi.revoke(row.id)
  ElMessage.success('API Key 已吊销')
  await load()
}

function statusMeta(row: ApiKeyView): { label: string; tone: 'success' | 'warn' | 'neutral' } {
  if (row.status !== 1) return { label: '已吊销', tone: 'neutral' }
  if (row.expired) return { label: '已过期', tone: 'warn' }
  return { label: '生效中', tone: 'success' }
}

onMounted(load)
</script>

<template>
  <div class="page" v-loading="loading">
    <div class="page-header">
      <div>
        <h2 class="page-title">API Key 管理</h2>
        <p class="page-subtitle">
          面向 Prometheus 指标抓取、CI/CD 备份与自动化探活的细粒度凭证；服务端仅落库 SHA-256 散列，明文仅创建瞬间展示一次。
        </p>
      </div>
      <el-button type="primary" data-testid="create-apikey-btn" @click="openCreate">
        <el-icon><Plus /></el-icon> 新建 API Key
      </el-button>
    </div>

    <div class="policy-strip">
      <div class="policy-item">
        <StatusBadge label="零明文落库" tone="accent" />
        <span>固定 <code>tkv_</code> 前缀 + 256-bit CSPRNG，服务端仅保存前缀索引与单向 SHA-256 哈希。</span>
      </div>
      <div class="policy-item">
        <StatusBadge label="Default-Deny" tone="success" />
        <span>严格按 Scope 白名单放行接口；用户管理、API Key 管理与修改密码端点对所有 API Key 永久封禁。</span>
      </div>
      <div class="policy-item">
        <StatusBadge label="认证方式" tone="neutral" />
        <span>支持 <code>X-API-Key: tkv_...</code> 或 <code>Authorization: Bearer tkv_...</code>（Prometheus 需 <code>metrics:read</code>）。</span>
      </div>
    </div>

    <div class="panel">
      <PageToolbar :meta="`共 ${rows.length} 个密钥 · ${activeCount} 个生效中`">
        <el-input
          v-model="keyword"
          placeholder="搜索名称 / 前缀 / Scope"
          clearable
          style="width: 220px"
        />
        <el-segmented
          v-model="statusFilter"
          size="small"
          :options="[
            { label: '全部', value: 'ALL' },
            { label: '生效中', value: 'ACTIVE' },
            { label: '失效/吊销', value: 'INACTIVE' }
          ]"
        />
        <el-button size="small" @click="load">刷新</el-button>
      </PageToolbar>

      <div class="table-frame">
        <el-table :data="filteredRows" size="small">
          <template #empty>
            <div class="empty-pad">
              <EmptyState
                title="暂无 API Key"
                description="点击右上角「新建 API Key」，为监控采集或运维脚本签发最小权限凭证。"
              />
            </div>
          </template>
          <el-table-column label="名称" min-width="160">
            <template #default="{ row }">
              <div class="key-name-cell">
                <span class="name-strong">{{ row.name }}</span>
                <span v-if="row.description" class="desc-muted">{{ row.description }}</span>
              </div>
            </template>
          </el-table-column>
          <el-table-column label="前缀" width="142">
            <template #default="{ row }">
              <span class="mono prefix-chip">{{ row.keyPrefix }}…</span>
            </template>
          </el-table-column>
          <el-table-column label="权限 Scope" min-width="210">
            <template #default="{ row }">
              <div class="scope-tags">
                <span v-for="sc in row.scopes" :key="sc" class="mono scope-pill">{{ sc }}</span>
              </div>
            </template>
          </el-table-column>
          <el-table-column v-if="auth.isAdmin" label="属主" width="120">
            <template #default="{ row }">
              <span class="mono muted">{{ row.ownerUsername }}</span>
            </template>
          </el-table-column>
          <el-table-column label="状态" width="96">
            <template #default="{ row }">
              <StatusBadge :label="statusMeta(row as ApiKeyView).label" :tone="statusMeta(row as ApiKeyView).tone" dot />
            </template>
          </el-table-column>
          <el-table-column label="过期时间" width="166">
            <template #default="{ row }">
              <span class="mono num muted">{{ row.expiresAt || '永不过期' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="最近使用" width="184">
            <template #default="{ row }">
              <div v-if="row.lastUsedAt" class="used-cell">
                <span class="mono num">{{ row.lastUsedAt }}</span>
                <span v-if="row.lastUsedIp" class="mono muted">{{ row.lastUsedIp }}</span>
              </div>
              <span v-else class="muted">尚未使用</span>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="96" align="right">
            <template #default="{ row }">
              <el-button
                v-if="row.status === 1"
                link
                type="danger"
                size="small"
                @click="revoke(row as ApiKeyView)"
              >
                吊销
              </el-button>
              <span v-else class="muted">—</span>
            </template>
          </el-table-column>
        </el-table>
      </div>
    </div>

    <el-dialog v-model="createVisible" title="新建 API Key" width="540px" append-to-body>
      <el-form ref="formRef" :model="form" :rules="rules" label-width="96px">
        <el-form-item label="名称" prop="name">
          <el-input v-model="form.name" placeholder="例如 prometheus-scraper / nightly-backup" maxlength="64" />
        </el-form-item>
        <el-form-item label="用途说明" prop="description">
          <el-input v-model="form.description" placeholder="可选：记录该凭证的消费系统与责任人" maxlength="255" />
        </el-form-item>
        <el-form-item label="有效期">
          <el-select v-model="form.expiresInDays" placeholder="选择有效期" clearable style="width: 100%">
            <el-option :value="7" label="7 天（短期临时凭证）" />
            <el-option :value="30" label="30 天" />
            <el-option :value="90" label="90 天（推荐轮换周期）" />
            <el-option :value="180" label="180 天" />
            <el-option :value="365" label="365 天" />
          </el-select>
        </el-form-item>
        <el-form-item label="权限 Scope" prop="scopes">
          <el-checkbox-group v-model="form.scopes" class="scope-checklist">
            <label
              v-for="item in scopes"
              :key="item.code"
              class="scope-option"
              :class="{ 'is-disabled': !item.allowedForCurrentUser }"
            >
              <el-checkbox :value="item.code" :disabled="!item.allowedForCurrentUser">
                <span class="mono scope-code">{{ item.code }}</span>
                <StatusBadge
                  :label="item.minRole"
                  :tone="item.minRole === 'ADMIN' ? 'accent' : item.minRole === 'OPS' ? 'success' : 'neutral'"
                  mono
                />
              </el-checkbox>
              <span class="scope-desc">{{ item.description }}</span>
            </label>
          </el-checkbox-group>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="creating" @click="submitCreate">立即生成</el-button>
      </template>
    </el-dialog>

    <el-dialog
      v-model="createdPlaintextVisible"
      title="API Key 创建成功（仅此一次展示明文）"
      width="560px"
      append-to-body
      :close-on-click-modal="false"
    >
      <el-alert
        title="服务端仅保存单向 SHA-256 散列值，关闭此弹窗后将无法再次查看该明文密钥，请立即安全保存。"
        type="warning"
        show-icon
        :closable="false"
        style="margin-bottom: 16px"
      />
      <div class="secret-meta">密钥名称：<strong>{{ createdKeyName }}</strong></div>
      <div class="secret-box">
        <code class="mono secret-value" data-testid="created-plaintext-key">{{ createdPlaintext }}</code>
        <el-button type="primary" size="small" @click="copyText(createdPlaintext, 'API Key')">
          <el-icon><CopyDocument /></el-icon> 复制
        </el-button>
      </div>
      <div class="curl-snippet">
        <div class="snippet-head">
          <span>快速调用示例</span>
          <el-button
            link
            size="small"
            @click="copyText(`curl -H 'X-API-Key: ${createdPlaintext}' http://<console-host>/api/v1/dashboard/overview`, '示例命令')"
          >
            复制命令
          </el-button>
        </div>
        <pre class="mono">curl -H "X-API-Key: {{ createdPlaintext }}" http://&lt;console-host&gt;/api/v1/dashboard/overview</pre>
      </div>
      <template #footer>
        <el-button type="primary" @click="createdPlaintextVisible = false">我已妥善保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.policy-strip {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
  margin-bottom: 16px;
}

.policy-item {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 8px;
  padding: 12px 14px;
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--surface);
  font-size: var(--text-xs);
  line-height: 1.55;
  color: var(--text-2);
}

.policy-item code {
  padding: 1px 4px;
  border-radius: var(--radius-xs);
  background: var(--surface-2);
  color: var(--text);
  font-family: var(--font-mono);
}

.key-name-cell {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.name-strong {
  font-weight: 500;
  color: var(--text);
}

.desc-muted {
  font-size: var(--text-xs);
  color: var(--text-3);
}

.prefix-chip {
  padding: 2px 6px;
  border: 1px solid var(--line);
  border-radius: var(--radius-xs);
  background: var(--surface-2);
  font-size: var(--text-xs);
  color: var(--text-1);
}

.scope-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
}

.scope-pill {
  padding: 1px 6px;
  border-radius: var(--radius-xs);
  border: 1px solid var(--accent-line);
  background: var(--accent-soft);
  color: var(--accent);
  font-size: var(--text-xs);
}

.used-cell {
  display: flex;
  flex-direction: column;
  gap: 1px;
  font-size: var(--text-xs);
}

.muted {
  color: var(--text-3);
}

.scope-checklist {
  display: flex;
  flex-direction: column;
  gap: 8px;
  width: 100%;
}

.scope-option {
  display: flex;
  flex-direction: column;
  gap: 3px;
  padding: 8px 10px;
  border: 1px solid var(--line);
  border-radius: var(--radius-sm);
  background: var(--surface-2);
}

.scope-option.is-disabled {
  opacity: 0.58;
}

.scope-code {
  margin-right: 8px;
  font-weight: 500;
  color: var(--text);
}

.scope-desc {
  padding-left: 22px;
  font-size: var(--text-xs);
  color: var(--text-3);
}

.secret-meta {
  margin-bottom: 10px;
  font-size: var(--text-sm);
  color: var(--text-2);
}

.secret-box {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 10px 12px;
  border: 1px solid var(--accent-line);
  border-radius: var(--radius-sm);
  background: var(--surface-2);
}

.secret-value {
  font-size: var(--text-xs);
  word-break: break-all;
  color: var(--text);
}

.curl-snippet {
  margin-top: 14px;
  padding: 10px 12px;
  border: 1px solid var(--line);
  border-radius: var(--radius-sm);
  background: var(--surface-2);
}

.snippet-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 6px;
  font-size: var(--text-xs);
  color: var(--text-3);
}

.curl-snippet pre {
  margin: 0;
  white-space: pre-wrap;
  word-break: break-all;
  font-size: var(--text-xs);
  color: var(--text-1);
}

@media (max-width: 960px) {
  .policy-strip {
    grid-template-columns: 1fr;
  }
}
</style>
