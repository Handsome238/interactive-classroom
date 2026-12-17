import { expect, it, vi } from 'vitest'
import { canRetest, collectPages, newer, percent } from './teaching'
import type { Question, Round, Statistics } from '../api/requests'

it('统计先按同轮次覆盖序号、再按生成时间去重，长序号不丢精度', () => {
  const stats = {roundId:'a',throughSeq:'9007199254740992'} as Statistics
  expect(newer(stats,stats)).toBe(false)
  const first = {...stats,generatedAt:'2026-12-17T10:00:00.000Z'}
  const second = {...stats,generatedAt:'2026-12-17T10:00:00.100Z'}
  expect(newer(first,second)).toBe(true)
  expect(newer(second,first)).toBe(false)
  expect(newer(stats,{...stats,throughSeq:'9007199254740991'})).toBe(false)
  expect(newer(stats,{...stats,throughSeq:'9007199254740993'})).toBe(true)
  expect(newer(stats,{...stats,roundId:'b',throughSeq:'9007199254740994'})).toBe(false)
})

it('没有共同样本和零正确率分开显示', () => {
  expect(percent(null)).toBe('—')
  expect(percent(0)).toBe('0%')
  expect(percent(.6)).toBe('60%')
})

it('二测要求已公布、同知识点、未归档且本课未使用', () => {
  const source = {state:'REVEALED',questionId:'q1',knowledgePointId:'p'} as Round
  const q = {questionId:'q2',archived:false,question:{knowledgePointId:'p'}} as Question
  expect(canRetest(source,q,[source])).toBe(true)
  expect(canRetest({...source,state:'CLOSED'},q,[])).toBe(false)
  expect(canRetest({...source,knowledgePointId:'other'},q,[])).toBe(false)
  expect(canRetest(source,{...q,archived:true},[])).toBe(false)
  expect(canRetest(source,q,[{...source,questionId:'q2'}])).toBe(false)
})

it('题库和轮次翻到末页，防止重复游标死循环', async () => {
  const read = vi.fn().mockResolvedValueOnce({items:[1],nextCursor:'2'})
    .mockResolvedValueOnce({items:[2],nextCursor:null})
  expect(await collectPages(read)).toEqual([1,2])
  expect(read).toHaveBeenLastCalledWith('2')
  await expect(collectPages(async()=>({items:[],nextCursor:'same'}))).rejects.toThrow('重复')
})
