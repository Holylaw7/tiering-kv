<script setup lang="ts">
defineProps<{
  label: string
  value: string | number
  hint?: string
  tone?: 'default' | 'accent' | 'success' | 'warn' | 'danger'
}>()
</script>

<template>
  <div class="stat" :class="tone && tone !== 'default' ? 'is-' + tone : undefined">
    <div class="stat-top">
      <span class="label">{{ label }}</span>
      <slot name="badge" />
    </div>
    <div class="value num">{{ value }}</div>
    <div v-if="hint" class="hint">{{ hint }}</div>
  </div>
</template>

<style scoped>
.stat {
  position: relative;
  overflow: hidden;
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: var(--radius);
  padding: 14px 16px 13px;
  box-shadow: var(--shadow-card);
  transition: border-color var(--dur) var(--ease), box-shadow var(--dur) var(--ease);
}

.stat:hover {
  border-color: var(--line-strong);
  box-shadow: var(--shadow-raised);
}

.stat-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.label {
  font-size: var(--text-xs);
  font-weight: 600;
  letter-spacing: 0.04em;
  color: var(--text-3);
  text-transform: uppercase;
}

.value {
  margin-top: 8px;
  font-size: 23px;
  font-weight: 600;
  letter-spacing: -0.025em;
  color: var(--text);
  line-height: 1.18;
}

.hint {
  margin-top: 6px;
  font-size: var(--text-xs);
  color: var(--text-3);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 语义色顶缘细指示条（仅在非默认 tone 时出现，克制凸显状态） */
.is-accent::before,
.is-success::before,
.is-warn::before,
.is-danger::before {
  content: '';
  position: absolute;
  top: 0;
  left: 0;
  right: 0;
  height: 2px;
}

.is-accent::before {
  background: var(--accent);
}

.is-accent .value {
  color: var(--accent);
}

.is-success::before {
  background: var(--success);
}

.is-success .value {
  color: var(--success);
}

.is-warn {
  border-color: var(--warn-line);
}

.is-warn::before {
  background: var(--warn);
}

.is-warn .value {
  color: var(--warn);
}

.is-danger {
  border-color: var(--danger-line);
}

.is-danger::before {
  background: var(--danger);
}

.is-danger .value {
  color: var(--danger);
}
</style>
