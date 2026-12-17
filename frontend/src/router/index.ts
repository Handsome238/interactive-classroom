import { createRouter, createWebHistory } from 'vue-router'
import LoginPage from '../features/auth/LoginPage.vue'
import TeacherHome from '../features/teacher/TeacherHome.vue'
import RoomConsolePage from '../features/teacher/RoomConsolePage.vue'
import StudentHome from '../features/student/StudentHome.vue'
import StudentRoomPage from '../features/student/StudentRoomPage.vue'
import ReplayPage from '../features/replay/ReplayPage.vue'
import { currentUser, restoreSession } from '../shared/session'
export const router = createRouter({ history: createWebHistory(), routes: [
  { path: '/', redirect: '/login' },
  { path: '/login', component: LoginPage },
  { path: '/teacher', component: TeacherHome, meta: { role: 'TEACHER' } },
  { path: '/teacher/rooms/:roomId', component: RoomConsolePage, meta: { role: 'TEACHER' } },
  { path: '/student', component: StudentHome, meta: { role: 'STUDENT' } },
  { path: '/student/rooms/:roomId', name: 'student-room', component: StudentRoomPage, meta: { role: 'STUDENT' } },
  { path: '/teacher/rooms/:roomId/replay', name: 'teacher-replay', component: ReplayPage, meta: { role: 'TEACHER' } },
  { path: '/student/rooms/:roomId/replay', name: 'student-replay', component: ReplayPage, meta: { role: 'STUDENT' } },
  { path: '/:pathMatch(.*)*', redirect: '/login' },
] })
router.beforeEach(async to => {
  if (to.path === '/login') return true
  try { await restoreSession() } catch { return '/login' }
  if (!currentUser.value) return '/login'
  if (currentUser.value.role !== to.meta.role) return currentUser.value.role === 'TEACHER' ? '/teacher' : '/student'
  return true
})
