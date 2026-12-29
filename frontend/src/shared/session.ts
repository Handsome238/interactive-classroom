import { shallowRef, watch } from 'vue'
import { request, ApiFailure } from './api/client'
import type { User } from './api/client'
export const currentUser = shallowRef<User | null>(null)
export const STUDENT_DRAFT_PREFIX = 'classroom:student:draft:'
watch(currentUser, (user, previous) => {
  if (!previous || previous.userId === user?.userId) return
  try {
    const prefix = STUDENT_DRAFT_PREFIX + previous.userId + ':'
    for (const key of Object.keys(sessionStorage)) {
      if (key.startsWith(prefix)) sessionStorage.removeItem(key)
    }
  } catch {
    // 浏览器禁用存储时仍允许退出。
  }
}, { flush: 'sync' })
let initialized = false
export async function restoreSession() {
  if (initialized) return
  try { currentUser.value = await request<User>('/auth/me'); initialized = true }
  catch (error) { if (error instanceof ApiFailure && error.status === 401) { currentUser.value = null; initialized = true } else throw error }
}
