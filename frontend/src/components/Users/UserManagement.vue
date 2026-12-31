<template>
  <section class="user-admin" aria-labelledby="users-heading">
    <header>
      <h1 id="users-heading">用户管理</h1>
      <p>共 {{ total }} 个账号</p>
    </header>
    <form class="search" @submit.prevent="load(0)">
      <label for="account-search">用户名</label>
      <input
        id="account-search"
        v-model="query"
        type="search"
        placeholder="搜索用户名"
        maxlength="100"
      />
      <button type="submit">搜索</button>
    </form>
    <p v-if="error" role="alert" class="error">{{ error }}</p>
    <p v-if="notice" role="status">{{ notice }}</p>
    <div class="table-wrap" :aria-busy="loading">
      <table>
        <thead>
          <tr>
            <th>用户名</th>
            <th>角色</th>
            <th>状态</th>
            <th>操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="user in users" :key="user.id">
            <th scope="row">{{ user.username }}</th>
            <td>{{ roleName(user.role) }}</td>
            <td>{{ user.enabled ? '正常' : '已停用' }}</td>
            <td><button type="button" @click="edit(user)">管理</button></td>
          </tr>
        </tbody>
      </table>
      <p v-if="!loading && !users.length">没有找到符合条件的账号。</p>
    </div>
    <nav v-if="total > size" aria-label="用户分页">
      <button :disabled="loading || page === 0" @click="load(page - 1)">上一页</button>
      <span>第 {{ page + 1 }} 页，共 {{ Math.ceil(total / size) }} 页</span>
      <button :disabled="loading || (page + 1) * size >= total" @click="load(page + 1)">
        下一页
      </button>
    </nav>
    <dialog ref="dialog" aria-labelledby="account-name" @close="dismiss" @cancel="onCancel">
      <div v-if="selected">
        <header class="account-heading">
          <h2 id="account-name">{{ selected.username }}</h2>
          <small>ID {{ selected.id }}</small>
          <button type="button" :disabled="busy" aria-label="关闭" @click="dialog?.close()">
            <i class="fa-solid fa-xmark" aria-hidden="true"></i>
          </button>
        </header>
        <div class="account-panels" role="group" aria-label="账号管理">
          <button
            v-for="panel in panels"
            :key="panel"
            type="button"
            :aria-pressed="section === panel"
            :disabled="busy"
            @click="showPanel(panel)"
          >
            {{ panel }}
          </button>
        </div>
        <AccountAudit v-if="section === '操作记录'" :key="selected.id" :account-id="selected.id" />
        <AccountLimits
          v-else-if="section === '请求频率'"
          :key="selected.id"
          :account-id="selected.id"
          v-model:busy="busy"
        />
        <template v-else>
          <form @submit.prevent="save">
            <label
              >角色<select v-model="role" :disabled="busy || self">
                <option value="user">普通用户</option>
                <option value="admin">管理员</option>
              </select></label
            >
            <label class="inline"
              ><input type="checkbox" v-model="enabled" :disabled="busy || self" />启用账号</label
            >
            <p v-if="self">当前管理员不能停用自己或降低自己的权限。</p>
            <button
              class="primary"
              :disabled="busy || (selected.role === role && selected.enabled === enabled)"
            >
              保存权限与状态
            </button>
          </form>
          <form @submit.prevent="resetPassword">
            <label
              >新密码<input
                type="password"
                v-model="password"
                maxlength="1024"
                autocomplete="new-password"
                :disabled="busy"
            /></label>
            <p>重置后，该用户需要用新密码重新登录。</p>
            <button :disabled="busy || !password.trim()">重置密码</button>
          </form>
          <p v-if="dialogError" role="alert" class="error">{{ dialogError }}</p>
        </template>
      </div>
    </dialog>
  </section>
</template>
<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue';
import api, { getPublicError } from '@/utils/api';
import { useAuthStore } from '@/stores/auth';
import AccountAudit from './AccountAudit.vue';
import AccountLimits from './AccountLimits.vue';

type Role = 'user' | 'admin';
interface Account {
  id: number;
  username: string;
  role: Role;
  enabled: boolean;
}
interface Page {
  users: Account[];
  total: number;
}
const auth = useAuthStore();
const panels = ['权限与密码', '请求频率', '操作记录'] as const;
const section = ref<(typeof panels)[number]>('权限与密码');
const users = ref<Account[]>([]),
  total = ref(0),
  page = ref(0),
  size = 25;
const query = ref(''),
  error = ref(''),
  notice = ref(''),
  loading = ref(false),
  busy = ref(false);
const dialog = ref<HTMLDialogElement | null>(null),
  selected = ref<Account | null>(null);
const password = ref(''),
  role = ref<Role>('user'),
  enabled = ref(true),
  dialogError = ref('');
const self = computed(() => selected.value?.username === auth.currentUser?.username);
const roleName = (value: Role) => (value === 'admin' ? '管理员' : '普通用户');
let request: AbortController | undefined;
let alive = true;
async function load(next: number) {
  request?.abort();
  const current = new AbortController();
  request = current;
  error.value = '';
  loading.value = true;
  try {
    const { data } = await api.get<Page>('/v1/admin/users', {
      params: { search: query.value.trim(), page: next, size },
      signal: current.signal,
    });
    if (alive && request === current) {
      users.value = data.users;
      total.value = data.total;
      page.value = next;
    }
  } catch (e) {
    if (alive && !current.signal.aborted) error.value = getPublicError(e).message;
  } finally {
    if (alive && request === current) loading.value = false;
  }
}
function edit(a: Account) {
  section.value = '权限与密码';
  selected.value = a;
  role.value = a.role;
  enabled.value = a.enabled;
  password.value = '';
  dialogError.value = '';
  notice.value = '';
  dialog.value?.showModal();
}
function showPanel(panel: (typeof panels)[number]) {
  if (busy.value || section.value === panel) return;
  section.value = panel;
  password.value = '';
  dialogError.value = '';
}
function dismiss() {
  password.value = '';
  selected.value = null;
  dialogError.value = '';
}
function onCancel(e: Event) {
  if (busy.value) e.preventDefault();
}
async function change(action: () => Promise<unknown>, message: string) {
  busy.value = true;
  dialogError.value = '';
  try {
    await action();
    if (alive) {
      dialog.value?.close();
      notice.value = message;
      await load(page.value);
    }
  } catch (e) {
    if (alive) dialogError.value = getPublicError(e).message;
  } finally {
    password.value = '';
    if (alive) busy.value = false;
  }
}
async function save() {
  const a = selected.value;
  if (!a) return;
  await change(
    () => api.patch('/v1/admin/users/' + a.id, { role: role.value, enabled: enabled.value }),
    '账号已更新'
  );
}
async function resetPassword() {
  const a = selected.value;
  if (!a) return;
  await change(
    () => api.post('/v1/admin/users/' + a.id + '/reset-password', { password: password.value }),
    '密码已重置'
  );
}
onMounted(() => load(0));
onBeforeUnmount(() => {
  alive = false;
  request?.abort();
  password.value = '';
});
</script>
<style scoped>
.user-admin {
  height: 100%;
  min-width: 0;
  overflow: auto;
  padding: clamp(20px, 4vw, 56px);
  color: inherit;
}
h1 {
  margin: 0;
  font-size: 1.75rem;
}
header p,
form p {
  opacity: 0.75;
}
.search,
nav,
.inline {
  display: flex;
  align-items: center;
  gap: 0.75rem;
}
.search input {
  flex: 1;
  min-width: 0;
  max-width: 23rem;
}
.search {
  margin-top: 1.2rem;
}
.table-wrap {
  overflow-x: auto;
  margin: 1.5rem 0;
}
table {
  width: 100%;
  border-collapse: collapse;
  text-align: left;
}
th,
td {
  padding: 0.9rem;
  border-bottom: 1px solid color-mix(in srgb, currentColor 15%, transparent);
}
.user-admin :deep(:is(button, input, select)) {
  font: inherit;
  color: inherit;
  border: 1px solid var(--line-strong);
  border-radius: var(--radius-sm);
  padding: 0.55rem 0.75rem;
  background: var(--surface);
}
.user-admin :deep(button) {
  cursor: pointer;
}
.user-admin :deep(button:enabled:hover) {
  border-color: var(--mint);
}
.user-admin :deep(button.primary),
.account-panels button[aria-pressed='true'] {
  color: var(--mint-ink);
  background: var(--mint);
  font-weight: 650;
}
.user-admin :deep(button:disabled) {
  opacity: 0.45;
  cursor: default;
}
dialog {
  margin: auto;
  width: min(36rem, 94vw);
  max-height: 88dvh;
  overflow-y: auto;
  overscroll-behavior: contain;
  border: 1px solid var(--line-strong);
  border-radius: var(--radius-xl);
  padding: clamp(14px, 3vw, 24px);
  color: var(--text);
  background: var(--page-bg);
  box-shadow: var(--card-shadow);
  font-size: var(--font-ui);
}
dialog::backdrop {
  background: #0006;
}
.account-heading,
.account-panels {
  display: flex;
  align-items: center;
  gap: 0.5rem;
  margin-bottom: 1rem;
}
.account-heading h2 {
  overflow-wrap: anywhere;
}
.account-heading button {
  margin-left: auto;
}
.account-heading small {
  color: var(--muted);
  white-space: nowrap;
}
.account-panels {
  flex-wrap: wrap;
}
dialog :deep(form) {
  display: grid;
  gap: 0.7rem;
  border-bottom: 1px solid var(--line);
  padding-bottom: 1rem;
  margin-bottom: 1rem;
}
dialog :deep(label) {
  display: flex;
  align-items: center;
  gap: 0.7rem;
}
dialog input[type='password'] {
  min-width: 0;
  flex: 1;
}
dialog :deep(p) {
  margin: 0;
  color: var(--text-soft);
  font-size: var(--font-small);
  line-height: 1.55;
}
.user-admin :deep(.error) {
  color: var(--danger);
}
</style>
