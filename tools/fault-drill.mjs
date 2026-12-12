#!/usr/bin/env node
// 故障演练矩阵：按项目计划书 T04/T06/T07 与 4.3「故障边界」执行可复现的故障注入，
// 记录故障时刻、实例健康变化、恢复时刻与待发事件，产出可核对的证据 JSON。
//
// 用法（仓库根目录）：
//   node tools/fault-drill.mjs --scenario app-node --instance app-a
//   node tools/fault-drill.mjs --scenario broker
//   node tools/fault-drill.mjs --scenario redis
//   node tools/fault-drill.mjs --scenario network --instance app-a
//   node tools/fault-drill.mjs --scenario all
//
// 证据写入 artifacts/faults/<时间戳>-<场景>.json（artifacts/ 已被忽略）。
// 每个场景结束时都会尽力恢复环境；失败时也会在 finally 里尝试恢复。
import { execFileSync } from 'node:child_process'
import { readFileSync, writeFileSync, mkdirSync, existsSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..')
const args = process.argv.slice(2)
const option = (name, fallback) => {
  const index = args.indexOf('--' + name)
  return index >= 0 && args[index + 1] ? args[index + 1] : fallback
}
const scenario = option('scenario', 'all')
const instance = option('instance', 'app-a')
const shortTimeout = Number(option('short-timeout', 90)) * 1000
const recoverTimeout = Number(option('recover-timeout', 240)) * 1000

const sleep = ms => new Promise(done => setTimeout(done, ms))

function loadEnv() {
  const file = resolve(root, '.env')
  if (!existsSync(file)) throw new Error('缺少 .env：先运行 node tools/init-env.mjs')
  return Object.fromEntries(
    readFileSync(file, 'utf8')
      .split(/\r?\n/)
      .filter(line => line && !line.startsWith('#') && line.includes('='))
      .map(line => [line.slice(0, line.indexOf('=')), line.slice(line.indexOf('=') + 1)])
  )
}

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
      // 继续尝试下一个候选路径。
    }
  }
  throw new Error('找不到 docker 命令：确认 Docker Desktop 已启动，或把 docker 加入 PATH')
}

const docker = findDocker()
const env = loadEnv()

function run(binary, commandArgs) {
  return execFileSync(binary, commandArgs, {
    cwd: root,
    encoding: 'utf8',
    stdio: ['ignore', 'pipe', 'pipe'],
    maxBuffer: 8 * 1024 * 1024
  })
}

const compose = (...commandArgs) => run(docker, ['compose', ...commandArgs])

/** compose ps --format json 在不同补丁版本里可能是数组或逐行对象，两种都接受。 */
function composePs() {
  const text = compose('ps', '--all', '--format', 'json').trim()
  if (!text) return []
  if (text.startsWith('[')) return JSON.parse(text)
  return text.split(/\r?\n/).filter(Boolean).map(line => JSON.parse(line))
}

function appStates() {
  const result = { 'app-a': { state: 'missing', health: '' }, 'app-b': { state: 'missing', health: '' } }
  for (const row of composePs()) {
    const service = row.Service
    if (service !== 'app-a' && service !== 'app-b') continue
    const status = row.Status || ''
    const health = row.Health
      || (/\(healthy\)/.test(status) ? 'healthy'
        : /\(unhealthy\)/.test(status) ? 'unhealthy'
          : /health: starting/.test(status) ? 'starting' : '')
    result[service] = { state: row.State || '', health, status }
  }
  return result
}

function outboxPending() {
  try {
    const sql = "SELECT COUNT(*) FROM outbox WHERE status IN ('PENDING','CLAIMED')"
    const output = compose('exec', '-T', 'mysql', 'sh', '-c',
      `MYSQL_PWD="${env.DB_PASSWORD}" mysql -u"${env.DB_USER}" classroom -N -B -e "${sql}"`)
    const value = Number(output.trim())
    return Number.isFinite(value) ? value : null
  } catch {
    return null
  }
}

function redisKeys() {
  try {
    const output = compose('exec', '-T', 'redis', 'redis-cli', '-a', env.REDIS_PASSWORD, '--no-auth-warning', 'DBSIZE')
    const value = Number(output.trim())
    return Number.isFinite(value) ? value : null
  } catch {
    return null
  }
}

function containerId(service) {
  return compose('ps', '-q', service).trim()
}

function networkOf(container) {
  const raw = run(docker, ['inspect', '--format', '{{range $name, $_ := .NetworkSettings.Networks}}{{$name}} {{end}}', container]).trim()
  return raw.split(/\s+/).filter(Boolean)[0]
}

function newEvidence(name) {
  return {
    scenario: name,
    instance,
    startedAt: new Date().toISOString(),
    faultAt: null,
    recoveredAt: null,
    recoveryMs: null,
    samples: [],
    verdict: {}
  }
}

/** collect 每次采样都重新取值：传函数表示动态字段，传对象表示固定字段。 */
function sample(evidence, collect) {
  const extra = typeof collect === 'function' ? collect() : (collect || {})
  const entry = { at: new Date().toISOString(), ...appStates(), outboxPending: outboxPending(), ...extra }
  evidence.samples.push(entry)
  return entry
}

async function waitUntil(evidence, predicate, timeoutMs, collect) {
  const deadline = Date.now() + timeoutMs
  let last = sample(evidence, collect)
  while (Date.now() < deadline) {
    if (predicate(last)) return last
    await sleep(1000)
    last = sample(evidence, collect)
  }
  return predicate(last) ? last : null
}

function save(evidence) {
  const dir = resolve(root, 'artifacts', 'faults')
  mkdirSync(dir, { recursive: true })
  const stamp = evidence.startedAt.replace(/[:.]/g, '-')
  const file = resolve(dir, `${stamp}-${evidence.scenario}.json`)
  writeFileSync(file, JSON.stringify(evidence, null, 2), 'utf8')
  return file
}

function printTimeline(evidence) {
  const rows = evidence.samples
    .filter((row, index, all) => index === 0 || index === all.length - 1
      || row['app-a'].health !== all[index - 1]['app-a'].health
      || row['app-b'].health !== all[index - 1]['app-b'].health
      || row.outboxPending !== all[index - 1].outboxPending)
  console.log('  时刻(相对)       app-a              app-b              待发')
  const base = new Date(evidence.samples[0]?.at || Date.now()).getTime()
  for (const row of rows) {
    const offset = String(Math.round((new Date(row.at).getTime() - base) / 1000)).padStart(4) + 's'
    const cell = service => `${service.state}/${service.health || '-'}`.padEnd(18)
    console.log(`  ${offset.padEnd(14)} ${cell(row['app-a'])} ${cell(row['app-b'])} ${row.outboxPending ?? '-'}`)
  }
}

// ---------------------------------------------------------------- 场景实现

/** T04：停止一个应用实例，另一个实例继续服务；重启后恢复健康。 */
async function drillAppNode() {
  const evidence = newEvidence('app-node')
  const other = instance === 'app-a' ? 'app-b' : 'app-a'
  console.log(`\n[app-node] 停止 ${instance}，观察 ${other} 是否继续健康`)

  sample(evidence)
  evidence.faultAt = new Date().toISOString()
  compose('stop', instance)

  const down = await waitUntil(evidence, row => row[instance].state !== 'running', shortTimeout)
  console.log(`  实例已停止: ${down ? '是' : '否（超时）'}`)

  const otherStayedHealthy = evidence.samples
    .filter(row => new Date(row.at) >= new Date(evidence.faultAt))
    .every(row => row[other].health === 'healthy')
  console.log(`  ${other} 在故障期间保持健康: ${otherStayedHealthy}`)

  const startAt = Date.now()
  compose('start', instance)
  const up = await waitUntil(evidence, row => row[instance].health === 'healthy', recoverTimeout)
  evidence.recoveredAt = up ? up.at : null
  evidence.recoveryMs = up ? Date.now() - startAt : null
  console.log(`  恢复健康: ${up ? '是' : '否（超时）'}  用时 ${evidence.recoveryMs ?? '-'} ms`)

  evidence.verdict = {
    instanceStopped: Boolean(down),
    peerStayedHealthy: otherStayedHealthy,
    recovered: Boolean(up),
    recoveryMs: evidence.recoveryMs,
    passed: Boolean(down) && otherStayedHealthy && Boolean(up)
  }
  return evidence
}

/** T06：暂停消息组件。要求应用进程不因此被判死亡（liveness 语义），恢复后发布器继续工作。 */
async function drillBroker() {
  const evidence = newEvidence('broker')
  console.log('\n[broker] 暂停 RabbitMQ，观察应用是否被误判为不健康')

  sample(evidence)
  evidence.faultAt = new Date().toISOString()
  compose('pause', 'rabbitmq')
  await waitUntil(evidence, () => false, 30_000)

  const stayedHealthy = evidence.samples
    .filter(row => new Date(row.at) >= new Date(evidence.faultAt))
    .every(row => row['app-a'].health === 'healthy' && row['app-b'].health === 'healthy')
  console.log(`  暂停期间两个实例保持健康: ${stayedHealthy}（期望 true：不因消息组件短暂中断判死）`)

  compose('unpause', 'rabbitmq')
  const recovered = await waitUntil(evidence,
    row => row['app-a'].health === 'healthy' && row['app-b'].health === 'healthy', recoverTimeout)
  evidence.recoveredAt = recovered ? recovered.at : null
  console.log(`  消息组件已恢复: ${recovered ? '是' : '否（超时）'}`)

  evidence.verdict = { appsStayedHealthyDuringOutage: stayedHealthy, recovered: Boolean(recovered), passed: stayedHealthy && Boolean(recovered) }
  return evidence
}

/** T07：清空 Redis。要求课堂事实仍可用（读 MySQL），且临时状态能自动重建。 */
async function drillRedis() {
  const evidence = newEvidence('redis')
  console.log('\n[redis] 清空缓存，观察系统是否仍健康、键是否自动重建')

  const before = sample(evidence, { redisKeys: redisKeys() })
  evidence.faultAt = new Date().toISOString()
  compose('exec', '-T', 'redis', 'redis-cli', '-a', env.REDIS_PASSWORD, '--no-auth-warning', 'FLUSHDB')
  const afterFlush = sample(evidence, { redisKeys: redisKeys() })
  console.log(`  清空前键数 ${before.redisKeys ?? '-'}，清空后 ${afterFlush.redisKeys ?? '-'}`)

  // 实例存活心跳 5 秒一次，10 秒内应能看到键重建。
  const rebuilt = await waitUntil(evidence,
    row => (row.redisKeys ?? 0) > 0 && row['app-a'].health === 'healthy' && row['app-b'].health === 'healthy',
    recoverTimeout, () => ({ redisKeys: redisKeys() }))
  evidence.recoveredAt = rebuilt ? rebuilt.at : null
  console.log(`  键自动重建: ${rebuilt ? '是' : '否（超时）'}  当前键数 ${rebuilt?.redisKeys ?? '-'}`)

  evidence.verdict = {
    flushed: afterFlush.redisKeys === 0,
    keysRebuilt: Boolean(rebuilt),
    appsHealthy: evidence.samples.every(row => row['app-a'].health === 'healthy' && row['app-b'].health === 'healthy'),
    passed: afterFlush.redisKeys === 0 && Boolean(rebuilt)
  }
  return evidence
}

/** 4.3：断开实例网络，readiness 应转为不健康；恢复网络后重新变为健康。 */
async function drillNetwork() {
  const evidence = newEvidence('network')
  const container = containerId(instance)
  const network = networkOf(container)
  console.log(`\n[network] 断开 ${instance}（容器 ${container.slice(0, 12)}，网络 ${network}）`)

  if (!container || !network) {
    evidence.verdict = { passed: false, reason: '找不到容器或网络名' }
    return evidence
  }
  const other = instance === 'app-a' ? 'app-b' : 'app-a'
  sample(evidence)
  evidence.faultAt = new Date().toISOString()
  run(docker, ['network', 'disconnect', network, container])

  const becameUnhealthy = await waitUntil(evidence, row => row[instance].health === 'unhealthy', recoverTimeout)
  console.log(`  readiness 转为不健康: ${becameUnhealthy ? '是' : '否（超时；健康检查需累计 12 次失败，约 2 分钟）'}`)

  const otherStayedHealthy = evidence.samples
    .filter(row => new Date(row.at) >= new Date(evidence.faultAt))
    .every(row => row[other].health === 'healthy')
  console.log(`  ${other} 保持健康: ${otherStayedHealthy}`)

  const reconnectAt = Date.now()
  run(docker, ['network', 'connect', network, container])
  const recovered = await waitUntil(evidence, row => row[instance].health === 'healthy', recoverTimeout)
  evidence.recoveredAt = recovered ? recovered.at : null
  evidence.recoveryMs = recovered ? Date.now() - reconnectAt : null
  console.log(`  恢复健康: ${recovered ? '是' : '否（超时）'}  用时 ${evidence.recoveryMs ?? '-'} ms`)

  evidence.verdict = {
    becameUnhealthy: Boolean(becameUnhealthy),
    peerStayedHealthy: otherStayedHealthy,
    recovered: Boolean(recovered),
    recoveryMs: evidence.recoveryMs,
    passed: Boolean(becameUnhealthy) && otherStayedHealthy && Boolean(recovered)
  }
  return evidence
}

// ---------------------------------------------------------------- 入口

const drills = {
  'app-node': drillAppNode,
  broker: drillBroker,
  redis: drillRedis,
  network: drillNetwork
}

async function recoverEnvironment() {
  try { compose('start', 'app-a') } catch { /* 已在运行 */ }
  try { compose('start', 'app-b') } catch { /* 已在运行 */ }
  try { compose('unpause', 'rabbitmq') } catch { /* 已在运行 */ }
  const container = containerId(instance)
  const network = container ? networkOf(container) : null
  if (container && !network) {
    // 断网场景失败退出时，容器可能仍缺少网络；按项目网络名兜底重连。
    try { run(docker, ['network', 'connect', 'interactive-classroom_classroom', container]) } catch { /* 已连接 */ }
  }
}

const selected = scenario === 'all' ? Object.keys(drills) : [scenario]
if (selected.some(name => !drills[name])) {
  console.error(`未知场景：${scenario}。可用：${Object.keys(drills).join(', ')}, all`)
  process.exit(1)
}

let failed = false
for (const name of selected) {
  let evidence = null
  try {
    evidence = await drills[name]()
  } catch (error) {
    console.error(`  [${name}] 执行出错：${error.message}`)
    failed = true
  } finally {
    try { await recoverEnvironment() } catch { /* 恢复失败时保留现场，交给人工处理 */ }
  }
  if (!evidence) continue
  const file = save(evidence)
  printTimeline(evidence)
  console.log(`  判定：${evidence.verdict.passed ? '通过' : '未通过'}  证据：${file}`)
  if (!evidence.verdict.passed) failed = true
  // 让环境稳定下来，避免上一个场景的恢复影响下一个场景的基线。
  await waitUntil({ samples: [] }, row => row['app-a'].health === 'healthy' && row['app-b'].health === 'healthy', recoverTimeout)
    .catch(() => null)
}

process.exit(failed ? 1 : 0)
