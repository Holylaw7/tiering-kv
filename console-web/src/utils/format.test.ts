import { describe, expect, it } from 'vitest'
import { formatBytes, formatNumber, formatPercent, formatSlowLogCommand } from './format'

describe('formatBytes', () => {
  it('小于 1KB 显示字节', () => {
    expect(formatBytes(0)).toBe('0 B')
    expect(formatBytes(512)).toBe('512 B')
  })

  it('按 1024 进制换算', () => {
    expect(formatBytes(1024)).toBe('1.00 KB')
    expect(formatBytes(1536)).toBe('1.50 KB')
    expect(formatBytes(1024 * 1024)).toBe('1.00 MB')
  })

  it('空值按 0 处理', () => {
    expect(formatBytes(undefined)).toBe('0 B')
    expect(formatBytes(null as unknown as number)).toBe('0 B')
  })
})

describe('formatNumber', () => {
  it('千分位分隔', () => {
    expect(formatNumber(1234567)).toBe('1,234,567')
  })

  it('支持小数位参数', () => {
    expect(formatNumber(12.345, 1)).toBe('12.3')
  })

  it('空值按 0 处理', () => {
    expect(formatNumber(undefined)).toBe('0')
    expect(formatNumber(null as unknown as number)).toBe('0')
  })
})

describe('formatPercent', () => {
  it('小数转百分比', () => {
    expect(formatPercent(0.8677)).toBe('86.8%')
    expect(formatPercent(1)).toBe('100.0%')
    expect(formatPercent(0)).toBe('0.0%')
  })

  it('超过 1 时原样计算（不做裁剪）', () => {
    expect(formatPercent(1.5)).toBe('150.0%')
  })
})

describe('formatSlowLogCommand (P1-12)', () => {
  it('后端 args[0] 已含命令名时不重复拼接 command', () => {
    expect(formatSlowLogCommand('GET', ['GET', 'foo'])).toBe('GET foo')
    expect(formatSlowLogCommand('SET', ['set', 'k', 'v'])).toBe('set k v')
  })

  it('args 仅含参数或为空时补全 command', () => {
    expect(formatSlowLogCommand('PING', [])).toBe('PING')
    expect(formatSlowLogCommand('GET', ['foo'])).toBe('GET foo')
  })
})