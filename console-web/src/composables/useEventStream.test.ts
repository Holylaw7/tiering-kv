import { effectScope } from 'vue'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import {
  firingAlertHint,
  parseSseBuffer,
  publishFiringAlertHint,
  useEventStream,
  type SseMessage
} from './useEventStream'

function makeStreamResponse(chunks: string[], status = 200, contentType = 'text/event-stream'): Response {
  const encoder = new TextEncoder()
  const stream = new ReadableStream<Uint8Array>({
    start(controller) {
      for (const chunk of chunks) {
        controller.enqueue(encoder.encode(chunk))
      }
      controller.close()
    }
  })
  return new Response(stream, {
    status,
    headers: { 'content-type': contentType }
  })
}

describe('useEventStream & parseSseBuffer', () => {
  beforeEach(() => {
    vi.useFakeTimers()
  })

  afterEach(() => {
    vi.useRealTimers()
    vi.restoreAllMocks()
  })

  it('parses split SSE chunks, multi-line data, CRLF endings, and ignores ping comments', () => {
    const step1 = parseSseBuffer(': ping\r\n\r\nevent: metrics\r\ndata: {"qps":1200')
    expect(step1.events).toEqual([])
    expect(step1.remainder).toBe('event: metrics\ndata: {"qps":1200')

    const step2 = parseSseBuffer(step1.remainder + '}\n\nevent: alert_summary\ndata: line1\ndata: line2\n\n')
    expect(step2.events).toEqual([
      { event: 'metrics', data: '{"qps":1200}' },
      { event: 'alert_summary', data: 'line1\nline2' }
    ])
    expect(step2.remainder).toBe('')
  })

  it('sends Authorization Bearer header (never query token) and delivers parsed SSE events', async () => {
    const received: SseMessage[] = []
    let capturedUrl = ''
    let capturedAuth = ''

    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      capturedUrl = String(input)
      const headers = new Headers(init?.headers)
      capturedAuth = headers.get('Authorization') ?? ''
      return makeStreamResponse([
        ': ping\n\n',
        'event: connected\ndata: {"mode":"sse","firingAlerts":1}\n\n',
        'event: metrics\ndata: {"instanceId":1,"firingAlerts":2}\n\n'
      ])
    })

    const scope = effectScope()
    const stream = scope.run(() =>
      useEventStream({
        url: () => '/api/v1/stream/dashboard?instanceId=1',
        getToken: () => 'jwt-secret-token',
        onEvent: (msg) => received.push(msg),
        fetchImpl: fetchMock as unknown as typeof fetch,
        pauseWhenHidden: false
      })
    )!

    stream.start()
    await vi.advanceTimersByTimeAsync(10)

    expect(capturedUrl).toBe('/api/v1/stream/dashboard?instanceId=1')
    expect(capturedUrl).not.toContain('token=')
    expect(capturedAuth).toBe('Bearer jwt-secret-token')
    expect(received).toEqual([
      { event: 'connected', data: '{"mode":"sse","firingAlerts":1}' },
      { event: 'metrics', data: '{"instanceId":1,"firingAlerts":2}' }
    ])

    scope.stop()
    expect(stream.active.value).toBe(false)
    expect(stream.status.value).toBe('idle')
  })

  it('stops immediately on 401 without retrying and notifies onUnauthorized', async () => {
    const onUnauthorized = vi.fn()
    const fetchMock = vi.fn(async () => new Response('{"code":40100}', { status: 401 }))

    const scope = effectScope()
    const stream = scope.run(() =>
      useEventStream({
        url: () => '/api/v1/stream/dashboard?instanceId=1',
        getToken: () => 'expired-jwt',
        onEvent: vi.fn(),
        onUnauthorized,
        fetchImpl: fetchMock as unknown as typeof fetch,
        pauseWhenHidden: false
      })
    )!

    stream.start()
    await vi.advanceTimersByTimeAsync(20_000)

    expect(fetchMock).toHaveBeenCalledTimes(1)
    expect(onUnauthorized).toHaveBeenCalledTimes(1)
    expect(stream.active.value).toBe(false)
    expect(stream.status.value).toBe('idle')
    scope.stop()
  })

  it('detaches visibilitychange listener on 401 and unmount without leaking (P1-15)', async () => {
    const addSpy = vi.spyOn(document, 'addEventListener')
    const removeSpy = vi.spyOn(document, 'removeEventListener')
    const onUnauthorized = vi.fn()
    const fetchMock = vi.fn(async () => new Response('{"code":40100}', { status: 401 }))

    const scope = effectScope()
    const stream = scope.run(() =>
      useEventStream({
        url: () => '/api/v1/stream/dashboard?instanceId=1',
        getToken: () => 'revoked-jwt',
        onEvent: vi.fn(),
        onUnauthorized,
        fetchImpl: fetchMock as unknown as typeof fetch,
        pauseWhenHidden: true
      })
    )!

    stream.start()
    const addedVis = addSpy.mock.calls.filter(([evt]) => evt === 'visibilitychange')
    expect(addedVis).toHaveLength(1)

    await vi.advanceTimersByTimeAsync(100)
    expect(onUnauthorized).toHaveBeenCalledTimes(1)

    const removedAfter401 = removeSpy.mock.calls.filter(([evt]) => evt === 'visibilitychange')
    expect(removedAfter401.length).toBeGreaterThanOrEqual(1)
    expect(removedAfter401[0][1]).toBe(addedVis[0][1])

    scope.stop()
  })

  it('backs off exponentially and falls back to polling after 3 consecutive failures', async () => {
    const fallbackChanges: boolean[] = []
    const fetchMock = vi.fn(async () => new Response('{"code":42900}', { status: 429 }))

    const scope = effectScope()
    const stream = scope.run(() =>
      useEventStream({
        url: () => '/api/v1/stream/dashboard?instanceId=1',
        getToken: () => 'valid-jwt',
        onEvent: vi.fn(),
        onFallbackChange: (flag) => fallbackChanges.push(flag),
        maxConsecutiveFailures: 3,
        backoffMs: [100, 200],
        fetchImpl: fetchMock as unknown as typeof fetch,
        pauseWhenHidden: false
      })
    )!

    stream.start()
    await vi.advanceTimersByTimeAsync(10)
    expect(fetchMock).toHaveBeenCalledTimes(1)
    expect(stream.status.value).toBe('reconnecting')

    await vi.advanceTimersByTimeAsync(100)
    expect(fetchMock).toHaveBeenCalledTimes(2)
    expect(stream.status.value).toBe('reconnecting')

    await vi.advanceTimersByTimeAsync(200)
    expect(fetchMock).toHaveBeenCalledTimes(3)
    expect(stream.status.value).toBe('fallback')
    expect(fallbackChanges).toEqual([true])

    // 进入降级态后不再继续空转重试
    await vi.advanceTimersByTimeAsync(10_000)
    expect(fetchMock).toHaveBeenCalledTimes(3)

    scope.stop()
  })

  it('supports HttpOnly Cookie SSO mode without localStorage token using credentials same-origin', async () => {
    const received: SseMessage[] = []
    let capturedCredentials: RequestCredentials | undefined
    let hasAuthHeader = true

    const fetchMock = vi.fn(async (_input: RequestInfo | URL, init?: RequestInit) => {
      capturedCredentials = init?.credentials
      const headers = new Headers(init?.headers)
      hasAuthHeader = headers.has('Authorization')
      return makeStreamResponse(['event: connected\ndata: {"mode":"cookie-sse"}\n\n'])
    })

    const scope = effectScope()
    const stream = scope.run(() =>
      useEventStream({
        url: () => '/api/v1/stream/dashboard?instanceId=1',
        getToken: () => '',
        onEvent: (msg) => received.push(msg),
        fetchImpl: fetchMock as unknown as typeof fetch,
        pauseWhenHidden: false
      })
    )!

    stream.start()
    await vi.advanceTimersByTimeAsync(10)

    expect(capturedCredentials).toBe('same-origin')
    expect(hasAuthHeader).toBe(false)
    expect(received).toEqual([{ event: 'connected', data: '{"mode":"cookie-sse"}' }])
    scope.stop()
  })

  it('publishes valid non-negative firingAlertHint values cleanly', () => {
    publishFiringAlertHint(3)
    expect(firingAlertHint.value).toBe(3)
    publishFiringAlertHint(-1)
    expect(firingAlertHint.value).toBe(3)
  })
})
