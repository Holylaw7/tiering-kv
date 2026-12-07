<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox, type FormInstance } from 'element-plus'
import { Plus } from '@element-plus/icons-vue'
import { userApi } from '@/api'
import type { UserView } from '@/api/types'
import { useAuthStore } from '@/stores/auth'
import EmptyState from '@/components/EmptyState.vue'
import StatusBadge from '@/components/StatusBadge.vue'
import PageToolbar from '@/components/PageToolbar.vue'

const auth = useAuthStore()
const rows = ref<UserView[]>([])
const total = ref(0)
const page = ref(1)
const size = ref(20)
const keyword = ref('')
const loading = ref(false)
const dialogVisible = ref(false)
const editingId = ref<number | null>(null)
const formRef = ref<FormInstance>()

const enabledAdminCount = computed(
  () => rows.value.filter((u) => u.role === 'ADMIN' && u.status === 1).length
)

function isLastEnabledAdmin(row: UserView): boolean {
  return (
    row.role === 'ADMIN' &&
    row.status === 1 &&
    !keyword.value &&
    total.value <= rows.value.length &&
    enabledAdminCount.value <= 1
  )
}

const editingRow = computed(() =>
  editingId.value ? rows.value.find((u) => u.id === editingId.value) ?? null : null
)
const editingLastAdmin = computed(() =>
  editingRow.value ? isLastEnabledAdmin(editingRow.value) : false
)

function deleteDisabledReason(row: UserView): string | null {
  if (auth.user?.id === row.id) {
    return '当前登录账号不可删除（请使用其他管理员账号操作）'
  }
  if (isLastEnabledAdmin(row)) {
    return '受「最后一个管理员」保护，系统至少需保留一名启用状态的管理员'
  }
  return null
}

const form = reactive({ username: '', password: '', nickname: '', email: '', role: 'VIEWER' })
const rules = {
  username: [{ required: true, message: '请输入用户名', trigger: 'blur' }],
  password: [{ required: true, message: '请输入密码', trigger: 'blur' }],
  role: [{ required: true, message: '请选择角色', trigger: 'change' }]
}

async function load() {
  loading.value = true
  try {
    const result = await userApi.page({ keyword: keyword.value || undefined, page: page.value, size: size.value })
    rows.value = result.items
    total.value = result.total
  } finally {
    loading.value = false
  }
}

function openCreate() {
  editingId.value = null
  Object.assign(form, { username: '', password: '', nickname: '', email: '', role: 'VIEWER' })
  dialogVisible.value = true
}

function openEdit(row: UserView) {
  editingId.value = row.id
  Object.assign(form, {
    username: row.username,
    password: '',
    nickname: row.nickname ?? '',
    email: row.email ?? '',
    role: row.role
  })
  dialogVisible.value = true
}

async function submit() {
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return
  if (editingId.value) {
    await userApi.update(editingId.value, {
      nickname: form.nickname,
      email: form.email || null,
      role: form.role
    })
    ElMessage.success('用户已更新')
  } else {
    await userApi.create({ ...form })
    ElMessage.success('用户已创建')
  }
  dialogVisible.value = false
  await load()
}

async function resetPassword(row: UserView) {
  const { value } = await ElMessageBox.prompt(`为 ${row.username} 设置新口令`, '重置口令', {
    inputType: 'password',
    inputPattern: /^.{6,64}$/,
    inputErrorMessage: '密码长度需在 6-64 之间'
  })
  await userApi.resetPassword(row.id, value)
  ElMessage.success('口令已重置')
}

async function remove(row: UserView) {
  await ElMessageBox.confirm(`确认删除用户 ${row.username}？`, '提示', { type: 'warning' })
  await userApi.remove(row.id)
  ElMessage.success('已删除')
  await load()
}

onMounted(load)
</script>

<template>
  <div class="page" v-loading="loading">
    <div class="page-header">
      <div>
        <h2 class="page-title">用户管理</h2>
        <p class="page-subtitle">ADMIN 全权 / OPS 运维读写 / VIEWER 只读，删除与降级受"最后一个管理员"保护。</p>
      </div>
      <el-button type="primary" @click="openCreate"><el-icon><Plus /></el-icon> 新建</el-button>
    </div>

    <div class="rbac-grid">
      <div class="rbac-card is-admin">
        <div class="rbac-head">
          <StatusBadge label="ADMIN" tone="accent" mono />
          <span class="rbac-title">系统管理员</span>
        </div>
        <p class="rbac-desc">全量权限：含用户账号、角色变更、审计检索导出与全量数据恢复。</p>
      </div>
      <div class="rbac-card is-ops">
        <div class="rbac-head">
          <StatusBadge label="OPS" tone="success" mono />
          <span class="rbac-title">运维人员</span>
        </div>
        <p class="rbac-desc">业务写权限：实例维护、键值读写、终端执行、慢日志重置、物理快照与备份创建。</p>
      </div>
      <div class="rbac-card is-viewer">
        <div class="rbac-head">
          <StatusBadge label="VIEWER" tone="neutral" mono />
          <span class="rbac-title">只读成员</span>
        </div>
        <p class="rbac-desc">只读观察：浏览监控面板、键空间只读查看、慢日志与备份记录；审计与用户管理不可见。</p>
      </div>
    </div>

    <div class="panel">
      <PageToolbar :meta="`共 ${total} 位账号`">
        <el-input v-model="keyword" placeholder="搜索用户名" clearable style="width: 210px" @keyup.enter="load" />
        <el-button size="small" @click="load">查询</el-button>
      </PageToolbar>

      <div class="table-frame">
        <el-table :data="rows" size="small">
          <template #empty>
            <div class="empty-pad">
              <EmptyState title="还没有用户" description="新建账号后，可以在这里分配角色与启用状态。" />
            </div>
          </template>
          <el-table-column prop="id" label="ID" width="72">
            <template #default="{ row }"><span class="mono num muted">#{{ row.id }}</span></template>
          </el-table-column>
          <el-table-column prop="username" label="用户名" width="144">
            <template #default="{ row }"><span class="mono name-strong">{{ row.username }}</span></template>
          </el-table-column>
          <el-table-column prop="nickname" label="昵称" width="140">
            <template #default="{ row }">{{ row.nickname || '—' }}</template>
          </el-table-column>
          <el-table-column prop="email" label="邮箱" min-width="180" show-overflow-tooltip>
            <template #default="{ row }"><span class="mono muted">{{ row.email || '—' }}</span></template>
          </el-table-column>
          <el-table-column label="角色" width="110">
            <template #default="{ row }">
              <StatusBadge
                :label="row.role"
                :tone="row.role === 'ADMIN' ? 'accent' : row.role === 'OPS' ? 'success' : 'neutral'"
                mono
              />
            </template>
          </el-table-column>
          <el-table-column label="状态" width="94">
            <template #default="{ row }">
              <StatusBadge
                :label="row.status === 1 ? '启用' : '禁用'"
                :tone="row.status === 1 ? 'success' : 'neutral'"
                dot
              />
            </template>
          </el-table-column>
          <el-table-column prop="lastLoginAt" label="最近登录" width="176">
            <template #default="{ row }"><span class="mono num muted">{{ row.lastLoginAt || '—' }}</span></template>
          </el-table-column>
          <el-table-column label="操作" width="196" align="right">
            <template #default="{ row }">
              <el-button link type="primary" size="small" @click="openEdit(row as UserView)">编辑</el-button>
              <el-button link size="small" @click="resetPassword(row as UserView)">重置口令</el-button>
              <el-tooltip
                v-if="deleteDisabledReason(row as UserView)"
                :content="deleteDisabledReason(row as UserView)!"
                placement="top-end"
                :trigger="['hover', 'focus']"
              >
                <span
                  class="disabled-action-wrap"
                  tabindex="0"
                  role="button"
                  aria-disabled="true"
                  :aria-label="`删除（${deleteDisabledReason(row as UserView)}）`"
                >
                  <el-button link type="danger" size="small" disabled tabindex="-1">删除</el-button>
                </span>
              </el-tooltip>
              <el-button v-else link type="danger" size="small" @click="remove(row as UserView)">删除</el-button>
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

    <el-dialog v-model="dialogVisible" :title="editingId ? '编辑用户' : '新建用户'" width="460px" append-to-body>
      <el-form ref="formRef" :model="form" :rules="rules" label-width="80px">
        <el-form-item label="用户名" prop="username">
          <el-input v-model="form.username" class="mono" :disabled="!!editingId" />
        </el-form-item>
        <el-form-item v-if="!editingId" label="口令" prop="password">
          <el-input v-model="form.password" type="password" show-password />
        </el-form-item>
        <el-form-item label="昵称">
          <el-input v-model="form.nickname" />
        </el-form-item>
        <el-form-item label="邮箱">
          <el-input v-model="form.email" class="mono" />
        </el-form-item>
        <el-form-item label="角色" prop="role">
          <el-select v-model="form.role" style="width: 100%" :disabled="editingLastAdmin">
            <el-option value="ADMIN" label="ADMIN 管理员" />
            <el-option value="OPS" label="OPS 运维" />
            <el-option value="VIEWER" label="VIEWER 只读" />
          </el-select>
          <p v-if="editingLastAdmin" class="role-guard-hint">
            当前为系统唯一启用管理员，角色受保护不可降级。
          </p>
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
.rbac-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
  margin-bottom: 16px;
}

.rbac-card {
  position: relative;
  overflow: hidden;
  background: var(--surface);
  border: 1px solid var(--line-card);
  border-radius: var(--radius);
  padding: 16px 18px;
  box-shadow: var(--shadow-card);
  transition: box-shadow 0.2s var(--ease), transform 0.2s var(--ease);
}

.rbac-card:hover {
  box-shadow: var(--shadow-raised);
  transform: translateY(-1px);
}

.rbac-card.is-admin {
  background: linear-gradient(180deg, var(--accent-soft) 0%, var(--surface) 48%);
}

.rbac-card.is-ops {
  background: linear-gradient(180deg, var(--success-soft) 0%, var(--surface) 48%);
}

.rbac-card.is-viewer {
  background: linear-gradient(180deg, var(--surface-2) 0%, var(--surface) 48%);
}

.rbac-head {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 7px;
}

.rbac-title {
  font-size: var(--text-sm);
  font-weight: 600;
  color: var(--text);
}

.rbac-desc {
  margin: 0;
  font-size: var(--text-xs);
  line-height: 1.6;
  color: var(--text-2);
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

.muted {
  color: var(--text-3);
  font-size: var(--text-xs);
}

.pager {
  margin-top: 14px;
  justify-content: flex-end;
}

.disabled-action-wrap {
  display: inline-flex;
  align-items: center;
  margin-left: 10px;
  padding: 2px 6px;
  border-radius: var(--radius-xs);
  cursor: not-allowed;
}

.disabled-action-wrap:focus-visible {
  outline: none;
  box-shadow: inset 0 0 0 2px var(--accent);
  background: var(--accent-soft);
}

.role-guard-hint {
  margin: 6px 0 0;
  font-size: var(--text-xs);
  line-height: 1.45;
  color: var(--warn);
}

@media (max-width: 900px) {
  .rbac-grid {
    grid-template-columns: 1fr;
  }
}
</style>
