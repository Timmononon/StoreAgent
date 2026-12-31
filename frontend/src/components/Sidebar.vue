<template>
  <aside class="sidebar" :class="{ 'sidebar-admin': authStore.isAdmin }">
    <div class="sidebar-header">
      <div class="logo-icon" aria-hidden="true">
        <img :src="knowledgeMark" class="brand-mark-image" alt="" />
      </div>
      <div class="brand-copy">
        <h1>知识助手</h1>
        <span>知识检索与问答</span>
      </div>
    </div>

    <div class="workspace-switcher">
      <span class="workspace-orb" aria-hidden="true"></span>
      <span class="workspace-copy">
        <strong>知识工作台</strong>
        <small>{{ workspaceMeta }}</small>
      </span>
    </div>

    <nav class="sidebar-nav" aria-label="主导航">
      <span class="nav-group-label">工作空间</span>
      <button
        type="button"
        :class="['nav-btn', { active: chatStore.activeNav === 'newChat' }]"
        aria-label="智能对话"
        @click="onNewChat"
      >
        <i class="fa-regular fa-message"></i>
        <span>智能对话</span>
      </button>
      <button
        type="button"
        :class="['nav-btn', { active: chatStore.activeNav === 'history' }]"
        aria-label="历史对话"
        :aria-current="chatStore.activeNav === 'history' ? 'page' : undefined"
        @click="chatStore.activeNav = 'history'"
      >
        <i class="fa-solid fa-clock-rotate-left"></i>
        <span>历史对话</span>
        <small v-if="threadStore.threads.length" class="nav-count">
          {{ threadStore.threads.length }}
        </small>
      </button>
      <button
        v-if="authStore.isAuthenticated"
        type="button"
        :class="['nav-btn', { active: chatStore.activeNav === 'settings' }]"
        aria-label="我的知识库"
        @click="chatStore.activeNav = 'settings'"
      >
        <i class="fa-regular fa-bookmark"></i>
        <span>我的知识库</span>
      </button>
      <button
        v-if="authStore.isAuthenticated"
        type="button"
        :class="['nav-btn', { active: chatStore.activeNav === 'personal-model' }]"
        aria-label="我的模型"
        @click="chatStore.activeNav = 'personal-model'"
      >
        <i class="fa-solid fa-sliders" aria-hidden="true"></i><span>我的模型</span>
      </button>
      <button
        v-if="authStore.isAuthenticated"
        type="button"
        :class="['nav-btn', { active: chatStore.activeNav === 'activity' }]"
        aria-label="消息与用量"
        title="消息与用量"
        :aria-current="chatStore.activeNav === 'activity' ? 'page' : undefined"
        @click="chatStore.activeNav = 'activity'"
      >
        <i class="fa-regular fa-bell" aria-hidden="true"></i><span>消息与用量</span>
        <small v-if="inbox.unread" class="nav-count" :title="inbox.unread + ' 条未读通知'">{{
          inbox.unread > 99 ? '99+' : inbox.unread
        }}</small>
      </button>
      <span v-if="authStore.isAdmin" class="nav-group-label nav-group-admin">管理与评估</span>
      <button
        v-if="authStore.isAdmin"
        type="button"
        :class="['nav-btn', { active: capabilityStore.centerOpen }]"
        aria-label="能力中心"
        @click="capabilityStore.openCenter"
      >
        <i class="fa-solid fa-wand-magic-sparkles"></i>
        <span>能力中心</span>
      </button>
      <button
        v-if="authStore.isAdmin"
        type="button"
        :class="['nav-btn', { active: chatStore.activeNav === 'users' }]"
        aria-label="用户管理"
        @click="onUsers"
      >
        <i class="fa-solid fa-users" aria-hidden="true"></i><span>用户管理</span>
      </button>
      <button
        v-if="authStore.isAdmin"
        type="button"
        :class="['nav-btn', { active: chatStore.activeNav === 'models' }]"
        aria-label="模型中心"
        @click="onModels"
      >
        <i class="fa-solid fa-microchip"></i>
        <span>模型中心</span>
      </button>
      <button
        v-if="authStore.isAdmin"
        type="button"
        :class="['nav-btn', { active: chatStore.activeNav === 'capabilities-admin' }]"
        aria-label="Skill 与 Tool 管理"
        @click="onCapabilitiesAdmin"
      >
        <i class="fa-solid fa-puzzle-piece"></i>
        <span>Skill / Tool</span>
      </button>
      <button
        v-if="authStore.isAdmin"
        type="button"
        :class="['nav-btn', { active: chatStore.activeNav === 'evaluations' }]"
        aria-label="RAG 评估"
        @click="onEvaluations"
      >
        <i class="fa-solid fa-flask-vial"></i>
        <span>RAG 评估</span>
      </button>
      <button
        v-if="authStore.isAdmin"
        type="button"
        :class="['nav-btn', { active: chatStore.activeNav === 'operations' }]"
        aria-label="运行状态"
        title="运行状态"
        :aria-current="chatStore.activeNav === 'operations' ? 'page' : undefined"
        @click="chatStore.activeNav = 'operations'"
      >
        <i class="fa-solid fa-wave-square" aria-hidden="true"></i><span>运行状态</span>
      </button>
    </nav>

    <template v-if="authStore.isAuthenticated">
      <div class="sidebar-section-label">最近对话</div>
      <div class="sidebar-recents">
        <button
          v-for="thread in recentThreads"
          :key="thread.thread_id"
          type="button"
          :class="['recent-thread', { active: thread.thread_id === chatStore.threadId }]"
          @click="onLoadThread(thread.thread_id)"
        >
          <span class="recent-dot" aria-hidden="true"></span>
          <span class="recent-copy">
            <strong>{{ thread.title || '未命名对话' }}</strong>
            <small>
              {{ threadStatusLabel(thread) }}
              · {{ formatRelativeTime(thread.updated_at) }}
            </small>
          </span>
        </button>

        <p v-if="threadStore.historyError" class="sidebar-operation-notice" role="status">
          对话同步失败：{{ threadStore.historyError }}
        </p>

        <div v-if="!recentThreads.length" class="recent-empty">
          还没有历史对话，开始第一次提问吧。
        </div>
      </div>
    </template>

    <div class="sidebar-bottom">
      <div class="theme-control">
        <span class="theme-control-label">
          <i :class="theme === 'light' ? 'fa-regular fa-sun' : 'fa-regular fa-moon'"></i>
          <span>{{ theme === 'light' ? '浅色模式' : '深色模式' }}</span>
        </span>
        <ThemeToggle :theme="theme" @toggle="$emit('toggle-theme')" />
      </div>

      <div v-if="authStore.isAuthenticated" class="user-panel">
        <span class="user-avatar">{{ userInitials }}</span>
        <span class="user-copy">
          <strong>{{ authStore.currentUser?.username }}</strong>
          <small>{{ roleLabel }}</small>
        </span>
        <span class="user-actions">
          <button
            type="button"
            title="清空当前对话"
            aria-label="清空当前对话"
            :disabled="threadStore.isDeletingThread(chatStore.threadId)"
            @click="chatStore.handleClearChat"
          >
            <i class="fa-regular fa-trash-can"></i>
          </button>
          <button
            type="button"
            title="退出登录"
            aria-label="退出登录"
            :disabled="authStore.authLoading"
            @click="onLogout"
          >
            <i
              :class="
                authStore.authLoading
                  ? 'fa-solid fa-spinner fa-spin'
                  : 'fa-solid fa-arrow-right-from-bracket'
              "
            ></i>
          </button>
        </span>
      </div>
    </div>
  </aside>
</template>

<script setup lang="ts">
import { computed } from 'vue';
import ThemeToggle from '@/components/ThemeToggle.vue';
import { useAuthStore } from '@/stores/auth';
import { useChatStore } from '@/stores/chat';
import { useThreadStore } from '@/stores/threads';
import { useCapabilityStore } from '@/stores/capabilities';
import { useInboxStore } from '@/stores/inbox';
import type { ThreadListItem } from '@/types/threads';
import knowledgeMark from '@/assets/images/knowledge-mark.svg';

defineProps<{
  theme: 'dark' | 'light';
}>();

defineEmits<{
  (e: 'toggle-theme'): void;
}>();

const authStore = useAuthStore();
const chatStore = useChatStore();
const threadStore = useThreadStore();
const capabilityStore = useCapabilityStore();
const inbox = useInboxStore();

const recentThreads = computed(() => threadStore.threads.slice(0, 4));

const workspaceMeta = computed(() => {
  return (threadStore.threads.length || 0) + ' 个对话 · 私有';
});

const roleLabel = computed(() => (authStore.currentUser?.role === 'admin' ? '管理员' : '普通用户'));

const userInitials = computed(() => {
  const name = authStore.currentUser?.username || 'ME';
  return name.slice(0, 2).toUpperCase();
});

const onNewChat = () => {
  void chatStore.handleNewChat();
};

const onUsers = () => {
  if (!authStore.isAdmin) return;
  capabilityStore.closeCenter();
  chatStore.activeNav = 'users';
};

const onModels = () => {
  if (!authStore.isAdmin) {
    alert('仅管理员可访问模型中心');
    return;
  }
  chatStore.activeNav = 'models';
};

const onCapabilitiesAdmin = () => {
  if (!authStore.isAdmin) {
    alert('仅管理员可访问 Skill 与 Tool 管理');
    return;
  }
  capabilityStore.closeCenter();
  chatStore.activeNav = 'capabilities-admin';
};

const onEvaluations = () => {
  if (!authStore.isAdmin) {
    alert('仅管理员可访问 RAG 评估');
    return;
  }
  chatStore.activeNav = 'evaluations';
};

const onLoadThread = async (threadId: string) => {
  try {
    await chatStore.loadThread(threadId);
  } catch (error: any) {
    alert('加载对话失败：' + error.message);
  }
};

const onLogout = async () => {
  capabilityStore.reset();
  await authStore.handleLogout();
};

const threadStatusLabel = (thread: ThreadListItem) => {
  if (thread.activeRunStatus === 'waiting_input') return '等待补充';
  if (thread.activeRunStatus === 'cancelling') return '终止中';
  if (thread.isStreaming) return '生成中';
  return `${thread.message_count} 条消息`;
};

const formatRelativeTime = (value: string) => {
  const timestamp = new Date(value).getTime();
  if (!Number.isFinite(timestamp)) return '刚刚';
  const diffMinutes = Math.max(0, Math.floor((Date.now() - timestamp) / 60000));
  if (diffMinutes < 1) return '刚刚';
  if (diffMinutes < 60) return diffMinutes + ' 分钟前';
  const diffHours = Math.floor(diffMinutes / 60);
  if (diffHours < 24) return diffHours + ' 小时前';
  const diffDays = Math.floor(diffHours / 24);
  if (diffDays < 7) return diffDays + ' 天前';
  return new Date(value).toLocaleDateString();
};
</script>
