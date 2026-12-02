<script setup lang="ts">
import { ref } from 'vue'
import { useRouter } from 'vue-router'
import { login } from '../../shared/api/client'
import { currentUser } from '../../shared/session'
const username = ref(''), password = ref(''), error = ref(''), busy = ref(false)
const router = useRouter()
async function submit() {
  busy.value = true; error.value = ''
  try { const result = await login(username.value, password.value); currentUser.value = result.user
    await router.push(result.user.role === 'TEACHER' ? '/teacher' : '/student')
  } catch (e) { error.value = e instanceof Error ? e.message : '登录失败，请重试' }
  finally { busy.value = false; password.value = '' }
}
</script>
<template>
  <main class="login-shell"><section class="intro"><span class="wordmark">在线互动课堂</span>
    <h1>让每一次提问<br />都有回应。</h1><p>教师与学生使用同一个入口。登录后进入各自的课堂工作区。</p>
  </section><section class="login-panel"><h2>登录课堂</h2><p class="muted">使用团队分配的教师或学生账号</p>
    <form @submit.prevent="submit"><label for="username">账号</label><input id="username" v-model="username" autocomplete="username" required minlength="3" maxlength="64" />
      <label for="password">密码</label><input id="password" v-model="password" type="password" autocomplete="current-password" required minlength="8" maxlength="128" />
      <p v-if="error" class="error" role="alert">{{ error }}</p><button :disabled="busy">{{ busy ? '正在登录…' : '登录' }}</button>
    </form></section></main>
</template>
