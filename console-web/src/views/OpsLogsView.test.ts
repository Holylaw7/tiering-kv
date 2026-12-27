import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { defineComponent } from 'vue'
import { createPinia, setActivePinia } from 'pinia'

const { logsSpy, diagBundleSpy, logLevelsSpy, updateLogLevelSpy, revertLogLevelSpy, replaceSpy } = vi.hoisted(() => ({
  logsSpy: vi.fn(),
  diagBundleSpy: vi.fn(),
  logLevelsSpy: vi.fn(),
  updateLogLevelSpy: vi.fn(),
  revertLogLevelSpy: vi.fn(),
  replaceSpy: vi.fn()
}))

vi.mock('vue-router', () => ({
  useRoute: () => ({ query: { requestId: 'req-init-001' } }),
  useRouter: () => ({ replace: replaceSpy, push: vi.fn() })
}))

vi.mock('@/api', () => ({
  opsApi: {
    logs: logsSpy,
    diagBundle: diagBundleSpy,
    logLevels: logLevelsSpy,
    updateLogLevel: updateLogLevelSpy,
    revertLogLevel: revertLogLevelSpy
  }
}))

import OpsLogsView from './OpsLogsView.vue'
import { useAuthStore } from '@/stores/auth'

const ElButtonStub = defineComponent({
  emits: ['click'],
  template: '<button @click="$emit(\'click\')"><slot /></button>'
})

describe('OpsLogsView', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    logsSpy.mockReset()
    diagBundleSpy.mockReset()
    logLevelsSpy.mockReset()
    updateLogLevelSpy.mockReset()
    revertLogLevelSpy.mockReset()
    replaceSpy.mockReset()
    logsSpy.mockResolvedValue({
      items: [
        {
          ts: '2026-12-27T03:00:00.000Z',
          level: 'ERROR',
          service: 'console-server',
          module: 'auth',
          eventCode: 'AUTH_LOGIN_FAIL',
          requestId: 'req-init-001',
          msg: '登录认证失败',
          ctx: { actor: 'alice' }
        }
      ],
      total: 1,
      page: 1,
      size: 50,
      scannedLines: 12,
      truncated: false,
      eventCodes: ['GENERAL', 'AUTH_LOGIN_FAIL']
    })
  })

  it('auto-loads ops logs using route query requestId and exposes admin dynamic log-level trigger', async () => {
    const auth = useAuthStore()
    auth.user = { id: 1, username: 'admin', role: 'ADMIN', status: 1 }

    const wrapper = mount(OpsLogsView, {
      global: {
        stubs: {
          'el-button': ElButtonStub,
          'el-icon': true,
          'el-alert': true,
          'el-input': true,
          'el-select': true,
          'el-option': true,
          'el-table': true,
          'el-table-column': true,
          'el-pagination': true,
          'el-dialog': true,
          'el-form': true,
          'el-form-item': true,
          'el-input-number': true,
          EmptyState: true,
          PageToolbar: { template: '<div><slot /></div>' },
          StatusBadge: true
        }
      }
    })

    await flushPromises()
    expect(logsSpy).toHaveBeenCalledWith(
      expect.objectContaining({ requestId: 'req-init-001', page: 1, size: 50 })
    )
    expect(wrapper.text()).toContain('运维日志')
    expect(wrapper.text()).toContain('动态调级')
  })
})
