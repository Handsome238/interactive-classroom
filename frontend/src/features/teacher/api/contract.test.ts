import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { expect, it } from 'vitest'
import { CONTRACT_ENDPOINTS } from './requests'

type Spec = { paths: Record<string, Record<string, unknown>> }

const specUrl = new URL('../../../../../docs/spec/openapi.json', import.meta.url)
const spec = JSON.parse(readFileSync(fileURLToPath(specUrl), 'utf8')) as Spec

it('教师端数据层只使用 OpenAPI 中已定义的路径与方法', () => {
  for (const endpoint of CONTRACT_ENDPOINTS) {
    const pathItem = spec.paths[endpoint.path]
    expect(pathItem, `未在契约中找到路径 ${endpoint.path}`).toBeTruthy()
    expect(Object.keys(pathItem ?? {}), `契约未定义 ${endpoint.method} ${endpoint.path}`).toContain(endpoint.method.toLowerCase())
  }
})

it('教师端数据层不重复声明同一方法路径', () => {
  const seen = new Set(CONTRACT_ENDPOINTS.map(endpoint => `${endpoint.method} ${endpoint.path}`))
  expect(seen.size).toBe(CONTRACT_ENDPOINTS.length)
})
