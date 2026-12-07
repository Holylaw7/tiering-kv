<script setup lang="ts">
defineProps<{
  label: string
  value: string | number
  hint?: string
  tone?: 'default' | 'accent' | 'success' | 'warn' | 'danger' | 'indigo' | 'terracotta'
}>()
</script>

<template>
  <div class="stat" :class="tone && tone !== 'default' ? 'is-' + tone : undefined">
    <div class="stat-top">
      <span class="label">
        <span class="label-dot" aria-hidden="true"></span>
        <span>{{ label }}</span>
      </span>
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
  border: 1px solid var(--line-card);
  border-radius: var(--radius);
  padding: 18px 20px 16px;
  box-shadow: var(--shadow-card);
  transition: box-shadow 0.2s var(--ease), transform 0.2s var(--ease), border-color 0.2s var(--ease);
}

.stat:hover {
  box-shadow: var(--shadow-raised);
  transform: translateY(-1px);
}

.stat-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.label {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  font-size: var(--text-xs);
  font-weight: 500;
  color: var(--text-2);
}

.label-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--line-strong);
  flex: none;
}

.value {
  margin-top: 10px;
  font-size: 24px;
  font-weight: 600;
  letter-spacing: -0.02em;
  color: var(--text);
  line-height: 1.2;
}

.hint {
  margin-top: 8px;
  font-size: var(--text-xs);
  color: var(--text-3);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 6 维大地宝石语义色区分（柔和不刺眼，对比度全部 >= 4.5:1） */
.is-accent .label-dot {
  background: var(--accent);
}
.is-accent .value {
  color: var(--accent);
}

.is-success .label-dot {
  background: var(--success);
}
.is-success .value {
  color: var(--success);
}

.is-warn .label-dot {
  background: var(--tier-hot);
}
.is-warn .value {
  color: var(--warn);
}

.is-danger {
  border-color: var(--danger-line);
}
.is-danger .label-dot {
  background: var(--danger);
}
.is-danger .value {
  color: var(--danger);
}

.is-indigo .label-dot {
  background: var(--metric-indigo);
}
.is-indigo .value {
  color: var(--metric-indigo);
}

.is-terracotta .label-dot {
  background: var(--metric-terracotta);
}
.is-terracotta .value {
  color: var(--metric-terracotta);
}
</style>
