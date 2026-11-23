<template>
  <div
    :class="['chat-modes', { 'chat-modes--compact': compact }]"
    role="group"
    aria-label="对话模式"
  >
    <button
      type="button"
      :aria-pressed="!capabilities.selectedSkillName"
      :disabled="locked"
      @click="select(null)"
    >
      <span>智能对话</span>
      <small v-if="!compact">根据问题自动选择工具</small>
    </button>
    <button
      type="button"
      :aria-pressed="capabilities.selectedSkillName === 'knowledge-base'"
      :disabled="locked || !knowledge?.available"
      :title="!knowledge?.available ? knowledgeHint : undefined"
      @click="select('knowledge-base')"
    >
      <span>知识库</span>
      <small v-if="!compact">{{ knowledgeHint }}</small>
    </button>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue';
import { useCapabilityStore } from '@/stores/capabilities';
import { useChatStore } from '@/stores/chat';

defineProps<{ compact?: boolean }>();
const capabilities = useCapabilityStore();
const chat = useChatStore();
const locked = computed(() => chat.isInputLocked || Boolean(chat.currentPendingHitl));
const knowledge = computed(() =>
  capabilities.skills.find((skill) => skill.name === 'knowledge-base')
);
const knowledgeHint = computed(() => {
  if (knowledge.value?.available) return '从我的文档中检索并引用';
  if (capabilities.loading) return '正在读取知识库状态…';
  return '知识库模式暂不可用';
});
function select(mode: 'knowledge-base' | null) {
  capabilities.selectSkill(mode);
  window.dispatchEvent(new CustomEvent('capability-selected'));
}
</script>

<style scoped>
.chat-modes {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
  width: min(100%, 390px);
  margin: 22px auto 0;
}
.chat-modes button {
  display: grid;
  align-content: center;
  gap: 5px;
  min-height: 64px;
  padding: 10px 14px;
  border: 1px solid var(--line-strong);
  border-radius: var(--radius-md);
  color: var(--text-soft);
  background: var(--surface);
  cursor: pointer;
  transition:
    background 150ms ease,
    border-color 150ms ease;
}
.chat-modes button:hover:not(:disabled) {
  background: var(--surface-hover);
}
.chat-modes button[aria-pressed='true'] {
  color: var(--mint);
  border-color: color-mix(in srgb, var(--mint) 56%, var(--line));
  background: color-mix(in srgb, var(--mint) 9%, var(--surface));
}
.chat-modes span {
  font-size: var(--font-ui);
  font-weight: 680;
}
.chat-modes small {
  color: var(--text-soft);
  font-size: var(--font-caption);
}
.chat-modes--compact {
  display: inline-flex;
  flex: none;
  gap: 2px;
  width: auto;
  margin: 0;
  padding: 3px;
  border: 1px solid var(--line);
  border-radius: 11px;
  background: var(--surface-soft);
}
.chat-modes--compact button {
  min-height: 29px;
  padding: 4px 10px;
  border-color: transparent;
  border-radius: 8px;
  background: transparent;
}
.chat-modes--compact span {
  font-size: var(--font-caption);
}
</style>
