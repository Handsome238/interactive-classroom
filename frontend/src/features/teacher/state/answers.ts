import { computed, shallowReactive, watch, type Ref } from 'vue'
import type { RoomEvent } from '../../../shared/realtime/protocol'
import type { Snapshot } from '../api/requests'

type Receipt = Pick<RoomEvent,'roomSeq'|'eventId'|'occurredAt'>

// 作答事件和 HTTP 快照独立到达。先记住每轮的最新回执，等快照选中该轮再补读统计。
export function useAnswerProgress(snapshot: Readonly<Ref<Snapshot|null>>) {
  const latest = shallowReactive(new Map<string, Receipt & {sampled:boolean}>())
  const answerSeq = computed(() => {
    const roundId = snapshot.value?.activeRound?.roundId
    return roundId ? latest.get(roundId)?.roomSeq ?? '0' : '0'
  })

  function record(roundId:string, {roomSeq,eventId,occurredAt}:Receipt) {
    const current = latest.get(roundId)
    if (current && BigInt(current.roomSeq) >= BigInt(roomSeq)) return
    latest.set(roundId,{roomSeq,eventId,occurredAt,sampled:false})
  }

  watch(snapshot, next => {
    if (!next) return
    for (const [roundId, receipt] of latest) {
      if (roundId !== next.activeRound?.roundId && BigInt(receipt.roomSeq) <= BigInt(next.throughSeq))
        latest.delete(roundId)
    }
  })

  // API-47 每条回执至多抽样一次。抽样后保留序号，切回统计页时仍需它作为补读下限。
  function takeSample(roundId:string, throughSeq:string) {
    const receipt = latest.get(roundId)
    if (!receipt || receipt.sampled || BigInt(throughSeq) < BigInt(receipt.roomSeq)) return
    receipt.sampled = true
    return receipt
  }

  return {answerSeq, record, takeSample}
}
