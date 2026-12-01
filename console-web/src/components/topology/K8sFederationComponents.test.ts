import { defineComponent, inject, provide, toRef } from 'vue'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import type { K8sClusterListView, K8sTargetView } from '@/api/types'
import K8sFederationPanel from './K8sFederationPanel.vue'
import K8sTargetDialog from './K8sTargetDialog.vue'

const { warningSpy } = vi.hoisted(() => ({
  warningSpy: vi.fn()
}))

vi.mock('element-plus', () => ({
  ElMessage: {
    warning: warningSpy
  }
}))

const TABLE_ROWS_KEY = Symbol('k8s-table-rows')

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
  props: { modelValue: { type: String, default: '' }, placeholder: { type: String, default: '' }, disabled: Boolean },
  emits: ['update:modelValue'],
  template: `<input class="el-input-stub" :value="modelValue" :placeholder="placeholder" :disabled="disabled" @input="$emit('update:modelValue', $event.target.value)" />`
})

const ElDialogStub = defineComponent({
  name: 'ElDialog',
  props: { modelValue: Boolean, title: { type: String, default: '' } },
  emits: ['update:modelValue'],
  template: `<div v-if="modelValue" class="el-dialog-stub" :data-title="title"><slot /><div class="dialog-footer"><slot name="footer" /></div></div>`
})

const stubs = {
  'el-table': ElTableStub,
  'el-table-column': ElTableColumnStub,
  'el-button': ElButtonStub,
  'el-input': ElInputStub,
  'el-select': { props: ['modelValue'], emits: ['update:modelValue'], template: '<div class="el-select-stub"><slot /></div>' },
  'el-option': { template: '<div />' },
  'el-switch': { props: ['modelValue'], emits: ['update:modelValue'], template: '<input type="checkbox" class="el-switch-stub" :checked="modelValue" @change="$emit(\'update:modelValue\', $event.target.checked)" />' },
  'el-checkbox': { props: ['modelValue'], emits: ['update:modelValue'], template: '<label><input type="checkbox" class="el-checkbox-stub" :checked="modelValue" @change="$emit(\'update:modelValue\', $event.target.checked)" /><slot /></label>' },
  'el-dialog': ElDialogStub,
  'el-form': { template: '<form><slot /></form>' },
  'el-form-item': { props: ['label'], template: '<div class="form-item" :data-label="label"><slot /></div>' },
  'el-alert': { props: ['type', 'title'], template: '<div class="alert-stub" :data-type="type">{{ title }}</div>' },
  'el-icon': { template: '<span class="icon-stub"><slot /></span>' }
}

const sampleTargets: K8sTargetView[] = [
  {
    id: 1,
    targetKey: 'cn-east',
    displayName: '华东生产',
    region: 'cn-east-1',
    environment: 'prod',
    apiServer: 'https://10.96.0.1:443',
    namespace: 'tiering-kv',
    enabled: true,
    hasToken: true,
    hasCustomCa: true,
    source: 'DB',
    readOnly: false
  },
  {
    id: 2,
    targetKey: 'us-west',
    displayName: '美西灾备',
    region: 'us-west-2',
    environment: 'staging',
    apiServer: 'https://10.97.0.1:443',
    namespace: 'tiering-kv',
    enabled: true,
    hasToken: true,
    hasCustomCa: false,
    source: 'DB',
    readOnly: false
  }
]

const sampleView: K8sClusterListView = {
  enabled: true,
  namespace: '2 个联邦目标',
  apiServer: 'federation (2 targets)',
  message: '1 / 2 个联邦目标暂不可达，健康目标已正常返回',
  clusters: [
    {
      name: 'prod-east-01',
      namespace: 'tiering-kv',
      phase: 'READY',
      image: 'ghcr.io/holylaw7/tiering-kv:v6.4.0',
      metadataReplicas: 3,
      readyMetadata: 3,
      storageReplicas: 3,
      readyStorage: 3,
      gatewayReplicas: 2,
      readyGateway: 2,
      regionIds: ['r1', 'r2'],
      targetKey: 'cn-east',
      targetName: '华东生产',
      region: 'cn-east-1',
      environment: 'prod'
    }
  ],
  targetStatuses: [
    {
      targetKey: 'cn-east',
      displayName: '华东生产',
      region: 'cn-east-1',
      environment: 'prod',
      namespace: 'tiering-kv',
      source: 'DB',
      reachable: true,
      latencyMs: 18,
      clusterCount: 1
    },
    {
      targetKey: 'us-west',
      displayName: '美西灾备',
      region: 'us-west-2',
      environment: 'staging',
      namespace: 'tiering-kv',
      source: 'DB',
      reachable: false,
      latencyMs: 4000,
      clusterCount: 0,
      error: '查询超时（>4000ms），已局部降级'
    }
  ]
}

describe('K8sFederationPanel', () => {
  it('renders partial fault-isolation status, filters targets, and enforces ADMIN action visibility', async () => {
    const wrapper = mount(K8sFederationPanel, {
      props: {
        k8sView: sampleView,
        targets: sampleTargets,
        selectedTargetKey: '',
        isAdmin: true,
        canOperate: true,
        backingUpCluster: null,
        testingTargetKey: null
      },
      global: { stubs }
    })

    expect(wrapper.text()).toContain('联邦 1/2 在线')
    expect(wrapper.text()).toContain('华东生产')
    expect(wrapper.text()).toContain('18ms · 1 套')
    expect(wrapper.text()).toContain('不可达')
    expect(wrapper.text()).toContain('查询超时（>4000ms）')
    expect(wrapper.text()).toContain('prod-east-01')

    await wrapper.findAll('button.el-btn-stub').find((b) => b.text().includes('接入 K8s 集群'))!.trigger('click')
    expect(wrapper.emitted('open-create-target')).toHaveLength(1)

    await wrapper.findAll('button.el-btn-stub').find((b) => b.text().includes('探测'))!.trigger('click')
    expect(wrapper.emitted('test-target')?.[0]).toEqual(['cn-east'])

    await wrapper.findAll('button.el-btn-stub').find((b) => b.text().includes('扩缩容'))!.trigger('click')
    expect(wrapper.emitted('scale')?.[0]?.[0]).toMatchObject({ name: 'prod-east-01', targetKey: 'cn-east' })

    // 切换选中不可达目标后，表格过滤为空
    await wrapper.setProps({ selectedTargetKey: 'us-west' })
    expect(wrapper.find('.table-empty').exists()).toBe(true)
  })

  it('hides ADMIN management buttons for VIEWER and protects read-only env default target', () => {
    const envTarget: K8sTargetView = {
      ...sampleTargets[0],
      targetKey: 'default',
      displayName: 'Default (Env)',
      source: 'ENV',
      readOnly: true
    }
    const viewerWrapper = mount(K8sFederationPanel, {
      props: {
        k8sView: sampleView,
        targets: [envTarget],
        selectedTargetKey: '',
        isAdmin: false,
        canOperate: false,
        backingUpCluster: null,
        testingTargetKey: null
      },
      global: { stubs }
    })
    expect(viewerWrapper.text()).not.toContain('接入 K8s 集群')
    expect(viewerWrapper.text()).not.toContain('探测')
    expect(viewerWrapper.text()).not.toContain('编辑')
    expect(viewerWrapper.text()).not.toContain('删除')

    const adminEnvWrapper = mount(K8sFederationPanel, {
      props: {
        k8sView: sampleView,
        targets: [envTarget],
        selectedTargetKey: '',
        isAdmin: true,
        canOperate: true,
        backingUpCluster: null,
        testingTargetKey: null
      },
      global: { stubs }
    })
    expect(adminEnvWrapper.text()).toContain('探测')
    expect(adminEnvWrapper.text()).not.toContain('编辑')
    expect(adminEnvWrapper.text()).not.toContain('删除')
  })
})

describe('K8sTargetDialog', () => {
  beforeEach(() => {
    warningSpy.mockClear()
  })

  it('validates create inputs including reserved default key and submits complete payload', async () => {
    const wrapper = mount(K8sTargetDialog, {
      props: {
        modelValue: true,
        editingTarget: null,
        saving: false
      },
      global: { stubs }
    })

    const inputs = wrapper.findAll('input.el-input-stub')
    await inputs[0].setValue('default')
    await inputs[1].setValue('非法保留名')
    await inputs[3].setValue('https://10.96.0.1:443')
    await inputs[4].setValue('tiering-kv')
    await inputs[5].setValue('my-token')

    const submitBtn = wrapper.findAll('button.el-btn-stub').find((b) => b.text().includes('确认接入'))!
    await submitBtn.trigger('click')
    expect(warningSpy).toHaveBeenCalledWith(expect.stringContaining('default'))
    expect(wrapper.emitted('create')).toBeUndefined()

    await inputs[0].setValue('cn-east-prod')
    await submitBtn.trigger('click')
    expect(wrapper.emitted('create')?.[0]?.[0]).toMatchObject({
      targetKey: 'cn-east-prod',
      displayName: '非法保留名',
      apiServer: 'https://10.96.0.1:443',
      namespace: 'tiering-kv',
      bearerToken: 'my-token'
    })
  })

  it('preserves blank token and CA when editing existing target', async () => {
    const wrapper = mount(K8sTargetDialog, {
      props: {
        modelValue: true,
        editingTarget: sampleTargets[0],
        saving: false
      },
      global: { stubs }
    })

    const inputs = wrapper.findAll('input.el-input-stub')
    // targetKey 禁止编辑
    expect(inputs[0].attributes('disabled')).toBeDefined()
    await inputs[1].setValue('华东生产-更新')

    const saveBtn = wrapper.findAll('button.el-btn-stub').find((b) => b.text().includes('保存并刷新缓存'))!
    await saveBtn.trigger('click')
    expect(wrapper.emitted('update')?.[0]).toEqual([
      'cn-east',
      expect.objectContaining({
        displayName: '华东生产-更新',
        apiServer: 'https://10.96.0.1:443',
        namespace: 'tiering-kv',
        bearerToken: undefined,
        caCertPem: undefined
      })
    ])
  })
})
