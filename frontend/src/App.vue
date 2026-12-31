<template>
  <div class="app-page" :class="{ 'guest-page': !inWorkspace }">
    <div :class="inWorkspace ? 'app-wrapper' : 'auth-wrapper'">
      <Sidebar v-if="inWorkspace" :theme="theme" @toggle-theme="toggleTheme" />
      <div v-else class="auth-appearance">
        <ThemeToggle :theme="theme" @toggle="toggleTheme" />
      </div>

      <main class="main-content">
        <section
          v-if="!authStore.authResolved"
          class="auth-page auth-restore-page"
          role="status"
          aria-live="polite"
        >
          <div class="auth-panel auth-restore-panel">
            <span class="auth-mini-logo" aria-hidden="true">
              <img :src="knowledgeMark" class="brand-mark-image" alt="" />
            </span>
            <i class="fa-solid fa-spinner fa-spin" aria-hidden="true"></i>
            <h1>正在恢复登录状态</h1>
            <p>正在安全连接你的私有知识空间…</p>
          </div>
        </section>

        <AuthPanel v-else-if="!authStore.isAuthenticated" />

        <template v-else>
          <HistoryPage v-if="chatStore.activeNav === 'history'" />
          <UserManagement
            v-else-if="chatStore.activeNav === 'users' && authStore.isAdmin"
            :key="authStore.currentUser?.username"
          />
          <PersonalActivity
            v-else-if="chatStore.activeNav === 'activity'"
            :key="authStore.currentUser?.username"
          />
          <OperationsOverview
            v-else-if="chatStore.activeNav === 'operations' && authStore.isAdmin"
            :key="authStore.currentUser?.username"
          />
          <DocumentSettings v-else-if="chatStore.activeNav === 'settings'" />
          <div v-else-if="chatStore.activeNav === 'personal-model'" class="workspace-page">
            <ModelConnectionForm :key="authStore.currentUser?.username" scope="me" />
          </div>
          <ModelCenter
            v-else-if="chatStore.activeNav === 'models' && authStore.isAdmin"
            :key="authStore.currentUser?.username"
          />
          <CapabilityAdmin
            v-else-if="chatStore.activeNav === 'capabilities-admin' && authStore.isAdmin"
          />
          <RagEvaluationWorkbench
            v-else-if="chatStore.activeNav === 'evaluations' && authStore.isAdmin"
          />
          <ChatArea v-else />
          <template v-if="authStore.isAdmin">
            <CapabilityCenter />
            <CommandPalette />
          </template>
          <ApprovalDialog />
        </template>
      </main>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, defineAsyncComponent, onMounted, onUnmounted, ref, watch } from 'vue';
import Sidebar from '@/components/Sidebar.vue';
import AuthPanel from '@/components/AuthPanel.vue';
import ThemeToggle from '@/components/ThemeToggle.vue';

import { useAuthStore } from '@/stores/auth';
import { useChatStore } from '@/stores/chat';
import { useThreadStore } from '@/stores/threads';
import { useRunsStore } from '@/stores/runs';
import { useRequestLimits } from '@/stores/requestLimits';
import { useInboxStore } from '@/stores/inbox';
import { useCapabilityStore } from '@/stores/capabilities';
import { useCapabilityAdminStore } from '@/stores/capabilityAdmin';
import { useDocumentStore } from '@/stores/documents';
import { useModelStore } from '@/stores/models';
import { useEvaluationStore } from '@/stores/evaluations';
import knowledgeMark from '@/assets/images/knowledge-mark.svg';

const HistoryPage = defineAsyncComponent(() => import('@/components/HistoryPage.vue'));
const ChatArea = defineAsyncComponent(() => import('@/components/Chat/ChatArea.vue'));
const DocumentSettings = defineAsyncComponent(
  () => import('@/components/Documents/DocumentSettings.vue')
);
const UserManagement = defineAsyncComponent(() => import('@/components/Users/UserManagement.vue'));
const PersonalActivity = defineAsyncComponent(
  () => import('@/components/Activity/PersonalActivity.vue')
);
const OperationsOverview = defineAsyncComponent(
  () => import('@/components/Activity/OperationsOverview.vue')
);
const ModelCenter = defineAsyncComponent(() => import('@/components/Models/ModelCenter.vue'));
const ModelConnectionForm = defineAsyncComponent(
  () => import('@/components/Models/ModelConnectionForm.vue')
);
const CapabilityAdmin = defineAsyncComponent(
  () => import('@/components/Capabilities/CapabilityAdmin.vue')
);
const RagEvaluationWorkbench = defineAsyncComponent(
  () => import('@/components/Evaluations/RagEvaluationWorkbench.vue')
);
const CapabilityCenter = defineAsyncComponent(
  () => import('@/components/Capabilities/CapabilityCenter.vue')
);
const CommandPalette = defineAsyncComponent(
  () => import('@/components/Capabilities/CommandPalette.vue')
);
const ApprovalDialog = defineAsyncComponent(
  () => import('@/components/Capabilities/ApprovalDialog.vue')
);

const authStore = useAuthStore();
const inWorkspace = computed(() => authStore.authResolved && authStore.isAuthenticated);
const chatStore = useChatStore();
const documentStore = useDocumentStore();
const threadStore = useThreadStore();
const runsStore = useRunsStore();
const requestLimits = useRequestLimits();
const inbox = useInboxStore();
const capabilityStore = useCapabilityStore();
const capabilityAdminStore = useCapabilityAdminStore();
const modelStore = useModelStore();
const evaluationStore = useEvaluationStore();

type Theme = 'dark' | 'light';

const storedTheme = localStorage.getItem('supermew-theme');
const theme = ref<Theme>(storedTheme === 'light' ? 'light' : 'dark');

const applyTheme = (nextTheme: Theme) => {
  document.documentElement.dataset.theme = nextTheme;
  document.documentElement.style.colorScheme = nextTheme;
  localStorage.setItem('supermew-theme', nextTheme);
};

const toggleTheme = () => {
  theme.value = theme.value === 'dark' ? 'light' : 'dark';
};

watch(theme, applyTheme, { immediate: true });

watch(
  [() => authStore.currentUser?.username, () => authStore.currentUser?.role],
  ([username]) => {
    documentStore.resetForAccount();
    requestLimits.reset();
    inbox.reset();
    chatStore.resetWorkspace();
    threadStore.$reset();
    modelStore.reset();
    evaluationStore.reset();
    capabilityAdminStore.reset();
    if (username) {
      void chatStore.refreshHistory();
      void inbox.load('badge');
      void capabilityStore.fetchCatalog().catch(() => undefined);
    }
  },
  { flush: 'sync', immediate: true }
);

const handleUnauthorized = () => {
  authStore.clearSession();
  alert('登录已过期，请重新登录');
};

const handleGlobalShortcut = (event: KeyboardEvent) => {
  if (!authStore.isAdmin) return;
  if ((event.metaKey || event.ctrlKey) && event.key.toLocaleLowerCase() === 'k') {
    event.preventDefault();
    if (capabilityStore.approvalOpen) return;
    capabilityStore.togglePalette();
  }
};

const handleCapabilitySelected = () => {
  chatStore.activeNav = 'newChat';
};

onMounted(async () => {
  window.addEventListener('unauthorized', handleUnauthorized);
  window.addEventListener('keydown', handleGlobalShortcut);
  window.addEventListener('capability-selected', handleCapabilitySelected);
  await authStore.restoreSession();
});

onUnmounted(() => {
  window.removeEventListener('unauthorized', handleUnauthorized);
  window.removeEventListener('keydown', handleGlobalShortcut);
  window.removeEventListener('capability-selected', handleCapabilitySelected);
  runsStore.disconnectAll();
  requestLimits.reset();
  inbox.reset();
  evaluationStore.stopPolling();
});
</script>
