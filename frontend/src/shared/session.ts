import { shallowRef } from 'vue'
import { request, ApiFailure } from './api/client'
import type { User } from './api/client'
export const currentUser = shallowRef<User | null>(null)
let initialized = false
export async function restoreSession() {
  if (initialized) return
  try { currentUser.value = await request<User>('/auth/me'); initialized = true }
  catch (error) { if (error instanceof ApiFailure && error.status === 401) { currentUser.value = null; initialized = true } else throw error }
}
