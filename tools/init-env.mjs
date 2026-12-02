import { existsSync, readFileSync, writeFileSync } from 'node:fs'
import { randomBytes } from 'node:crypto'
const file = new URL('../.env', import.meta.url)
if (existsSync(file)) { console.log('.env 已存在，保留当前配置'); process.exit(0) }
const template = readFileSync(new URL('../.env.example', import.meta.url), 'utf8')
writeFileSync(file, template.replaceAll('replace-with-random-secret', () => randomBytes(24).toString('hex')), { flag: 'wx', mode: 0o600 })
console.log('.env 已生成。示例账号密码见该文件的 SEED_TEACHER_PASSWORD 和 SEED_STUDENT_PASSWORD。')
