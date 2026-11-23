<template>
  <section class="welcome-screen">
    <img :src="knowledgeMark" class="welcome-avatar" alt="" aria-hidden="true" />
    <h2>你好，我是知识助手。</h2>
    <p>基于你的文档查找信息、整理答案，并提供可追溯的引用。</p>

    <ChatModePicker />
  </section>
</template>

<script setup lang="ts">
import ChatModePicker from './ChatModePicker.vue';
import knowledgeMark from '@/assets/images/knowledge-mark.svg';
</script>
