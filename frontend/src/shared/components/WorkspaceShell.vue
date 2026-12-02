<script setup lang="ts">
import { ref } from 'vue'
import { useRouter } from 'vue-router'
import { currentUser } from '../session'
import { logout } from '../api/client'
defineProps<{ title: string }>()
const router = useRouter(), error = ref('')
async function exit() { try { await logout(); currentUser.value = null; await router.push('/login') } catch { error.value = '退出未完成，请重试' } }
</script>
<template><main class="workspace"><header><span class="wordmark">在线互动课堂</span><div>{{ currentUser?.displayName }}<button class="secondary" @click="exit">退出</button></div></header>
  <p v-if="error" class="error" role="alert">{{ error }}</p><section><h1>{{ title }}</h1><slot /></section></main></template>
