import { onBeforeUnmount, onMounted, useTemplateRef, ref, shallowRef, watch } from 'vue'
import { createRoomSession } from '../../../shared/realtime/room-session'
import { serverNow } from '../../../shared/api/server-clock'
import { readSnapshot, reportTelemetry, type Statistics, type TelemetryInput } from '../api/requests'
import { teacherFailureText } from '../api/errors'
import type { RoomConsoleStore } from './room-console'
import { observePaints } from './paints'
import { newer, write } from './teaching'

export function useLiveRoom(id:string, store:RoomConsoleStore, closed:(code:number)=>void) {
  let disposed = false
  let refreshTimer:number|undefined
  let presenceTimer:number|undefined
  let offlineAt:number|undefined
  let lastSample = -Infinity
  const revision = ref(0)
  const pushed = shallowRef<Statistics>()
  const answerSeq = ref('0')
  const telemetryError = ref('')
  const paintRoot = useTemplateRef<HTMLElement>('paintRoot')
  let stopPaints: (()=>void) | undefined
  // 仅用于低频 API-47 看板抽样，完整绘制记录由控制器按覆盖序号关联。
  let pending: {id:string,time:number,seq:string,roundId:string}|undefined

  function sample(kind:TelemetryInput['kind'], correlationId:string, start:number) {
    requestAnimationFrame(() => requestAnimationFrame(() => {
      if (disposed || document.hidden || performance.now()-lastSample < 210) return
      const recovery = kind==='RECOVERY'
      const durationMs = (recovery ? performance.now() : serverNow()) - start
      if (!Number.isFinite(durationMs) || durationMs < 0 || durationMs > 600000) return
      lastSample = performance.now()
      const body:TelemetryInput = {kind,correlationId,durationMs,clockMode:recovery?'SAME_CLOCK':'CALIBRATED',
        sampledAt:new Date(serverNow()).toISOString()}
      void write('telemetry:'+id,body,key=>reportTelemetry(id,body,key))
        .then(()=>{ telemetryError.value='' })
        .catch(e=>{ telemetryError.value='性能上报失败 · '+teacherFailureText(e) })
    }))
  }

  onMounted(() => {
    if (!paintRoot.value) return
    stopPaints = observePaints(paintRoot.value, id, () => store.snapshot.value?.activeRound?.roundId, frame => {
      // 看板仅抽样。控制器的逐条回执匹配独立于此限流。
      if (frame.kind === 'HAND_RENDER') sample(frame.kind,frame.handId,Date.parse(frame.raisedAt))
      else if (pending?.roundId === frame.roundId && BigInt(frame.throughSeq)>=BigInt(pending.seq)) {
        sample(frame.kind,pending.id,pending.time)
        pending = undefined
      }
    })
  })

  function reload() {
    if (refreshTimer!==undefined) return
    refreshTimer = window.setTimeout(() => {
      refreshTimer = undefined
      revision.value++
      void store.load()
    },100)
  }
  function membersChanged() {
    if (presenceTimer!==undefined) return
    presenceTimer = window.setTimeout(() => {
      presenceTimer = undefined
      void store.loadMembers()
    },150)
  }
  store.loading.value = true
  const session = createRoomSession(id, async signal => {
    try { return await readSnapshot(id,signal) }
    catch(e) { if (!signal.aborted) store.error.value = teacherFailureText(e); throw e }
    finally { store.loading.value = false }
  }, (type,payload) => {
    if (type==='presence.changed') return membersChanged()
    const stats = (payload.statistics ?? payload) as Statistics
    if (!stats || typeof stats.throughSeq!=='string' || !/^\d+$/.test(stats.throughSeq) ||
        !Array.isArray(stats.optionCounts) || !stats.roundId) return
    if (stats.roundId === store.snapshot.value?.activeRound?.roundId &&
        (stats.roundId !== pushed.value?.roundId || newer(pushed.value,stats))) pushed.value = stats
  })
  session.onClosed(closed)
  session.onSnapshot(s => {
    store.installSnapshot(s)
    void store.loadMembers()
    revision.value++
  })
  watch(()=>store.snapshot.value?.activeRound?.roundId,(next,prev)=>{
    if (prev && next!==prev) {
      answerSeq.value = '0'
      pending = undefined
    }
  })
  session.onEvents(events => {
    for (const e of events) {
      if (e.type.startsWith('ROOM_') || e.type.startsWith('ROUND_')) reload()
      if (e.type==='ANSWER_ACCEPTED') {
        const answer = e.payload.answer as {roundId:string}
        if (answer?.roundId !== store.snapshot.value?.activeRound?.roundId) continue
        answerSeq.value = e.roomSeq
        pending = {id:e.eventId,time:Date.parse(e.occurredAt),seq:e.roomSeq,roundId:answer.roundId}
      }
    }
  })
  watch(session.state, async state => {
    if (state==='offline') offlineAt ??= performance.now()
    if (state==='online' && offlineAt!==undefined) {
      const start = offlineAt
      offlineAt = undefined
      revision.value++
      await Promise.all([store.load(),store.loadMembers()])
      if (!store.error.value && !store.membersError.value && session.state.value==='online')
        sample('RECOVERY',crypto.randomUUID(),start)
    }
  })
  onBeforeUnmount(()=>{
    disposed=true
    stopPaints?.()
    session.disconnect()
    window.clearTimeout(refreshTimer)
    window.clearTimeout(presenceTimer)
  })
  return {session, pushed, answerSeq, revision, membersChanged, telemetryError}
}
