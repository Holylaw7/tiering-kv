<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { CopyDocument } from '@element-plus/icons-vue'
import type {
  PitrPlanApproveRequest,
  PitrPreviewRequest,
  PitrPreviewView,
  PitrSnapshotSummary
} from '@/api/types'
import { formatBytes } from '@/utils/format'
import StatusBadge from '@/components/StatusBadge.vue'

const props = defineProps<{
  modelValue: boolean
  instanceId?: number
  instanceName: string
  snapshots: PitrSnapshotSummary[]
  initialSnapshotId?: string
  defaultLatestTs?: number
  preview: PitrPreviewView | null
  previewLoading: boolean
  approving: boolean
  isAdmin: boolean
}>()

const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void
  (e: 'preview', payload: PitrPreviewRequest): void
  (e: 'approve', payload: PitrPlanApproveRequest): void
}>()

const visible = computed({
  get: () => props.modelValue,
  set: (val: boolean) => emit('update:modelValue', val)
})

const targetMode = ref<'LATEST' | 'TIMESTAMP'>('LATEST')
const targetTimestampInput = ref('')
const baseSnapshotId = ref('')
const targetDataDir = ref('/var/lib/tiering-kv/pitr-restore')
const confirmInstanceName = ref('')
const note = ref('')

watch(
  () => props.modelValue,
  (open) => {
    if (open) {
      baseSnapshotId.value = props.initialSnapshotId ?? ''
      targetMode.value = 'LATEST'
      targetTimestampInput.value = props.defaultLatestTs && props.defaultLatestTs > 0
        ? String(props.defaultLatestTs)
        : ''
      confirmInstanceName.value = ''
      note.value = ''
    }
  }
)

const canConfirmApprove = computed(() =>
  props.isAdmin
  && Boolean(props.preview?.valid)
  && Boolean(props.instanceName)
  && confirmInstanceName.value.trim() === props.instanceName
)

function buildBasePayload(): PitrPreviewRequest | null {
  if (!props.instanceId) {
    ElMessage.warning('请先选择目标实例')
    return null
  }
  const dir = targetDataDir.value.trim()
  if (!dir) {
    ElMessage.warning('请填写隔离目标绝对路径（不可覆盖运行中实例目录）')
    return null
  }
  let targetTs: number | undefined
  if (targetMode.value === 'TIMESTAMP') {
    const parsed = Number(targetTimestampInput.value.trim())
    if (!Number.isFinite(parsed) || parsed <= 0) {
      ElMessage.warning('请填写合法的 Unix 毫秒时间戳')
      return null
    }
    targetTs = Math.floor(parsed)
  }
  return {
    instanceId: props.instanceId,
    targetMode: targetMode.value,
    targetTimestampMillis: targetTs,
    baseSnapshotId: baseSnapshotId.value.trim() || undefined,
    targetDataDir: dir
  }
}

function runPreview() {
  const payload = buildBasePayload()
  if (!payload) return
  emit('preview', payload)
}

function submitApprove() {
  const payload = buildBasePayload()
  if (!payload) return
  if (!canConfirmApprove.value) {
    ElMessage.warning(`请输入精确的目标实例名称「${props.instanceName}」完成二次确认`)
    return
  }
  emit('approve', {
    ...payload,
    confirmInstanceName: confirmInstanceName.value.trim(),
    note: note.value.trim() || undefined
  })
}

async function copyCli() {
  const cmd = props.preview?.cliCommand
  if (!cmd) return
  try {
    await navigator.clipboard.writeText(cmd)
    ElMessage.success('已复制脱敏离线恢复 CLI 命令，执行前请人工核对目标目录与归档参数')
  } catch {
    ElMessage.warning('剪贴板不可用，请手动选中命令复制')
  }
}
</script>

<template>
  <el-dialog
    v-model="visible"
    title="PITR 时间点恢复向导（只读 Dry-Run + 隔离目录离线恢复）"
    width="660px"
    append-to-body
  >
    <div class="pitr-wizard">
      <el-alert
        type="info"
        title="安全红线：控制台仅调用数据面只读 PITR.PLAN 预演并生成脱敏离线 CLI 命令，严禁在线覆写运行中实例目录；S3 密钥仅经运维机环境变量传入。"
        :closable="false"
        show-icon
        class="wizard-alert"
      />

      <el-form label-width="116px" size="small" class="wizard-form">
        <el-form-item label="恢复目标位点">
          <el-radio-group v-model="targetMode">
            <el-radio value="LATEST">LATEST（最新已归档点）</el-radio>
            <el-radio value="TIMESTAMP">指定 Unix 毫秒时间戳</el-radio>
          </el-radio-group>
        </el-form-item>

        <el-form-item v-if="targetMode === 'TIMESTAMP'" label="目标时间戳(ms)">
          <el-input
            v-model="targetTimestampInput"
            placeholder="例如 1735000200000"
            class="mono"
          />
        </el-form-item>

        <el-form-item label="基线一致快照">
          <el-select v-model="baseSnapshotId" clearable placeholder="自动选择不晚于目标时刻的最近基线" style="width: 100%">
            <el-option
              v-for="s in snapshots"
              :key="s.snapshotId"
              :label="`${s.snapshotId} (${s.archivedInStore ? '已归档' : '仅本地'})`"
              :value="s.snapshotId"
            />
          </el-select>
        </el-form-item>

        <el-form-item label="隔离目标目录">
          <el-input
            v-model="targetDataDir"
            placeholder="/var/lib/tiering-kv/pitr-restore"
            class="mono"
          />
        </el-form-item>
      </el-form>

      <div class="preview-action-row">
        <el-button type="primary" :loading="previewLoading" @click="runPreview">
          执行只读 Dry-Run 预演
        </el-button>
      </div>

      <div v-if="preview" v-loading="previewLoading" class="preview-box">
        <el-alert
          v-if="!preview.valid"
          type="error"
          :title="preview.error || 'WAL 归档链校验失败或无可用基线快照'"
          :closable="false"
          show-icon
          class="wizard-alert"
        />

        <div v-if="preview.gaps.length > 0" class="gap-list">
          <div class="section-label">检测到的 WAL 归档断链缺口（Fail-Closed 阻断）：</div>
          <div class="chip-row">
            <StatusBadge
              v-for="(g, idx) in preview.gaps"
              :key="idx"
              :label="`shard-${g.shardId} [${g.fromSequence}..${g.toSequence}] ${g.reason}`"
              tone="danger"
              mono
            />
          </div>
        </div>

        <template v-if="preview.valid">
          <div class="preview-grid">
            <div class="preview-stat">
              <span class="stat-label">选中基线快照</span>
              <strong class="stat-val mono">{{ preview.selectedSnapshotId || '—' }}</strong>
              <span class="stat-sub">来源：{{ preview.snapshotSource || 'ARCHIVE' }}</span>
            </div>
            <div class="preview-stat">
              <span class="stat-label">需重放 WAL 段</span>
              <strong class="stat-val num">{{ preview.segmentsToReplay }} 段</strong>
              <span class="stat-sub">{{ preview.shardCount }} 分片</span>
            </div>
            <div class="preview-stat">
              <span class="stat-label">校验回放字节</span>
              <strong class="stat-val num">{{ formatBytes(preview.bytesToReplay) }}</strong>
              <span class="stat-sub">后端：{{ preview.archiveBackend }}</span>
            </div>
            <div class="preview-stat" :class="{ 'stat-warn': preview.clearBarriersCrossed > 0 }">
              <span class="stat-label">跨越 FLUSHALL</span>
              <strong class="stat-val num">{{ preview.clearBarriersCrossed }} 次</strong>
              <span class="stat-sub">纪元 E{{ preview.baseClearEpoch }} → E{{ preview.estimatedClearEpoch }}</span>
            </div>
          </div>

          <div class="scope-line">
            <span class="section-label">向量恢复边界声明：</span>
            <span class="code-chip mono">{{ preview.vectorScope }}</span>
          </div>

          <div class="cli-section">
            <div class="cli-header">
              <span class="section-label">脱敏离线恢复 CLI 命令（不含任何明文密钥）</span>
              <el-button link type="primary" size="small" @click="copyCli">
                <el-icon><CopyDocument /></el-icon> 复制命令
              </el-button>
            </div>
            <pre class="cli-block mono">{{ preview.cliCommand }}</pre>
          </div>

          <div v-if="isAdmin" class="approve-section">
            <div class="approve-title">ADMIN 二次确认审批入账（Flyway V14 审计台账）</div>
            <el-form label-width="116px" size="small">
              <el-form-item :label="`确认实例名`">
                <el-input
                  v-model="confirmInstanceName"
                  :placeholder="`请输入精确实例名称：${instanceName}`"
                  class="mono"
                />
              </el-form-item>
              <el-form-item label="审批备注">
                <el-input v-model="note" placeholder="可选：故障单号 / 演练说明" />
              </el-form-item>
            </el-form>
          </div>
          <div v-else class="ops-hint">
            当前账号非 ADMIN 角色，可执行只读 Dry-Run 预演并复制离线命令；审批入账需由 ADMIN 完成二次确认。
          </div>
        </template>
      </div>
    </div>

    <template #footer>
      <el-button @click="visible = false">关闭</el-button>
      <el-button
        v-if="isAdmin"
        type="warning"
        :loading="approving"
        :disabled="!canConfirmApprove"
        @click="submitApprove"
      >
        二次确认并生成审批计划
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.wizard-alert {
  margin-bottom: 12px;
}

.wizard-form {
  margin-top: 4px;
}

.preview-action-row {
  display: flex;
  justify-content: flex-end;
  margin-bottom: 12px;
}

.preview-box {
  padding-top: 12px;
  border-top: 1px solid var(--line-soft);
}

.preview-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 8px;
  margin-bottom: 12px;
}

.preview-stat {
  padding: 10px;
  border: 1px solid var(--line);
  border-radius: var(--radius-sm);
  background: var(--surface-2);
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.stat-warn {
  border-color: var(--warn-line);
  background: var(--warn-soft);
}

.stat-label {
  font-size: var(--text-xs);
  color: var(--text-3);
}

.stat-val {
  font-size: var(--text-sm);
  font-weight: 600;
  color: var(--text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.stat-sub {
  font-size: var(--text-xs);
  color: var(--text-2);
}

.scope-line {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 10px;
}

.section-label {
  font-size: var(--text-xs);
  font-weight: 600;
  color: var(--text-2);
}

.gap-list {
  margin-bottom: 10px;
}

.chip-row {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 6px;
}

.cli-section {
  margin-top: 8px;
}

.cli-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 6px;
}

.cli-block {
  margin: 0;
  padding: 10px 12px;
  border-radius: var(--radius-sm);
  background: var(--term-bg);
  color: var(--term-text);
  font-size: var(--text-xs);
  line-height: 1.5;
  white-space: pre-wrap;
  word-break: break-all;
}

.approve-section {
  margin-top: 14px;
  padding-top: 12px;
  border-top: 1px solid var(--line-soft);
}

.approve-title {
  font-size: var(--text-sm);
  font-weight: 600;
  color: var(--text-1);
  margin-bottom: 10px;
}

.ops-hint {
  margin-top: 12px;
  font-size: var(--text-xs);
  color: var(--text-3);
}
</style>
