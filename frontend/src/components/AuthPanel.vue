<template>
  <section class="auth-page">
    <div class="auth-panel">
      <div class="auth-panel-heading">
        <span class="auth-mini-logo" aria-hidden="true">
          <img :src="knowledgeMark" class="brand-mark-image" alt="" />
        </span>
        <h1>{{ authStore.authMode === 'login' ? '登录知识助手' : '注册知识助手' }}</h1>
      </div>
      <p class="auth-description">
        {{
          authStore.authMode === 'login'
            ? '进入你的私有知识空间，继续上一次对话。'
            : '创建账号后即可开始对话和保存历史记录。'
        }}
      </p>

      <p v-if="authStore.authNotice" class="operation-notice" role="status" aria-live="polite">
        {{ authStore.authNotice }}
      </p>

      <form class="auth-form" @submit.prevent="onSubmit">
        <label class="form-field">
          <span>用户名</span>
          <span class="field-input">
            <i class="fa-regular fa-user"></i>
            <input
              v-model="authStore.authForm.username"
              type="text"
              autocomplete="username"
              placeholder="请输入用户名"
            />
          </span>
        </label>

        <label class="form-field">
          <span>密码</span>
          <span class="field-input">
            <i class="fa-solid fa-lock"></i>
            <input
              v-model="authStore.authForm.password"
              type="password"
              :autocomplete="authStore.authMode === 'login' ? 'current-password' : 'new-password'"
              placeholder="请输入密码"
            />
          </span>
        </label>

        <label v-if="authStore.authMode === 'register'" class="form-field">
          <span>账号角色</span>
          <span class="field-input">
            <i class="fa-regular fa-id-badge"></i>
            <select v-model="authStore.authForm.role">
              <option value="user">普通用户</option>
              <option value="admin">管理员</option>
            </select>
          </span>
        </label>

        <label
          v-if="authStore.authMode === 'register' && authStore.authForm.role === 'admin'"
          class="form-field"
        >
          <span>管理员邀请码</span>
          <span class="field-input">
            <i class="fa-solid fa-key"></i>
            <input
              v-model="authStore.authForm.admin_code"
              type="password"
              autocomplete="off"
              placeholder="请输入管理员邀请码"
            />
          </span>
        </label>

        <button class="auth-submit" type="submit" :disabled="authStore.authLoading">
          <span>{{
            authStore.authLoading
              ? '正在连接...'
              : authStore.authMode === 'login'
                ? '进入工作台'
                : '创建账号'
          }}</span>
          <i
            :class="
              authStore.authLoading ? 'fa-solid fa-spinner fa-spin' : 'fa-solid fa-arrow-right'
            "
          ></i>
        </button>
      </form>

      <button class="auth-switch" type="button" @click="toggleAuthMode">
        {{ authStore.authMode === 'login' ? '还没有账号？创建一个' : '已有账号？返回登录' }}
      </button>
      <p class="auth-footnote">登录即表示你理解 AI 输出需要经过必要的人工复核。</p>
    </div>
  </section>
</template>

<script setup lang="ts">
import { useAuthStore } from '@/stores/auth';
import knowledgeMark from '@/assets/images/knowledge-mark.svg';

const authStore = useAuthStore();

const toggleAuthMode = () => {
  authStore.authMode = authStore.authMode === 'login' ? 'register' : 'login';
};

const onSubmit = async () => {
  try {
    await authStore.handleAuthSubmit();
  } catch (error: any) {
    alert(error.message);
  }
};
</script>
