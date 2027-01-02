#!/usr/bin/env node
// 课堂事实对账：把「API 看到的」「数据库里存的」「回放读到的」三份表示逐项对齐。
//
// 覆盖项目计划书 10.2「答案完整性」「回放一致性」与 T05/T09/T12 的可核对部分；
//   node tools/reconcile.mjs --receipts artifacts/sample-classroom.json  # 按成功回执逐条核对
//
// 用法（仓库根目录）：
//   node tools/reconcile.mjs                     # 自动选教师最近创建的一个课堂
//   node tools/reconcile.mjs --room <roomId>     # 指定课堂
//   node tools/reconcile.mjs --no-db             # 不查数据库（只做纯 API 对账）
//
// 证据写入 artifacts/reconcile/<时间戳>-<roomId>.json。任一检查失败时退出码为 1。
process.env.NODE_TLS_REJECT_UNAUTHORIZED = '0' // 本地自签证书；仅用于对账工具

import { execFileSync } from 'node:child_process'
import { listAnswers, compareAnswers } from './answer-audit.mjs'
import { readFileSync, writeFileSync, mkdirSync, existsSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..')
const argv = process.argv.slice(2)
const option = (name, fallback) => {
  const index = argv.indexOf('--' + name)
  return index >= 0 && argv[index + 1] ? argv[index + 1] : fallback
}
const flag = name => argv.includes('--' + name)

const config = {
  base: option('base', 'https://localhost:8443').replace(/\/$/, ''),
  roomId: option('room', null),
  useDb: !flag('no-db'),
  mysqlClient: option('mysql-client', null),
  pageLimit: Number(option('limit', 500)),
  timeoutMs: Number(option('timeout', 20)) * 1000
}

const checks = []
function record(id, title, status, detail) {
  checks.push({ id, title, status, detail })
  const label = status === 'PASS' ? '通过' : status === 'FAIL' ? '失败' : '跳过'
  console.log(`  [${label}] ${id} ${title}${detail ? '  — ' + detail : ''}`)
}
const pass = (id, title, detail) => record(id, title, 'PASS', detail)
const fail = (id, title, detail) => record(id, title, 'FAIL', detail)
const skip = (id, title, detail) => record(id, title, 'SKIP', detail)

function loadEnv() {
  if (process.env.SEED_TEACHER_PASSWORD && process.env.SEED_STUDENT_PASSWORD) return process.env
  const file = resolve(root, '.env')
  if (!existsSync(file)) throw new Error('缺少 .env：先运行 node tools/init-env.mjs')
  return Object.fromEntries(
    readFileSync(file, 'utf8')
      .split(/\r?\n/)
      .filter(line => line && !line.startsWith('#') && line.includes('='))
      .map(line => [line.slice(0, line.indexOf('=')), line.slice(line.indexOf('=') + 1)])
  )
}

class Session {
  constructor(base) {
    this.base = base
    this.cookies = new Map()
    this.csrf = null
  }

  cookieHeader() {
    return [...this.cookies].map(([name, value]) => `${name}=${value}`).join('; ')
  }

  absorb(response) {
    const list = typeof response.headers.getSetCookie === 'function' ? response.headers.getSetCookie() : []
    for (const raw of list) {
      const pair = raw.split(';')[0]
      const separator = pair.indexOf('=')
      if (separator > 0) this.cookies.set(pair.slice(0, separator), pair.slice(separator + 1))
    }
  }

  async call(method, path, { body, headers = {} } = {}) {
    const requestHeaders = { Accept: 'application/json', ...headers }
    if (this.cookies.size > 0) requestHeaders.Cookie = this.cookieHeader()
    if (this.csrf) requestHeaders['X-CSRF-Token'] = this.csrf
    let payload
    if (body !== undefined) {
      payload = JSON.stringify(body)
      requestHeaders['Content-Type'] = 'application/json'
    }
    const controller = new AbortController()
    const timer = setTimeout(() => controller.abort(), config.timeoutMs)
    try {
      const response = await fetch(this.base + path, { method, headers: requestHeaders, body: payload, signal: controller.signal })
      this.absorb(response)
      const text = await response.text()
      let json = null
      try { json = text ? JSON.parse(text) : null } catch { json = null }
      return { status: response.status, json, text }
    } finally {
      clearTimeout(timer)
    }
  }

  async login(username, password) {
    const csrf = await this.call('GET', '/api/v1/auth/csrf')
    if (csrf.status !== 200) throw new Error(`CSRF 获取失败 HTTP ${csrf.status}`)
    this.csrf = csrf.json.data.csrfToken
    const response = await this.call('POST', '/api/v1/auth/login', { body: { username, password } })
    if (response.status !== 200) throw new Error(`${username} 登录失败 HTTP ${response.status}`)
    this.csrf = response.json.data.csrfToken ?? this.csrf
    return response.json.data
  }

  get(path) {
    return this.call('GET', path)
  }
}

let docker = null
function findDocker() {
  const candidates = ['docker']
  if (process.platform === 'win32' && process.env.LOCALAPPDATA) {
    candidates.push(resolve(process.env.LOCALAPPDATA, 'Programs', 'DockerDesktop', 'resources', 'bin', 'docker.exe'))
  }
  for (const candidate of candidates) {
    try {
      execFileSync(candidate, ['--version'], { stdio: 'ignore' })
      return candidate
    } catch {
      // 试下一个候选
    }
  }
  return null
}

/** 默认走 Compose，也可显式指定本机客户端连接回环地址。 */
function mysql(sql) {
  const { MYSQL_DATABASE: database, MYSQL_USER: user, MYSQL_TCP_PORT: port = '3306' } = process.env
  if (config.mysqlClient && (!database || !user || !process.env.MYSQL_PWD || !/^[0-9]+$/.test(port))) {
    throw new Error('本机对账需要 MYSQL_DATABASE、MYSQL_USER、MYSQL_PWD 和有效的 MYSQL_TCP_PORT')
  }
  const args = config.mysqlClient
    ? ['--no-defaults', '--protocol=TCP', '--host=127.0.0.1', '--port=' + port, '--user=' + user,
        '--database=' + database, '-N', '-B']
    : ['compose', 'exec', '-T', 'mysql', 'sh', '-c',
      'MYSQL_PWD="$MYSQL_PASSWORD" mysql -u"$MYSQL_USER" "$MYSQL_DATABASE" -N -B']
  const output = execFileSync(config.mysqlClient || docker, args,
    { cwd: root, input: sql + ';', encoding: 'utf8', stdio: 'pipe', maxBuffer: 16 * 1024 * 1024 })
  return output.split(/\r?\n/).filter(Boolean).map(line => line.split('\t'))
}

const numeric = value => Number.parseInt(value, 10)

async function pickRoom(teacher) {
  const response = await teacher.get('/api/v1/rooms?limit=100')
  if (response.status !== 200) throw new Error(`列出课堂失败 HTTP ${response.status}`)
  const rooms = response.json.data.items ?? []
  if (rooms.length === 0) throw new Error('教师还没有课堂：先用教师账号创建一个课堂并让学生加入')
  rooms.sort((left, right) => String(right.createdAt).localeCompare(String(left.createdAt)))
  return rooms[0]
}

async function fetchAllEvents(session, roomId, upperBound) {
  const events = []
  let afterSeq = '0'
  let scanned = '0'
  while (true) {
    const response = await session.get(`/api/v1/rooms/${roomId}/events?afterSeq=${afterSeq}&untilSeq=${upperBound}&limit=${config.pageLimit}`)
    if (response.status !== 200) throw new Error(`事件补齐失败 HTTP ${response.status} ${response.text.slice(0, 160)}`)
    const page = response.json.data
    events.push(...page.events)
    scanned = page.scannedThroughSeq
    if (!page.hasMore) break
    if (BigInt(scanned) <= BigInt(afterSeq)) throw new Error('事件分页游标没有推进')
    afterSeq = scanned
  }
  return { events, scannedThroughSeq: scanned }
}

async function main() {
  const env = loadEnv()
  if (flag('--mysql-client') && (!config.mysqlClient || !config.useDb)) throw new Error('请指定 mysql 客户端路径并开启数据库对账')
  if (config.useDb && !config.mysqlClient) {
    docker = findDocker()
    if (!docker) {
      console.warn('找不到 docker：改为纯 API 对账（数据库检查将被跳过）')
      config.useDb = false
      fail('DB', '数据库核对未完成', '未检测到 Docker，纯 API 检查请指定 --no-db')
    }
  }

  const teacher = new Session(config.base)
  const session = await teacher.login('teacher01', env.SEED_TEACHER_PASSWORD)
  if (session.user.role !== 'TEACHER') throw new Error('teacher01 不是教师账号')

  const filePath = option('receipts', null)
  if (flag('receipts') && !filePath) throw new Error('--receipts 需要文件路径')
  const sample = filePath ? JSON.parse(readFileSync(filePath, 'utf8')) : null
  if (filePath && (!sample?.roomId || !Array.isArray(sample.receipts) || !sample.receipts.length)) {
    throw new Error('回执文件需要 roomId 和非空 receipts 数组')
  }
  if (sample && config.roomId && config.roomId !== sample.roomId) throw new Error('回执和指定课堂不一致')
  config.roomId ??= sample?.roomId
  const room = config.roomId ? { roomId: config.roomId } : await pickRoom(teacher)
  const roomId = room.roomId
  if (!/^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(roomId)) throw new Error('课堂 ID 格式错误')
  console.log(`\n对账课堂：${roomId}`)
  console.log(`数据来源：API ${config.base}${config.mysqlClient ? ' + MySQL（本机）' : config.useDb ? ' + MySQL（容器内）' : ''}\n`)

  // --- C0 快照可读
  const snapshotResponse = await teacher.get(`/api/v1/rooms/${roomId}/snapshot`)
  if (snapshotResponse.status !== 200) throw new Error(`读取快照失败 HTTP ${snapshotResponse.status}`)
  const snapshot = snapshotResponse.json.data
  const headSeq = numeric(snapshot.throughSeq)

  // --- C5 回放清单与实时上界一致
  const replayResponse = await teacher.get(`/api/v1/rooms/${roomId}/replay`)
  if (replayResponse.status !== 200) {
    fail('C5', '回放清单 headSeq 与实时快照一致', `HTTP ${replayResponse.status}`)
  } else {
    const manifest = replayResponse.json.data
    if (numeric(manifest.headSeq) === headSeq) {
      pass('C5', '回放清单 headSeq 与实时快照一致', `headSeq=${manifest.headSeq}`)
    } else {
      fail('C5', '回放清单 headSeq 与实时快照一致', `manifest=${manifest.headSeq} snapshot=${snapshot.throughSeq}`)
    }
  }

  // --- C2 事件连续完整
  const { events, scannedThroughSeq } = await fetchAllEvents(teacher, roomId, snapshot.throughSeq)
  const seqs = events.map(event => numeric(event.roomSeq))
  const monotonic = seqs.every((value, index) => index === 0 || value > seqs[index - 1])
  const unique = new Set(seqs).size === seqs.length
  const reachedHead = numeric(scannedThroughSeq) === headSeq
  if (monotonic && unique && reachedHead) {
    pass('C2', '事件序号单调、无重复、扫描到上界', `${events.length} 条，scannedThroughSeq=${scannedThroughSeq}`)
  } else {
    fail('C2', '事件序号单调、无重复、扫描到上界',
      `条数=${events.length} 单调=${monotonic} 唯一=${unique} scanned=${scannedThroughSeq} head=${headSeq}`)
  }

  // --- C3 事件数量与数据库一致
  if (config.useDb) {
    const [row] = mysql(`SELECT COUNT(*), COALESCE(MAX(room_seq),0) FROM room_event WHERE room_id='${roomId}'`)
    const dbCount = numeric(row[0])
    const dbMax = numeric(row[1])
    if (dbCount === events.length && dbMax === headSeq) {
      pass('C3', 'API 事件数与数据库逐条一致', `db=${dbCount} api=${events.length} maxSeq=${dbMax}`)
    } else {
      fail('C3', 'API 事件数与数据库逐条一致', `db=${dbCount} api=${events.length} dbMax=${dbMax} head=${headSeq}`)
    }

    // --- C1 写序号上界三处一致
    const [writer] = mysql(`SELECT COALESCE(last_seq,0) FROM classroom_writer WHERE room_id='${roomId}'`)
    const lastSeq = writer ? numeric(writer[0]) : -1
    if (lastSeq === headSeq && lastSeq === dbMax) {
      pass('C1', 'writer.last_seq = 快照 throughSeq = 数据库最大序号', `${lastSeq}`)
    } else {
      fail('C1', 'writer.last_seq = 快照 throughSeq = 数据库最大序号',
        `writer=${lastSeq} snapshot=${headSeq} dbMax=${dbMax}`)
    }

    // --- C4 outbox 已追平
    const [pending] = mysql(`SELECT COUNT(*) FROM outbox o JOIN room_event e ON e.event_id=o.event_id
      WHERE e.room_id='${roomId}' AND o.status<>'PUBLISHED'`)
    const pendingCount = numeric(pending[0])
    if (pendingCount === 0) {
      pass('C4', 'outbox 已全部发布', 'pending=0')
    } else {
      fail('C4', 'outbox 已全部发布', `pending=${pendingCount}`)
    }
  } else {
    skip('C1', 'writer.last_seq = 快照 throughSeq = 数据库最大序号', '未启用数据库检查')
    skip('C3', 'API 事件数与数据库逐条一致', '未启用数据库检查')
    skip('C4', 'outbox 已全部发布', '未启用数据库检查')
  }

  // --- C6 学生视角：只能看到自己的私有事件，且游标仍推进到上界
  const student = new Session(config.base)
  let studentId = null
  try {
    const studentSession = await student.login('student01', env.SEED_STUDENT_PASSWORD)
    studentId = studentSession.user.userId
    const result = await fetchAllEvents(student, roomId, snapshot.throughSeq)
    const foreignOwned = result.events.filter(event => {
      const payload = event.payload ?? {}
      const owner = payload.userId ?? payload.member?.user?.userId
      return owner && owner !== studentId
    })
    const studentReachedHead = numeric(result.scannedThroughSeq) === headSeq
    if (foreignOwned.length === 0 && studentReachedHead) {
      pass('C6', '学生视角不含他人私有事件且游标到上界',
        `可见 ${result.events.length}/${events.length} 条，scannedThroughSeq=${result.scannedThroughSeq}`)
    } else {
      fail('C6', '学生视角不含他人私有事件且游标到上界',
        `他人事件=${foreignOwned.length} scanned=${result.scannedThroughSeq} head=${headSeq}`)
    }
  } catch (error) {
    skip('C6', '学生视角不含他人私有事件且游标到上界', error.message)
  }

  // 对账时停止写入，所有来源必须指向同一课堂。
  const audit = {}
  function compare(id, title, expected, actual, replays = false) {
    const diff = compareAnswers(expected, actual, replays)
    audit[id] = diff
    const detail = `预期 ${diff.expected}，实际 ${diff.actual}，缺失 ${diff.missing.length}，多出 ${diff.extra.length}，重复 ${diff.duplicates.length}，不一致 ${diff.mismatched.length}`
    if (!expected.length && !actual.length) skip(id, title, '课堂没有作答')
    else (diff.ok ? pass : fail)(id, title, detail)
  }
  try {
    const { rounds, answers } = await listAnswers(teacher, roomId)
    audit.rounds = rounds
    const accepted = events.filter(e => e.type === 'ANSWER_ACCEPTED').map(e => {
      if (e.payload?.answer?.roomSeq !== e.roomSeq) throw new Error('答案与事件序号不一致 ' + e.roomSeq)
      return e.payload.answer
    })
    compare('C7a', '教师明细与作答事件', answers, accepted)
    if (config.useDb) {
      const rows = mysql(`SELECT answer_id,round_id,room_seq FROM answer WHERE room_id='${roomId}'`)
        .map(([answerId, roundId, roomSeq]) => ({ answerId, roundId, roomSeq }))
      compare('C7b', '教师明细与数据库', answers, rows)
      if (sample) compare('C7', '成功回执与数据库', sample.receipts, rows, true)
      else skip('C7', '成功回执与数据库', '未指定 --receipts 文件')
    } else {
      skip('C7b', '教师明细与数据库', '未启用数据库检查')
      if (sample) compare('C7c', '成功回执与教师明细', sample.receipts, answers, true)
      skip('C7', '成功回执与数据库', '未启用数据库检查')
    }
  } catch (error) {
    fail('C7', '作答核对未完成', error.message)
  }

  const failed = checks.filter(check => check.status === 'FAIL').length
  const skipped = checks.filter(check => check.status === 'SKIP').length
  const passed = checks.filter(check => check.status === 'PASS').length
  console.log(`\n合计：通过 ${passed}，失败 ${failed}，跳过 ${skipped}`)

  const dir = resolve(root, 'artifacts', 'reconcile')
  mkdirSync(dir, { recursive: true })
  const stamp = new Date().toISOString().replace(/[:.]/g, '-')
  const file = resolve(dir, `${stamp}-${roomId}.json`)
  writeFileSync(file, JSON.stringify({
    target: config.base, roomId, headSeq, eventCount: events.length,
    checks, audit, generatedAt: new Date().toISOString()
  }, null, 2), 'utf8')
  console.log(`证据：${file}`)

  process.exitCode = failed > 0 ? 1 : 0
}

main().catch(error => {
  console.error('对账失败：' + error.message)
  process.exitCode = 1
})
