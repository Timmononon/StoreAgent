<template>
  <section class="settings-panel" aria-labelledby="activity-title">
    <header class="settings-header">
      <div>
        <span class="panel-eyebrow">Activity</span>
        <h1 id="activity-title">消息与用量</h1>
        <p>查看文档入库进展和已结束的问答。时间均为北京时间。</p>
      </div>
      <button type="button" class="settings-refresh-btn" :disabled="pending" @click="refresh">
        <i class="fa-solid fa-rotate" :class="{ 'fa-spin': pending }" aria-hidden="true"></i>
        刷新数据
      </button>
    </header>

    <div class="activity-grid">
      <section class="panel" aria-labelledby="inbox-title">
        <header class="panel-head">
          <h2 id="inbox-title">站内通知</h2>
          <span v-if="inbox.unread !== null" class="unread-count">{{ inbox.unread }} 条未读</span>
        </header>
        <p v-if="inbox.page?.enabled === false" class="hint">新通知已暂停，仍可阅读历史通知。</p>
        <p v-if="labelError" role="status" class="hint">暂时无法获取文档名称，请刷新重试。</p>
        <p v-if="inbox.loading.error || inbox.reading.error" class="error" role="alert">
          {{ inbox.loading.error?.message || inbox.reading.error?.message }}
        </p>
        <p v-if="inbox.loading.pending && !inbox.page" role="status">正在加载通知…</p>
        <p v-else-if="inbox.page && !inbox.page.items.length" class="empty">
          暂无通知。文档完成索引或最终失败时，结果会显示在这里。
        </p>
        <ul v-else-if="inbox.page" :aria-busy="inbox.loading.pending">
          <li v-for="item in inbox.page.items" :key="item.id">
            <i
              aria-hidden="true"
              :class="
                item.type === 'document.published'
                  ? 'fa-regular fa-circle-check success'
                  : 'fa-solid fa-circle-exclamation error'
              "
            ></i>
            <div>
              <strong>
                {{ item.type === 'document.published' ? '文档索引已完成' : '文档索引失败' }}
                <small v-if="!item.read_at" class="unread-count">未读</small>
              </strong>
              <p v-if="names.get(item.document_id)" class="filename">
                {{ names.get(item.document_id) }}
              </p>
              <time :datetime="item.occurred_at">{{ beijingTime(item.occurred_at) }}</time>
              <div class="actions">
                <button type="button" :disabled="inboxBusy" @click="open(item)">查看文档</button>
                <button
                  v-if="!item.read_at"
                  type="button"
                  :disabled="inboxBusy"
                  @click="inbox.markRead(item)"
                >
                  标为已读
                </button>
              </div>
            </div>
          </li>
        </ul>
        <button
          v-if="inbox.page?.next_cursor"
          type="button"
          class="more"
          :disabled="inboxBusy"
          @click="inbox.load('more')"
        >
          {{ inbox.loading.pending ? '加载中…' : '加载更多通知' }}
        </button>
      </section>

      <section class="panel" aria-labelledby="usage-title">
        <header class="panel-head">
          <h2 id="usage-title">我的用量</h2>
          <select v-model="range" aria-label="统计周期" @change="loadUsage">
            <option v-for="n in [7, 30, 90]" :key="n" :value="n">近 {{ n }} 天</option>
          </select>
        </header>
        <p class="hint">每次问答按结束日期计一次。提问的频率限制单独计算。</p>
        <p v-if="history.pending" role="status">正在加载用量…</p>
        <p v-else-if="history.error" role="alert" class="error">{{ history.error.message }}</p>
        <template v-else-if="usage">
          <p v-if="!usage.enabled" class="hint">用量统计已暂停，以下仅显示已收到的记录。</p>
          <p v-if="!usage.started_on" class="empty">尚未收到已结束的问答记录。</p>
          <template v-else>
            <div class="summary">
              <span
                >已结束 <strong>{{ total }} 次</strong></span
              >
              <span>首次记录于 {{ usage.started_on }}</span>
            </div>
            <p v-if="days.length < usage.days.length" class="hint">
              首次记录之前的日期没有统计数据。
            </p>
            <div class="days">
              <table aria-label="每日问答结果">
                <thead>
                  <tr>
                    <th scope="col">日期</th>
                    <th scope="col">成功</th>
                    <th scope="col">失败</th>
                    <th scope="col">取消</th>
                    <th scope="col">合计</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="day in days" :key="day.date">
                    <th scope="row">{{ day.date }}</th>
                    <td>{{ day.completed }}</td>
                    <td :class="{ error: day.failed > 0 }">{{ day.failed }}</td>
                    <td>{{ day.cancelled }}</td>
                    <td>
                      <strong>{{ sum(day) }}</strong>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
            <p class="hint">
              {{
                usage.updated_at
                  ? '最近入库于 ' + beijingTime(usage.updated_at)
                  : '最近入库时间未知'
              }}。新记录可能延迟显示。
            </p>
          </template>
        </template>
      </section>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed, onMounted, onScopeDispose, ref } from 'vue';
import { useInboxStore, type NotificationItem } from '@/stores/inbox';
import { useDocumentStore } from '@/stores/documents';
import { useChatStore } from '@/stores/chat';
import { useScopedRequest } from '@/stores/scopedRequest';
import api from '@/utils/api';
import { beijingTime } from './time';

interface Day {
  date: string;
  completed: number;
  failed: number;
  cancelled: number;
}
interface Usage {
  enabled: boolean;
  started_on: string | null;
  updated_at: string | null;
  days: Day[];
}

const inbox = useInboxStore();
const documents = useDocumentStore();
const chat = useChatStore();
const history = useScopedRequest();
const usage = ref<Usage | null>(null);
const range = ref(7);
const inboxBusy = computed(() => inbox.loading.pending || inbox.reading.pending);
const pending = computed(() => inboxBusy.value || history.pending);
const days = computed(
  () => usage.value?.days.filter((day) => day.date >= (usage.value?.started_on ?? '')) ?? []
);
const sum = (day: Day) => day.completed + day.failed + day.cancelled;
const total = computed(() => days.value.reduce((count, day) => count + sum(day), 0));
const names = ref(new Map<string, string>());
const labelError = ref(false);
let alive = true;

function loadUsage() {
  return history.run(
    (signal) => api.get<Usage>('/v1/me/usage', { signal, params: { days: range.value } }),
    ({ data }) => {
      usage.value = data;
    }
  );
}

async function refresh() {
  names.value.clear();
  labelError.value = false;
  void loadUsage();
  await inbox.load();
  if (!alive || !inbox.page?.items.length) return;
  // The event carries only identifiers. Obtain labels with current permissions.
  try {
    const authorized = await documents.loadDocuments();
    if (!alive || !authorized) return;
    for (const doc of authorized) {
      if (doc.document_id && doc.status !== 'deleted')
        names.value.set(doc.document_id, doc.filename);
    }
  } catch {
    if (alive) labelError.value = true;
  }
}

async function open(item: NotificationItem) {
  if (!item.read_at) {
    await inbox.markRead(item);
    if (!alive || !item.read_at) return;
  }
  documents.notificationTarget = {
    documentId: item.document_id,
    versionId: item.version_id,
    published: item.type === 'document.published',
    available: null,
  };
  chat.activeNav = 'settings';
}

onMounted(refresh);
onScopeDispose(() => {
  alive = false;
});
</script>

<style scoped>
.activity-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(24rem, 100%), 1fr));
  align-items: start;
  gap: 1rem;
  margin-top: 1.25rem;
  font-size: var(--font-ui);
}
.panel {
  min-width: 0;
  padding: clamp(0.8rem, 2vw, 1.3rem);
  border: 1px solid var(--line);
  border-radius: var(--radius-lg);
  background: var(--surface);
}
.panel-head,
.actions,
.summary {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 0.75rem;
}
.panel-head {
  margin-bottom: 0.8rem;
}
h2 {
  font-size: var(--font-title-sm);
}
.panel button,
select {
  padding: 0.45rem 0.65rem;
  border: 1px solid var(--line-strong);
  border-radius: var(--radius-sm);
  background: var(--surface);
  color: var(--text-soft);
  font-size: var(--font-caption);
  cursor: pointer;
}
.panel button:hover,
select:hover {
  border-color: var(--mint);
}
.unread-count,
.success {
  color: var(--mint);
}
small {
  margin-left: 0.5rem;
}
.hint,
time {
  font-size: var(--font-caption);
  color: var(--muted);
}
p {
  line-height: 1.6;
  margin-block: 0.4rem;
}
.error {
  color: var(--danger);
}
.empty {
  padding-block: 1.5rem;
  text-align: center;
  color: var(--text-soft);
}
ul {
  list-style: none;
}
li {
  display: grid;
  grid-template-columns: 1.1rem minmax(0, 1fr);
  gap: 0.6rem;
  padding-block: 1rem;
  border-top: 1px solid var(--line);
}
li i {
  padding-top: 0.2rem;
}
.filename {
  overflow-wrap: anywhere;
  color: var(--text-soft);
}
.actions {
  margin-top: 0.6rem;
  justify-content: flex-start;
}
.more {
  width: 100%;
}
.summary {
  margin-block: 1.1rem;
  color: var(--text-soft);
  font-size: var(--font-caption);
}
.summary strong {
  color: var(--text);
  font-size: 1.45rem;
}
.days {
  max-height: 24rem;
  overflow: auto;
}
table {
  width: 100%;
  border-collapse: collapse;
  font-size: var(--font-caption);
  font-variant-numeric: tabular-nums;
  text-align: right;
}
th,
td {
  padding: 0.7rem 0.25rem;
  border-bottom: 1px solid var(--line);
  white-space: nowrap;
}
th:first-child {
  text-align: left;
}
tbody th {
  font-weight: 400;
}
thead th {
  position: sticky;
  top: 0;
  background: var(--page-bg);
  color: var(--text-soft);
}
</style>
