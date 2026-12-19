type Frame = {roomId:string, frameAt:number} & (
  | {kind:'ANSWER_RENDER',roundId:string,throughSeq:string,submittedCount:number}
  | {kind:'HAND_RENDER',handId:string,queueSeq:string,raisedAt:string}
)

// 在绘制前读取本帧实际布局，下一帧通知控制器。不要在第二帧重新读取更新后的数据。
export function observePaints(root: HTMLElement, roomId:string, active:()=>string|undefined,
  sample:(frame:Frame)=>void) {
  const coverage = new Map<string,bigint>()
  let lastHand = -1n
  let scheduled = 0
  let stopped = false

  function scan(frameAt:number) {
    scheduled = 0
    if (stopped || document.hidden) return
    const frames: Frame[] = []
    const stats = root.querySelector<HTMLElement>('[data-stat-round]')
    if (stats?.getClientRects().length) {
      const {statRound:roundId,through:throughSeq,submitted} = stats.dataset
      if (roundId && roundId === active() && throughSeq && BigInt(throughSeq) > (coverage.get(roundId) ?? -1n)) {
        frames.push({roomId,frameAt,kind:'ANSWER_RENDER',roundId,throughSeq,submittedCount:Number(submitted)})
        coverage.set(roundId,BigInt(throughSeq))
      }
    }
    for (const item of Array.from(root.querySelectorAll<HTMLElement>('[data-hand-id]'))) {
      const {handId,queueSeq,raisedAt} = item.dataset
      if (handId && queueSeq && raisedAt && BigInt(queueSeq)>lastHand && item.getClientRects().length) {
        frames.push({roomId,frameAt,kind:'HAND_RENDER',handId,queueSeq,raisedAt})
        lastHand = BigInt(queueSeq)
      }
    }
    if (frames.length) requestAnimationFrame(() => {
      if (stopped) return
      if (document.hidden) {
        // 页面在两帧间进入后台，不将这次不可见刷新视为已确认。
        for (const f of frames) {
          if (f.kind==='ANSWER_RENDER') coverage.delete(f.roundId)
          else if (BigInt(f.queueSeq)<=lastHand) lastHand=BigInt(f.queueSeq)-1n
        }
        return
      }
      for (const detail of frames) {
        window.dispatchEvent(new CustomEvent('classroom:teacher-painted',{detail}))
        sample(detail)
      }
    })
  }

  function schedule() {
    if (!scheduled && !document.hidden) scheduled=requestAnimationFrame(scan)
  }
  const observer = new MutationObserver(schedule)
  observer.observe(root,{subtree:true,childList:true,attributes:true,
    attributeFilter:['style','data-through','data-stat-round','data-queue-seq']})
  document.addEventListener('visibilitychange',schedule)
  schedule()
  return () => {
    stopped=true
    observer.disconnect()
    document.removeEventListener('visibilitychange',schedule)
    cancelAnimationFrame(scheduled)
  }
}
