#!/usr/bin/env node
// 抓取两个后端实例管理端口的 Prometheus 指标，保存为验收证据。
// 用法（仓库根目录）：node tools/metrics-snapshot.mjs
// 默认读取基础 compose 发布在本机的管理端口 18091/18092；需要 Basic 认证。
import { readFileSync, writeFileSync, mkdirSync, existsSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..')
const envFile = resolve(root, '.env')
if (!existsSync(envFile)) {
  console.error('缺少 .env：先运行 node tools/init-env.mjs')
  process.exit(1)
}

const env = Object.fromEntries(
  readFileSync(envFile, 'utf8')
    .split(/\r?\n/)
    .filter(line => line && !line.startsWith('#') && line.includes('='))
    .map(line => [line.slice(0, line.indexOf('=')), line.slice(line.indexOf('=') + 1)])
)

const user = env.MANAGEMENT_USER
const password = env.MANAGEMENT_PASSWORD
if (!user || !password) {
  console.error('.env 缺少 MANAGEMENT_USER 或 MANAGEMENT_PASSWORD')
  process.exit(1)
}

const targets = [
  { name: 'app-a', url: `http://127.0.0.1:${process.env.APP_A_MANAGEMENT_PORT || env.APP_A_MANAGEMENT_PORT || 18091}/actuator/prometheus` },
  { name: 'app-b', url: `http://127.0.0.1:${process.env.APP_B_MANAGEMENT_PORT || env.APP_B_MANAGEMENT_PORT || 18092}/actuator/prometheus` }
]

// 只汇报本项目的业务指标，避免把 JVM/HTTP 客户端指标混进摘要。
const summary = [
  'classroom_outbox_pending',
  'classroom_outbox_oldest_age_seconds',
  'classroom_ws_connections',
  'classroom_event_replay_total',
  'classroom_idempotent_replays_total',
  'classroom_answer_to_render_seconds_count',
  'classroom_hand_to_render_seconds_count',
  'classroom_recovery_seconds_count'
]

const authorization = 'Basic ' + Buffer.from(`${user}:${password}`).toString('base64')
const stamp = new Date().toISOString().replace(/[:.]/g, '-')
const outDir = resolve(root, 'artifacts', 'metrics')
mkdirSync(outDir, { recursive: true })

let failed = false
for (const target of targets) {
  try {
    const response = await fetch(target.url, { headers: { Authorization: authorization } })
    if (!response.ok) {
      console.error(`${target.name}: HTTP ${response.status}（检查 MANAGEMENT_USER / MANAGEMENT_PASSWORD）`)
      failed = true
      continue
    }
    const text = await response.text()
    const file = resolve(outDir, `${stamp}-${target.name}.prom`)
    writeFileSync(file, text, 'utf8')

    const lines = text.split('\n')
    const picked = summary.flatMap(name =>
      lines.filter(line => line.startsWith(name + ' ') || line.startsWith(name + '{'))
    )
    console.log(`\n${target.name} -> ${file}（${lines.length} 行）`)
    if (picked.length === 0) {
      console.log(`  （还没有业务指标样本：先在教师端或压测控制器调用 API-47 上报）`)
    } else {
      for (const line of picked.slice(0, 12)) console.log('  ' + line)
    }
  } catch (error) {
    console.error(`${target.name}: ${error.message}（请检查实例和管理端口）`)
    failed = true
  }
}

process.exitCode = failed ? 1 : 0
