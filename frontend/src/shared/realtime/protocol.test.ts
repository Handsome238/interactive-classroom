import { describe, it, expect } from 'vitest'
import { applyBatch } from './protocol'
describe('事件扫描游标', () => {
  it('没有可见事件仍推进扫描上界', () => { expect(applyBatch('40', { fromSeq: '40', throughSeq: '43', headSeq: '43', events: [] }, () => {})).toBe('43') })
  it('超过 Number 安全范围仍精确处理', () => { expect(applyBatch('9007199254740992', { fromSeq: '9007199254740992', throughSeq: '9007199254740993', headSeq: '9007199254740993', events: [] }, () => {})).toBe('9007199254740993') })
  it('缺失区间拒绝推进', () => { expect(() => applyBatch('40', { fromSeq: '42', throughSeq: '43', headSeq: '43', events: [] }, () => {})).toThrow('缺失') })
  it('状态变更失败不得确认批次', () => { expect(() => applyBatch('40', { fromSeq: '40', throughSeq: '43', headSeq: '43', events: [] }, () => { throw Error('reducer failure') })).toThrow('reducer failure') })
})
