<template>
  <section aria-label="请求频率">
    <p v-if="loading.pending" role="status">正在加载请求频率…</p>
    <p v-else-if="loading.error" role="alert" class="error">
      {{ loading.error.message }}
      <button type="button" @click="load">重新加载</button>
    </p>
    <form v-else-if="saved" @submit.prevent="save">
      <p>留空使用系统默认值。新频率从下次请求生效，当前时段已用次数保留。</p>
      <label>
        每分钟提问次数
        <input
          v-model="runs"
          type="number"
          min="1"
          max="600"
          placeholder="默认 30"
          :disabled="saving.pending"
          @input="notice = ''"
        />
      </label>
      <label>
        每小时上传次数
        <input
          v-model="uploads"
          type="number"
          min="1"
          max="1000"
          placeholder="默认 10"
          :disabled="saving.pending"
          @input="notice = ''"
        />
      </label>
      <div class="actions">
        <button class="primary" :disabled="!changed || saving.pending || conflict">
          {{ saving.pending ? '正在保存…' : '保存频率' }}
        </button>
        <button
          type="button"
          :disabled="saving.pending || (runs === '' && uploads === '') || conflict"
          @click="restore"
        >
          恢复默认值
        </button>
      </div>
      <p v-if="conflict" class="error" role="alert">
        另一位管理员已更新频率。请重新加载后再修改。
        <button type="button" @click="load">重新加载</button>
      </p>
      <p v-else-if="saving.error" class="error" role="alert">{{ saving.error.message }}</p>
      <p v-else-if="notice" role="status">{{ notice }}</p>
    </form>
  </section>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue';
import api from '@/utils/api';
import { useScopedRequest } from '@/stores/scopedRequest';

interface AccountLimits {
  run_requests_per_minute: number | null;
  uploads_per_hour: number | null;
  version: number;
}
const props = defineProps<{ accountId: number }>();
const busy = defineModel<boolean>('busy', { required: true });
const loading = useScopedRequest();
const saving = useScopedRequest();
const endpoint = '/v1/admin/users/' + props.accountId + '/limits';
const saved = ref<AccountLimits | null>(null);
const runs = ref<number | ''>('');
const uploads = ref<number | ''>('');
const notice = ref('');
const conflict = computed(() => saving.error?.code === 'CONFLICT');
const draft = computed(() => ({
  run_requests_per_minute: runs.value === '' ? null : runs.value,
  uploads_per_hour: uploads.value === '' ? null : uploads.value,
}));
const changed = computed(
  () =>
    saved.value &&
    (saved.value.run_requests_per_minute !== draft.value.run_requests_per_minute ||
      saved.value.uploads_per_hour !== draft.value.uploads_per_hour)
);

function apply(values: AccountLimits) {
  saved.value = values;
  runs.value = values.run_requests_per_minute ?? '';
  uploads.value = values.uploads_per_hour ?? '';
}

function load() {
  saving.cancel();
  notice.value = '';
  return loading.run(
    (signal) => api.get<AccountLimits>(endpoint, { signal }),
    ({ data }) => apply(data)
  );
}

function restore() {
  runs.value = '';
  uploads.value = '';
  notice.value = changed.value ? '点击「保存频率」恢复默认值。' : '';
}

async function save() {
  if (saving.pending || !changed.value || !saved.value || conflict.value) return;
  const payload = { ...draft.value, version: saved.value.version };
  busy.value = true;
  notice.value = '';
  try {
    await saving.run(
      (signal) => api.put<AccountLimits>(endpoint, payload, { signal }),
      ({ data }) => {
        apply(data);
        notice.value = '请求频率已保存。';
      }
    );
  } finally {
    busy.value = false;
  }
}

onMounted(load);
</script>

<style scoped>
label {
  justify-content: space-between;
}
label input {
  width: 45%;
}
.actions {
  display: flex;
  flex-wrap: wrap;
  gap: 0.5rem;
}
</style>
