import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { execFileSync } from 'node:child_process'
const root = fileURLToPath(new URL('../', import.meta.url))
const target = fileURLToPath(new URL('../frontend/src/shared/api/generated.ts', import.meta.url))
const before = readFileSync(target, 'utf8')
// Redocly 在 Windows 中文绝对路径上会二次转义；以工程目录为 cwd 使用相对输入。
execFileSync(process.execPath, ['node_modules/openapi-typescript/bin/cli.js', '../docs/spec/openapi.json', '-o', 'src/shared/api/generated.ts'], { cwd: root + '/frontend', stdio: 'inherit' })
if (before !== readFileSync(target, 'utf8')) { console.error('接口类型已更新，请检查并提交 generated.ts'); process.exit(1) }
console.log('接口契约与前端类型一致')
