/**
 * C 模块双实例实时验收脚本（Node 24 原生 HTTP + WebSocket，零第三方依赖）。
 * 覆盖：WS 来源与未认证拦截、跨实例 Outbox->RabbitMQ->WS 推送与权限裁剪、
 * 跨实例在线通知（C-02 含多连接保护）、跨实例踢人 4403 撤权、
 * A+C+G 回放链路（API-42/43 -> API-41）、以及跨实例登出 4401 撤权。
 */
import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import { readFileSync } from 'node:fs'
import http from 'node:http'
import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

function parseArgs(argv) {
  const args = {
    portA: 18080,
    portB: 18082,
    envFile: resolve(fileURLToPath(new URL('..', import.meta.url)), '.env')
  }
  for (let i = 0; i < argv.length; i++) {
    if (argv[i] === '--port-a') args.portA = Number(argv[++i])
    else if (argv[i] === '--port-b') args.portB = Number(argv[++i])
    else if (argv[i] === '--env-file') args.envFile = resolve(argv[++i])
  }
  return args
}

function loadEnv(file) {
  const env = {}
  for (const raw of readFileSync(file, 'utf8').replace(/^\uFEFF/, '').split(/\r?\n/)) {
    const line = raw.trim()
    if (!line || line.startsWith('#') || !line.includes('=')) continue
    const idx = line.indexOf('=')
    env[line.slice(0, idx)] = line.slice(idx + 1)
  }
  return env
}

const sleep = ms => new Promise(resolvePromise => setTimeout(resolvePromise, ms))

class HttpClient {
  constructor(origin) {
    this.origin = origin
    this.cookie = null
    this.csrf = null
    this.lastHeaders = {}
  }

  request(port, method, path, { body = null, key = null, expected = 200 } = {}) {
    return new Promise((resolvePromise, reject) => {
      const headers = { Origin: this.origin, Accept: 'application/json' }
      if (this.cookie) headers.Cookie = this.cookie
      if (method !== 'GET' && this.csrf) headers['X-CSRF-Token'] = this.csrf
      if (key) headers['Idempotency-Key'] = String(key)
      let payload = null
      if (body !== null) {
        payload = Buffer.from(JSON.stringify(body), 'utf8')
        headers['Content-Type'] = 'application/json'
        headers['Content-Length'] = String(payload.length)
      }
      const req = http.request({ hostname: '127.0.0.1', port, path: '/api/v1' + path, method, headers, timeout: 15000 }, res => {
        const chunks = []
        res.on('data', chunk => chunks.push(chunk))
        res.on('end', () => {
          const text = Buffer.concat(chunks).toString('utf8')
          let content
          try {
            content = JSON.parse(text)
          } catch (error) {
            reject(new Error(`${method} ${path}: non-JSON HTTP ${res.statusCode}`))
            return
          }
          this.lastHeaders = Object.fromEntries(Object.entries(res.headers).map(([k, v]) => [k.toLowerCase(), v]))
          const setCookies = res.headers['set-cookie'] ?? []
          for (const rawCookie of setCookies) {
            const match = /^SID=([^;]*)/.exec(rawCookie)
            if (match) this.cookie = match[1] ? 'SID=' + match[1] : null
          }
          const allowed = Array.isArray(expected) ? expected : [expected]
          if (!allowed.includes(res.statusCode)) {
            reject(new Error(`${method} ${path}: expected HTTP ${allowed.join('/')}, got ${res.statusCode}, code=${content?.code}`))
            return
          }
          if (res.statusCode < 300) {
            assert.equal(content.code, 'OK', `${method} ${path}: envelope code`)
            assert.ok(content.requestId && content.serverTime, `${method} ${path}: envelope metadata`)
            resolvePromise({ status: res.statusCode, data: content.data, raw: content })
          } else {
            resolvePromise({ status: res.statusCode, data: null, raw: content })
          }
        })
      })
      req.on('timeout', () => req.destroy(new Error(`${method} ${path}: request timeout`)))
      req.on('error', reject)
      if (payload) req.write(payload)
      req.end()
    })
  }

  async login(firstPort, secondPort, username, password) {
    this.csrf = (await this.request(firstPort, 'GET', '/auth/csrf')).data.csrfToken
    const session = (await this.request(secondPort, 'POST', '/auth/login', { body: { username, password } })).data
    this.csrf = session.csrfToken
    return session.user
  }

  async joinRoom(port, joinCode) {
    const key = randomUUID()
    let res = await this.request(port, 'POST', '/memberships', { body: { joinCode }, key, expected: [200, 429] })
    if (res.status === 429) {
      // 若刚跑完 smoke-classroom.py，student01 的 60 秒加入配额处于冷却期；按 Retry-After 等待后用原幂等键重试。
      assert.equal(res.raw?.code, 'RATE_LIMITED', 'expected RATE_LIMITED on 429')
      const waitSeconds = Math.min(65, Math.max(1, Number(this.lastHeaders['retry-after'] ?? 60)))
      console.log(`INFO: join quota active from prior smoke; waiting ${waitSeconds + 1}s before retrying with same Idempotency-Key`)
      await sleep((waitSeconds + 1) * 1000)
      res = await this.request(port, 'POST', '/memberships', { body: { joinCode }, key, expected: 200 })
    }
    return res.data
  }
}

class WsClient {
  constructor(port, origin, cookie) {
    const headers = {}
    if (origin) headers.Origin = origin
    if (cookie) headers.Cookie = cookie
    this.queue = []
    this.waiters = []
    this.closed = null
    this.ws = new WebSocket(`ws://127.0.0.1:${port}/ws/v1`, { headers })
    this.openPromise = new Promise((resolvePromise, reject) => {
      this.ws.addEventListener('open', () => resolvePromise(), { once: true })
      this.ws.addEventListener('error', () => reject(new Error(`WS handshake/connect failed on port ${port}`)), { once: true })
    })
    this.closePromise = new Promise(resolvePromise => {
      this.ws.addEventListener('close', event => {
        this.closed = { code: event.code, reason: event.reason }
        resolvePromise(this.closed)
      }, { once: true })
    })
    this.ws.addEventListener('message', event => {
      const parsed = JSON.parse(String(event.data))
      for (let i = 0; i < this.waiters.length; i++) {
        if (this.waiters[i].predicate(parsed)) {
          const waiter = this.waiters.splice(i, 1)[0]
          clearTimeout(waiter.timer)
          waiter.resolve(parsed)
          return
        }
      }
      this.queue.push(parsed)
    })
  }

  async open(timeoutMs = 10000) {
    let timer
    try {
      await Promise.race([
        this.openPromise,
        new Promise((_, reject) => { timer = setTimeout(() => reject(new Error('WS open timeout')), timeoutMs) })
      ])
    } finally {
      clearTimeout(timer)
    }
  }

  sendCommand(type, roomId, payload) {
    const msgId = randomUUID()
    this.ws.send(JSON.stringify({
      v: 1,
      type,
      msgId,
      replyTo: null,
      roomId: roomId ?? null,
      sentAt: new Date().toISOString(),
      payload
    }))
    return msgId
  }

  waitFor(predicate, label, timeoutMs = 15000) {
    const idx = this.queue.findIndex(predicate)
    if (idx >= 0) return Promise.resolve(this.queue.splice(idx, 1)[0])
    return new Promise((resolvePromise, reject) => {
      const waiter = { predicate, resolve: resolvePromise, timer: null }
      waiter.timer = setTimeout(() => {
        const pos = this.waiters.indexOf(waiter)
        if (pos >= 0) this.waiters.splice(pos, 1)
        const seen = this.queue.map(m => m.type).join(', ') || '(none)'
        reject(new Error(`WS timeout waiting for ${label}; buffered=${seen}; closed=${JSON.stringify(this.closed)}`))
      }, timeoutMs)
      this.waiters.push(waiter)
    })
  }

  async expectNoMessage(predicate, durationMs = 500, label = 'unexpected message') {
    const existing = this.queue.find(predicate)
    assert.equal(existing, undefined, `Unexpected buffered message (${label}): ${JSON.stringify(existing)}`)
    await sleep(durationMs)
    const arrived = this.queue.find(predicate)
    assert.equal(arrived, undefined, `Unexpected message arrived (${label}): ${JSON.stringify(arrived)}`)
  }

  async waitForClose(timeoutMs = 10000) {
    let timer
    try {
      return await Promise.race([
        this.closePromise,
        new Promise((_, reject) => { timer = setTimeout(() => reject(new Error('WS close timeout')), timeoutMs) })
      ])
    } finally {
      clearTimeout(timer)
    }
  }

  async closeCleanly() {
    if (!this.closed && this.ws.readyState === WebSocket.OPEN) {
      this.ws.close(1000, 'smoke-done')
    }
    await this.waitForClose(5000).catch(() => {})
  }
}

async function expectHandshakeRejected(port, origin, cookie, label) {
  const client = new WsClient(port, origin, cookie)
  let opened = false
  try {
    await client.open(5000)
    opened = true
  } catch {
    // 预期握手被拒绝。
  } finally {
    await client.closeCleanly()
  }
  assert.equal(opened, false, `Expected WS handshake rejection for ${label}`)
}

async function collectBatchesUntil(ws, roomId, targetSeq) {
  const collected = []
  let through = 0n
  const target = BigInt(targetSeq)
  while (through < target) {
    const batch = await ws.waitFor(m => m.type === 'events.batch' && m.roomId === roomId, `events.batch up to ${targetSeq}`)
    for (const event of batch.payload.events) collected.push(event)
    through = BigInt(batch.payload.throughSeq)
    const ackId = ws.sendCommand('ack', roomId, { throughSeq: batch.payload.throughSeq })
    const ack = await ws.waitFor(m => m.type === 'command.ack' && m.replyTo === ackId, `command.ack(${batch.payload.throughSeq})`)
    assert.equal(ack.payload.accepted, true)
  }
  return collected
}

async function main() {
  const args = parseArgs(process.argv.slice(2))
  const env = loadEnv(args.envFile)
  const origin = env.APP_ALLOWED_ORIGINS.split(',')[0]
  const { portA, portB } = args

  // 1. 握手安全校验：非法 Origin 与无会话均拒绝建连。
  await expectHandshakeRejected(portA, 'https://untrusted.example', null, 'untrusted origin')
  await expectHandshakeRejected(portA, origin, null, 'missing session cookie')

  // 2. 跨实例登录与创建/加入课堂。
  const teacher = new HttpClient(origin)
  const student = new HttpClient(origin)
  const teacherUser = await teacher.login(portA, portB, 'teacher01', env.SEED_TEACHER_PASSWORD)
  const studentUser = await student.login(portB, portA, 'student01', env.SEED_STUDENT_PASSWORD)
  assert.equal(teacherUser.role, 'TEACHER')
  assert.equal(studentUser.role, 'STUDENT')

  const room = (await teacher.request(portA, 'POST', '/rooms', {
    body: { title: '双实例实时验收课堂', capacity: 2 },
    key: randomUUID(),
    expected: 201
  })).data
  const roomId = room.roomId
  const roomPath = `/rooms/${roomId}`
  await student.joinRoom(portB, room.joinCode)

  // 3. 教师连 app-a、学生连 app-b，验证握手、心跳与跨实例在线通知（C-02）。
  const teacherWs = new WsClient(portA, origin, teacher.cookie)
  const studentWsB = new WsClient(portB, origin, student.cookie)
  let studentWsA = null
  let studentWsB2 = null
  try {
    await teacherWs.open()
    const teacherHello = await teacherWs.waitFor(m => m.type === 'server.hello', 'teacher server.hello')
    assert.equal(teacherHello.payload.instanceId, 'app-a')
    assert.equal(teacherHello.payload.heartbeatMs, 5000)
    assert.equal(teacherHello.payload.maxFrameBytes, 262144)

    const pingId = teacherWs.sendCommand('ping', null, { clientSendMs: Date.now() })
    const pong = await teacherWs.waitFor(m => m.type === 'pong' && m.replyTo === pingId, 'teacher pre-subscribe pong')
    assert.equal(pong.payload.headSeq, null)

    const tSubId = teacherWs.sendCommand('subscribe', roomId, { afterSeq: '0' })
    const tSub = await teacherWs.waitFor(m => m.type === 'subscribed' && m.replyTo === tSubId, 'teacher subscribed')
    assert.equal(tSub.payload.headSeq, '1')
    const initialTeacherEvents = await collectBatchesUntil(teacherWs, roomId, '1')
    assert.equal(initialTeacherEvents[0]?.type, 'MEMBER_JOINED')

    await studentWsB.open()
    const studentHello = await studentWsB.waitFor(m => m.type === 'server.hello', 'student server.hello')
    assert.equal(studentHello.payload.instanceId, 'app-b')
    const sSubId = studentWsB.sendCommand('subscribe', roomId, { afterSeq: '0' })
    await studentWsB.waitFor(m => m.type === 'subscribed' && m.replyTo === sSubId, 'student subscribed')
    await collectBatchesUntil(studentWsB, roomId, '1')

    // 学生在 app-b 订阅 -> 经 RabbitMQ 4 跨实例广播 -> app-a 教师实时收到 presence.changed(online=true)。
    const onlineNotice = await teacherWs.waitFor(
      m => m.type === 'presence.changed' && m.roomId === roomId && m.payload.userId === studentUser.userId && m.payload.online === true,
      'cross-instance presence.changed(online=true)'
    )
    assert.ok(onlineNotice.payload.observedAt)
    const members = (await teacher.request(portA, 'GET', roomPath + '/members')).data.items
    assert.equal(members.find(item => item.user.userId === studentUser.userId)?.online, true)

    const sPingId = studentWsB.sendCommand('ping', roomId, { clientSendMs: Date.now() })
    const sPong = await studentWsB.waitFor(m => m.type === 'pong' && m.replyTo === sPingId, 'student room pong')
    assert.equal(sPong.payload.headSeq, '1')

    // 4. 在 app-b 写入课堂变更与开课 -> Outbox->RabbitMQ->WS 跨实例推至 app-a 教师与 app-b 学生（校验 joinCode 脱敏）。
    await teacher.request(portB, 'PATCH', roomPath, {
      body: { expectedVersion: 1, title: '跨实例推送后的课堂', capacity: 2 },
      key: randomUUID()
    })
    await teacher.request(portB, 'POST', roomPath + '/start', {
      body: { expectedVersion: 2 },
      key: randomUUID()
    })

    const teacherPushed = await collectBatchesUntil(teacherWs, roomId, '3')
    assert.deepEqual(teacherPushed.map(e => e.type), ['ROOM_UPDATED', 'ROOM_STARTED'])
    assert.equal(teacherPushed[0].payload.room.joinCode, room.joinCode)
    assert.equal(teacherPushed[1].payload.room.state, 'RUNNING')

    const studentPushed = await collectBatchesUntil(studentWsB, roomId, '3')
    assert.deepEqual(studentPushed.map(e => e.type), ['ROOM_UPDATED', 'ROOM_STARTED'])
    assert.equal(studentPushed[0].payload.room.joinCode, null)
    assert.equal(studentPushed[1].payload.room.joinCode, null)

    // 5. 多连接在线保护 + 跨实例离线通知：学生在 app-a 开第二连接，关闭 app-a 连接不误报离线；再退订 app-b 触发跨实例离线。
    studentWsA = new WsClient(portA, origin, student.cookie)
    await studentWsA.open()
    await studentWsA.waitFor(m => m.type === 'server.hello', 'student second server.hello')
    const s2SubId = studentWsA.sendCommand('subscribe', roomId, { afterSeq: '3' })
    await studentWsA.waitFor(m => m.type === 'subscribed' && m.replyTo === s2SubId, 'student second subscribed')

    await studentWsA.closeCleanly()
    await teacherWs.expectNoMessage(
      m => m.type === 'presence.changed' && m.payload.userId === studentUser.userId && m.payload.online === false,
      500,
      'false offline while another student connection remains open'
    )

    const unsubId = studentWsB.sendCommand('unsubscribe', roomId, {})
    await studentWsB.waitFor(m => m.type === 'unsubscribed' && m.replyTo === unsubId, 'student unsubscribed')
    await teacherWs.waitFor(
      m => m.type === 'presence.changed' && m.roomId === roomId && m.payload.userId === studentUser.userId && m.payload.online === false,
      'cross-instance presence.changed(online=false)'
    )
    await studentWsB.closeCleanly()

    // 刷新教师心跳，避免后续步骤在较慢 CI 节点上接近 15 秒心跳超时窗口。
    const keepAlivePing = teacherWs.sendCommand('ping', roomId, { clientSendMs: Date.now() })
    await teacherWs.waitFor(m => m.type === 'pong' && m.replyTo === keepAlivePing, 'teacher keepalive pong')

    // 6. 跨实例踢人撤权：学生在 app-b 重连订阅 -> 教师在 app-a 移出学生 -> app-b 自动以 4403 关闭学生连接，API-41 返回 403。
    studentWsB2 = new WsClient(portB, origin, student.cookie)
    await studentWsB2.open()
    await studentWsB2.waitFor(m => m.type === 'server.hello', 'student reconnect server.hello')
    const s3SubId = studentWsB2.sendCommand('subscribe', roomId, { afterSeq: '3' })
    await studentWsB2.waitFor(m => m.type === 'subscribed' && m.replyTo === s3SubId, 'student reconnect subscribed')
    await teacherWs.waitFor(
      m => m.type === 'presence.changed' && m.roomId === roomId && m.payload.userId === studentUser.userId && m.payload.online === true,
      'student reconnect online notice'
    )

    await teacher.request(portA, 'POST', `${roomPath}/members/${studentUser.userId}/kick`, {
      body: { reason: '双实例实时撤权验收' },
      key: randomUUID()
    })
    const kickedClose = await studentWsB2.waitForClose(10000)
    assert.equal(kickedClose.code, 4403, `expected 4403 on kick, got ${JSON.stringify(kickedClose)}`)
    const kickEvents = await collectBatchesUntil(teacherWs, roomId, '4')
    assert.equal(kickEvents[0]?.type, 'MEMBER_KICKED')
    await student.request(portA, 'GET', `${roomPath}/events?afterSeq=0`, { expected: 403 })

    // 7. A + C + G 跨实例回放链路：结课 -> API-42（G）-> API-43（G）-> API-41（C）分页补齐至 headSeq=5。
    await teacher.request(portB, 'POST', roomPath + '/end', {
      body: { expectedVersion: 3 },
      key: randomUUID()
    })
    const endEvents = await collectBatchesUntil(teacherWs, roomId, '5')
    assert.equal(endEvents[0]?.type, 'ROOM_ENDED')

    const manifest = (await teacher.request(portB, 'GET', roomPath + '/replay')).data
    assert.equal(manifest.firstSeq, '1')
    assert.equal(manifest.headSeq, '5')
    assert.equal(manifest.snapshotIntervalEvents, 200)
    assert.equal(manifest.mediaIncluded, false)

    const located = (await teacher.request(portA, 'GET', roomPath + '/replay/snapshot?atSeq=5')).data
    let cursor = located.snapshotSeq
    let hasMore = BigInt(cursor) < BigInt(manifest.headSeq)
    let guard = 0
    while (hasMore && guard++ < 10) {
      const page = (await teacher.request(portB, 'GET', `${roomPath}/events?afterSeq=${cursor}&untilSeq=${manifest.headSeq}&limit=2`)).data
      assert.equal(page.headSeq, manifest.headSeq)
      cursor = page.scannedThroughSeq
      hasMore = page.hasMore
    }
    assert.equal(hasMore, false)
    assert.equal(cursor, '5')

    const fullEvents = (await teacher.request(portA, 'GET', `${roomPath}/events?afterSeq=0&untilSeq=5&limit=200`)).data
    assert.deepEqual(fullEvents.events.map(e => e.type), ['MEMBER_JOINED', 'ROOM_UPDATED', 'ROOM_STARTED', 'MEMBER_KICKED', 'ROOM_ENDED'])
    assert.deepEqual(fullEvents.events.map(e => e.roomSeq), ['1', '2', '3', '4', '5'])

    // 8. 跨实例登出撤权：教师在 app-b 登出 -> app-a 心跳巡检检测共享会话失效并自动以 4401 关闭连接。
    await teacher.request(portB, 'POST', '/auth/logout')
    const logoutClose = await teacherWs.waitForClose(10000)
    assert.equal(logoutClose.code, 4401, `expected 4401 on cross-instance logout, got ${JSON.stringify(logoutClose)}`)
    await student.request(portA, 'POST', '/auth/logout')
  } finally {
    await Promise.all([
      teacherWs.closeCleanly(),
      studentWsB.closeCleanly(),
      studentWsA?.closeCleanly(),
      studentWsB2?.closeCleanly()
    ])
  }

  console.log('PASS: ws handshake guard, cross-instance outbox->ws push, presence.changed (C-02), multi-conn guard, kick 4403, replay API-42/43->API-41, logout 4401')
}

main().catch(error => {
  console.error('FAIL:', error)
  process.exit(1)
})
