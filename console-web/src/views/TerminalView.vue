<script setup lang="ts">
import { nextTick, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { terminalApi } from '@/api'
import type { TerminalHistory } from '@/api/types'
import { useInstanceStore } from '@/stores/instance'
import StatusBadge from '@/components/StatusBadge.vue'

interface Entry {
  command: string
  payload: unknown
  costMs: number
  error: boolean
  at: string
}

const route = useRoute()
const store = useInstanceStore()
const command = ref('')
const entries = ref<Entry[]>([])
const history = ref<TerminalHistory[]>([])
const busy = ref(false)
const outputRef = ref<HTMLDivElement | null>(null)
const expanded = ref(false)

const quickGroups = [
  { label: '诊断与观测', items: ['PING', 'INFO', 'INFO persistence', 'SLOWLOG GET 10'] },
  { label: '数据与快照', items: ['DBSIZE', 'SCAN 0 COUNT 20', 'BGSAVE', 'LASTSAVE'] }
]

function isRedacted(cmd: string): boolean {
  return cmd.includes('<redacted>') || cmd.includes('***')
}

function applyQueryCommand() {
  const incoming = route.query.cmd
  if (typeof incoming === 'string' && incoming.trim()) {
    command.value = incoming.trim()
  }
}

async function execute(raw?: string) {
  const text = (raw ?? command.value).trim()
  if (!text || !store.selectedId) return
  busy.value = true
  try {
    const result = await terminalApi.execute(store.selectedId, text)
    entries.value.push({
      command: text,
      payload: result.payload,
      costMs: result.costMs,
      error: result.error,
      at: new Date().toLocaleTimeString('zh-CN')
    })
    command.value = ''
    await loadHistory()
  } finally {
    busy.value = false
    await nextTick()
    if (outputRef.value) outputRef.value.scrollTop = outputRef.value.scrollHeight
  }
}

function clear() {
  entries.value = []
}

async function loadHistory() {
  const page = await terminalApi.history(1, 12)
  history.value = page.items
}

function render(payload: unknown): string {
  if (payload === null || payload === undefined) return '(nil)'
  if (typeof payload === 'string') return payload
  return JSON.stringify(payload, null, 2)
}

function useHistory(item: TerminalHistory) {
  command.value = item.command
}

watch(() => route.query.cmd, applyQueryCommand)
onMounted(() => {
  applyQueryCommand()
  loadHistory()
})
</script>

<template>
  <div class="page">
    <div class="page-header">
      <div>
        <h2 class="page-title">在线终端</h2>
        <p class="page-subtitle">直连实例执行原始命令；危险命令由平台策略拦截并全程审计。</p>
      </div>
      <div class="head-actions">
        <span class="session code-chip mono">
          <span class="dot"></span>{{ store.selected?.host }}:{{ store.selected?.port }}
        </span>
        <el-button size="small" @click="clear">清空会话</el-button>
      </div>
    </div>

    <div class="workspace">
      <section class="terminal">
        <header class="term-bar">
          <span class="term-lights" aria-hidden="true"><i></i><i></i><i></i></span>
          <span class="term-title">会话 · {{ store.selected?.name ?? '未选择实例' }}</span>
          <span class="term-meta mono num">{{ entries.length }} 条命令</span>
          <button class="term-action" type="button" @click="expanded = !expanded">
            {{ expanded ? '收起' : '展开' }}
          </button>
        </header>

        <div ref="outputRef" class="term-body mono" :class="{ expanded }">
          <div v-if="!entries.length" class="term-empty">
            <p class="term-empty-title">会话尚未开始</p>
            <p class="term-empty-desc">输入命令后回车执行；右侧快捷命令可直接点击。</p>
          </div>

          <div v-for="(entry, index) in entries" :key="index" class="entry">
            <div class="cmd">
              <span class="prompt">{{ store.selected?.name }}&gt;</span>
              <span class="text">{{ entry.command }}</span>
              <span class="cost num">{{ entry.costMs }} ms · {{ entry.at }}</span>
            </div>
            <pre :class="['reply', { error: entry.error }]">{{ render(entry.payload) }}</pre>
          </div>
        </div>

        <footer class="term-input">
          <span class="prompt">&gt;</span>
          <input
            v-model="command"
            class="command-input mono"
            placeholder="输入命令后回车执行"
            :disabled="busy"
            @keyup.enter="execute()"
          />
          <button class="send" type="button" :disabled="busy" @click="execute()">
            {{ busy ? '执行中' : '执行' }}
          </button>
        </footer>
      </section>

      <aside class="side">
        <section class="panel side-block">
          <div class="panel-title">
            快捷命令
            <span class="hint">点击执行</span>
          </div>
          <div v-for="group in quickGroups" :key="group.label" class="chip-group">
            <span class="chip-group-label">{{ group.label }}</span>
            <div class="chips">
              <button
                v-for="item in group.items"
                :key="item"
                type="button"
                class="chip mono"
                @click="execute(item)"
              >
                {{ item }}
              </button>
            </div>
          </div>
        </section>

        <section class="panel side-block">
          <div class="panel-title">
            最近命令
            <span class="hint">敏感凭据已脱敏 · 点击填入</span>
          </div>
          <div v-if="!history.length" class="side-empty">暂无命令记录</div>
          <ul v-else class="history">
            <li v-for="item in history" :key="item.id" class="history-item" @click="useHistory(item)">
              <span class="status" :class="item.success ? 'ok' : 'err'"></span>
              <span class="history-cmd mono">
                {{ item.command }}
                <StatusBadge v-if="isRedacted(item.command)" label="已脱敏" tone="accent" />
              </span>
              <span class="history-meta num">{{ item.costMs }} ms · {{ item.createdAt?.slice(11) }}</span>
            </li>
          </ul>
        </section>
      </aside>
    </div>
  </div>
</template>

<style scoped>
.head-actions {
  display: flex;
  align-items: center;
  gap: 10px;
  flex: none;
}

.session {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 26px;
  padding: 0 9px;
}

.session .dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--success);
  box-shadow: 0 0 0 2px var(--success-soft);
}

.workspace {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 312px;
  gap: 16px;
  align-items: start;
}

/* ---------- 终端工作区（浅色控制台中的高对比度深色 CLI） ---------- */

.terminal {
  display: flex;
  flex-direction: column;
  border: 1px solid var(--term-line);
  border-radius: var(--radius);
  background: var(--term-bg);
  overflow: hidden;
  box-shadow: var(--shadow-raised);
}

.term-bar {
  display: flex;
  align-items: center;
  gap: 10px;
  height: 38px;
  padding: 0 14px;
  border-bottom: 1px solid var(--term-line);
  background: var(--term-surface);
}

.term-lights {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  margin-right: 2px;
}

.term-lights i {
  display: block;
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--term-line-strong);
}

.term-title {
  font-size: var(--text-sm);
  font-weight: 500;
  color: var(--term-text-strong);
}

.term-meta {
  font-size: var(--text-xs);
  color: var(--term-muted);
}

.term-body {
  height: 468px;
  scroll-behavior: smooth;
  overflow-y: auto;
  padding: 16px 18px;
  color: var(--term-text);
  font-family: var(--font-mono);
  font-size: 13px;
  line-height: 1.65;
}

.term-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  height: 100%;
  gap: 5px;
  text-align: center;
}

.term-empty-title {
  margin: 0;
  font-size: var(--text-base);
  font-weight: 500;
  color: var(--term-text);
}

.term-empty-desc {
  margin: 0;
  font-size: var(--text-sm);
  color: var(--term-muted);
}

.entry + .entry {
  margin-top: 14px;
}

.cmd {
  display: flex;
  align-items: baseline;
  gap: 8px;
}

.prompt {
  color: var(--term-prompt);
  font-size: var(--text-sm);
  font-weight: 600;
}

.text {
  color: var(--term-text-strong);
  word-break: break-all;
}

.cost {
  margin-left: auto;
  font-size: var(--text-xs);
  color: var(--term-muted);
  white-space: nowrap;
}

.reply {
  margin: 4px 0 0 18px;
  padding: 0 0 0 10px;
  border: 0;
  border-left: 1px solid var(--term-line);
  background: transparent;
  color: var(--term-text-dim);
  font-size: 12.5px;
  line-height: 1.65;
  white-space: pre-wrap;
  word-break: break-all;
}

.reply.error {
  color: var(--term-error);
  border-left-color: var(--term-error-line);
}

.term-body.expanded {
  height: min(72vh, 720px);
}

.term-action {
  margin-left: auto;
  padding: 2px 9px;
  border: 1px solid var(--term-line-strong);
  border-radius: var(--radius-xs);
  background: var(--term-btn);
  color: var(--term-text-dim);
  font-size: var(--text-xs);
  font-weight: 500;
  cursor: pointer;
  transition: color var(--dur) var(--ease), border-color var(--dur) var(--ease),
    background-color var(--dur) var(--ease);
}

.term-action:hover {
  background: var(--term-btn-hover);
  color: var(--term-text-strong);
  border-color: var(--term-muted);
}

/* ---------- 输入区 ---------- */

.term-input {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 14px;
  border-top: 1px solid var(--term-line);
  background: var(--term-surface);
}

.command-input {
  flex: 1;
  height: 32px;
  padding: 0 10px;
  border: 1px solid var(--term-line);
  border-radius: var(--radius-sm);
  background: var(--term-bg);
  color: var(--term-text-strong);
  font-size: 12.5px;
  outline: none;
  transition: border-color var(--dur) var(--ease), box-shadow var(--dur) var(--ease);
}

.command-input::placeholder {
  color: var(--term-placeholder);
}

.command-input:focus {
  border-color: var(--term-prompt);
  box-shadow: var(--term-focus-ring);
}

.send {
  height: 32px;
  padding: 0 14px;
  border: 1px solid var(--term-line-strong);
  border-radius: var(--radius-sm);
  background: var(--term-btn);
  color: var(--term-text-strong);
  font-size: var(--text-sm);
  font-weight: 500;
  cursor: pointer;
  transition: background-color var(--dur) var(--ease);
}

.send:hover:not(:disabled) {
  background: var(--term-btn-hover);
}

.send:disabled {
  opacity: 0.55;
  cursor: default;
}

/* ---------- 侧栏 ---------- */

.side {
  display: grid;
  gap: 14px;
}

.side-block {
  padding: 15px 16px;
}

.chip-group + .chip-group {
  margin-top: 12px;
}

.chip-group-label {
  display: block;
  margin-bottom: 6px;
  font-size: var(--text-xs);
  font-weight: 600;
  letter-spacing: 0.03em;
  text-transform: uppercase;
  color: var(--text-3);
}

.chips {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.chip {
  padding: 4px 8px;
  border: 1px solid var(--line);
  border-radius: var(--radius-xs);
  background: var(--surface-2);
  color: var(--text-2);
  font-size: var(--text-xs);
  cursor: pointer;
  transition: background-color var(--dur) var(--ease), color var(--dur) var(--ease),
    border-color var(--dur) var(--ease);
}

.chip:hover {
  background: var(--accent-soft);
  border-color: var(--accent-line);
  color: var(--accent);
}

.side-empty {
  padding: 18px 0;
  text-align: center;
  font-size: var(--text-sm);
  color: var(--text-3);
}

.history {
  list-style: none;
  margin: 0;
  padding: 0;
}

.history-item {
  display: grid;
  grid-template-columns: 6px minmax(0, 1fr);
  column-gap: 8px;
  padding: 7px 8px;
  margin: 0 -8px;
  border-radius: var(--radius-sm);
  cursor: pointer;
  transition: background-color var(--dur) var(--ease);
}

.history-item:hover {
  background: var(--surface-2);
}

.status {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  margin-top: 6px;
}

.status.ok {
  background: var(--success);
}

.status.err {
  background: var(--danger);
}

.history-cmd {
  grid-column: 2;
  font-size: var(--text-sm);
  color: var(--text-1);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.history-meta {
  grid-column: 2;
  font-size: var(--text-xs);
  color: var(--text-3);
}

@media (max-width: 1200px) {
  .workspace {
    grid-template-columns: 1fr;
  }
}
</style>
