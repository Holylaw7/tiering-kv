<script setup lang="ts">
withDefaults(
  defineProps<{
    title: string
    description?: string
  }>(),
  { description: '' }
)
</script>

<template>
  <div class="empty">
    <div class="mark-well" aria-hidden="true">
      <svg class="mark" viewBox="0 0 36 36" fill="none">
        <rect x="4.5" y="7.5" width="27" height="21" rx="3" stroke="currentColor" stroke-width="1.35" />
        <path d="M4.5 13.5h27" stroke="currentColor" stroke-width="1.35" />
        <circle cx="8.5" cy="10.5" r="1" fill="currentColor" />
        <circle cx="11.8" cy="10.5" r="1" fill="currentColor" />
        <path d="M10 19.5h9M10 23.5h5.5" stroke="currentColor" stroke-width="1.35" stroke-linecap="round" />
      </svg>
    </div>
    <p class="title">{{ title }}</p>
    <p v-if="description" class="desc">{{ description }}</p>
    <div class="actions"><slot /></div>
  </div>
</template>

<style scoped>
.empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  padding: 36px 20px 40px;
  margin: 8px 0;
  border: 1px dashed var(--line);
  border-radius: var(--radius);
  background: var(--surface-2);
  text-align: center;
}

.mark-well {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 44px;
  height: 44px;
  border-radius: 10px;
  background: var(--surface);
  border: 1px solid var(--line);
  box-shadow: var(--shadow-card);
  margin-bottom: 12px;
}

.mark {
  width: 28px;
  height: 28px;
  color: var(--text-3);
}

.title {
  margin: 0;
  font-size: var(--text-base);
  font-weight: 600;
  color: var(--text);
}

.desc {
  margin: 5px 0 0;
  max-width: 44ch;
  font-size: var(--text-sm);
  line-height: 1.55;
  color: var(--text-2);
}

.actions:not(:empty) {
  margin-top: 14px;
  display: flex;
  gap: 8px;
}
</style>
