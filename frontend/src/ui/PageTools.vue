<script setup lang="ts">
import Icon from './Icon.vue'
</script>

<template>
  <Teleport defer v-if="$slots.path" to="#page-path"><slot name="path" /></Teleport>
  <Teleport defer v-if="$slots.search" to="#page-search">
    <div class="search">
      <Icon name="Search" />
      <slot name="search" />
      <kbd aria-hidden="true">⌘ K</kbd>
    </div>
  </Teleport>
</template>

<style scoped>
.search {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  height: 35px;
  padding: 0 11px;
  border-radius: 11px;
  background: var(--soft);
  color: var(--sub);
  transition: box-shadow var(--duration);
}
.search:focus-within { box-shadow: 0 0 0 3px #0b82ff38, 0 0 0 1px var(--active-text); }
.search svg { flex: none; width: 16px; height: 16px; stroke-width: 2; }
.search :slotted(input) {
  min-width: 0;
  flex: 1;
  padding: 0;
  border: none;
  outline: none;
  background: transparent;
  color: var(--ink);
  font: inherit;
  font-size: 13px;
}
kbd { font: inherit; font-size: 12px; color: var(--sub); white-space: nowrap; }
@media (max-width: 740px) {
  .search { height: 33px; }
  .search :slotted(input) { height: 44px; }
  kbd { display: none; }
}
</style>
