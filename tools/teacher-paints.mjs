// 由同一个 Node 控制器调用。先安装监听，再记录请求发起时间。允许 HTTP 回执晚于绘制确认。
export async function trackTeacherPaints(page) {
  const history = new Map()
  await page.exposeFunction('acceptTeacherPaint', frame => {
    const receivedAt = performance.now()
    const key = frame.roomId + ':' + (frame.roundId ?? frame.handId)
    const list = history.get(key) ?? []
    list.push({...frame, receivedAt})
    history.set(key,list)
  })
  await page.addInitScript(() => {
    window.addEventListener('classroom:teacher-painted', e => window.acceptTeacherPaint(e.detail))
  })
  return (roomId, receipt, startedAt) => firstPaint(history.get(roomId+':'+(receipt.roundId ?? receipt.handId)) ?? [], roomId,receipt,startedAt)
}

export function firstPaint(frames, roomId, receipt, startedAt) {
  const hit = frames.find(f => f.roomId===roomId && f.receivedAt>=startedAt && (
    f.kind==='ANSWER_RENDER'
      ? receipt.roundId===f.roundId && BigInt(f.throughSeq)>=BigInt(receipt.roomSeq)
      : receipt.handId===f.handId && f.queueSeq===receipt.queueSeq
  ))
  if (hit) return {...hit,roomSeq:receipt.roomSeq ?? receipt.queueSeq,durationMs:hit.receivedAt-startedAt}
}
