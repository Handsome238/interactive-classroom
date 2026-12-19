import {test} from 'node:test'
import assert from 'node:assert/strict'
import {firstPaint} from './teacher-paints.mjs'

test('先建甲乙，乙先发布。迟到的乙帧和甲的旧帧不覆盖甲的回执',()=>{
  const frame = {kind:'ANSWER_RENDER',roomId:'room',roundId:'甲',receivedAt:42,throughSeq:'9007199254740994'}
  const frames=[{...frame,roundId:'乙',receivedAt:38},{...frame,throughSeq:'9007199254740992',receivedAt:39},
    frame,{...frame,receivedAt:48}]
  for (const seq of ['9007199254740993','9007199254740994']) {
    const receipt={roundId:'甲',roomSeq:seq}
    assert.equal(firstPaint(frames,'room',receipt,31).durationMs,11)
    assert.equal(firstPaint(frames,'other',receipt,31),undefined)
    assert.equal(firstPaint(frames,'room',{...receipt,roomSeq:'9007199254740995'},31),undefined)
  }
})
test('举手只认同课堂、同 handId、同一排队序号的首次画面',()=>{
  const hand={handId:'h',queueSeq:'7'}
  const frames=[{...hand,kind:'HAND_RENDER',roomId:'r',receivedAt:5}]
  assert.equal(firstPaint(frames,'r',hand,2).durationMs,3)
  assert.equal(firstPaint(frames,'r',{...hand,queueSeq:'8'},2),undefined)
})
