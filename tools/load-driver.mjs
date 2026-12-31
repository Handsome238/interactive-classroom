#!/usr/bin/env node
// 基础负载驱动（connections 场景）：N 名学生登录 → 凭加入码加入课堂 → 建立真实 WebSocket → 心跳保活。
//
// 加 --rounds N 时复用在线学生会话，每轮并发答题，并由一名学生举手。
//   node tools/load-driver.mjs --students 5 --rounds 2
//
// 用法（仓库根目录）：
//   node tools/load-driver.mjs --students 200
//   node tools/load-driver.mjs --students 20 --hold 30 --base https://localhost:8443
//
// 证据写入 artifacts/load/<时间戳>-connections.json（artifacts/ 已被忽略）。
// 计时使用同一进程的单调时钟 performance.now()，符合「同一测量控制器」口径。
process.env.NODE_TLS_REJECT_UNAUTHORIZED = '0' // 本地自签证书；仅用于压测驱动

import { randomUUID } from 'node:crypto'
import { readFileSync, writeFileSync, mkdirSync, existsSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..')
const argv = process.argv.slice(2)
const option = (name, fallback) => {
  const index = argv.indexOf('--' + name)
  return index >= 0 && argv[index + 1] ? argv[index + 1] : fallback
}

const config = {
  students: Number(option('students', 200)),
  concurrency: Number(option('concurrency', 50)),
  hold: Number(option('hold', 15)),
  rounds: Number(option('rounds', 0)),
  base: option('base', 'https://localhost:8443').replace(/\/$/, ''),
  timeoutMs: Number(option('timeout', 20)) * 1000
}
const wsUrl = config.base.replace(/^http/, 'ws') + '/ws/v1'

const sleep = ms => new Promise(done => setTimeout(done, ms))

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

/** 百分位口径与计划书一致：升序第 ceil(p×N) 个样本。 */
function percentile(values, p) {
  if (values.length === 0) return null
  const sorted = [...values].sort((a, b) => a - b)
  const index = Math.ceil(p * sorted.length) - 1
  return sorted[Math.max(0, Math.min(index, sorted.length - 1))]
}

function round(value) {
  return value === null ? null : Math.round(value * 10) / 10
}

/** 一个登录会话：自己维护 Cookie 与轮换后的 CSRF 令牌。 */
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

  async call(method, path, { body, headers = {}, timeoutMs = config.timeoutMs } = {}) {
    const requestHeaders = { Accept: 'application/json', ...headers }
    if (this.cookies.size > 0) requestHeaders.Cookie = this.cookieHeader()
    if (this.csrf) requestHeaders['X-CSRF-Token'] = this.csrf
    let payload
    if (body !== undefined) {
      payload = JSON.stringify(body)
      requestHeaders['Content-Type'] = 'application/json'
    }
    const controller = new AbortController()
    const timer = setTimeout(() => controller.abort(), timeoutMs)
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
    if (response.status !== 200) {
      throw new Error(`登录失败 HTTP ${response.status} ${response.text.slice(0, 120)}`)
    }
    this.csrf = response.json.data.csrfToken ?? this.csrf
    return response.json.data
  }

  async createRoom(title, capacity) {
    const response = await this.call('POST', '/api/v1/rooms', {
      body: { title, capacity },
      headers: { 'Idempotency-Key': randomUUID() }
    })
    if (response.status !== 201 && response.status !== 200) {
      throw new Error(`创建课堂失败 HTTP ${response.status} ${response.text.slice(0, 200)}`)
    }
    return response.json.data
  }

  async joinRoom(joinCode) {
    const response = await this.call('POST', '/api/v1/memberships', {
      body: { joinCode },
      headers: { 'Idempotency-Key': randomUUID() }
    })
    if (response.status !== 200 && response.status !== 201) {
      throw new Error(`加入课堂失败 HTTP ${response.status} ${response.text.slice(0, 160)}`)
    }
    return response.json.data
  }
}

/** 建立 WebSocket；返回握手耗时与套接字。Node 24 的 WebSocket 支持自定义请求头。
 *  握手必须带 Origin（服务端按 APP_ALLOWED_ORIGINS 校验同源）与 SID Cookie。 */
function openSocket(cookie, timeoutMs) {
  return new Promise((resolve, reject) => {
    const started = performance.now()
    const socket = new WebSocket(wsUrl, { headers: { Cookie: cookie, Origin: config.base } })
    let settled = false
    const timer = setTimeout(() => {
      if (settled) return
      settled = true
      try { socket.close() } catch { /* 忽略关闭异常 */ }
      reject(new Error('WebSocket 握手超时'))
    }, timeoutMs)
    socket.addEventListener('open', () => {
      if (settled) return
      settled = true
      clearTimeout(timer)
      resolve({ socket, openMs: performance.now() - started })
    }, { once: true })
    socket.addEventListener('error', () => {
      if (settled) return
      settled = true
      clearTimeout(timer)
      reject(new Error('WebSocket 握手失败'))
    }, { once: true })
  })
}

async function mapLimit(items, limit, worker) {
  const results = new Array(items.length)
  let cursor = 0
  const runners = Array.from({ length: Math.max(1, Math.min(limit, items.length)) }, async () => {
    while (true) {
      const index = cursor++
      if (index >= items.length) return
      results[index] = await worker(items[index], index)
    }
  })
  await Promise.all(runners)
  return results
}

async function main() {
  const env = loadEnv()
  if (!Number.isInteger(config.concurrency) || config.concurrency < 1 || !Number.isFinite(config.timeoutMs) || config.timeoutMs <= 0) {
    throw new Error('--concurrency 和 --timeout 必须大于零，并发数须为整数')
  }
  if (!Number.isInteger(config.rounds) || config.rounds < 0) throw new Error('--rounds 需要非负整数')
  if (!Number.isInteger(config.students) || config.students < 1) throw new Error('--students 至少为 1')
  if (config.students > 200) {
    console.warn(`课堂容量上限为 200，已把学生数从 ${config.students} 收敛到 200`)
    config.students = 200
  }

  console.log(`目标：${config.base}`)
  const scenario = config.rounds ? `作答 ${config.rounds} 轮` : `保活 ${config.hold}s`
  console.log(`学生数：${config.students}  登录并发：${config.concurrency}  ${scenario}\n`)

  const teacher = new Session(config.base)
  await teacher.login('teacher01', env.SEED_TEACHER_PASSWORD)
  const room = await teacher.createRoom(`压测课堂 ${new Date().toISOString().slice(11, 19)}`, config.students)
  console.log(`课堂已创建：${room.roomId}  加入码 ${room.joinCode}`)

  const sockets = []
  const records = await mapLimit(
    Array.from({ length: config.students }, (_, index) => index + 1),
    config.concurrency,
    async index => {
      const username = `student${String(index).padStart(2, '0')}`
      const record = {
        username, loginMs: null, joinMs: null, wsMs: null, messages: 0, pongs: 0,
        subscribed: false, closedCode: null, closedReason: null, error: null,
        // 异常断线时刻：只在非脚本主动关闭时记录，用于「持续在线」逐会话报告。
        disconnectedAt: null, closeExpected: false
      }
      const session = new Session(config.base)
      try {
        let started = performance.now()
        await session.login(username, env.SEED_STUDENT_PASSWORD)
        record.loginMs = performance.now() - started

        started = performance.now()
        await session.joinRoom(room.joinCode)
        record.joinMs = performance.now() - started

        const { socket, openMs } = await openSocket(session.cookieHeader(), config.timeoutMs)
        record.wsMs = openMs
        socket.addEventListener('message', event => {
          record.messages++
          let frame = null
          try {
            frame = JSON.parse(event.data)
          } catch {
            return // 非 JSON 帧不影响计数
          }
          if (frame.type === 'subscribed') record.subscribed = true
          if (frame.type === 'pong') {
            record.pongs++
            return
          }
          // 真实客户端必须逐批确认：未确认批次累计到 32 个时服务端会以 4408 关闭连接。
          if (frame.type === 'events.batch' && frame.payload?.throughSeq) {
            socket.send(JSON.stringify({
              v: 1, type: 'ack', msgId: randomUUID(), replyTo: null,
              roomId: frame.roomId ?? room.roomId, sentAt: new Date().toISOString(),
              payload: { throughSeq: frame.payload.throughSeq }
            }))
          }
        })
        socket.addEventListener('close', event => {
          record.closedCode = event.code
          record.closedReason = event.reason
          // 主动关闭（脚本结束）记为正常收尾，不算掉线。
          if (!record.closeExpected && record.disconnectedAt === null) {
            record.disconnectedAt = new Date().toISOString()
          }
        })
        // 订阅课堂事件：安装初始游标 0，服务端随即开始按批次推送。
        socket.send(JSON.stringify({
          v: 1, type: 'subscribe', msgId: randomUUID(), replyTo: null,
          roomId: room.roomId, sentAt: new Date().toISOString(), payload: { afterSeq: '0' }
        }))
        sockets.push({ socket, record, session })
      } catch (error) {
        record.error = error.message
      }
      return record
    }
  )

  const connected = records.filter(record => record.error === null)
  console.log(`登录/加入/建连完成：${connected.length}/${config.students}`)

  if (config.rounds) {
    const { runAnswerLoad } = await import('./answer-load.mjs')
    const heartbeat = setInterval(() => {
      for (const { socket } of sockets) {
        if (socket.readyState === 1) socket.send(JSON.stringify({
          v: 1, type: 'ping', msgId: randomUUID(), replyTo: null, roomId: room.roomId,
          sentAt: new Date().toISOString(), payload: { clientSendMs: Date.now() }
        }))
      }
    }, 5000)
    try {
      const until = performance.now() + config.timeoutMs
      while (sockets.some(s => !s.record.subscribed) && performance.now() < until) await sleep(50)
      if (connected.length !== config.students || sockets.some(s => !s.record.subscribed)) {
        throw new Error('学生未全部订阅成功，取消作答测试')
      }
      await runAnswerLoad({ root, config, teacher, sockets, room, metric })
    } finally {
      clearInterval(heartbeat)
      // 主动关闭前先把逐会话记录落盘：关闭回调会把 closedCode 写成 1005，
      // 不能把脚本自己的收尾算成掉线（「持续在线」验收项要逐会话数据）。
      const sessionsFile = writeSessions(root, room.roomId, config, records)
      console.log(`逐会话记录：${sessionsFile}`)
      for (const { socket, record } of sockets) {
        record.closeExpected = true
        socket.close()
      }
    }
    return
  }

  // 保活：每 5 秒一次 ping，与服务端心跳周期一致。
  const holdDeadline = Date.now() + config.hold * 1000
  while (Date.now() < holdDeadline) {
    for (const { socket, record } of sockets) {
      if (socket.readyState === 1) {
        socket.send(JSON.stringify({
          v: 1, type: 'ping', msgId: randomUUID(), replyTo: null, roomId: room.roomId,
          sentAt: new Date().toISOString(), payload: { clientSendMs: Date.now() }
        }))
      } else if (record.closedCode === null) {
        record.closedCode = socket.readyState === 3 ? -1 : null
      }
    }
    await sleep(5000)
  }

  const dropped = sockets.filter(({ record }) => record.closedCode !== null).length
  console.log(`保活结束：断线 ${dropped} 条，存活 ${sockets.length - dropped} 条\n`)

  for (const { socket, record } of sockets) {
    record.closeExpected = true
    try { socket.close() } catch { /* 已关闭 */ }
  }

  const summary = {
    target: config.base,
    students: config.students,
    concurrency: config.concurrency,
    holdSeconds: config.hold,
    roomId: room.roomId,
    joined: connected.length,
    droppedDuringHold: dropped,
    login: metric(records.map(record => record.loginMs)),
    join: metric(records.map(record => record.joinMs)),
    websocket: metric(records.map(record => record.wsMs)),
    serverFrames: records.reduce((sum, record) => sum + record.messages, 0),
    pongs: records.reduce((sum, record) => sum + record.pongs, 0),
    failures: records.filter(record => record.error).map(record => ({ username: record.username, error: record.error })).slice(0, 20)
  }

  console.log('阶段           样本   P50      P95      P99      最大')
  for (const [label, value] of [['登录', summary.login], ['加入课堂', summary.join], ['WS 建连', summary.websocket]]) {
    console.log([
      label.padEnd(14),
      String(value.count).padStart(5),
      String(round(value.p50) ?? '-').padStart(8),
      String(round(value.p95) ?? '-').padStart(8),
      String(round(value.p99) ?? '-').padStart(8),
      String(round(value.max) ?? '-').padStart(8)
    ].join(''))
  }
  console.log(`\n服务端推送帧合计 ${summary.serverFrames}，pong ${summary.pongs}`)
  if (summary.failures.length > 0) {
    console.log(`\n失败样本（前 ${summary.failures.length} 条）：`)
    for (const failure of summary.failures) console.log(`  ${failure.username}: ${failure.error}`)
  }

  const dir = resolve(root, 'artifacts', 'load')
  mkdirSync(dir, { recursive: true })
  const stamp = new Date().toISOString().replace(/[:.]/g, '-')
  const file = resolve(dir, `${stamp}-connections.json`)
  writeFileSync(file, JSON.stringify({ summary, records }, null, 2), 'utf8')
  console.log(`\n证据：${file}`)
}

function writeSessions(root, roomId, config, records) {
  const dir = resolve(root, 'artifacts', 'load')
  mkdirSync(dir, { recursive: true })
  const stamp = new Date().toISOString().replace(/[:.]/g, '-')
  const file = resolve(dir, `${stamp}-sessions.json`)
  writeFileSync(file, JSON.stringify({
    roomId,
    students: config.students,
    rounds: config.rounds,
    recordedAt: new Date().toISOString(),
    records: records.map(record => ({
      username: record.username,
      subscribed: record.subscribed,
      pongs: record.pongs,
      messages: record.messages,
      wsMs: record.wsMs,
      closedCode: record.closedCode,
      closedReason: record.closedReason,
      disconnectedAt: record.disconnectedAt,
      error: record.error
    }))
  }, null, 2), 'utf8')
  return file
}

function metric(values) {
  const present = values.filter(value => typeof value === 'number')
  return {
    count: present.length,
    p50: percentile(present, 0.50),
    p95: percentile(present, 0.95),
    p99: percentile(present, 0.99),
    max: present.length ? Math.max(...present) : null
  }
}

main().catch(error => {
  console.error('压测失败：' + error.message)
  process.exit(1)
})
