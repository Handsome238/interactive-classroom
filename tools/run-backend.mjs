import { readFileSync } from 'node:fs'
import { spawn } from 'node:child_process'
import { fileURLToPath } from 'node:url'
const root = fileURLToPath(new URL('../', import.meta.url))
const lines = readFileSync(root + '/.env', 'utf8').split(/\r?\n/)
const env = { ...process.env }
for (const line of lines) { if (!line.trim() || line.trim().startsWith('#')) continue; const index = line.indexOf('='); if (index > 0) env[line.slice(0, index)] = line.slice(index + 1) }
env.APP_COOKIE_SECURE = 'false' // 本机 Vite HTTP 专用；Compose 保持 Secure=true。
env.APP_ALLOWED_ORIGINS = 'http://127.0.0.1:5173,http://localhost:5173'
env.MANAGEMENT_PORT = '8081'; env.INSTANCE_ID = 'app-local'
const child = process.platform === 'win32'
  ? spawn('cmd.exe', ['/d', '/c', 'mvnw.cmd', '-B', '-ntp', 'spring-boot:run'], { cwd: root + '/backend', env, stdio: 'inherit' })
  : spawn('./mvnw', ['-B', '-ntp', 'spring-boot:run'], { cwd: root + '/backend', env, stdio: 'inherit' })
child.on('exit', code => process.exit(code ?? 1))
