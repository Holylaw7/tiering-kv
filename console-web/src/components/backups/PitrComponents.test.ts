import { defineComponent, inject, provide, toRef } from 'vue'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import type { PitrPlanView, PitrPreviewView, PitrWindowView } from '@/api/types'
import PitrRecoveryPanel from './PitrRecoveryPanel.vue'
import PitrPlanDialog from './PitrPlanDialog.vue'

const { successSpy, warningSpy } = vi.hoisted(() => ({
  successSpy: vi.fn(),
  warningSpy: vi.fn()
}))

vi.mock('element-plus', () => ({
  ElMessage: {
    success: successSpy,
    warning: warningSpy
  }
}))

const TABLE_ROWS_KEY = Symbol('pitr-table-rows')

const ElTableStub = defineComponent({
  name: 'ElTable',
  props: { data: { type: Array, default: () => [] } },
  setup(props) {
    provide(TABLE_ROWS_KEY, toRef(props, 'data'))
    return {}
  },
  template: `
    <div class="el-table-stub">
      <div v-if="!data || data.length === 0" class="table-empty"><slot name="empty" /></div>
      <div v-else class="table-body"><slot /></div>
    </div>
  `
})

const ElTableColumnStub = defineComponent({
  name: 'ElTableColumn',
  props: { label: { type: String, default: '' }, prop: { type: String, default: '' } },
  setup() {
    const rows = inject<{ value: Record<string, unknown>[] }>(TABLE_ROWS_KEY, { value: [] })
    return { rows }
  },
  template: `
    <div class="el-col-stub" :data-label="label">
      <div v-for="(row, idx) in rows" :key="idx" class="el-cell-stub">
        <slot :row="row">{{ prop ? row[prop] : '' }}</slot>
      </div>
    </div>
  `
})

const ElButtonStub = defineComponent({
  name: 'ElButton',
  props: { disabled: Boolean, loading: Boolean },
  emits: ['click'],
  template: `<button class="el-btn-stub" :disabled="disabled" @click="$emit('click', $event)"><slot /></button>`
})

const ElInputStub = defineComponent({
  name: 'ElInput',
  props: { modelValue: { type: [String, Number], default: '' }, placeholder: { type: String, default: '' } },
  emits: ['update:modelValue'],
  template: `<input class="el-input-stub" :value="modelValue" :placeholder="placeholder" @input="$emit('update:modelValue', $event.target.value)" />`
})

const ElRadioGroupStub = defineComponent({
  name: 'ElRadioGroup',
  props: { modelValue: { type: String, default: '' } },
  emits: ['update:modelValue'],
  template: `<div class="el-radio-group-stub"><slot /></div>`
})

const ElDialogStub = defineComponent({
  name: 'ElDialog',
  props: { modelValue: Boolean, title: { type: String, default: '' } },
  emits: ['update:modelValue'],
  template: `<div v-if="modelValue" class="el-dialog-stub" :data-title="title"><slot /><div class="dialog-footer"><slot name="footer" /></div></div>`
})

const commonStubs = {
  'el-table': ElTableStub,
  'el-table-column': ElTableColumnStub,
  'el-button': ElButtonStub,
  'el-input': ElInputStub,
  'el-select': { props: ['modelValue'], emits: ['update:modelValue'], template: '<div class="el-select-stub"><slot /></div>' },
  'el-option': { template: '<div class="el-option-stub"><slot /></div>' },
  'el-radio-group': ElRadioGroupStub,
  'el-radio': { props: ['value'], template: '<label><slot /></label>' },
  'el-dialog': ElDialogStub,
  'el-form': { template: '<form><slot /></form>' },
  'el-form-item': { props: ['label'], template: '<div class="form-item" :data-label="label"><slot /></div>' },
  'el-alert': { props: ['type', 'title'], template: '<div class="alert-stub" :data-type="type">{{ title }}</div>' },
  'el-icon': { template: '<span class="icon-stub"><slot /></span>' }
}

const sampleWindow: PitrWindowView = {
  supported: true,
  archiveEnabled: true,
  archiveBackend: 's3',
  archiveLocation: 's3://tkv-prod/wal-pitr/ (http://rustfs:9000)',
  earliestTimestampMillis: 1735000000000,
  latestTimestampMillis: 1735000300000,
  vectorScope: 'PITR_TYPED_KV_AND_BASE_SNAPSHOT_COLLECTIONS',
  snapshots: [
    {
      snapshotId: 'snap-1735000000000-000001',
      createdAtEpochMillis: 1735000000000,
      clearEpoch: 0,
      walShardCount: 4,
      memTableEntries: 120,
      coldTableCount: 2,
      localAvailable: true,
      archivedInStore: true
    }
  ]
}

const samplePlans: PitrPlanView[] = [
  {
    id: 7,
    instanceId: 1,
    instanceName: 'prod-primary',
    baseSnapshotId: 'snap-1735000000000-000001',
    targetMode: 'TIMESTAMP',
    targetTimestampMillis: 1735000200000,
    targetDataDir: '/var/lib/tiering-kv/pitr-out',
    archiveBackend: 's3',
    archiveLocation: 's3://tkv-prod/wal-pitr/ (http://rustfs:9000)',
    segmentsToReplay: 8,
    clearBarriersCrossed: 1,
    vectorScope: 'PITR_TYPED_KV_AND_BASE_SNAPSHOT_COLLECTIONS',
    cliCommand: 'scripts/pitr-restore.sh --archive-type s3 --s3-bucket tkv-prod --target-dir /var/lib/tiering-kv/pitr-out',
    status: 'APPROVED',
    approvedBy: 'admin',
    note: 'drill',
    createdAt: '2026-12-01T12:00:00'
  }
]

const validPreview: PitrPreviewView = {
  valid: true,
  selectedSnapshotId: 'snap-1735000000000-000001',
  snapshotSource: 'ARCHIVE',
  targetMode: 'LATEST',
  targetTimestampMillis: 1735000300000,
  baseCreatedAtEpochMillis: 1735000000000,
  baseClearEpoch: 0,
  estimatedClearEpoch: 1,
  clearBarriersCrossed: 1,
  shardCount: 4,
  segmentsToReplay: 8,
  bytesToReplay: 4096,
  vectorScope: 'PITR_TYPED_KV_AND_BASE_SNAPSHOT_COLLECTIONS',
  archiveBackend: 's3',
  archiveLocation: 's3://tkv-prod/wal-pitr/ (http://rustfs:9000)',
  gaps: [],
  cliCommand: 'TIERING_ARCHIVE_S3_ACCESS_KEY="<YOUR_ACCESS_KEY>" scripts/pitr-restore.sh --archive-type s3'
}

describe('PitrRecoveryPanel', () => {
  beforeEach(() => {
    successSpy.mockClear()
    warningSpy.mockClear()
  })

  it('renders S3 archive window, snapshots, approved V14 plans, and emits actions', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'clipboard', {
      value: { writeText },
      configurable: true
    })

    const wrapper = mount(PitrRecoveryPanel, {
      props: {
        window: sampleWindow,
        windowError: '',
        plans: samplePlans,
        loading: false,
        verifyingSnapshotId: null,
        canOperate: true
      },
      global: {
        directives: { loading: () => {} },
        stubs: commonStubs
      }
    })

    expect(wrapper.text()).toContain('S3 异地归档')
    expect(wrapper.text()).toContain('snap-1735000000000-000001')
    expect(wrapper.text()).toContain('本地 + 归档')
    expect(wrapper.text()).toContain('PITR_TYPED_KV_AND_BASE_SNAPSHOT_COLLECTIONS')
    expect(wrapper.text()).toContain('Flyway V14')
    expect(wrapper.text()).toContain('admin · 8 段')

    const btns = wrapper.findAll('button.el-btn-stub')
    await btns.find((b) => b.text().includes('刷新窗口'))!.trigger('click')
    expect(wrapper.emitted('refresh')).toHaveLength(1)

    await btns.find((b) => b.text().includes('Dry-Run 预演'))!.trigger('click')
    expect(wrapper.emitted('open-wizard')?.[0]).toEqual([])

    await btns.find((b) => b.text().trim() === '校验')!.trigger('click')
    expect(wrapper.emitted('verify-snapshot')?.[0]).toEqual(['snap-1735000000000-000001'])

    await btns.find((b) => b.text().trim() === '预演')!.trigger('click')
    expect(wrapper.emitted('open-wizard')?.[1]).toEqual(['snap-1735000000000-000001'])

    await btns.find((b) => b.text().includes('复制 CLI'))!.trigger('click')
    expect(writeText).toHaveBeenCalledWith(samplePlans[0].cliCommand)
    expect(successSpy).toHaveBeenCalled()
  })

  it('gracefully degrades when data plane does not support PITR.WINDOW', () => {
    const wrapper = mount(PitrRecoveryPanel, {
      props: {
        window: { ...sampleWindow, supported: false, archiveEnabled: false, snapshots: [] },
        windowError: '',
        plans: [],
        loading: false,
        verifyingSnapshotId: null,
        canOperate: true
      },
      global: {
        directives: { loading: () => {} },
        stubs: commonStubs
      }
    })

    expect(wrapper.text()).toContain('旧版不支持')
    expect(wrapper.text()).toContain('PITR.WINDOW')
    const wizardBtn = wrapper.findAll('button.el-btn-stub').find((b) => b.text().includes('Dry-Run 预演'))!
    expect(wizardBtn.attributes('disabled')).toBeDefined()
  })
})

describe('PitrPlanDialog', () => {
  beforeEach(() => {
    successSpy.mockClear()
    warningSpy.mockClear()
  })

  it('runs Dry-Run preview and enforces ADMIN exact instance-name double confirmation', async () => {
    const wrapper = mount(PitrPlanDialog, {
      props: {
        modelValue: true,
        instanceId: 1,
        instanceName: 'prod-primary',
        snapshots: sampleWindow.snapshots,
        defaultLatestTs: 1735000300000,
        preview: validPreview,
        previewLoading: false,
        approving: false,
        isAdmin: true
      },
      global: {
        directives: { loading: () => {} },
        stubs: commonStubs
      }
    })

    expect(wrapper.text()).toContain('snap-1735000000000-000001')
    expect(wrapper.text()).toContain('8 段')
    expect(wrapper.text()).toContain('1 次')
    expect(wrapper.text()).toContain('<YOUR_ACCESS_KEY>')

    // Dry-Run 触发
    const previewBtn = wrapper.findAll('button.el-btn-stub').find((b) => b.text().includes('执行只读 Dry-Run'))!
    await previewBtn.trigger('click')
    expect(wrapper.emitted('preview')?.[0]?.[0]).toEqual({
      instanceId: 1,
      targetMode: 'LATEST',
      targetTimestampMillis: undefined,
      baseSnapshotId: undefined,
      targetDataDir: '/var/lib/tiering-kv/pitr-restore'
    })

    // 未输入实例名前，二次确认审批按钮禁用
    const approveBtn = wrapper.findAll('button.el-btn-stub').find((b) => b.text().includes('二次确认并生成审批计划'))!
    expect(approveBtn.attributes('disabled')).toBeDefined()

    // 输入精确实例名后解锁并提交
    const inputs = wrapper.findAll('input.el-input-stub')
    const confirmInput = inputs.find((i) => (i.attributes('placeholder') || '').includes('prod-primary'))!
    await confirmInput.setValue('prod-primary')
    expect(approveBtn.attributes('disabled')).toBeUndefined()

    await approveBtn.trigger('click')
    expect(wrapper.emitted('approve')?.[0]?.[0]).toMatchObject({
      instanceId: 1,
      targetMode: 'LATEST',
      targetDataDir: '/var/lib/tiering-kv/pitr-restore',
      confirmInstanceName: 'prod-primary'
    })
  })

  it('displays WAL gap details on failed Dry-Run and restricts OPS users from approving', async () => {
    const failedPreview: PitrPreviewView = {
      ...validPreview,
      valid: false,
      gaps: [{ shardId: 2, fromSequence: 3, toSequence: 4, reason: 'MISSING_SEGMENT_SEQUENCE' }],
      error: 'WAL archive continuity gap detected',
      cliCommand: ''
    }

    const wrapper = mount(PitrPlanDialog, {
      props: {
        modelValue: true,
        instanceId: 1,
        instanceName: 'prod-primary',
        snapshots: sampleWindow.snapshots,
        preview: failedPreview,
        previewLoading: false,
        approving: false,
        isAdmin: false
      },
      global: {
        directives: { loading: () => {} },
        stubs: commonStubs
      }
    })

    expect(wrapper.find('.alert-stub[data-type="error"]').text()).toContain('WAL archive continuity gap detected')
    expect(wrapper.text()).toContain('shard-2 [3..4] MISSING_SEGMENT_SEQUENCE')
    expect(wrapper.findAll('button.el-btn-stub').some((b) => b.text().includes('二次确认'))).toBe(false)

    // 切换至 TIMESTAMP 并填写非法时间戳触发校验提示
    wrapper.findComponent(ElRadioGroupStub).vm.$emit('update:modelValue', 'TIMESTAMP')
    await wrapper.vm.$nextTick()
    const previewBtn = wrapper.findAll('button.el-btn-stub').find((b) => b.text().includes('执行只读 Dry-Run'))!
    await previewBtn.trigger('click')
    expect(warningSpy).toHaveBeenCalledWith('请填写合法的 Unix 毫秒时间戳')
  })
})
