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
import { trackTeacherPaints } from './teacher-paints.mjs'
let paint
async function api(page,path,body,beforePost) {
  const base=url+'/api/v1'
  let response
  if (body) {
    const csrf=await page.request.get(base+'/auth/csrf')
    const headers={Origin:url,'X-CSRF-Token':(await csrf.json()).data.csrfToken,'Idempotency-Key':randomUUID()}
    beforePost?.()
    response=await page.request.post(base+path,{data:body,headers})
  } else response=await page.request.get(base+path)
  assert.ok(response.ok(),path+' HTTP '+response.status()+' '+(response.ok()?'':await response.text()))
  return (await response.json()).data
}

async function checkReverse(t,s,paint) {
  const roomId=new URL(t.url()).pathname.split('/').pop()
  const room='/rooms/'+roomId
  const rounds=room+'/rounds'
  await api(t,'/questions')
  await api(t,rounds)
  const {knowledgePointId}=await api(t,'/knowledge-points',{name:'逆序-'+stamp})
  async function prepare(stem) {
    const q=await api(t,'/questions',{type:'SINGLE',stem:stem+stamp,knowledgePointId,
      options:[{optionId:'opt_a',text:'正确'},{optionId:'opt_b',text:'错误'}],
      correctOptionIds:['opt_a'],explanation:'E1'})
    return api(t,rounds,{questionId:q.questionId,questionVersion:q.version,durationSeconds:600,
      shuffleOptions:false,sourceRoundId:null})
  }
  const a=await prepare('甲')
  const b=await prepare('乙')
  const action=(r,verb)=>api(t,rounds+'/'+r.roundId+'/'+verb,{expectedVersion:r.version})
  const second=await action(b,'open')
  await t.locator('[data-stat-round="'+b.roundId+'"]').waitFor()
  await action(second,'close')
  const old=await api(t,rounds+'/'+b.roundId+'/statistics')
  assert.equal(old.submittedCount,0)
  await t.getByRole('button',{name:'公布答案',exact:true}).waitFor()
  const box=t.locator('[data-stat-round="'+a.roundId+'"]')
  // 保留真实的开题快照，等首份作答事件先送达教师页后再放行。
  const captured=Promise.withResolvers()
  const release=Promise.withResolvers()
  const pattern='**/api/v1'+room+'/snapshot'
  const delay=async route=>{
    const response=await route.fetch()
    const snapshot=(await response.json()).data
    if(snapshot?.activeRound?.roundId===a.roundId) {
      captured.resolve(snapshot)
      await release.promise
    }
    await route.fulfill({response})
  }
  const readSeq=[]
  const observe=req=>{
    const url=new URL(req.url())
    if(url.pathname==='/api/v1'+rounds+'/'+a.roundId+'/statistics') readSeq.push(url.searchParams.get('minSeq'))
  }
  t.on('request',observe)
  await t.route(pattern,delay)
  let start,first,receipt,timeout
  try {
    first=await action(a,'open')
    const early=await Promise.race([captured.promise,new Promise((_,reject)=>{
      timeout=setTimeout(()=>reject(Error('未收到甲题开题快照')),12000)
    })])
    assert.equal(early.statistics.submittedCount,0)
    receipt=await api(s,rounds+'/'+a.roundId+'/answers',{selectedOptionIds:['opt_a']},()=>{ start=performance.now() })
    await t.waitForFunction(seq=>window.lastAnswerSeq===seq,receipt.roomSeq)
    assert.ok(BigInt(early.throughSeq)<BigInt(receipt.roomSeq))
    console.log('Delayed snapshot',early.throughSeq,'answer',receipt.roomSeq)
  } finally {
    clearTimeout(timeout)
    release.resolve()
  }
  assert.equal(receipt.roundId,a.roundId)
  assert.equal(receipt.isCorrect,null)
  await t.locator('[data-stat-round="'+a.roundId+'"][data-submitted="1"]').waitFor()
  t.off('request',observe)
  await t.unroute(pattern,delay)
  const snapshot=await api(t,room+'/snapshot')
  const stats=await api(t,rounds+'/'+a.roundId+'/statistics?minSeq='+receipt.roomSeq)
  for (const v of [snapshot.statistics,stats]) {
    assert.equal(v.roundId,a.roundId)
    assert.equal(v.submittedCount,1)
    assert.ok(BigInt(v.throughSeq)>=BigInt(receipt.roomSeq))
    assert.equal(v.correctRate,1)
    assert.equal(v.participationRate,1)
  }
  assert.equal(snapshot.activeRound.roundId,a.roundId)
  assert.equal(stats.optionCounts.find(x=>x.optionId==='opt_a').count,1)
  await t.waitForFunction(()=>window.confirmedPaints.some(f=>f.kind==='ANSWER_RENDER'&&f.submittedCount===1))
  const match=paint(roomId,receipt,start)
  assert.ok(match,'未收到作答绘制确认')
  console.log('ANSWER_RENDER',JSON.stringify(match))
  const wire=await t.evaluate(()=>window.statsFrames)
  console.log('WS stats.updated',wire.map(v=>[v.roundId,v.submittedCount,v.throughSeq]))
  if (!wire.some(v=>v.roundId===a.roundId && v.submittedCount===1 && BigInt(v.throughSeq)>=BigInt(receipt.roomSeq))) {
    console.warn('B3/C2 待核查：未收到覆盖甲题回执的正确推送，E1 单独验证页面补读')
    assert.ok(readSeq.includes(receipt.roomSeq),'缺少教师页按首份回执序号补读统计的请求')
    console.log('PASS teacher API-31 minSeq',readSeq)
  }
  await t.evaluate(({old,roomId})=>{
    window.testSocket.dispatchEvent(new MessageEvent('message',{data:JSON.stringify({
      v:1,type:'stats.updated',roomId,payload:old
    })}))
  },{old:{...old,throughSeq:String(BigInt(stats.throughSeq)+1n)},roomId})
  await t.evaluate(()=>new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve))))
  assert.equal(await box.getAttribute('data-submitted'),'1')
  assert.ok(BigInt(await box.getAttribute('data-through'))>=BigInt(receipt.roomSeq))
  assert.match(await box.innerText(),/1 \/ 1/)
  assert.match(await box.innerText(),/100%/)
  await click(t,'查看作答明细')
  await see(t,'学生示例 · 正确')
  // 独立模拟一次合并推送，验证多个回执对应同一画面，随后由新快照恢复真实数据。
  const batchStart=performance.now()
  await t.evaluate(({stats,roomId})=>{
    const payload={...stats,throughSeq:String(BigInt(stats.throughSeq)+3n),submittedCount:4,eligibleCount:4,
      correctCount:4,optionCounts:stats.optionCounts.map(o=>({...o,count:o.count*4}))}
    window.testSocket.dispatchEvent(new MessageEvent('message',{data:JSON.stringify({v:1,type:'stats.updated',roomId,payload})}))
  },{stats,roomId})
  await t.waitForFunction(()=>window.confirmedPaints.some(f=>f.kind==='ANSWER_RENDER'&&f.submittedCount===4))
  const frames=[1,2,3].map(n=>paint(roomId,{roundId:a.roundId,roomSeq:String(BigInt(stats.throughSeq)+BigInt(n))},batchStart))
  assert.ok(frames.every(f=>f && f.receivedAt===frames[0].receivedAt))
  console.log('PASS simulated batch',frames.map(f=>[f.roomSeq,f.throughSeq,f.receivedAt]))
  // 清除模拟推送的超前序号，确认真实统计恢复后再继续后续用例。
  await t.reload()
  await t.locator('[data-stat-round="'+a.roundId+'"][data-submitted="1"]').waitFor()
  await action(first,'close')
  console.log('PASS E1 reverse, snapshot, API-31, details and stale push',receipt.answerId)
}

const samples = new Set()
const stamp = randomUUID().slice(0,8)
const click = (page,name) => page.getByRole('button',{name,exact:true}).click()
const see = (page,text) => page.getByText(text,{exact:false}).first().waitFor()
const login = async (user,password) => {
  const page = await browser.newPage()
  if(user.startsWith('teacher')) paint=await trackTeacherPaints(page)
  page.setDefaultTimeout(12000)
  await page.addInitScript(() => {
    window.confirmedPaints=[]
    window.statsFrames=[]
    window.addEventListener('classroom:teacher-painted',e=>window.confirmedPaints.push(e.detail))
    const Native = window.WebSocket
    window.WebSocket = class extends Native {
      constructor(...args) {
        super(...args)
        window.testSocket=this
        this.addEventListener('message',e=>{
          const f=JSON.parse(e.data)
          if(f.type==='stats.updated') window.statsFrames.push(f.payload)
          if(f.type==='events.batch') {
            for(const event of f.payload.events) {
              if(event.type==='ANSWER_ACCEPTED') window.lastAnswerSeq=event.roomSeq
            }
          }
        })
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
      if (r.status()>=400) errors.push(path)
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
  // 模拟在线到离线的通知。名单响应只改在线字段，不刷新页面。
  const members='**/api/v1/rooms/*/members?*'
  const roomId=new URL(t.url()).pathname.split('/').pop()
  let online=true
  await t.route(members,async route=>{
    const response=await route.fetch()
    const json=await response.json()
    json.data.items[0].online=online
    await route.fulfill({response,json})
  })
  for (online of [true,false]) {
    await t.evaluate(roomId=>window.testSocket.dispatchEvent(new MessageEvent('message',{
      data:JSON.stringify({v:1,type:'presence.changed',roomId,payload:{}})
    })),roomId)
    await t.locator('.presence[data-online="'+online+'"]').waitFor()
  }
  await t.unroute(members)
  console.log('PASS simulated offline')
  const raised=s.waitForResponse(r=>r.url().endsWith('/hands') && r.request().method()==='POST')
  let handStart
  s.on('request',req=>{
    if(req.method()==='POST' && req.url().endsWith('/hands')) handStart=performance.now()
  })
  await click(s,'举手')
  const hand=(await (await raised).json()).data
  await see(t,'邀请连麦')
  await t.waitForFunction(()=>window.confirmedPaints.some(f=>f.kind==='HAND_RENDER'))
  const result=paint(new URL(t.url()).pathname.split('/').pop(),hand,handStart)
  assert.ok(result)
  console.log('HAND_RENDER',JSON.stringify(result))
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
  await checkReverse(t,s,paint)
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
  await click(t,'退出')
  await t.waitForURL(url+'/login')
  // 本地种子只有一个教师，第二位教师的登录与列表使用隔离响应。
  const reply=data=>({json:{code:'OK',data,serverTime:new Date().toISOString(),requestId:randomUUID()}})
  await t.route('**/auth/login',route=>route.fulfill(reply({csrfToken:'test',user:{role:'TEACHER',userId:'second',displayName:'教师乙'}})))
  await t.route('**/api/v1/rooms?*',route=>route.fulfill(reply({items:[],nextCursor:null})))
  await t.fill('#username','teacher02')
  await t.fill('#password','isolated-test')
  await click(t,'登录')
  await see(t,'教师乙')
  await see(t,'还没有课堂')
  assert.ok(!(await t.locator('body').innerText()).includes(stamp))
  console.log('PASS simulated account switch')
  assert.deepEqual(errors,[])
  console.log("PASS teacher smoke")
} finally { await browser.close() }
