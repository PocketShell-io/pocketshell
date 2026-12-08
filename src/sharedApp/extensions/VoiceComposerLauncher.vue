<script setup lang="ts">
import { computed } from 'vue';
import type { ComposerExtensionContext } from '@ui/app/extensions';
import { useLayoutClass } from '@ui/app/layoutClass';
import DictationMicIcon from '@/components/DictationMicIcon.vue';

const props = defineProps<{ context: ComposerExtensionContext }>();
const layout = useLayoutClass();
const compact = computed(() => layout.value === 'compact');

</script>

<template>
  <button
    v-if="compact"
    class="voice-launcher"
    type="button"
    data-testid="voice-composer-launcher"
    aria-label="Open voice composer"
    title="Open voice composer"
    @click="context.open()"
  >
    <DictationMicIcon :size="20" />
  </button>
</template>

<style scoped>
.voice-launcher {
  position: absolute;
  right: calc(var(--sp-3) + 48px + var(--sp-2));
  bottom: var(--sp-3);
  width: 48px;
  height: 48px;
  min-width: var(--hit-min);
  min-height: var(--hit-min);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  padding: 0;
  pointer-events: auto;
  background: var(--surface-2);
  color: var(--accent);
  border: 1px solid var(--accent-dim);
  border-radius: 50%;
  box-shadow: var(--shadow-card);
  cursor: pointer;
}
.voice-launcher:focus-visible {
  outline: var(--focus-ring-width) solid var(--focus-ring);
  outline-offset: var(--focus-ring-offset);
}
</style>
