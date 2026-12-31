import { randomUUID } from 'node:crypto'
import assert from 'node:assert/strict'

export async function login(client, username, password) {
  const csrf = await (await client.request.get('/api/v1/auth/csrf')).json()
  let token = csrf.data.csrfToken
  async function api(path, body, method = body ? 'POST' : 'GET') {
    const response = await client.request.fetch('/api/v1' + path, {
      method, data: body, headers: { 'X-CSRF-Token': token, 'Idempotency-Key': randomUUID() }
    })
    const json = await response.json()
    assert.equal(json.code, 'OK', path + ' ' + json.code)
    return json.data
  }
  const session = await api('/auth/login', { username, password })
  token = session.csrfToken
  return { api, user: session.user }
}

// Playwright 在独立页面中执行，避免依赖宿主机麦克风。
export function installTestMicrophone() {
  window.micRequests = 0
  navigator.mediaDevices.getUserMedia = async () => {
    window.micRequests++
    if (window.micPending) return new Promise(() => {})
    if (window.denyMic) return Promise.reject(new DOMException('denied', 'NotAllowedError'))
    // 只注入采集源，协商、加密传输和远端解码均由浏览器完成。
    const context = new AudioContext()
    const destination = context.createMediaStreamDestination()
    const oscillator = context.createOscillator()
    oscillator.connect(destination)
    oscillator.start()
    await context.resume()
    return destination.stream
  }
}
