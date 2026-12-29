// 轮次列表与每个轮次的答案各有自己的游标。缺页时不能用已读部分判定通过。
async function* pages(session, path) {
  const seen = new Set()
  let cursor = null
  do {
    const query = new URLSearchParams({ limit: '100' })
    if (cursor) query.set('cursor', cursor)
    const response = await session.get(path + '?' + query)
    const page = response.json?.data
    if (response.status !== 200 || !Array.isArray(page?.items)) {
      throw new Error(`${path} 第 ${seen.size + 1} 页读取失败，HTTP ${response.status}`)
    }
    yield* page.items
    cursor = page.nextCursor
    if (cursor !== null && (typeof cursor !== 'string' || !cursor || seen.has(cursor))) {
      throw new Error(path + ' 分页游标无效或重复')
    }
    seen.add(cursor)
  } while (cursor !== null)
}

export async function listAnswers(session, roomId) {
  const base = '/api/v1/rooms/' + roomId + '/rounds'
  const answers = []
  const rounds = new Set()
  for await (const { roundId } of pages(session, base)) {
    if (!roundId || rounds.has(roundId)) throw new Error('轮次 ID 缺失或重复')
    rounds.add(roundId)
    for await (const { answer } of pages(session, base + '/' + roundId + '/answers')) {
      if (answer?.roundId !== roundId) throw new Error('作答轮次不匹配 ' + roundId)
      answers.push(answer)
    }
  }
  return { rounds: rounds.size, answers }
}

// 一份成功回执可因重试收到多次。数据库、教师明细和作答事件必须各有且仅有一条。
export function compareAnswers(expected, actual, allowReplays = false) {
  const duplicates = [], mismatched = []
  function index(rows, source) {
    const map = new Map()
    for (const row of rows) {
      const { answerId, roundId, roomSeq } = row
      if (!answerId || !roundId || typeof roomSeq !== 'string' || !/^\d+$/.test(roomSeq)) {
        throw new Error(source + ' 缺少有效的 answerId、roundId 或 roomSeq')
      }
      if (map.has(answerId)) {
        duplicates.push({ source, answerId })
        const first = map.get(answerId)
        if (first.roundId !== roundId || first.roomSeq !== roomSeq) mismatched.push(answerId)
      } else map.set(answerId, row)
    }
    return map
  }
  const before = index(expected, 'expected')
  const after = index(actual, 'actual')
  const missing = [], extra = []
  for (const [id, row] of before) {
    const found = after.get(id)
    if (!found) missing.push(id)
    else if (row.roomSeq !== found.roomSeq || row.roundId !== found.roundId) mismatched.push(id)
  }
  for (const id of after.keys()) if (!before.has(id)) extra.push(id)
  const ok = !missing.length && !extra.length && !mismatched.length &&
    duplicates.every(item => allowReplays && item.source === 'expected')
  return { ok, expected: before.size, actual: after.size, missing, extra, duplicates, mismatched }
}
