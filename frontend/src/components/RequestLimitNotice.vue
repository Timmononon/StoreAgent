<template>
  <p v-if="item.window || item.rejection" class="request-limit" role="status">
    <strong v-if="item.rejection">
      {{ reason }}，
      <template v-if="item.rejection.retryAt"
        >{{ time.format(item.rejection.retryAt) }} 后可重试</template
      >
      <template v-else>请稍后重试</template>
    </strong>
    <span v-if="item.window">
      {{ label }}剩余 {{ item.window.remaining }}/{{ item.window.limit }} 次
      <template v-if="item.rejection?.code !== 'RATE_LIMITED'">
        · {{ time.format(item.window.resetAt) }} 重置
      </template>
    </span>
  </p>
</template>
<script setup lang="ts">
import { computed } from 'vue';
import { useRequestLimits, type RequestAction } from '@/stores/requestLimits';

const props = defineProps<{ action: RequestAction }>();
const limits = useRequestLimits();
const item = computed(() => limits.state[props.action]);
const label = computed(() => (props.action === 'question' ? '提问' : '上传'));
const reason = computed(() => {
  if (item.value.rejection?.code === 'CAPACITY_EXCEEDED') return '服务繁忙';
  if (item.value.rejection?.code === 'RATE_LIMIT_UNAVAILABLE') return '频率检查暂时不可用';
  return label.value + '过于频繁';
});
const time = new Intl.DateTimeFormat('zh-CN', { timeStyle: 'medium', hour12: false });
</script>
<style scoped>
.request-limit {
  display: flex;
  flex-wrap: wrap;
  gap: 0.25rem 0.75rem;
  margin-top: 0.55rem;
  color: var(--text-soft);
  font-size: var(--font-caption);
  font-variant-numeric: tabular-nums;
}
.request-limit strong {
  color: var(--warning);
}
</style>
