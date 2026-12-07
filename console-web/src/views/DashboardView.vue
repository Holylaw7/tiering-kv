<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { Refresh } from '@element-plus/icons-vue'
import { dashboardApi, instanceApi } from '@/api'
import type { OverviewView, TrendPoint } from '@/api/types'
import { useAuthStore } from '@/stores/auth'
import { useInstanceStore } from '@/stores/instance'
import { publishFiringAlertHint, useEventStream } from '@/composables/useEventStream'
import { usePolling } from '@/composables/usePolling'
import { formatUptime } from '@/utils/format'
import EmptyState from '@/components/EmptyState.vue'
import StatusBadge from '@/components/StatusBadge.vue'
import InstanceSummaryStrip from '@/components/dashboard/InstanceSummaryStrip.vue'
import TieringMemoryPanel from '@/components/dashboard/TieringMemoryPanel.vue'
import TrendChartsGrid from '@/components/dashboard/TrendChartsGrid.vue'
import SstableInventoryDrawer from '@/components/dashboard/SstableInventoryDrawer.vue'

const TIME_RANGES = [
  { value: 5, label: '5分钟', title: '近 5 分钟' },
  { value: 30, label: '30分钟', title: '近 30 分钟' },
  { value: 60, label: '1小时', title: '近 1 小时' },
  { value: 180, label: '3小时', title: '近 3 小时' }
] as const

const router = useRouter()
const authStore = useAuthStore()
const instanceStore = useInstanceStore()
const overview = ref<OverviewView>()
const trends = ref<TrendPoint[]>([])
const minutes = ref(30)
const autoRefresh = ref(true)
const loading = ref(false)
const tablesVisible = ref(false)
let overviewRefreshInFlight = false

const live = computed(() => overview.value?.live)
const selected = computed(() => instanceStore.selected)
const instances = computed(() => overview.value?.instances ?? instanceStore.list)
const instanceOffline = computed(() => !live.value || selected.value?.status === 'DOWN')
const offline = computed(() => !live.value)

async function load(silent = false) {
  if (!silent) loading.value = true
  try {
    await instanceStore.load()
    const id = instanceStore.selectedId
    if (!id) {
      overview.value = undefined
      trends.value = []
      return
    }
    const [ov, tr] = await Promise.all([
      dashboardApi.overview(id),
      dashboardApi.trends(id, minutes.value)
    ])
    overview.value = ov
    trends.value = tr
    publishFiringAlertHint(ov.firingAlerts ?? 0)
    if (ov.selected) {
      instanceStore.syncInstance(
        ov.live && ov.selected.status === 'UNKNOWN' ? { ...ov.selected, status: 'UP' } : ov.selected
      )
    }
  } catch {
    // 全局拦截器已提示
  } finally {
    loading.value = false
  }
}

async function probe(id: number) {
  await instanceApi.probe(id)
  ElMessage.success('探测完成')
  await load(true)
}

const poller = usePolling(() => load(true), {
  intervalMs: 5000,
  pauseWhenHidden: true,
  refreshOnVisible: true
})

async function refreshOverviewQuietly(instanceId: number) {
  if (overviewRefreshInFlight || instanceStore.selectedId !== instanceId) return
  overviewRefreshInFlight = true
  try {
    const ov = await dashboardApi.overview(instanceId)
    if (instanceStore.selectedId !== instanceId) return
    overview.value = ov
    publishFiringAlertHint(ov.firingAlerts ?? 0)
    if (ov.selected) {
      instanceStore.syncInstance(
        ov.live && ov.selected.status === 'UNKNOWN' ? { ...ov.selected, status: 'UP' } : ov.selected
      )
    }
  } catch {
    // 后台刷新静默忽略，避免打断实时流展示
  } finally {
    overviewRefreshInFlight = false
  }
}

function appendTrendPoint(point: TrendPoint) {
  const maxPoints = Math.max(60, Math.ceil((minutes.value * 60) / 5) + 12)
  const list = trends.value
  if (list.length > 0 && list[list.length - 1].time === point.time) {
    trends.value = [...list.slice(0, -1), point]
    return
  }
  const next = [...list, point]
  trends.value = next.length > maxPoints ? next.slice(next.length - maxPoints) : next
}

const eventStream = useEventStream({
  url: () => (instanceStore.selectedId ? `/api/v1/stream/dashboard?instanceId=${instanceStore.selectedId}` : null),
  getToken: () => authStore.token,
  onEvent: ({ event, data }) => {
    try {
      const payload = JSON.parse(data) as {
        instanceId?: number
        trend?: TrendPoint
        firingAlerts?: number
        status?: 'UP' | 'DOWN' | 'UNKNOWN'
      }
      if (typeof payload.firingAlerts === 'number') {
        publishFiringAlertHint(payload.firingAlerts)
        if (overview.value) {
          overview.value = { ...overview.value, firingAlerts: payload.firingAlerts }
        }
      }
      if (event === 'metrics' && payload.instanceId === instanceStore.selectedId) {
        if (payload.trend) {
          appendTrendPoint(payload.trend)
        }
        void refreshOverviewQuietly(payload.instanceId)
      } else if (event === 'instance_status' && payload.instanceId === instanceStore.selectedId) {
        void refreshOverviewQuietly(payload.instanceId)
      }
    } catch {
      // 忽略异常负载帧，保持流连接不断开
    }
  },
  onFallbackChange: (inFallback) => {
    if (inFallback && autoRefresh.value) {
      poller.start()
    } else {
      poller.stop()
    }
  },
  onUnauthorized: () => {
    poller.stop()
    authStore.logout()
    void router.push('/login')
  }
})

const liveToggleLabel = computed(() => {
  if (!autoRefresh.value) return '已暂停'
  return eventStream.status.value === 'open' ? 'SSE 实时推送' : '自动刷新'
})

watch(() => instanceStore.selectedId, async () => {
  await load()
  if (autoRefresh.value) {
    eventStream.restart()
  }
})

watch(minutes, () => {
  void load()
})

watch(autoRefresh, (enabled) => {
  if (enabled) {
    eventStream.start()
  } else {
    eventStream.stop()
    poller.stop()
  }
})

onMounted(async () => {
  await load()
  if (autoRefresh.value) {
    eventStream.start()
  }
})
</script>

<template>
  <div class="page" v-loading="loading">
    <div class="page-header">
      <div>
        <h2 class="page-title">运行总览</h2>
        <p class="page-subtitle">实时读取内核 INFO 指标（SSE 推送，后台标签页自动暂停），按当前选中实例聚合展示。</p>
      </div>
      <div class="actions">
        <div class="segmented" role="group" aria-label="趋势时间窗">
          <button
            v-for="item in TIME_RANGES"
            :key="item.value"
            type="button"
            class="seg-btn"
            :class="{ 'is-active': minutes === item.value }"
            :aria-pressed="minutes === item.value"
            :title="item.title"
            @click="minutes = item.value"
          >
            {{ item.label }}
          </button>
        </div>

        <div class="live-toggle" :class="{ 'is-live': autoRefresh }">
          <span class="live-dot" aria-hidden="true"></span>
          <el-switch v-model="autoRefresh" size="small" />
          <span class="switch-label">{{ liveToggleLabel }}</span>
        </div>

        <el-button class="refresh-btn" aria-label="手动刷新" @click="load()">
          <el-icon><Refresh /></el-icon>
          <span>刷新</span>
        </el-button>
      </div>
    </div>

    <InstanceSummaryStrip
      :selected="selected"
      :live="live"
      :firing-alerts="overview?.firingAlerts ?? 0"
      :offline="offline"
    />

    <TieringMemoryPanel
      :live="live"
      :instance-offline="instanceOffline"
      @open-tables="tablesVisible = true"
    />

    <TrendChartsGrid :trends="trends" :live="live" :offline="offline" />

    <section class="panel flush list-panel">
      <div class="list-head">
        <div class="list-head-left">
          <h3 class="list-title">纳管实例状态</h3>
          <span class="list-pill num">{{ instanceStore.upCount }} / {{ instances.length }} 在线</span>
        </div>
        <button type="button" class="manage-link" @click="router.push('/instances')">管理全部实例 →</button>
      </div>
      <el-table :data="instances" size="small">
        <template #empty>
          <div class="table-empty-pad">
            <EmptyState
              title="还没有纳管实例"
              description="在「实例管理」中添加一个 Tiering-KV 实例后，这里会显示它的探测状态。"
            />
          </div>
        </template>
        <el-table-column prop="name" label="实例名称" min-width="150">
          <template #default="{ row }">
            <span class="inst-name">{{ row.name }}</span>
          </template>
        </el-table-column>
        <el-table-column label="节点地址" min-width="180">
          <template #default="{ row }">
            <span class="inst-addr num">{{ row.host }}:{{ row.port }}</span>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="124">
          <template #default="{ row }">
            <StatusBadge
              :label="row.status === 'UP' ? '运行中' : row.status === 'DOWN' ? '异常' : row.status"
              :tone="row.status === 'UP' ? 'success' : row.status === 'DOWN' ? 'danger' : 'neutral'"
              dot
            />
          </template>
        </el-table-column>
        <el-table-column label="版本" width="110">
          <template #default="{ row }">
            <span class="muted num">{{ row.version || '—' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="运行时长" width="130">
          <template #default="{ row }">
            <span class="num">{{ row.id === selected?.id ? formatUptime(live?.uptimeSeconds) : '—' }}</span>
          </template>
        </el-table-column>
        <el-table-column prop="lastProbeAt" label="最近探测" width="184">
          <template #default="{ row }">
            <span class="dim num">{{ row.lastProbeAt || '—' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="104" align="right">
          <template #default="{ row }">
            <el-button link size="small" @click="probe(row.id)">探测</el-button>
          </template>
        </el-table-column>
      </el-table>
    </section>

    <SstableInventoryDrawer v-model="tablesVisible" :instance-id="instanceStore.selectedId" />
  </div>
</template>

<style scoped>
.actions {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  flex: none;
}

/* 现代胶囊槽时间窗选择器（Scheme B） */
.segmented {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  padding: 3px;
  border-radius: var(--radius-pill);
  background: var(--surface-3);
}

.seg-btn {
  height: 28px;
  padding: 0 12px;
  border: 0;
  border-radius: var(--radius-pill);
  background: transparent;
  color: var(--text-2);
  font-size: var(--text-xs);
  font-weight: 500;
  cursor: pointer;
  transition: background-color var(--dur) var(--ease), color var(--dur) var(--ease),
    box-shadow var(--dur) var(--ease);
}

.seg-btn:hover {
  color: var(--text);
}

.seg-btn.is-active {
  background: var(--accent);
  color: var(--text-inverse);
  font-weight: 600;
  box-shadow: 0 2px 6px rgba(37, 99, 235, 0.24);
}

.live-toggle {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  height: 34px;
  padding: 0 12px;
  border: 1px solid var(--line-card);
  border-radius: var(--radius-pill);
  background: var(--surface);
  box-shadow: 0 1px 2px rgba(28, 25, 23, 0.03);
}

.live-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--text-4);
}

.live-toggle.is-live .live-dot {
  background: var(--success);
}

.switch-label {
  font-size: var(--text-xs);
  font-weight: 500;
  color: var(--text-2);
  white-space: nowrap;
}

.refresh-btn {
  border-radius: var(--radius-pill) !important;
}

.list-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 18px 22px 14px;
}

.list-head-left {
  display: flex;
  align-items: center;
  gap: 10px;
}

.list-title {
  margin: 0;
  font-size: var(--text-md);
  font-weight: 600;
  color: var(--text);
}

.list-pill {
  display: inline-flex;
  align-items: center;
  height: 22px;
  padding: 0 10px;
  border-radius: var(--radius-pill);
  background: var(--success-soft);
  color: var(--success);
  font-size: var(--text-xs);
  font-weight: 600;
}

.manage-link {
  border: 0;
  background: transparent;
  padding: 0;
  font-size: var(--text-xs);
  font-weight: 600;
  color: var(--accent);
  cursor: pointer;
}

.manage-link:hover {
  color: var(--accent-hover);
  text-decoration: underline;
}

.inst-name {
  font-weight: 600;
  color: var(--text);
}

.inst-addr {
  color: var(--text-2);
}

.table-empty-pad {
  padding: 20px 0;
}
</style>
