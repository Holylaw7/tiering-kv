<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Finished, Refresh, Setting, Upload } from '@element-plus/icons-vue'
import type { EChartsOption } from 'echarts'
import { clusterApi } from '@/api'
import type {
  ClusterTopologyView,
  K8sClusterListView,
  K8sClusterSummary
} from '@/api/types'
import { useInstanceStore } from '@/stores/instance'
import { useAuthStore } from '@/stores/auth'
import {
  CHART_AXIS_LABEL,
  CHART_AXIS_LINE,
  CHART_COLORS,
  CHART_SPLIT_LINE,
  CHART_TOOLTIP
} from '@/utils/chartTheme'
import ChartPanel from '@/components/ChartPanel.vue'
import EmptyState from '@/components/EmptyState.vue'
import PageToolbar from '@/components/PageToolbar.vue'
import StatCard from '@/components/StatCard.vue'
import StatusBadge from '@/components/StatusBadge.vue'

const store = useInstanceStore()
const auth = useAuthStore()

const loading = ref(false)
const topology = ref<ClusterTopologyView | null>(null)
const topologyError = ref('')
const k8sView = ref<K8sClusterListView | null>(null)

// K8s 扩容与滚动升级对话框（ref 避免 Volar 3.3 reactive 收窄退化）
const scaleDialogVisible = ref(false)
const scaleSaving = ref(false)
const scaleForm = ref({
  name: '',
  storageReplicas: 3,
  gatewayReplicas: 1,
  metadataReplicas: 1
})

const upgradeDialogVisible = ref(false)
const upgradeSaving = ref(false)
const upgradeForm = ref({
  name: '',
  image: ''
})

const backingUpCluster = ref<string | null>(null)

const isHorizontalSlotChart = computed(() => (topology.value?.regions?.length ?? 0) > 6)

const slotChartHeight = computed(() => {
  const count = topology.value?.regions?.length ?? 0
  if (count <= 6) return '256px'
  return `${Math.min(480, Math.max(256, count * 30 + 56))}px`
})

const slotChartOption = computed<EChartsOption>(() => {
  const regions = topology.value?.regions ?? []
  if (isHorizontalSlotChart.value) {
    return {
      backgroundColor: 'transparent',
      tooltip: {
        ...CHART_TOOLTIP,
        axisPointer: { type: 'shadow' }
      },
      grid: { left: 168, right: 28, top: 18, bottom: 32 },
      xAxis: {
        type: 'value',
        name: 'HashSlots',
        nameTextStyle: { color: CHART_COLORS.textMuted, fontSize: 10 },
        axisLabel: CHART_AXIS_LABEL,
        splitLine: CHART_SPLIT_LINE,
        axisLine: { show: false }
      },
      yAxis: {
        type: 'category',
        inverse: true,
        data: regions.map((r) => `${r.regionId} (${r.host}:${r.port})`),
        axisLabel: { ...CHART_AXIS_LABEL, interval: 0 },
        axisLine: CHART_AXIS_LINE,
        axisTick: { show: false }
      },
      series: [
        {
          name: '槽位数',
          type: 'bar',
          barMaxWidth: 18,
          data: regions.map((r) => r.slotCount),
          itemStyle: {
            color: CHART_COLORS.accent,
            borderRadius: [0, 4, 4, 0]
          }
        }
      ]
    }
  }
  return {
    backgroundColor: 'transparent',
    tooltip: {
      ...CHART_TOOLTIP,
      axisPointer: { type: 'shadow' }
    },
    grid: { left: 60, right: 20, top: 28, bottom: 40 },
    xAxis: {
      type: 'category',
      data: regions.map((r) => `${r.regionId}\n${r.host}:${r.port}`),
      axisLabel: { ...CHART_AXIS_LABEL, lineHeight: 15, interval: 0 },
      axisLine: CHART_AXIS_LINE,
      axisTick: { show: false }
    },
    yAxis: {
      type: 'value',
      name: 'HashSlots',
      nameTextStyle: { color: CHART_COLORS.textMuted, fontSize: 10 },
      axisLabel: CHART_AXIS_LABEL,
      splitLine: CHART_SPLIT_LINE,
      axisLine: { show: false }
    },
    series: [
      {
        name: '槽位数',
        type: 'bar',
        barMaxWidth: 48,
        data: regions.map((r) => r.slotCount),
        itemStyle: {
          color: CHART_COLORS.accent,
          borderRadius: [4, 4, 0, 0]
        }
      }
    ]
  }
})

const lastSaveText = computed(() => {
  const p = topology.value?.persistence
  if (!p || !p.lastSaveTime) return '尚未触发 BGSAVE'
  return new Date(p.lastSaveTime * 1000).toLocaleString('zh-CN', { hour12: false })
})

async function load() {
  loading.value = true
  topologyError.value = ''
  try {
    const tasks: Array<Promise<void>> = [
      clusterApi.k8sClusters().then((res) => {
        k8sView.value = res
      })
    ]
    if (store.selectedId) {
      tasks.push(
        clusterApi
          .topology(store.selectedId)
          .then((res) => {
            topology.value = res
          })
          .catch((err: unknown) => {
            topology.value = null
            topologyError.value = err instanceof Error ? err.message : '集群拓扑读取失败'
          })
      )
    } else {
      topology.value = null
    }
    await Promise.all(tasks)
  } finally {
    loading.value = false
  }
}

function openScale(row: K8sClusterSummary) {
  scaleForm.value = {
    name: row.name,
    storageReplicas: row.storageReplicas,
    gatewayReplicas: row.gatewayReplicas,
    metadataReplicas: row.metadataReplicas
  }
  scaleDialogVisible.value = true
}

async function submitScale() {
  scaleSaving.value = true
  try {
    await clusterApi.scaleK8sCluster(scaleForm.value.name, {
      storageReplicas: scaleForm.value.storageReplicas,
      gatewayReplicas: scaleForm.value.gatewayReplicas,
      metadataReplicas: scaleForm.value.metadataReplicas
    })
    ElMessage.success(`已下发 ${scaleForm.value.name} 在线扩缩容指令，Operator 正在协调`)
    scaleDialogVisible.value = false
    await load()
  } finally {
    scaleSaving.value = false
  }
}

function openUpgrade(row: K8sClusterSummary) {
  upgradeForm.value = {
    name: row.name,
    image: row.image || ''
  }
  upgradeDialogVisible.value = true
}

async function submitUpgrade() {
  if (!upgradeForm.value.image.trim()) {
    ElMessage.warning('请填写目标镜像地址')
    return
  }
  upgradeSaving.value = true
  try {
    await clusterApi.upgradeK8sCluster(upgradeForm.value.name, upgradeForm.value.image.trim())
    ElMessage.success(`已触发 ${upgradeForm.value.name} 镜像滚动升级`)
    upgradeDialogVisible.value = false
    await load()
  } finally {
    upgradeSaving.value = false
  }
}

async function triggerK8sBackup(row: K8sClusterSummary) {
  await ElMessageBox.confirm(
    `确认为集群「${row.name}」通过 Operator CR 注解触发按需备份 Job？`,
    '触发按需备份',
    { type: 'info' }
  )
  backingUpCluster.value = row.name
  try {
    const res = await clusterApi.backupK8sCluster(row.name)
    ElMessage.success(res.message)
    await load()
  } finally {
    backingUpCluster.value = null
  }
}

watch(() => store.selectedId, load)
onMounted(load)
</script>

<template>
  <div class="page" v-loading="loading">
    <div class="page-header">
      <div>
        <h2 class="page-title">分布式集群拓扑与云原生控制</h2>
        <p class="page-subtitle">
          实时解析内核 # Cluster / # Transaction / # Persistence 与 16384 HashSlot 分布，并支持零依赖直连 Kubernetes Operator 扩缩容、升级与按需备份。
        </p>
      </div>
      <div class="header-actions">
        <el-button size="small" @click="load">
          <el-icon><Refresh /></el-icon>
          <span>刷新拓扑</span>
        </el-button>
      </div>
    </div>

    <el-alert
      v-if="topologyError"
      type="error"
      show-icon
      :closable="false"
      class="gap-bottom"
      :title="topologyError"
    />

    <div class="kpi-grid">
      <StatCard
        label="运行模式"
        :value="topology ? topology.mode : '—'"
        :tone="topology?.distributed ? 'accent' : 'default'"
        :hint="topology ? `节点 ${topology.nodeId || topology.instanceName} · v${topology.version || '-'}` : '请选择实例'"
      />
      <StatCard
        label="Region 分片"
        :value="topology ? `${topology.regionCount} 个` : '—'"
        :hint="topology ? `覆盖 ${topology.totalSlots.toLocaleString()} HashSlots` : '16384 槽位路由'"
      />
      <StatCard
        label="集群活跃键"
        :value="topology ? topology.totalKeys.toLocaleString() : '—'"
        :hint="topology?.persistence ? `最近快照：${lastSaveText}` : '实时 Keyspace 聚合'"
      />
      <StatCard
        label="K8s Operator 桥接"
        :value="k8sView?.enabled ? `${k8sView.clusters.length} 套集群` : '未接入'"
        :tone="k8sView?.enabled ? 'success' : 'default'"
        :hint="k8sView?.enabled ? `命名空间 ${k8sView.namespace}` : '纯 JDK HttpClient · 零外部依赖'"
      />
    </div>

    <div class="topology-grid gap-bottom">
      <ChartPanel
        title="16384 HashSlot 分片分布"
        :hint="topology?.distributed ? 'CRC16(key) % N 均匀路由' : '单机模式独占全部 16384 槽位'"
        :option="slotChartOption"
        :height="slotChartHeight"
      />

      <section class="panel flush region-panel">
        <div class="section-head">
          <h3 class="section-title">Region 节点清单</h3>
          <span class="section-count num">{{ topology?.regions?.length ?? 0 }} 个分片</span>
        </div>
        <el-table :data="topology?.regions ?? []" size="small">
          <template #empty>
            <div class="empty-pad">
              <EmptyState title="暂无 Region 数据" description="请确保当前选中实例在线并支持 INFO 命令。" />
            </div>
          </template>
          <el-table-column prop="regionId" label="Region" width="112">
            <template #default="{ row }">
              <StatusBadge :label="row.regionId" :tone="topology?.distributed ? 'accent' : 'neutral'" mono />
            </template>
          </el-table-column>
          <el-table-column label="节点地址" min-width="176" show-overflow-tooltip>
            <template #default="{ row }">
              <span class="mono addr-text">{{ row.host }}:{{ row.port }}</span>
            </template>
          </el-table-column>
          <el-table-column label="槽位数" width="90" align="right">
            <template #default="{ row }"><span class="num">{{ row.slotCount }}</span></template>
          </el-table-column>
          <el-table-column label="占比" width="148">
            <template #default="{ row }">
              <div class="pct-cell">
                <el-progress :percentage="Math.round(row.slotPercent)" :stroke-width="6" :show-text="false" style="width: 72px" />
                <span class="mono num muted">{{ row.slotPercent.toFixed(1) }}%</span>
              </div>
            </template>
          </el-table-column>
        </el-table>
      </section>
    </div>

    <section v-if="topology?.transaction" class="panel gap-bottom">
      <div class="panel-title">
        <span>Percolator 2PC 分布式事务实时指标</span>
        <span class="code-chip"># Transaction</span>
      </div>
      <div class="txn-grid">
        <div class="metric-box">
          <span class="metric-label">累计提交</span>
          <strong class="metric-val mono num">{{ topology.transaction.committedTxn }}</strong>
        </div>
        <div class="metric-box">
          <span class="metric-label">活跃事务</span>
          <strong class="metric-val mono num">{{ topology.transaction.activeTxn }}</strong>
        </div>
        <div class="metric-box">
          <span class="metric-label">冲突 / 回滚</span>
          <strong class="metric-val mono num">{{ topology.transaction.conflictTxn }} / {{ topology.transaction.rollbackTxn }}</strong>
        </div>
        <div class="metric-box">
          <span class="metric-label">平均提交延迟</span>
          <strong class="metric-val mono num">{{ topology.transaction.commitLatencyMs.toFixed(3) }} ms</strong>
        </div>
        <div class="metric-box">
          <span class="metric-label">平均 Prewrite 延迟</span>
          <strong class="metric-val mono num">{{ topology.transaction.prepareLatencyMs.toFixed(3) }} ms</strong>
        </div>
        <div class="metric-box">
          <span class="metric-label">锁持有 / 网络重试</span>
          <strong class="metric-val mono num">{{ topology.transaction.lockCount }} / {{ topology.transaction.networkRetry }}</strong>
        </div>
      </div>
    </section>

    <section class="panel">
      <PageToolbar
        :meta="
          k8sView?.enabled
            ? `Kubernetes Operator 托管集群（命名空间 ${k8sView.namespace} · tieringkv.io/v1）`
            : 'Kubernetes Operator 桥接（纯 JDK HttpClient 直连，未启用时自动降级）'
        "
      >
        <StatusBadge
          :label="k8sView?.enabled ? 'K8s 已接入' : '未启用桥接'"
          :tone="k8sView?.enabled ? 'success' : 'neutral'"
          dot
        />
      </PageToolbar>

      <div v-if="k8sView && !k8sView.enabled" class="k8s-disabled">
        <el-alert
          type="info"
          show-icon
          :closable="false"
          :title="k8sView.message || '当前控制面未开启 Kubernetes Operator 桥接'"
          description="部署在 Kubernetes 中时，配置环境变量 CONSOLE_K8S_ENABLED=true 并为控制台 Pod 绑定 TieringKVCluster RBAC 权限，即可在页面直接完成扩缩容、镜像滚动升级与按需备份。"
        />
      </div>

      <el-table v-else :data="k8sView?.clusters ?? []" size="small">
        <template #empty>
          <EmptyState title="当前命名空间暂无 TieringKVCluster CR" description="可使用 kubectl apply -f deploy/operator/kind-cluster-sample.yaml 创建集群。" />
        </template>
        <el-table-column prop="name" label="集群名称" min-width="130" show-overflow-tooltip>
          <template #default="{ row }"><span class="mono name-strong">{{ row.name }}</span></template>
        </el-table-column>
        <el-table-column label="状态" width="110">
          <template #default="{ row }">
            <StatusBadge
              :label="row.phase"
              :tone="row.phase === 'READY' ? 'success' : row.phase === 'FAILED' ? 'danger' : 'warn'"
              dot
              mono
            />
          </template>
        </el-table-column>
        <el-table-column label="副本就绪 (Meta / Storage / GW)" width="204">
          <template #default="{ row }">
            <span class="mono num">
              {{ row.readyMetadata }}/{{ row.metadataReplicas }} ·
              {{ row.readyStorage }}/{{ row.storageReplicas }} ·
              {{ row.readyGateway }}/{{ row.gatewayReplicas }}
            </span>
          </template>
        </el-table-column>
        <el-table-column prop="image" label="运行镜像" min-width="210" show-overflow-tooltip>
          <template #default="{ row }"><span class="mono muted">{{ row.image || '—' }}</span></template>
        </el-table-column>
        <el-table-column label="最近备份" width="150">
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
        <el-table-column label="云原生操作" width="240" align="right">
          <template #default="{ row }">
            <el-button v-if="auth.isAdmin" link type="primary" size="small" @click="openScale(row as K8sClusterSummary)">
              <el-icon><Setting /></el-icon> 扩缩容
            </el-button>
            <el-button v-if="auth.isAdmin" link type="warning" size="small" @click="openUpgrade(row as K8sClusterSummary)">
              <el-icon><Upload /></el-icon> 滚动升级
            </el-button>
            <el-button
              v-if="auth.canOperate"
              link
              type="primary"
              size="small"
              :loading="backingUpCluster === row.name"
              @click="triggerK8sBackup(row as K8sClusterSummary)"
            >
              <el-icon><Finished /></el-icon> 按需备份
            </el-button>
          </template>
        </el-table-column>
      </el-table>
    </section>

    <el-dialog v-model="scaleDialogVisible" :title="`在线扩缩容：${scaleForm.name}`" width="440px" append-to-body>
      <el-form label-width="116px" @submit.prevent>
        <el-form-item label="Storage 副本数">
          <el-input-number v-model="scaleForm.storageReplicas" :min="1" :max="32" />
        </el-form-item>
        <el-form-item label="Gateway 副本数">
          <el-input-number v-model="scaleForm.gatewayReplicas" :min="1" :max="16" />
        </el-form-item>
        <el-form-item label="Metadata 副本数">
          <el-input-number v-model="scaleForm.metadataReplicas" :min="1" :max="7" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="scaleDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="scaleSaving" @click="submitScale">确认下发</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="upgradeDialogVisible" :title="`滚动升级镜像：${upgradeForm.name}`" width="500px" append-to-body>
      <el-form label-width="96px" @submit.prevent>
        <el-form-item label="目标镜像">
          <el-input v-model="upgradeForm.image" placeholder="例如 ghcr.io/holylaw7/tiering-kv:v6.2.0" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="upgradeDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="upgradeSaving" @click="submitUpgrade">开始滚动升级</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.header-actions {
  display: flex;
  gap: 8px;
}

.gap-bottom {
  margin-bottom: 16px;
}

.topology-grid {
  display: grid;
  grid-template-columns: minmax(320px, 1fr) minmax(320px, 1fr);
  gap: 14px;
}

@media (max-width: 1080px) {
  .topology-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}

.region-panel {
  display: flex;
  flex-direction: column;
}

.section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 14px 18px 12px;
}

.section-title {
  margin: 0;
  font-size: var(--text-base);
  font-weight: 600;
  letter-spacing: -0.01em;
  color: var(--text);
}

.section-count {
  font-size: var(--text-xs);
  color: var(--text-3);
}

.empty-pad {
  padding: 10px 18px;
}

.addr-text {
  color: var(--text-2);
}

.name-strong {
  font-weight: 500;
  color: var(--text);
}

.pct-cell {
  display: flex;
  align-items: center;
  gap: 8px;
}

.txn-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(168px, 1fr));
  gap: 10px;
}

.metric-box {
  padding: 11px 14px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--line);
  background: var(--surface-2);
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.metric-label {
  font-size: var(--text-xs);
  color: var(--text-3);
}

.metric-val {
  font-size: 15px;
  font-weight: 600;
  color: var(--text);
}

.k8s-disabled {
  padding-top: 4px;
}

.muted {
  color: var(--text-3);
  font-size: var(--text-xs);
}
</style>
