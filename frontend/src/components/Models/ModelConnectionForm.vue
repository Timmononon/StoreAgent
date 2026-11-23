<template>
  <section
    :class="['connection-settings', { 'workspace-page-body': personal }]"
    :aria-label="title"
  >
    <header class="connection-heading">
      <component :is="personal ? 'h1' : 'h2'">{{ title }}</component>
      <p>
        {{
          personal
            ? '选择支持流式输出和结构化输出的 OpenAI 兼容服务，用于你的个人问答。'
            : '选择支持结构化输出的 OpenAI 兼容服务，为新建评测任务评分。'
        }}
      </p>
    </header>

    <div class="connection-layout">
      <form class="connection-form" :aria-busy="!!pending" @submit.prevent="perform('save')">
        <h3>连接设置</h3>
        <div class="connection-fields">
          <div class="connection-field">
            <label :for="scope + '-endpoint'">模型地址</label>
            <input
              :id="scope + '-endpoint'"
              v-model.trim="endpoint"
              type="url"
              required
              maxlength="512"
              :aria-describedby="scope + '-endpoint-hint'"
              :disabled="!!pending || !saved"
              placeholder="https://api.example.com/v1"
              autocomplete="off"
              autocapitalize="none"
              spellcheck="false"
            />
            <small :id="scope + '-endpoint-hint'"
              >使用服务商提供的公网 HTTPS 地址（443 端口）。</small
            >
          </div>
          <div class="connection-field">
            <label :for="scope + '-model'">模型名称</label>
            <input
              :id="scope + '-model'"
              v-model.trim="name"
              required
              maxlength="160"
              :disabled="!!pending || !saved"
              placeholder="服务商提供的模型标识"
              autocomplete="off"
              autocapitalize="none"
              spellcheck="false"
            />
          </div>
          <div class="connection-field">
            <label :for="scope + '-key'">API Key</label>
            <input
              :id="scope + '-key'"
              v-model="key"
              type="password"
              required
              maxlength="4096"
              :disabled="!!pending || !saved"
              :aria-describedby="scope + '-key-hint'"
              :placeholder="saved?.configured ? '修改连接时请重新输入 Key' : '输入该服务的 API Key'"
              autocomplete="new-password"
              autocapitalize="none"
              spellcheck="false"
            />
            <small :id="scope + '-key-hint'">密钥在服务器加密保存。</small>
          </div>
        </div>
        <footer class="connection-footer">
          <p
            v-if="message"
            :class="{ 'connection-error': failed }"
            :role="failed ? 'alert' : 'status'"
          >
            {{ message }}
          </p>
          <button
            v-if="!saved && !pending"
            type="button"
            class="connection-retry"
            @click="perform('read')"
          >
            重试
          </button>
          <button type="submit" class="connection-save" :disabled="!!pending || !saved">
            {{ pending === 'save' ? '正在保存…' : '保存连接' }}
          </button>
        </footer>
      </form>

      <aside class="connection-summary" aria-label="当前连接">
        <h3>当前连接</h3>
        <p :class="['connection-status', { 'is-configured': saved?.configured }]">
          <span aria-hidden="true"></span
          >{{
            saved
              ? saved.configured
                ? '已保存专用连接'
                : '当前使用平台默认配置'
              : pending
                ? '正在读取配置…'
                : '未能读取配置'
          }}
        </p>
        <dl v-if="saved?.configured" class="connection-details">
          <dt>已保存的模型</dt>
          <dd>{{ saved.model_name }}</dd>
          <dt>服务地址</dt>
          <dd>{{ saved.base_url }}</dd>
        </dl>
        <p class="connection-scope">
          {{
            personal
              ? '个人配置从你的下一次提问起生效。提问和检索到的相关文档片段会发送到所选服务。'
              : '此连接从下一个评测任务起生效，用于裁判评分。'
          }}
        </p>
        <template v-if="saved?.configured">
          <button
            type="button"
            class="connection-remove"
            :disabled="!!pending"
            @click="perform('clear')"
          >
            移除 Key 并恢复默认
          </button>
          <small>移除后，仍需旧 Key 的任务将无法继续调用该模型。</small>
        </template>
      </aside>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed, onMounted, onBeforeUnmount, ref } from 'vue';
import api, { getPublicError } from '@/utils/api';

const props = defineProps<{ scope: 'me' | 'evaluation' }>();
const emit = defineEmits<{ changed: [] }>();
const personal = computed(() => props.scope === 'me');
const title = computed(() => (personal.value ? '我的模型' : '评测裁判模型'));
const endpoint = ref('');
const name = ref('');
const key = ref('');
const saved = ref<Connection | null>(null);
const pending = ref<'read' | 'save' | 'clear' | null>(null);
const failed = ref(false);
const message = ref('');
const controller = new AbortController();

interface Connection {
  configured: boolean;
  model_name: string;
  base_url: string;
}

async function perform(action: 'save' | 'read' | 'clear') {
  if (pending.value) return;
  pending.value = action;
  message.value = '';
  failed.value = false;
  const url = '/v1/models/' + props.scope + '/connection';
  const options = { signal: controller.signal };
  try {
    let value: Connection;
    if (action === 'save') {
      const request = api.put<Connection>(
        url,
        { base_url: endpoint.value, model_name: name.value, api_key: key.value },
        options
      );
      key.value = '';
      value = (await request).data;
    } else if (action === 'clear') {
      value = (await api.delete<Connection>(url, options)).data;
    } else {
      value = (await api.get<Connection>(url, options)).data;
    }
    if (controller.signal.aborted) return;
    saved.value = value;
    endpoint.value = value.base_url;
    name.value = value.model_name;
    if (action !== 'read') {
      key.value = '';
      message.value =
        action === 'save' ? '已保存，下次使用时生效。' : '已移除 Key，并恢复平台默认配置。';
      emit('changed');
    }
  } catch (err) {
    if (!controller.signal.aborted) {
      failed.value = true;
      message.value = getPublicError(err).message;
    }
  } finally {
    pending.value = null;
  }
}

onMounted(() => perform('read'));
onBeforeUnmount(() => {
  key.value = '';
  controller.abort();
});
</script>

<style scoped>
.connection-settings {
  container-type: inline-size;
  min-width: 0;
  margin-bottom: 24px;
}
.connection-heading {
  margin-bottom: 26px;
}
.connection-heading h1,
.connection-heading h2,
.connection-settings h3 {
  color: var(--text);
}
.connection-heading h1 {
  font-size: clamp(25px, 3vw, 34px);
  letter-spacing: -0.045em;
}
.connection-heading h2 {
  font-size: 21px;
}
.connection-heading p {
  margin-top: 9px;
  color: var(--text-soft);
  font-size: var(--font-ui);
  line-height: 1.7;
}
.connection-layout {
  display: grid;
  grid-template-columns: minmax(0, 1.8fr) minmax(220px, 1fr);
  align-items: start;
  gap: 20px;
}
.connection-form,
.connection-summary {
  min-width: 0;
  border: 1px solid var(--line-strong);
  border-radius: var(--radius-lg);
}
.connection-form {
  overflow: hidden;
  background: var(--surface-strong);
  box-shadow: var(--shadow);
}
.connection-settings h3 {
  font-size: var(--font-title-sm);
  font-weight: 680;
}
.connection-form > h3 {
  padding: 23px 26px 0;
}
.connection-fields {
  display: grid;
  gap: 20px;
  padding: 23px 26px 26px;
}
.connection-field {
  display: grid;
  gap: 8px;
}
.connection-field label {
  color: var(--text);
  font-size: var(--font-ui);
  font-weight: 620;
}
.connection-field input {
  width: 100%;
  min-width: 0;
  min-height: 44px;
  padding: 10px 13px;
  border: 1px solid var(--line-strong);
  border-radius: 9px;
  color: var(--text);
  background: var(--surface-soft);
  font-size: var(--font-body);
}
.connection-field input::placeholder {
  color: var(--muted);
}
.connection-field input:focus {
  border-color: var(--mint);
  outline: 2px solid color-mix(in srgb, var(--mint) 24%, transparent);
  outline-offset: 1px;
}
.connection-settings small {
  display: block;
  color: var(--text-soft);
  font-size: var(--font-caption);
  line-height: 1.65;
}
.connection-footer {
  display: flex;
  flex-wrap: wrap;
  justify-content: flex-end;
  align-items: center;
  gap: 12px;
  padding: 16px 26px;
  border-top: 1px solid var(--line);
  background: var(--surface-soft);
}
.connection-footer p {
  flex: 1 1 150px;
  font-size: var(--font-small);
  color: var(--mint);
}
.connection-footer .connection-error {
  color: var(--danger);
}
.connection-save,
.connection-retry,
.connection-remove {
  border-radius: 9px;
  padding: 9px 16px;
  font-size: var(--font-ui);
  font-weight: 650;
  cursor: pointer;
}
.connection-save {
  min-height: 40px;
  color: var(--mint-ink);
  background: var(--mint);
}
.connection-save:hover:not(:disabled) {
  background: color-mix(in srgb, var(--mint) 88%, var(--text));
}
.connection-retry,
.connection-remove {
  color: var(--text-soft);
  border: 1px solid var(--line-strong);
  background: var(--surface);
}
.connection-summary {
  padding: 23px;
  border-top: 3px solid color-mix(in srgb, var(--mint) 65%, var(--line));
  background:
    linear-gradient(145deg, color-mix(in srgb, var(--mint) 7%, transparent), transparent 65%),
    var(--surface);
}
.connection-status {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 16px;
  color: var(--text);
  font-size: var(--font-ui);
  font-weight: 600;
}
.connection-status > span {
  flex: none;
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--muted);
}
.connection-status.is-configured > span {
  background: var(--mint);
}
.connection-details {
  display: grid;
  gap: 4px;
  margin-top: 18px;
}
.connection-details dt {
  color: var(--muted);
  font-size: var(--font-caption);
}
.connection-details dt:not(:first-child) {
  margin-top: 8px;
}
.connection-details dd {
  overflow-wrap: anywhere;
  color: var(--text);
  font-size: var(--font-ui);
}
.connection-scope {
  margin-top: 17px;
  padding-top: 15px;
  border-top: 1px solid var(--line);
  color: var(--text-soft);
  font-size: var(--font-small);
  line-height: 1.8;
}
.connection-remove {
  margin: 18px 0 7px;
}
.connection-remove:hover:not(:disabled) {
  color: var(--danger);
}
@container (max-width: 650px) {
  .connection-layout {
    grid-template-columns: minmax(0, 1fr);
    gap: 14px;
  }
  .connection-heading {
    margin-bottom: 20px;
  }
  .connection-form > h3 {
    padding: 18px 18px 0;
  }
  .connection-fields {
    padding: 18px;
    gap: 16px;
  }
  .connection-footer {
    padding: 12px 18px;
  }
  .connection-summary {
    padding: 18px;
  }
}
</style>
