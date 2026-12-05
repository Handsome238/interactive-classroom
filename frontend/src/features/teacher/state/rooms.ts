import { computed, ref, shallowRef } from 'vue'
import { teacherFailureText } from '../api/errors'
import { beginOperation, completeOperation } from '../api/idempotency'
import { createRoom as createRoomRequest, listMyRooms, type Room, type RoomWrite } from '../api/requests'

const PAGE_SIZE = 20

/**
 * 教师自己的课堂列表。课堂只在创建时由教师产生，因此新建成功后直接插到列表头部，
 * 不必等待旧分页游标失效。
 */
export function createRoomsStore() {
  const rooms = shallowRef<Room[]>([])
  const loading = ref(false)
  const loaded = ref(false)
  const error = ref('')
  const nextCursor = ref<string | null>(null)
  const hasMore = computed(() => nextCursor.value !== null)
  const runningCount = computed(() => rooms.value.filter(room => room.state === 'RUNNING').length)

  async function load(): Promise<void> {
    if (loading.value) return
    loading.value = true
    error.value = ''
    try {
      const page = await listMyRooms({ limit: PAGE_SIZE })
      rooms.value = page.items
      nextCursor.value = page.nextCursor
      loaded.value = true
    } catch (failure) {
      error.value = teacherFailureText(failure)
    } finally {
      loading.value = false
    }
  }

  async function loadMore(): Promise<void> {
    const cursor = nextCursor.value
    if (!cursor || loading.value) return
    loading.value = true
    error.value = ''
    try {
      const page = await listMyRooms({ cursor, limit: PAGE_SIZE })
      const known = new Set(rooms.value.map(room => room.roomId))
      rooms.value = [...rooms.value, ...page.items.filter(room => !known.has(room.roomId))]
      nextCursor.value = page.nextCursor
    } catch (failure) {
      error.value = teacherFailureText(failure)
    } finally {
      loading.value = false
    }
  }

  /**
   * 建课使用保存到 sessionStorage 的幂等键：响应丢失后再次提交同一内容，
   * 后端返回原课堂而不是重复建课。
   */
  async function create(input: RoomWrite): Promise<Room | null> {
    error.value = ''
    const operation = beginOperation('create-room', input)
    try {
      const room = await createRoomRequest(input, operation.key)
      completeOperation(operation)
      // 幂等重放会返回原课堂，按 roomId 去重避免列表出现两行。
      rooms.value = [room, ...rooms.value.filter(item => item.roomId !== room.roomId)]
      loaded.value = true
      return room
    } catch (failure) {
      error.value = teacherFailureText(failure)
      return null
    }
  }

  function remember(room: Room): void {
    rooms.value = [room, ...rooms.value.filter(item => item.roomId !== room.roomId)]
  }

  function reset(): void {
    rooms.value = []
    loading.value = false
    loaded.value = false
    error.value = ''
    nextCursor.value = null
  }

  return { rooms, loading, loaded, error, hasMore, runningCount, load, loadMore, create, remember, reset }
}

export type RoomsStore = ReturnType<typeof createRoomsStore>

/** 教师工作区共用一个实例，列表在页面切换后仍然保留。 */
export const roomsStore = createRoomsStore()
