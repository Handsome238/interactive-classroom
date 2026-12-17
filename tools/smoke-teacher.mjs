import {createSocket} from 'node:dgram'
// 仅为回环测试提供 STUN Binding 响应，不模拟业务 API 或 TURN。
const stun=createSocket('udp4')
stun.on('message',(msg,peer)=>{
  if(msg.length<20 || msg.readUInt16BE(0)!==1 || msg.readUInt32BE(4)!==0x2112a442)return
  const out=Buffer.alloc(32)
  msg.copy(out,4,4,20)
  out.writeUInt16BE(0x101,0)
  out.writeUInt16BE(12,2)
  out.writeUInt16BE(0x20,20)
  out.writeUInt16BE(8,22)
  out[25]=1
  out.writeUInt16BE(peer.port ^ 0x2112,26)
  peer.address.split('.').forEach((v,i)=>out[28+i]=Number(v)^msg[4+i])
  stun.send(out,peer.port,peer.address)
})
stun.bind(33478,'127.0.0.1')
stun.unref()
import { createRequire } from 'node:module'
import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
const {chromium,request} = createRequire(import.meta.url)('playwright')
const url = process.env.E_TEST_URL
if (!url || !['localhost','127.0.0.1'].includes(new URL(url).hostname)) throw Error('仅在本机独立演示环境运行')
const browser = await chromium.launch({channel:'chrome', headless:true, args:['--use-fake-device-for-media-stream','--use-fake-ui-for-media-stream']})
const errors = []
const blocked = new Set()
const samples = new Set()
const stamp = randomUUID().slice(0,8)
const click = (page,name) => page.getByRole('button',{name,exact:true}).click()
const see = (page,text) => page.getByText(text,{exact:false}).first().waitFor()
const login = async (user,password) => {
  const page = await browser.newPage()
  page.setDefaultTimeout(12000)
  await page.addInitScript(() => {
    const Native = window.WebSocket
    window.WebSocket = class extends Native {
      constructor(...args) {
        super(...args)
        if (new URL(this.url).pathname === '/ws/v1') window.closeClassroomSocket = () => this.close(4000,'E reconnect test')
      }
    }
  })
  page.on('pageerror',e=>errors.push(e.message))
  page.on('response',async r=>{
    const path=new URL(r.url()).pathname
    if(path.includes('/calls/') && r.request().method()==='PATCH') {
      const action=r.request().postDataJSON().action
      const {code}=await r.json()
      console.log(user,action,r.status(),code)
      if(action==='CONNECTED' && code==='VERSION_CONFLICT')return
    }
    if(path.startsWith('/api/') && (r.status()>=400 || /telemetry|observability|diagnostics|replay/.test(path))) {
      console.log(r.status(),path)
      if (r.status()===200 && path.endsWith('/telemetry')) samples.add(r.request().postDataJSON().kind)
      if (r.status()===404 && /\/(questions|rounds)$/.test(path)) blocked.add(path)
      else if (r.status()>=400) errors.push(path)
    }
  })
  await page.goto(url+'/login')
  await page.fill('#username',user)
  await page.fill('#password',password)
  await click(page,'登录')
  await page.waitForURL(url+(user.startsWith('teacher')?'/teacher':'/student'))
  return page
}
try {
  const t = await login('teacher01',process.env.SEED_TEACHER_PASSWORD)
  await click(t,'新建课堂')
  await t.fill('#room-title','E 验收 '+stamp)
  await t.fill('#room-capacity','30')
  await click(t,'创建课堂')
  const code = (await t.locator('.fact-code dd').innerText()).trim()
  assert.match(code,/^\d{6}$/)
  console.log('PASS create',new URL(t.url()).pathname)
  await click(t,'开始课堂')
  await see(t,'结束课堂')
  const s = await login('student01',process.env.SEED_STUDENT_PASSWORD)
  await s.locator('input').first().fill(code)
  await click(s,'加入课堂')
  await see(s,'举手')
  await t.locator('#direct-student option').nth(1).waitFor({state:'attached'})
  console.log('PASS join & member notification')
  await click(s,'举手')
  await see(t,'邀请连麦')
  console.log('PASS raise')
  await click(t,'邀请连麦')
  await click(s,'接受连麦')
  await Promise.all([see(t,'语音已连接'),see(s,'语音已连接')])
  console.log('PASS audio')
  for (const p of [t,s]) await p.locator('[data-call-state="ACTIVE"]').waitFor()
  console.log('PASS both ACTIVE')
  if(await t.getByText('切换到文字',{exact:true}).count()) await click(t,'切换到文字')
  await see(s,'文字交流')
  await see(t,'文字交流')
  await t.fill('#interaction-message','E 对账 '+stamp)
  await click(t,'发送')
  await see(s,'E 对账 '+stamp)
  await click(t,'结束互动')
  await s.locator('#interaction-message').waitFor({state:'detached'})
  await t.selectOption('#direct-student',{index:1})
  await click(t,'发送邀请')
  await click(s,'拒绝')
  await t.locator('#direct-student').waitFor()
  console.log('PASS call & text')
  for (let i=2;i<=25;i++) {
    const api=await request.newContext({baseURL:url,extraHTTPHeaders:{Origin:url}})
    try {
      const csrf=(await (await api.get('/api/v1/auth/csrf')).json()).data.csrfToken
      const auth=await api.post('/api/v1/auth/login',{headers:{'X-CSRF-Token':csrf},
        data:{username:'student'+String(i).padStart(2,'0'),password:process.env.SEED_STUDENT_PASSWORD}})
      assert.equal(auth.status(),200,'login '+i+' HTTP '+auth.status())
      const joined=await api.post('/api/v1/memberships',{headers:{'X-CSRF-Token':(await auth.json()).data.csrfToken,
        'Idempotency-Key':randomUUID()},data:{joinCode:code}})
      assert.equal(joined.status(),200,'membership '+i+' HTTP '+joined.status())
    } finally {await api.dispose()}
  }
  await t.locator('#direct-student option').nth(25).waitFor({state:'attached'})
  await see(t,'25 /')
  assert.equal(await t.locator('li.member').count(),20)
  await t.selectOption('#direct-student',{index:25})
  await click(t,'发送邀请')
  await click(t,'撤回邀请')
  await click(t,'加载更多成员')
  assert.equal(await t.locator('li.member').count(),25)
  await see(t,'25 /')
  console.log('PASS 25 members')
  const recovered = t.waitForResponse(r=>r.url().endsWith('/telemetry') && r.request().postDataJSON().kind==='RECOVERY')
  await t.evaluate(()=>window.closeClassroomSocket())
  assert.equal((await recovered).status(),200)
  await see(t,'25 /')
  assert.ok(samples.has('HAND_RENDER'))
  console.log('PASS reconnect and telemetry')
  await click(t,'知识点与题库')
  await t.getByLabel('新知识点').fill('E-'+stamp)
  await click(t,'添加知识点')
  await see(t,'已添加知识点')
  await click(t,'诊断与二测')
  await see(t,'尚无样本')
  await click(t,'监控看板')
  await see(t,'健康实例')
  console.log('PASS knowledge,diagnostics,metrics')
  await click(t,'结束课堂')
  await click(t,'确认结束课堂')
  await see(t,'课堂已结束')
  await t.getByRole('link',{name:/课堂回放/}).click()
  await see(t,'定位')
  await see(t,'E 对账 '+stamp)
  await t.fill('#jump','1')
  await click(t,'定位')
  await see(t,'已应用 1')
  await t.getByText('E 对账 '+stamp).waitFor({state:'detached'})
  console.log('PASS end & replay')
  assert.deepEqual(errors,[])
  if (blocked.size) console.log('BLOCKED B:',[...blocked].join(', '))
  else console.log('请单独执行答题轮次和二测验收')
} finally { await browser.close() }
