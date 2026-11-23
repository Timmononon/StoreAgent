<template>
  <section class="connection-card" :aria-label="title">
    <h2>{{ title }}</h2>
    <p>
      {{
        personal
          ? '填写支持流式输出和结构化输出的 OpenAI 兼容服务。你的新提问和检索到的相关片段会发送到这里，用于规划、判断和回答。'
          : '填写支持结构化输出的 OpenAI 兼容服务，用于新建评测任务的评分。'
      }}
    </p>
    <p v-if="loaded" class="connection-state">
      {{ configured ? '已保存专用连接' : '当前使用平台默认配置' }}
    </p>
    <form @submit.prevent="perform('save')">
      <label
        >模型地址<input
          v-model.trim="endpoint"
          type="url"
          required
          maxlength="512"
          placeholder="https://api.example.com/v1"
          autocomplete="off"
      /></label>
      <label
        >模型名称<input
          v-model.trim="name"
          required
          maxlength="160"
          placeholder="服务商提供的模型标识"
          autocomplete="off"
      /></label>
      <label
        >API Key<input
          v-model="key"
          type="password"
          required
          maxlength="4096"
          :placeholder="configured ? '修改连接时请重新输入 Key' : '输入该服务的 API Key'"
          autocomplete="new-password"
          spellcheck="false"
      /></label>
      <div class="connection-actions">
        <button type="submit" class="primary-button" :disabled="busy || !loaded">保存连接</button>
        <button
          v-if="configured"
          type="button"
          class="secondary-button"
          :disabled="busy"
          @click="perform('clear')"
        >
          移除 Key 并恢复默认
        </button>
        <button
          v-if="!loaded && !busy"
          type="button"
          class="secondary-button"
          @click="perform('read')"
        >
          重试
        </button>
      </div>
      <small v-if="configured">移除后，仍需旧 Key 的任务将无法继续调用该模型。</small>
    </form>
    <p v-if="message" :role="failed ? 'alert' : 'status'">{{ message }}</p>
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
const configured = ref(false);
const loaded = ref(false);
const busy = ref(false);
const failed = ref(false);
const message = ref('');
const controller = new AbortController();

interface Connection {
  configured: boolean;
  model_name: string;
  base_url: string;
}

async function perform(action: 'save' | 'read' | 'clear') {
  if (busy.value) return;
  busy.value = true;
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
    configured.value = value.configured;
    endpoint.value = value.base_url;
    name.value = value.model_name;
    loaded.value = true;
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
    busy.value = false;
  }
}

onMounted(() => perform('read'));
onBeforeUnmount(() => {
  key.value = '';
  controller.abort();
});
</script>

<style scoped>
.connection-card {
  display: grid;
  gap: 0.9rem;
  max-width: 48rem;
  padding: 1.5rem;
  margin-bottom: 1.5rem;
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: 12px;
}
.connection-card h2,
.connection-card p {
  margin: 0;
}
.connection-card form,
.connection-card label {
  display: grid;
  gap: 0.5rem;
}
.connection-card form {
  gap: 1rem;
}
.connection-card input {
  width: 100%;
  box-sizing: border-box;
  padding: 0.6rem 0.75rem;
  border-radius: 6px;
  border: 1px solid var(--line-strong);
  background: var(--surface-strong);
  color: inherit;
}
.connection-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 0.75rem;
}
button {
  border: 1px solid var(--line-strong);
  border-radius: 8px;
  padding: 0.55rem 0.9rem;
  font-weight: 650;
  cursor: pointer;
}
.primary-button {
  color: var(--mint-ink);
  background: var(--mint);
}
.secondary-button {
  color: var(--text);
  background: var(--surface);
}
button:disabled {
  opacity: 0.55;
  cursor: default;
}
input:focus-visible,
button:focus-visible {
  outline: 2px solid var(--mint-strong);
  outline-offset: 2px;
}
small,
.connection-state {
  color: var(--text-soft);
}
</style>
