<template>
  <section class="workspace-page" aria-labelledby="history-title">
    <div class="workspace-page-body">
      <header class="history-header">
        <div>
          <h1 id="history-title">历史对话</h1>
          <p v-if="threadStore.threads.length">共 {{ threadStore.threads.length }} 个对话</p>
        </div>
        <button
          type="button"
          class="history-refresh"
          :disabled="threadStore.historyLoading"
          @click="chatStore.refreshHistory()"
        >
          <i
            class="fa-solid fa-rotate"
            aria-hidden="true"
            :class="{ 'fa-spin': threadStore.historyLoading }"
          ></i>
          刷新
        </button>
      </header>

      <p v-if="threadStore.historyError" class="operation-notice" role="status" aria-live="polite">
        历史对话同步失败：{{ threadStore.historyError }}
      </p>

      <div
        v-if="!threadStore.threads.length && threadStore.historyLoading"
        class="empty-history"
        role="status"
      >
        正在加载历史对话…
      </div>
      <div
        v-else-if="!threadStore.threads.length && !threadStore.historyError"
        class="empty-history"
      >
        <img :src="emptyHistory" class="empty-illustration empty-history-illustration" alt="" />
        <h3>暂无历史记录</h3>
        <p>开始新对话后，可以在这里查看和继续。</p>
      </div>

      <ul v-if="threadStore.threads.length" class="history-list" aria-label="历史对话列表">
        <li
          v-for="thread in threadStore.threads"
          :key="thread.thread_id"
          :class="['history-item', { active: thread.thread_id === chatStore.threadId }]"
        >
          <button type="button" class="thread-body" @click="onLoadThread(thread.thread_id)">
            <span class="thread-state-dot" aria-hidden="true"></span>
            <span class="thread-info">
              <strong class="thread-title">{{ thread.title || '未命名对话' }}</strong>
              <span class="thread-meta">
                <span>{{ thread.message_count }} 条消息</span>
                <span v-if="thread.activeRunStatus === 'waiting_input'" class="thread-status"
                  >等待补充</span
                >
                <span v-else-if="thread.activeRunStatus === 'cancelling'" class="thread-status"
                  >终止中</span
                >
                <span v-else-if="thread.isStreaming" class="thread-status">生成中</span>
                <time :datetime="thread.updated_at">{{ formatDate(thread.updated_at) }}</time>
              </span>
            </span>
          </button>
          <button
            type="button"
            class="history-delete-btn"
            title="删除对话"
            aria-label="删除对话"
            :disabled="threadStore.isDeletingThread(thread.thread_id)"
            @click.stop="onDeleteThread(thread.thread_id)"
          >
            <i
              :class="
                threadStore.isDeletingThread(thread.thread_id)
                  ? 'fa-solid fa-spinner fa-spin'
                  : 'fa-regular fa-trash-can'
              "
            ></i>
          </button>
        </li>
      </ul>
    </div>
  </section>
</template>

<script setup lang="ts">
import { onMounted } from 'vue';
import { useChatStore } from '@/stores/chat';
import { useThreadStore } from '@/stores/threads';
import { useRunsStore } from '@/stores/runs';
import emptyHistory from '@/assets/images/empty-history.svg';

const chatStore = useChatStore();
const threadStore = useThreadStore();
const runsStore = useRunsStore();

onMounted(() => chatStore.refreshHistory());

const onLoadThread = async (threadId: string) => {
  try {
    await chatStore.loadThread(threadId);
  } catch (error: any) {
    alert('加载对话失败：' + error.message);
  }
};

const onDeleteThread = async (threadId: string) => {
  if (runsStore.activeForThread(threadId) || threadStore.threadById(threadId)?.isStreaming) {
    alert('该对话仍有活跃运行，请先终止或等待完成后再删除');
    return;
  }

  const threadLabel =
    threadStore.threads.find((thread) => thread.thread_id === threadId)?.title || threadId;
  if (!confirm('确定要删除对话“' + threadLabel + '”吗？')) {
    return;
  }

  try {
    await threadStore.deleteThread(threadId);
    chatStore.removeThreadState(threadId);
    if (chatStore.threadId === threadId) {
      chatStore.resetDraft();
    } else {
      chatStore.mergeCachedThreadsIntoHistory();
    }
  } catch (error: any) {
    alert('删除对话失败：' + error.message);
  }
};

const formatDate = (value: string) => {
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return '刚刚';
  return new Intl.DateTimeFormat('zh-CN', {
    month: 'short',
    day: 'numeric',
    hour: '2-digit',
    minute: '2-digit',
  }).format(date);
};
</script>
