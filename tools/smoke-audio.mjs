// 真实浏览器 WebRTC 和 WebSocket。使用浏览器生成测试音轨，不录音或保存信令。
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { existsSync } from 'node:fs'
import { login, installTestMicrophone } from './browser-session.mjs'

const baseURL = process.env.AUDIO_TEST_URL ?? 'https://localhost:8443'
assert.ok(['localhost', '127.0.0.1'].includes(new URL(baseURL).hostname))
if (existsSync('.env')) process.loadEnvFile('.env')
const { SEED_TEACHER_PASSWORD, SEED_STUDENT_PASSWORD, CHROMIUM_PATH } = process.env
assert.ok(SEED_TEACHER_PASSWORD && SEED_STUDENT_PASSWORD, '缺少演示账号密码')
const { chromium } = createRequire(import.meta.url)('playwright')
const browser = await chromium.launch({
  executablePath: CHROMIUM_PATH || undefined,
  args: ['--allow-loopback-in-peer-connection', '--use-fake-device-for-media-stream', '--autoplay-policy=no-user-gesture-required']
})
const click = (page, name) => page.getByRole('button', { name, exact: true }).click()
const wait = (page, selector) => page.locator(selector).first().waitFor()
const active = '[data-testid="active-call"]'
const online = '.interaction-panel[data-connection="online"]'

async function actor(role, password) {
  const context = await browser.newContext({ baseURL, ignoreHTTPSErrors: true, permissions: ['microphone'] })
  const { api, user } = await login(context, role + '01', password)
  const page = await context.newPage()
  page.setDefaultTimeout(15000)
  await page.addInitScript(installTestMicrophone)
  await page.addInitScript(() => {
    window.peers = []
    window.RTCPeerConnection = class extends RTCPeerConnection {
      constructor(config) { super(config); window.peers.push(this) }
    }
    window.WebSocket = class extends WebSocket {
      constructor(...args) {
        super(...args)
        if (this.url.endsWith('/ws/v1')) window.classroomSocket = this
      }
    }
  })
  return { page, api, user }
}

async function verifyAudio(page, path, minimum = 0) {
  await wait(page, '[data-call-state="ACTIVE"][data-media-mode="AUDIO"]')
  await wait(page, '[data-rtc-path="' + path + '"]')
  await page.waitForFunction(async previous => {
    const peer = window.peers.at(-1)
    if (peer?.connectionState !== 'connected') return false
    const reports = [...(await peer.getStats()).values()]
    return reports.some(r => r.type === 'inbound-rtp' && r.kind === 'audio' &&
      r.packetsReceived > 4 && r.totalAudioEnergy > previous)
  }, minimum)
  return page.evaluate(async () => {
    const reports = [...(await window.peers.at(-1).getStats()).values()]
    return reports.find(r => r.type === 'inbound-rtp' && r.kind === 'audio').totalAudioEnergy
  })
}

try {
  const teacher = await actor('teacher', SEED_TEACHER_PASSWORD)
  const student = await actor('student', SEED_STUDENT_PASSWORD)
  const { roomId, joinCode } = await teacher.api('/rooms', { title: '语音联调', capacity: 2 })
  const room = '/rooms/' + roomId
  await student.api('/memberships', { joinCode })
  await teacher.api(room + '/start', { expectedVersion: 1 })
  const t = teacher.page, s = student.page
  const both = fn => Promise.all([t, s].map(fn))
  async function open(relay) {
    await both(async page => {
      await page.goto((page === t ? '/teacher' : '/student') + room + (relay ? '?rtcRelayOnly=1' : ''))
      await wait(page, online)
    })
  }
  async function invite() {
    await t.selectOption('#direct-student', student.user.userId)
    await click(t, '发送邀请')
    await wait(s, '[data-call-state="INVITED"]')
    return s.locator(active).getAttribute('data-call-id')
  }
  const finished = () => both(page => page.locator(active).waitFor({ state: 'detached' }))
  await open(false)
  await click(s, '举手')
  await wait(t, '[data-hand-id]')
  await invite()
  await t.locator('[data-hand-id]').waitFor({ state: 'detached' })
  await click(s, '拒绝')
  await finished()
  assert.deepEqual(await both(p => p.evaluate(() => window.micRequests)), [0, 0])
  console.log('PASS 点名移除举手，拒绝时双方均未请求麦克风')

  for (const path of ['direct', 'relay']) {
    if (path === 'relay') await open(true)
    const call = await invite()
    await click(s, '接受连麦')
    await both(p => verifyAudio(p, path))
    await s.evaluate(() => {
      window.oldSocket = window.classroomSocket
      window.oldSocket.close(4000)
    })
    await s.waitForFunction(() => window.classroomSocket !== window.oldSocket && window.classroomSocket.readyState === 1)
    await wait(s, online)
    assert.equal(await s.locator(active).getAttribute('data-call-id'), call)
    const afterReconnect = await both(p => verifyAudio(p, path))
    await both((p, i) => verifyAudio(p, path, afterReconnect[i]))
    await click(t, '结束互动')
    await finished()
    await both(p => p.waitForFunction(() => window.peers.every(peer => peer.connectionState === 'closed')))
    console.log('PASS', path, '双方收到音频，信令连接重建后沿用原通话，结束后释放连接')
  }

  await open(false)
  await s.evaluate(() => { window.denyMic = true })
  const call = await invite()
  await click(s, '接受连麦')
  await both(p => wait(p, '[data-media-mode="TEXT"]'))
  assert.equal(await t.locator(active).getAttribute('data-call-id'), call)
  await s.fill('#interaction-message', '改用文字')
  await click(s, '发送')
  await t.getByText('改用文字', { exact: true }).waitFor()
  await click(t, '结束互动')
  await finished()
  console.log('PASS 拒绝麦克风后使用同一通话发送文字')

  await open(false)
  await t.evaluate(() => { window.micPending = true })
  const delayed = await invite()
  await click(s, '接受连麦')
  await t.waitForFunction(() => window.micRequests > 0)
  await both(async page => {
    await page.locator('[data-call-state="ACTIVE"][data-media-mode="TEXT"]').waitFor({ timeout: 30000 })
    assert.equal(await page.locator(active).getAttribute('data-call-id'), delayed)
  })
  await t.fill('#interaction-message', '等待超时，继续讨论')
  await click(t, '发送')
  await s.getByText('等待超时，继续讨论', { exact: true }).waitFor()
  await click(t, '结束互动')
  await finished()
  await teacher.api(room + '/end', { expectedVersion: 2 })
  console.log('PASS 麦克风授权未响应，连接到期后原通话转为文字', roomId)
} finally {
  await browser.close()
}
