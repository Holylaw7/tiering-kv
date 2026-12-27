import axios, { type AxiosInstance, type AxiosRequestConfig } from 'axios'
import { h } from 'vue'
import { ElMessage } from 'element-plus'
import { useAuthStore } from '../stores/auth'

export const TOKEN_KEY = 'tk_console_token'
export const USER_KEY = 'tk_console_user'
export const XSRF_COOKIE_NAME = 'XSRF-TOKEN'
export const XSRF_HEADER_NAME = 'X-XSRF-TOKEN'
export const REQUEST_ID_HEADER = 'X-Request-Id'

const MUTATING_METHODS = new Set(['post', 'put', 'patch', 'delete'])

export interface ConsoleRequestConfig extends AxiosRequestConfig {
  skipAuthHandler?: boolean
}

/** 生成 16 位十六进制短请求 ID（满足服务端 ^[A-Za-z0-9._:-]{4,64}$ 严格校验）。 */
export function generateRequestId(): string {
  const bytes = new Uint8Array(8)
  if (typeof globalThis.crypto !== 'undefined' && typeof globalThis.crypto.getRandomValues === 'function') {
    globalThis.crypto.getRandomValues(bytes)
  } else {
    for (let i = 0; i < bytes.length; i++) {
      bytes[i] = Math.floor(Math.random() * 256)
    }
  }
  return Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('')
}

export function extractRequestId(
  headers?: Record<string, unknown>,
  fallbackHeaders?: Record<string, unknown>
): string {
  const fromResp = readHeaderIgnoreCase(headers, REQUEST_ID_HEADER)
  if (fromResp) return fromResp
  return readHeaderIgnoreCase(fallbackHeaders, REQUEST_ID_HEADER)
}

function readHeaderIgnoreCase(headers: Record<string, unknown> | undefined, name: string): string {
  if (!headers) return ''
  const target = name.toLowerCase()
  for (const [key, val] of Object.entries(headers)) {
    if (key.toLowerCase() === target && typeof val === 'string' && val.trim()) {
      return val.trim()
    }
  }
  return ''
}

function copyRequestId(requestId: string) {
  if (typeof navigator !== 'undefined' && navigator.clipboard && typeof navigator.clipboard.writeText === 'function') {
    navigator.clipboard.writeText(requestId).then(
      () => ElMessage.success?.('已复制 Request ID'),
      () => {}
    )
  }
}

function openOpsLogs(requestId: string) {
  if (typeof location !== 'undefined') {
    location.hash = `#/ops-logs?requestId=${encodeURIComponent(requestId)}`
  }
}

export function showErrorToast(message: string, requestId?: string) {
  if (!requestId) {
    ElMessage.error(message)
    return
  }
  const canInspectOps = (() => {
    try {
      return useAuthStore().canOperate
    } catch {
      return false
    }
  })()
  const actions = [
    h(
      'button',
      {
        type: 'button',
        class: 'req-toast-btn',
        onClick: () => copyRequestId(requestId)
      },
      '复制'
    )
  ]
  if (canInspectOps) {
    actions.push(
      h(
        'button',
        {
          type: 'button',
          class: 'req-toast-btn',
          onClick: () => openOpsLogs(requestId)
        },
        '查日志'
      )
    )
  }
  ElMessage.error({
    duration: 6500,
    showClose: true,
    message: h('div', { class: 'req-err-toast', 'data-request-id': requestId }, [
      h('div', { class: 'req-err-msg' }, message),
      h('div', { class: 'req-err-meta' }, [
        h('span', { class: 'req-err-id' }, `Request ID: ${requestId}`),
        ...actions
      ])
    ])
  })
}

export function readCookie(name: string): string {
  if (typeof document === 'undefined' || !document.cookie) {
    return ''
  }
  const target = `${name}=`
  for (const part of document.cookie.split(';')) {
    const trimmed = part.trim()
    if (trimmed.startsWith(target)) {
      return decodeURIComponent(trimmed.slice(target.length))
    }
  }
  return ''
}

const UNAUTHORIZED_COOLDOWN_MS = 1500
let handlingUnauthorized = false
let unauthorizedTimer: ReturnType<typeof setTimeout> | null = null

/** 测试辅助：重置 401 防重弹窗锁。 */
export function resetUnauthorizedGuard() {
  handlingUnauthorized = false
  if (unauthorizedTimer !== null) {
    clearTimeout(unauthorizedTimer)
    unauthorizedTimer = null
  }
}

const http: AxiosInstance = axios.create({
  baseURL: '/api/v1',
  timeout: 20000,
  withCredentials: true
})

http.interceptors.request.use((config) => {
  config.headers = config.headers ?? {}
  if (!readHeaderIgnoreCase(config.headers as Record<string, unknown>, REQUEST_ID_HEADER)) {
    config.headers[REQUEST_ID_HEADER] = generateRequestId()
  }
  const token = localStorage.getItem(TOKEN_KEY)
  if (token) {
    config.headers.Authorization = 'Bearer ' + token
  }
  const method = (config.method ?? 'get').toLowerCase()
  if (MUTATING_METHODS.has(method)) {
    const xsrf = readCookie(XSRF_COOKIE_NAME)
    if (xsrf) {
      config.headers[XSRF_HEADER_NAME] = xsrf
    }
  }
  return config
})

http.interceptors.response.use(
  (response) => {
    const body = response.data
    if (body && typeof body === 'object' && 'code' in body && 'data' in body) {
      if (body.code !== 0) {
        const reqId = extractRequestId(
          response.headers as Record<string, unknown>,
          response.config?.headers as Record<string, unknown>
        )
        showErrorToast(body.message || '请求失败', reqId)
        return Promise.reject(new Error(body.message || '请求失败'))
      }
      return body.data
    }
    return body
  },
  (error) => {
    const cfg = error?.config as ConsoleRequestConfig | undefined
    const status = error?.response?.status
    const message = error?.response?.data?.message || error.message || '网络异常'
    const reqId = extractRequestId(
      error?.response?.headers as Record<string, unknown>,
      cfg?.headers as Record<string, unknown>
    )
    if (status === 401) {
      if (cfg?.skipAuthHandler) {
        return Promise.reject(error)
      }
      if (!handlingUnauthorized) {
        handlingUnauthorized = true
        try {
          useAuthStore().logout()
        } catch {
          localStorage.removeItem(TOKEN_KEY)
          localStorage.removeItem(USER_KEY)
        }
        if (location.hash !== '#/login') {
          location.hash = '#/login'
        }
        ElMessage.warning('登录已过期，请重新登录')
        unauthorizedTimer = setTimeout(() => {
          handlingUnauthorized = false
          unauthorizedTimer = null
        }, UNAUTHORIZED_COOLDOWN_MS)
      }
    } else if (!cfg?.skipAuthHandler) {
      showErrorToast(message, reqId)
    }
    return Promise.reject(error)
  }
)

export default http
