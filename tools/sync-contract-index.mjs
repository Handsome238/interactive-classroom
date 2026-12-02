import { writeFileSync } from 'node:fs'
import { renderIndex, indexUrl } from './contract-index.mjs'
writeFileSync(indexUrl, renderIndex())
console.log('模块交接表已同步')
