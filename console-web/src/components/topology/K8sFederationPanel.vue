<script setup lang="ts">
import { computed } from 'vue'
import { Connection, Delete, Edit, Finished, Plus, Setting, Upload } from '@element-plus/icons-vue'
import type {
  K8sClusterListView,
  K8sClusterSummary,
  K8sTargetStatusView,
  K8sTargetView
} from '@/api/types'
import EmptyState from '@/components/EmptyState.vue'
import PageToolbar from '@/components/PageToolbar.vue'
import StatusBadge from '@/components/StatusBadge.vue'

const props = defineProps<{
  k8sView: K8sClusterListView | null
  targets: K8sTargetView[]
  selectedTargetKey: string
  isAdmin: boolean
  canOperate: boolean
  backingUpCluster: string | null
  testingTargetKey: string | null
}>()

const emit = defineEmits<{
  (e: 'select-target', targetKey: string): void
  (e: 'open-create-target'): void
  (e: 'open-edit-target', target: K8sTargetView): void
  (e: 'delete-target', target: K8sTargetView): void
  (e: 'test-target', targetKey: string): void
  (e: 'scale', row: K8sClusterSummary): void
  (e: 'upgrade', row: K8sClusterSummary): void
  (e: 'backup', row: K8sClusterSummary): void
}>()

const statusByTarget = computed<Record<string, K8sTargetStatusView>>(() => {
  const map: Record<string, K8sTargetStatusView> = {}
  for (const st of props.k8sView?.targetStatuses ?? []) {
    map[st.targetKey] = st
  }
  return map
})

const reachableCount = computed(() =>
  (props.k8sView?.targetStatuses ?? []).filter((st) => st.reachable).length
)

const totalQueriedTargets = computed(() => (props.k8sView?.targetStatuses ?? []).length)

const toolbarBadgeLabel = computed(() => {
  if (!props.k8sView?.enabled) return '未启用桥接'
  if (totalQueriedTargets.value > 1) {
    return `联邦 ${reachableCount.value}/${totalQueriedTargets.value} 在线`
  }
  return reachableCount.value === 1 ? 'K8s 已接入' : 'K8s 暂不可达'
})

const toolbarBadgeTone = computed<'success' | 'warn' | 'danger' | 'neutral'>(() => {
  if (!props.k8sView?.enabled) return 'neutral'
  if (totalQueriedTargets.value === 0) return 'neutral'
  if (reachableCount.value === totalQueriedTargets.value) return 'success'
  return reachableCount.value > 0 ? 'warn' : 'danger'
})

const toolbarMeta = computed(() => {
  if (props.targets.length > 0) {
    return `多 Kubernetes 集群联邦（${props.targets.length} 个纳管目标 · tieringkv.io/v1 · 并发扇出隔离）`
  }
  if (props.k8sView?.enabled) {
    return `Kubernetes Operator 托管集群（命名空间 ${props.k8sView.namespace || 'tiering-kv'} · tieringkv.io/v1）`
  }
  return 'Kubernetes Operator 多集群联邦（纯 JDK HttpClient · AES-GCM 加密凭据 · VPC 友好 SSRF 防护）'
})

const filteredClusters = computed<K8sClusterSummary[]>(() => {
  const rows = props.k8sView?.clusters ?? []
  if (!props.selectedTargetKey) return rows
  return rows.filter((c) => (c.targetKey || 'default') === props.selectedTargetKey)
})

function backupKey(row: K8sClusterSummary): string {
  return `${row.targetKey || 'default'}:${row.name}`
}
</script>

<template>
  <section class="panel">
    <PageToolbar :meta="toolbarMeta">
      <StatusBadge :label="toolbarBadgeLabel" :tone="toolbarBadgeTone" dot />
      <template #right>
        <el-button
          v-if="isAdmin"
          type="primary"
          size="small"
          @click="emit('open-create-target')"
        >
          <el-icon><Plus /></el-icon>
          <span>接入 K8s 集群</span>
        </el-button>
      </template>
    </PageToolbar>

    <!-- 多集群联邦目标健康栏与筛选器 -->
    <div v-if="targets.length > 0" class="target-strip">
      <button
        type="button"
        class="target-pill"
        :class="{ active: selectedTargetKey === '' }"
        @click="emit('select-target', '')"
      >
        <span class="pill-title">全部目标</span>
        <span class="pill-meta mono num">{{ k8sView?.clusters?.length ?? 0 }} 套集群</span>
      </button>

      <div
        v-for="target in targets"
        :key="target.targetKey"
        class="target-card"
        :class="{
          active: selectedTargetKey === target.targetKey,
          disabled: !target.enabled,
          unreachable: target.enabled && statusByTarget[target.targetKey] && !statusByTarget[target.targetKey].reachable
        }"
      >
        <button
          type="button"
          class="target-card-main"
          @click="emit('select-target', selectedTargetKey === target.targetKey ? '' : target.targetKey)"
        >
          <div class="target-card-head">
            <span class="target-name">{{ target.displayName }}</span>
            <StatusBadge
              v-if="!target.enabled"
              label="已禁用"
              tone="neutral"
            />
            <StatusBadge
              v-else-if="statusByTarget[target.targetKey]?.reachable"
              :label="`${statusByTarget[target.targetKey].latencyMs}ms · ${statusByTarget[target.targetKey].clusterCount} 套`"
              tone="success"
              dot
              mono
            />
            <StatusBadge
              v-else-if="statusByTarget[target.targetKey]"
              label="不可达"
              tone="danger"
              dot
            />
            <StatusBadge
              v-else
              :label="target.readOnly ? 'ENV' : '已配置'"
              tone="accent"
              mono
            />
          </div>
          <div class="target-card-meta mono">
            <span>{{ target.targetKey }}</span>
            <span v-if="target.region">· {{ target.region }}</span>
            <span>· {{ target.environment }}</span>
            <span>· ns/{{ target.namespace }}</span>
          </div>
          <div
            v-if="statusByTarget[target.targetKey] && !statusByTarget[target.targetKey].reachable && statusByTarget[target.targetKey].error"
            class="target-card-error"
          >
            {{ statusByTarget[target.targetKey].error }}
          </div>
        </button>

        <div v-if="isAdmin" class="target-card-actions">
          <el-button
            link
            type="primary"
            size="small"
            :loading="testingTargetKey === target.targetKey"
            @click="emit('test-target', target.targetKey)"
          >
            <el-icon><Connection /></el-icon> 探测
          </el-button>
          <el-button
            v-if="!target.readOnly"
            link
            type="primary"
            size="small"
            @click="emit('open-edit-target', target)"
          >
            <el-icon><Edit /></el-icon> 编辑
          </el-button>
          <el-button
            v-if="!target.readOnly"
            link
            type="danger"
            size="small"
            @click="emit('delete-target', target)"
          >
            <el-icon><Delete /></el-icon> 删除
          </el-button>
        </div>
      </div>
    </div>

    <!-- 局部故障隔离降级提示 -->
    <el-alert
      v-if="k8sView?.enabled && k8sView.message"
      type="warning"
      show-icon
      :closable="false"
      class="gap-alert"
      :title="k8sView.message"
    />

    <!-- 未接入任何目标时的友好降级提示 -->
    <div v-if="k8sView && !k8sView.enabled && targets.length === 0" class="k8s-disabled">
      <el-alert
        type="info"
        show-icon
        :closable="false"
        :title="k8sView.message || '当前控制面未开启 Kubernetes Operator 桥接'"
        description="管理员可点击右上角「接入 K8s 集群」直接纳管多个 VPC/公有云 K8s 集群，或通过环境变量 CONSOLE_K8S_ENABLED=true 接入默认集群。"
      />
    </div>

    <el-table v-else :data="filteredClusters" size="small">
      <template #empty>
        <EmptyState
          title="当前筛选下暂无 TieringKVCluster CR"
          description="请确认目标集群已部署 Tiering-KV Operator 并创建了 TieringKVCluster 资源，或检查目标连通状态。"
        />
      </template>
      <el-table-column label="联邦目标 / 区域" min-width="138" show-overflow-tooltip>
        <template #default="{ row }">
          <div class="target-cell">
            <span class="name-strong">{{ row.targetName || row.targetKey || 'default' }}</span>
            <span class="muted mono">
              {{ row.targetKey || 'default' }}<template v-if="row.region"> · {{ row.region }}</template>
            </span>
          </div>
        </template>
      </el-table-column>
      <el-table-column prop="name" label="集群名称" min-width="118" show-overflow-tooltip>
        <template #default="{ row }">
          <span class="mono name-strong">{{ row.name }}</span>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="96">
        <template #default="{ row }">
          <StatusBadge
            :label="row.phase"
            :tone="row.phase === 'READY' ? 'success' : row.phase === 'FAILED' ? 'danger' : 'warn'"
            dot
            mono
          />
        </template>
      </el-table-column>
      <el-table-column label="副本 (Meta/Stor/GW)" width="150">
        <template #default="{ row }">
          <span class="mono num">
            {{ row.readyMetadata }}/{{ row.metadataReplicas }} ·
            {{ row.readyStorage }}/{{ row.storageReplicas }} ·
            {{ row.readyGateway }}/{{ row.gatewayReplicas }}
          </span>
        </template>
      </el-table-column>
      <el-table-column prop="image" label="运行镜像" min-width="148" show-overflow-tooltip>
        <template #default="{ row }">
          <span class="mono muted">{{ row.image || '—' }}</span>
        </template>
      </el-table-column>
      <el-table-column label="最近备份" width="108">
        <template #default="{ row }">
          <StatusBadge
            v-if="row.lastBackupStatus"
            :label="row.lastBackupStatus"
            :tone="row.lastBackupStatus === 'SUCCEEDED' ? 'success' : 'warn'"
            mono
          />
          <span v-else class="muted">—</span>
        </template>
      </el-table-column>
      <el-table-column label="云原生操作" width="212" align="right" fixed="right">
        <template #default="{ row }">
          <el-button v-if="isAdmin" link type="primary" size="small" @click="emit('scale', row as K8sClusterSummary)">
            <el-icon><Setting /></el-icon> 扩缩容
          </el-button>
          <el-button v-if="isAdmin" link type="warning" size="small" @click="emit('upgrade', row as K8sClusterSummary)">
            <el-icon><Upload /></el-icon> 滚动升级
          </el-button>
          <el-button
            v-if="canOperate"
            link
            type="primary"
            size="small"
            :loading="backingUpCluster === backupKey(row as K8sClusterSummary)"
            @click="emit('backup', row as K8sClusterSummary)"
          >
            <el-icon><Finished /></el-icon> 按需备份
          </el-button>
        </template>
      </el-table-column>
    </el-table>
  </section>
</template>

<style scoped>
.target-strip {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  margin: 12px 0 14px;
}

.target-pill {
  display: flex;
  flex-direction: column;
  justify-content: center;
  align-items: flex-start;
  gap: 4px;
  padding: 12px 16px;
  border-radius: 12px;
  border: 1px solid var(--line-card);
  background: var(--surface-2);
  color: var(--text);
  cursor: pointer;
  min-width: 116px;
  transition: border-color 0.16s var(--ease), background-color 0.16s var(--ease), box-shadow 0.16s var(--ease);
}

.target-pill.active {
  border-color: var(--accent-line);
  background: var(--accent-soft);
  box-shadow: 0 2px 8px rgba(37, 99, 235, 0.08);
}

.pill-title {
  font-size: var(--text-sm);
  font-weight: 600;
  color: var(--text);
}

.pill-meta {
  font-size: var(--text-xs);
  color: var(--text-3);
}

.target-card {
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  gap: 8px;
  padding: 12px 14px;
  border-radius: 12px;
  border: 1px solid var(--line-card);
  background: var(--surface-2);
  min-width: 248px;
  max-width: 340px;
  flex: 1 1 256px;
  transition: border-color 0.16s var(--ease), background-color 0.16s var(--ease), box-shadow 0.16s var(--ease);
}

.target-card.active {
  border-color: var(--accent-line);
  background: var(--accent-soft);
  box-shadow: 0 2px 8px rgba(37, 99, 235, 0.08);
}

.target-card.unreachable {
  border-color: var(--danger);
}

.target-card.disabled {
  opacity: 0.72;
}

.target-card-main {
  border: none;
  background: transparent;
  padding: 0;
  text-align: left;
  cursor: pointer;
  display: flex;
  flex-direction: column;
  gap: 4px;
  color: var(--text);
}

.target-card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.target-name {
  font-size: var(--text-sm);
  font-weight: 600;
  color: var(--text);
}

.target-card-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
  font-size: var(--text-xs);
  color: var(--text-3);
}

.target-card-error {
  font-size: var(--text-xs);
  color: var(--danger);
  line-height: 1.4;
  word-break: break-word;
}

.target-card-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  padding-top: 4px;
  border-top: 1px solid var(--line);
}

.gap-alert {
  margin-bottom: 12px;
}

.k8s-disabled {
  padding-top: 4px;
}

.target-cell {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.name-strong {
  font-weight: 500;
  color: var(--text);
}

.muted {
  color: var(--text-3);
  font-size: var(--text-xs);
}
</style>
