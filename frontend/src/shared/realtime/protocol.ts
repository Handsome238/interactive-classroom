import type { components } from '../api/generated'
export type RoomEvent = components['schemas']['Event']
export type EventBatch = { fromSeq: string; throughSeq: string; headSeq: string; events: RoomEvent[] }
export type WireEnvelope<T> = { v: 1; type: string; msgId: string; replyTo: string | null; roomId: string | null; sentAt: string; payload: T }
const sequence = /^(0|[1-9][0-9]*)$/
export function parseSeq(value: string): bigint { if (!sequence.test(value)) throw new Error('无效的事件序号'); return BigInt(value) }
/** C/F 共用；先完成本批状态变更，再保存返回的游标并 ack，隐藏事件仍推进扫描上界。 */
export function applyBatch(current: string, batch: EventBatch, apply: (events: RoomEvent[]) => void): string {
  const cursor = parseSeq(current), from = parseSeq(batch.fromSeq), through = parseSeq(batch.throughSeq), head = parseSeq(batch.headSeq)
  if (from > through || through > head) throw new Error('无效的批次区间')
  if (through <= cursor) return current
  if (from > cursor) throw new Error('事件区间缺失，需要从当前游标重新订阅')
  let previous = from
  for (const event of batch.events) { const seq = parseSeq(event.roomSeq); if (seq <= previous || seq > through) throw new Error('事件未按区间有序排列'); previous = seq }
  apply(batch.events.filter(event => parseSeq(event.roomSeq) > cursor))
  return batch.throughSeq
}
