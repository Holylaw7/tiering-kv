<script setup lang="ts">
import { computed } from 'vue'

export type BadgeTone =
  | 'neutral'
  | 'accent'
  | 'success'
  | 'warn'
  | 'danger'
  | 'cache'
  | 'indigo'
  | 'terracotta'

const props = withDefaults(
  defineProps<{
    label: string
    tone?: BadgeTone
    dot?: boolean
    mono?: boolean
  }>(),
  {
    tone: 'neutral',
    dot: false,
    mono: false
  }
)

const toneClass = computed(() => `tone-${props.tone}`)
</script>

<template>
  <span class="status-badge" :class="[toneClass, { 'is-mono': mono }]">
    <span v-if="dot" class="badge-dot" aria-hidden="true"></span>
    <span>{{ label }}</span>
  </span>
</template>

<style scoped>
.status-badge {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 22px;
  padding: 0 8px;
  border-radius: var(--radius-pill);
  border: 1px solid transparent;
  background: var(--surface-3);
  color: var(--text-2);
  font-size: var(--text-xs);
  font-weight: 500;
  line-height: 1;
  white-space: nowrap;
}

.status-badge.is-mono {
  font-variant-numeric: tabular-nums;
  font-size: var(--text-xs);
}

.badge-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: currentColor;
  flex: none;
}

.tone-accent {
  background: var(--accent-soft);
  color: var(--accent);
}

.tone-success {
  background: var(--success-soft);
  color: var(--success);
}

.tone-warn {
  background: var(--warn-soft);
  color: var(--warn);
}

.tone-danger {
  background: var(--danger-soft);
  color: var(--danger);
}

.tone-cache {
  background: var(--tier-cache-soft);
  color: var(--tier-cache-text);
}

.tone-indigo {
  background: var(--metric-indigo-soft);
  color: var(--metric-indigo);
}

.tone-terracotta {
  background: var(--metric-terracotta-soft);
  color: var(--metric-terracotta);
}
</style>
