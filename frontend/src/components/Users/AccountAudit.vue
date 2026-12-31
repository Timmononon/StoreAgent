<template>
  <section aria-label="操作记录">
    <form class="filters" @submit.prevent="search">
      <label>
        操作者 ID
        <input v-model="actor" type="number" min="1" max="2147483647" placeholder="全部" />
      </label>
      <label>
        操作类型
        <select v-model="operation">
          <option value="">全部操作</option>
          <option v-for="(name, key) in labels" :key="key" :value="key">{{ name }}</option>
        </select>
      </label>
      <label>
        起始时间
        <input
          v-model="start"
          type="datetime-local"
          min="1000-01-01T00:00"
          max="9999-12-31T23:59"
        />
      </label>
      <label>
        截止时间（不含）
        <input v-model="end" type="datetime-local" min="1000-01-01T00:00" max="9999-12-31T23:59" />
      </label>
      <div class="actions">
        <button type="submit" class="primary">查询记录</button>
        <button type="button" @click="reset">清空筛选</button>
        <small>按本地时间显示</small>
      </div>
    </form>
    <p v-if="invalid || request.error" role="alert" class="error">
      {{ invalid || request.error?.message }}
    </p>
    <ul :aria-busy="request.pending">
      <li v-for="entry in events" :key="entry.id">
        <div>
          <strong>{{ labels[entry.operation] || '未知操作' }}</strong>
          <span>{{ entry.actor_username || '已移除账号' }} · ID {{ entry.actor_id }}</span>
        </div>
        <time :datetime="entry.created_at">{{
          displayTime.format(new Date(entry.created_at))
        }}</time>
      </li>
    </ul>
    <p v-if="request.pending" role="status">正在加载操作记录…</p>
    <p v-else-if="!events.length && !request.error && !invalid">没有符合条件的操作记录。</p>
    <button v-else-if="cursor" type="button" @click="load(cursor)">加载更多记录</button>
  </section>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue';
import api from '@/utils/api';
import { useScopedRequest } from '@/stores/scopedRequest';

const labels = {
  account_changed: '账号变更',
  role_changed: '变更角色',
  account_enabled: '启用账号',
  account_disabled: '停用账号',
  password_reset: '重置密码',
  limits_changed: '调整请求频率',
  limits_reset: '恢复默认频率',
};
interface AuditEvent {
  id: string;
  actor_id: number;
  actor_username: string | null;
  operation: keyof typeof labels;
  created_at: string;
}
interface AuditPage {
  events: AuditEvent[];
  next_cursor: string | null;
}
const props = defineProps<{ accountId: number }>();
const request = useScopedRequest();
const actor = ref<number | ''>('');
const operation = ref<keyof typeof labels | ''>('');
const start = ref('');
const end = ref('');
const invalid = ref('');
const events = ref<AuditEvent[]>([]);
const cursor = ref<string | null>(null);
const displayTime = new Intl.DateTimeFormat('zh-CN', {
  dateStyle: 'medium',
  timeStyle: 'medium',
  hour12: false,
});
let applied: Record<string, string | number> = {};

function search() {
  invalid.value = '';
  const from = start.value ? new Date(start.value).toISOString() : '';
  const until = end.value ? new Date(end.value).toISOString() : '';
  if (from && until && from >= until) {
    invalid.value = '截止时间需晚于起始时间。';
    return;
  }
  // Keep the cursor bound to the applied filters while editing the next query.
  applied = {
    target_id: props.accountId,
    size: 25,
    ...(actor.value ? { actor_id: actor.value } : {}),
    ...(operation.value ? { operation: operation.value } : {}),
    ...(from ? { from } : {}),
    ...(until ? { until } : {}),
  };
  events.value = [];
  cursor.value = null;
  void load();
}

function reset() {
  actor.value = '';
  operation.value = '';
  start.value = '';
  end.value = '';
  search();
}

function load(after?: string) {
  return request.run(
    (signal) =>
      api.get<AuditPage>('/v1/admin/users/audit-events', {
        params: { ...applied, ...(after ? { cursor: after } : {}) },
        signal,
      }),
    ({ data }) => {
      events.value.push(...data.events);
      cursor.value = data.next_cursor;
    }
  );
}

onMounted(search);
</script>

<style scoped>
.filters {
  grid-template-columns: repeat(2, minmax(0, 1fr));
}
.filters label {
  display: grid;
  gap: 0.35rem;
}
.filters input,
.filters select {
  min-width: 0;
  width: 100%;
}
.actions {
  grid-column: 1 / -1;
  display: flex;
  flex-wrap: wrap;
  gap: 0.5rem;
  align-items: center;
}
.actions small {
  margin-left: auto;
  color: var(--muted);
}
ul {
  list-style: none;
  margin-bottom: 1rem;
  max-height: min(40dvh, 24rem);
  overflow-y: auto;
}
li {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 0.5rem;
  border-bottom: 1px solid var(--line);
  padding: 0.7rem 0;
}
li strong {
  display: block;
  margin-bottom: 0.25rem;
}
time,
li span {
  overflow-wrap: anywhere;
  font-size: var(--font-caption);
  color: var(--text-soft);
}
@media (max-width: 540px) {
  .filters {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
