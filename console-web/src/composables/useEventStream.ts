import { getCurrentScope, onScopeDispose, readonly, ref, type Ref } from 'vue'

export type StreamStatus = 'idle' | 'connecting' | 'open' | 'reconnecting' | 'fallback'

export interface SseMessage {
  event: string
  data: string
}

export interface UseEventStreamOptions {
  /** 返回目标流地址（返回 null 表示当前暂不连接；严禁在 URL 中携带 token） */
  url: () => string | null
  /** 返回当前 Bearer JWT（本地登录），Cookie SSO 模式下允许返回空串，由同源 HttpOnly Cookie 鉴权 */
  getToken: () => string
  /** 收到完整 SSE 业务事件回调 */
  onEvent: (message: SseMessage) => void
  /** 收到 401 未认证响应时的回调（立即中止，不再重连） */
  onUnauthorized?: () => void
  /** 进入或退出轮询降级态的回调 */
  onFallbackChange?: (inFallback: boolean) => void
  /** 连续失败达到此次数后自动降级回轮询，默认 3 */
  maxConsecutiveFailures?: number
  /** 重连指数退避阶梯（毫秒），默认 [1000, 2000, 4000, 15000] */
  backoffMs?: number[]
  /** 标签页切至后台时主动断开释放服务端连接配额，默认 true */
  pauseWhenHidden?: boolean
  /** 可注入自定义 fetch（供单测使用） */
  fetchImpl?: typeof fetch
}

export interface EventStreamHandle {
  status: Readonly<Ref<StreamStatus>>
  active: Readonly<Ref<boolean>>
  start: () => void
  stop: () => void
  restart: () => void
}

const DEFAULT_BACKOFF_MS = [1_000, 2_000, 4_000, 15_000]

/** 跨视图轻量活跃告警计数同步信号（单连接驱动 Dashboard 与顶栏徽标，避免重复建连） */
const firingAlertHintState = ref<number | null>(null)
export const firingAlertHint = readonly(firingAlertHintState)

export function publishFiringAlertHint(count: number): void {
  if (Number.isFinite(count) && count >= 0) {
    firingAlertHintState.value = Math.floor(count)
  }
}

/**
 * 纯函数 SSE 文本帧解析器：兼容 `\r\n` / `\n`、跨分片拆包、多行 `data:` 与 `: ping` 注释心跳。
 * 返回已解析完整事件及尚未结束的尾部残余缓冲。
 */
export function parseSseBuffer(buffer: string): { events: SseMessage[]; remainder: string } {
  const normalized = buffer.replace(/\r\n/g, '\n').replace(/\r/g, '\n')
  const blocks = normalized.split('\n\n')
  const remainder = blocks.pop() ?? ''
  const events: SseMessage[] = []

  for (const block of blocks) {
    if (!block.trim()) continue
    let eventName = 'message'
    const dataLines: string[] = []
    for (const rawLine of block.split('\n')) {
      if (!rawLine || rawLine.startsWith(':')) {
        // 注释行（如服务端 20s `: ping` 心跳）静默忽略
        continue
      }
      const colonIdx = rawLine.indexOf(':')
      const field = colonIdx === -1 ? rawLine : rawLine.slice(0, colonIdx)
      let value = colonIdx === -1 ? '' : rawLine.slice(colonIdx + 1)
      if (value.startsWith(' ')) {
        value = value.slice(1)
      }
      if (field === 'event') {
        eventName = value || 'message'
      } else if (field === 'data') {
        dataLines.push(value)
      }
    }
    if (dataLines.length > 0) {
      events.push({ event: eventName, data: dataLines.join('\n') })
    }
  }
  return { events, remainder }
}

/**
 * Wave 4 U1-b：基于 `fetch()` + `ReadableStream` 的 SSE 实时流 Composable。
 *
 * - 严格使用 `Authorization: Bearer` 请求头鉴权（严禁 `?token=`）；
 * - 兼容同源严格 CSP (`connect-src 'self'`)；
 * - 收到 401 立即停止；连续失败达到阈值自动切至 `fallback` 交由 `usePolling` 兜底；
 * - 监听 `document.visibilitychange` 后台断开释放配额、前台自动重连。
 */
export function useEventStream(options: UseEventStreamOptions): EventStreamHandle {
  const pauseWhenHidden = options.pauseWhenHidden ?? true
  const maxFailures = Math.max(1, options.maxConsecutiveFailures ?? 3)
  const backoff = options.backoffMs?.length ? options.backoffMs : DEFAULT_BACKOFF_MS
  const fetchFn = options.fetchImpl ?? globalThis.fetch

  const status = ref<StreamStatus>('idle')
  const active = ref(false)

  let controller: AbortController | null = null
  let retryTimer: ReturnType<typeof setTimeout> | null = null
  let consecutiveFailures = 0
  let inFallback = false
  let generation = 0

  function setFallback(next: boolean) {
    if (inFallback !== next) {
      inFallback = next
      options.onFallbackChange?.(next)
    }
  }

  function clearRetryTimer() {
    if (retryTimer !== null) {
      clearTimeout(retryTimer)
      retryTimer = null
    }
  }

  function abortCurrent() {
    clearRetryTimer()
    if (controller) {
      controller.abort()
      controller = null
    }
  }

  function scheduleReconnectOrFallback(gen: number) {
    if (!active.value || gen !== generation) return
    consecutiveFailures += 1
    if (consecutiveFailures >= maxFailures) {
      status.value = 'fallback'
      setFallback(true)
      return
    }
    status.value = 'reconnecting'
    const delay = backoff[Math.min(consecutiveFailures - 1, backoff.length - 1)]
    retryTimer = setTimeout(() => {
      retryTimer = null
      if (active.value && gen === generation) {
        void connect(gen)
      }
    }, delay)
  }

  async function connect(gen: number) {
    if (!active.value || gen !== generation) return
    if (pauseWhenHidden && typeof document !== 'undefined' && document.hidden) {
      status.value = 'idle'
      return
    }
    const targetUrl = options.url()
    const token = options.getToken()
    if (!targetUrl || typeof fetchFn !== 'function') {
      status.value = 'fallback'
      setFallback(true)
      return
    }

    abortCurrent()
    const localController = new AbortController()
    controller = localController
    status.value = consecutiveFailures > 0 ? 'reconnecting' : 'connecting'

    try {
      const headers: Record<string, string> = {
        Accept: 'text/event-stream, application/json'
      }
      if (token) {
        headers.Authorization = `Bearer ${token}`
      }
      const response = await fetchFn(targetUrl, {
        method: 'GET',
        credentials: 'same-origin',
        headers,
        cache: 'no-store',
        signal: localController.signal
      })

      if (!active.value || gen !== generation) return

      if (response.status === 401) {
        active.value = false
        generation += 1
        abortCurrent()
        detachVisibility()
        status.value = 'idle'
        setFallback(false)
        options.onUnauthorized?.()
        return
      }

      const contentType = response.headers.get('content-type') ?? ''
      if (!response.ok || !contentType.toLowerCase().includes('text/event-stream') || !response.body) {
        scheduleReconnectOrFallback(gen)
        return
      }

      consecutiveFailures = 0
      status.value = 'open'
      setFallback(false)

      const reader = response.body.getReader()
      const decoder = new TextDecoder('utf-8')
      let pending = ''

      try {
        while (active.value && gen === generation) {
          const { done, value } = await reader.read()
          if (done) break
          pending += decoder.decode(value, { stream: true })
          const { events, remainder } = parseSseBuffer(pending)
          pending = remainder
          for (const msg of events) {
            if (!active.value || gen !== generation) break
            options.onEvent(msg)
          }
        }
      } finally {
        reader.releaseLock()
      }

      if (active.value && gen === generation && !localController.signal.aborted) {
        scheduleReconnectOrFallback(gen)
      }
    } catch (err) {
      if (localController.signal.aborted || !active.value || gen !== generation) {
        return
      }
      if (err instanceof DOMException && err.name === 'AbortError') {
        return
      }
      scheduleReconnectOrFallback(gen)
    }
  }

  function onVisibilityChange() {
    if (!pauseWhenHidden || !active.value) return
    if (document.hidden) {
      generation += 1
      abortCurrent()
      status.value = 'idle'
    } else {
      generation += 1
      consecutiveFailures = 0
      void connect(generation)
    }
  }

  function attachVisibility() {
    if (pauseWhenHidden && typeof document !== 'undefined') {
      document.addEventListener('visibilitychange', onVisibilityChange)
    }
  }

  function detachVisibility() {
    if (pauseWhenHidden && typeof document !== 'undefined') {
      document.removeEventListener('visibilitychange', onVisibilityChange)
    }
  }

  function start() {
    if (active.value) return
    active.value = true
    consecutiveFailures = 0
    setFallback(false)
    attachVisibility()
    generation += 1
    void connect(generation)
  }

  function stop() {
    // 无论当前是否已因 401 等原因回到 idle，卸载/停止时都必须确保解绑 document visibilitychange 监听（v6.5.2 P1-15）
    detachVisibility()
    if (!active.value && status.value === 'idle') return
    active.value = false
    generation += 1
    abortCurrent()
    consecutiveFailures = 0
    status.value = 'idle'
    setFallback(false)
  }

  function restart() {
    if (!active.value) {
      start()
      return
    }
    generation += 1
    abortCurrent()
    consecutiveFailures = 0
    setFallback(false)
    void connect(generation)
  }

  if (getCurrentScope()) {
    onScopeDispose(stop)
  }

  return {
    status: readonly(status),
    active: readonly(active),
    start,
    stop,
    restart
  }
}
