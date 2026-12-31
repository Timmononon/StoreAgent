<template>
  <section class="settings-panel" aria-labelledby="operations-title">
    <header class="settings-header">
      <div>
        <span class="panel-eyebrow">Operations</span>
        <h1 id="operations-title">运行状态</h1>
        <p>查看当前实例及其依赖服务。2 秒内重复刷新会复用同一份服务检查结果。</p>
      </div>
      <button
        class="settings-refresh-btn"
        type="button"
        :disabled="request.pending"
        @click="refresh"
      >
        <i
          class="fa-solid fa-rotate"
          :class="{ 'fa-spin': request.pending }"
          aria-hidden="true"
        ></i>
        {{ request.pending ? '检查中…' : '刷新状态' }}
      </button>
    </header>
    <p v-if="request.error" class="error" role="alert">
      未能获取运行状态，{{ request.error.message }}
    </p>
    <p v-else-if="!report" role="status" class="note">正在检查服务…</p>
    <template v-if="report">
      <header class="group-heading">
        <h2>服务检查</h2>
        <span>北京时间 {{ beijingTime(report.checked_at) }}</span>
      </header>
      <ul class="services" :aria-busy="request.pending">
        <li v-for="service in services" :key="service.name">
          <header>
            <h3>{{ labels[service.name] }}</h3>
            <span :class="['status', service.status]">{{ status[service.status] }}</span>
          </header>
          <div class="details">
            <span v-if="service.name === 'gateway' && service.status === 'up'">当前入口可响应</span>
            <span v-else-if="service.name === 'indexing_worker' && service.status !== 'unknown'"
              >来自引擎的心跳报告</span
            >
            <span v-else>{{
              service.latency_ms == null ? '未测得耗时' : service.latency_ms + ' ms'
            }}</span>
            <span v-if="service.name === 'reranker'">{{ rerankConfig }}</span>
          </div>
          <p v-if="service.reason">{{ service.reason }}</p>
        </li>
      </ul>
      <p class="note">
        GPU 重排状态反映服务可达性。要确认某次问答是否使用了原始排序，请查看对应回答的检索详情。
      </p>

      <header class="group-heading">
        <h2>入口并发</h2>
        <span>当前连接 / 上限</span>
      </header>
      <ul class="capacities">
        <li v-for="pool in report.capacities" :key="pool.kind">
          <header>
            <h3>{{ capacityNames[pool.kind] || '其他请求' }}</h3>
            <strong>{{ pool.active }} / {{ pool.limit }}</strong>
          </header>
          <meter
            :aria-label="capacityNames[pool.kind]"
            :max="pool.limit"
            min="0"
            :value="pool.active"
            :high="pool.limit * 0.9"
            optimum="0"
          ></meter>
          <div class="details">
            <span>已拒绝 {{ pool.rejected }} 次</span>
            <span v-if="pool.active >= pool.limit" class="full">已满</span>
          </div>
        </li>
      </ul>
      <p class="note">拒绝次数从本次服务启动开始累计。连接数包括正在等待响应的请求。</p>
    </template>
  </section>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue';
import api from '@/utils/api';
import { useScopedRequest } from '@/stores/scopedRequest';
import { beijingTime } from './time';

const labels = {
  gateway: 'Spring 主入口',
  engine: 'Agent 引擎',
  indexing_worker: '索引 Worker',
  mysql: 'MySQL',
  redis: 'Redis',
  reranker: 'GPU 重排',
};
const status = { up: '正常', down: '不可用', disabled: '未启用', unknown: '未知' };
const capacityNames = { run_create: '新建问答', run_reconnect: '对话重连', upload: '文档上传' };

interface Service {
  name: keyof typeof labels;
  status: keyof typeof status;
  latency_ms: number | null;
  reason: string | null;
}
interface Capacity {
  kind: keyof typeof capacityNames;
  active: number;
  limit: number;
  rejected: number;
}
interface Overview {
  checked_at: string;
  rerank_enabled: boolean | null;
  services: Service[];
  capacities: Capacity[];
}

const report = ref<Overview | null>(null);
const request = useScopedRequest();
const services = computed(() =>
  (Object.keys(labels) as Service['name'][]).map(
    (name) =>
      report.value?.services.find((service) => service.name === name) ?? {
        name,
        status: 'unknown' as const,
        latency_ms: null,
        reason: null,
      }
  )
);
const rerankConfig = computed(() => {
  const enabled = report.value?.rerank_enabled;
  if (enabled == null) return '引擎配置未知';
  return enabled ? '引擎已开启重排' : '引擎未开启重排';
});

function refresh() {
  // A failed probe must not leave an old green status on the screen.
  report.value = null;
  return request.run(
    (signal) => api.get<Overview>('/v1/admin/operations/overview', { signal }),
    ({ data }) => {
      report.value = data;
    }
  );
}

onMounted(refresh);
</script>

<style scoped>
.group-heading,
li header,
.details {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 0.5rem;
}
.group-heading,
.details,
.note {
  color: var(--muted);
  font-size: var(--font-caption);
}
.group-heading {
  margin: 1.5rem 0 0.75rem;
}
h2 {
  color: var(--text);
  font-size: var(--font-title-sm);
}
ul {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 0.8rem;
  list-style: none;
}
li {
  padding: 1rem;
  border: 1px solid var(--line);
  border-radius: var(--radius-md);
  background: var(--surface);
  font-size: var(--font-ui);
  font-variant-numeric: tabular-nums;
}
h3 {
  font-size: var(--font-body);
}
.status {
  display: inline-flex;
  align-items: center;
  gap: 0.4rem;
  color: var(--text-soft);
  font-size: var(--font-small);
}
.status::before {
  width: 0.5rem;
  height: 0.5rem;
  border-radius: 50%;
  background: currentColor;
  content: '';
}
.up {
  color: var(--mint);
}
.down,
.error {
  color: var(--danger);
}
.unknown,
.full {
  color: var(--warning);
}
.details,
.note,
p {
  margin-top: 0.75rem;
}
p {
  line-height: 1.6;
  font-size: var(--font-small);
  color: var(--text-soft);
  overflow-wrap: anywhere;
}
meter {
  width: 100%;
  height: 0.8rem;
  margin-top: 0.6rem;
}
meter::-webkit-meter-bar {
  border: 0;
  border-radius: 1rem;
  background: var(--line-strong);
}
meter::-webkit-meter-optimum-value {
  background: var(--mint-strong);
}
meter::-webkit-meter-suboptimum-value {
  background: var(--warning);
}
@media (max-width: 1080px) {
  .services {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
@media (max-width: 800px) {
  .capacities {
    grid-template-columns: minmax(0, 1fr);
  }
}
@media (max-width: 540px) {
  .services {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
