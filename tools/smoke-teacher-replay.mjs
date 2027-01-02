// E 与 G 的六人样例。只在本机测试库创建独立课堂，复用真实登录、回执和回放接口。
import { trackTeacherPaints } from './teacher-paints.mjs'
import { createRequire } from 'node:module'
import { randomUUID } from 'node:crypto'
import { mkdirSync } from 'node:fs'
import assert from 'node:assert/strict'

const { chromium } = createRequire(import.meta.url)('playwright')
const url = process.env.E_TEST_URL
assert.ok(url && ['localhost','127.0.0.1'].includes(new URL(url).hostname))
assert.ok(process.env.SEED_TEACHER_PASSWORD && process.env.SEED_STUDENT_PASSWORD)
const browser = await chromium.launch(process.env.CHROMIUM_PATH ? {executablePath:process.env.CHROMIUM_PATH} : {channel:'chrome'})
const tag = randomUUID().slice(0,8)
const errors = []
const explanation = '同一请求重试时，服务端应返回首次成功的回执，避免重复写入。'
const followUp = '先查已保存的回执，再判断是否允许新提交。这样即使已经截止，也能找回首次结果。'

async function session(username, password) {
  const context = await browser.newContext({baseURL:url, ignoreHTTPSErrors:true})
  context.setDefaultTimeout(12000)
  const http = context.request
  let token = (await (await http.get('/api/v1/auth/csrf')).json()).data.csrfToken
  async function call(path, data, method = data === undefined ? 'GET' : 'POST') {
    const response = await http.fetch('/api/v1'+path, {
      method, data, headers:{Origin:url,'X-CSRF-Token':token,'Idempotency-Key':randomUUID()},
    })
    const body = await response.json()
    assert.ok(response.ok() && body.code==='OK',path+' '+response.status()+' '+body.code+' '+body.requestId)
    return body.data
  }
  token = (await call('/auth/login',{username,password})).csrfToken
  return {context,call}
}

async function openPage(context, path, setup) {
  const page = await context.newPage()
  page.on('pageerror', e=>errors.push(e.message))
  page.on('response', r=>{
    const path = new URL(r.url()).pathname
    if (path.startsWith('/api/') && r.status()>=400) errors.push(path+' '+r.status())
  })
  if (setup) await setup(page)
  await page.goto(path)
  return page
}

// 只保留教学面板和回放卡片，不截取加入码、登录信息和网络配置。
async function capture(locator, name) {
  if (!process.argv.includes('--screenshots')) return
  mkdirSync('artifacts/demo', {recursive:true})
  await locator.screenshot({path:'artifacts/demo/'+name+'.png', animations:'disabled'})
}

const click = (p,name)=>p.getByRole('button',{name,exact:true}).click()
async function seek(page,seq) {
  await page.fill('#jump',seq)
  await click(page,'定位')
  await page.getByText('已应用 '+seq,{exact:true}).waitFor()
  return page.locator('body').innerText()
}

try {
  const teacher = await session('teacher01',process.env.SEED_TEACHER_PASSWORD)
  const students = []
  for (let i=1;i<=6;i++) students.push(await session('student0'+i,process.env.SEED_STUDENT_PASSWORD))
  const post=teacher.call
  const {knowledgePointId}=await post('/knowledge-points',{name:'幂等与重试 · '+tag})
  const {roomId,joinCode}=await post('/rooms',{title:'分布式课堂 · 断线后怎样找回答案 · '+tag,capacity:8})
  const room='/rooms/'+roomId
  const rounds=room+'/rounds'
  const checkpoints={}
  async function mark(label) { checkpoints[label]=(await post(room+'/snapshot')).throughSeq }
  const started=await post(room+'/start',{expectedVersion:1})
  for (const student of students.slice(0,5)) await student.call('/memberships',{joinCode})

  async function prepare(stem,sourceRoundId=null) {
    const q=await post('/questions',{type:'SINGLE',knowledgePointId,
      stem:stem+' · '+(sourceRoundId ? '第一次提交已成功，截止后用原键重试相同答案，服务端应怎样处理？'
        : '提交成功后网络断开，学生用同一个幂等键重试相同答案，应收到什么？'),
      options:[
        {optionId:'opt_a',text:sourceRoundId ? '返回之前保存的回执' : '第一次提交的回执'},
        {optionId:'opt_b',text:sourceRoundId ? '直接按超时拒绝' : '新生成的第二份答案'}
      ],
      correctOptionIds:['opt_a'],explanation:sourceRoundId ? followUp : explanation})
    const r=await post(rounds,{questionId:q.questionId,questionVersion:q.version,durationSeconds:600,
      shuffleOptions:true,sourceRoundId})
    await post(rounds+'/'+r.roundId+'/open',{expectedVersion:r.version})
    return r.roundId
  }
  async function submit(id, correct) {
    // 不刷新页面。读取同一控制器时钟，逐条核对真实回执对应的第一帧。
    let lookup
    const page=await openPage(teacher.context,'/teacher'+room,async p=>{ lookup=await trackTeacherPaints(p) })
    const box=page.locator('[data-stat-round="'+id+'"]')
    await box.waitFor()
    await page.locator('[data-stat-round="'+id+'"][data-submitted="0"]').waitFor()
    const receipts=[]
    for (const [i,ok] of correct.entries()) {
      const start=performance.now()
      const a=await students[i].call(rounds+'/'+id+'/answers',{selectedOptionIds:[ok?'opt_a':'opt_b']})
      assert.equal(a.isCorrect,null)
      receipts.push({a,start})
    }
    await page.locator('[data-stat-round="'+id+'"][data-submitted="'+correct.length+'"]').waitFor()
    const text=await box.innerText()
    assert.ok(text.includes('100%') && text.includes(correct.length===5?'60%':'83.33%'),text)
    const until=performance.now()+4000
    while (receipts.some(({a,start})=>!lookup(roomId,a,start)) && performance.now()<until) {
      await new Promise(resolve=>setTimeout(resolve,30))
    }
    const frames=receipts.map(({a,start})=>lookup(roomId,a,start))
    assert.ok(frames.every(f=>f && f.roundId===id))
    console.log('PASS real answer frames',frames.map(f=>[f.roomSeq,f.throughSeq,Math.round(f.durationMs)]))
    await page.close()
  }
  const original = await prepare('原题')
  await mark('open')
  await students[5].call('/memberships',{joinCode})
  assert.equal((await students[5].call(rounds+'/'+original)).eligible,false)
  await submit(original,[true,true,true,false,false])
  await mark('answered')
  const caller=students[4]
  const hand=await caller.call(room+'/hands',undefined,'POST')
  await mark('hand')
  const call=await post(room+'/calls',{studentId:hand.userId,handId:hand.handId})
  await mark('invite')
  const path=room+'/calls/'+call.callId
  await caller.call(path,{action:'ACCEPT',expectedVersion:call.version},'PATCH')
  await post(path+'/messages',{text:'课堂留言'+tag})
  await mark('text')
  await post(rounds+'/'+original+'/close',{expectedVersion:2})
  await mark('closed')
  // 调度器异步写入。先确认存在非零基线，再公布并验证后续增量。
  const deadline=performance.now()+15000
  while ((await post(room+'/replay/snapshot?atSeq='+checkpoints.closed)).snapshotSeq==='0') {
    assert.ok(performance.now()<deadline,'未生成历史快照，请检查快照调度器')
    await new Promise(resolve=>setTimeout(resolve,750))
  }
  await post(rounds+'/'+original+'/reveal',{expectedVersion:3})
  await mark('revealed')
  const second=await prepare('二测',original)
  await submit(second,[true,true,true,true,false,true])
  await post(rounds+'/'+second+'/close',{expectedVersion:2})
  await post(rounds+'/'+second+'/reveal',{expectedVersion:3})
  await mark('second')
  await post(room+'/end',{expectedVersion:started.version})
  console.log({roomId,original,second,checkpoints})

  const t=await openPage(teacher.context,'/teacher'+room)
  await t.locator('[data-stat-round="'+second+'"][data-submitted="6"]').waitFor()
  await click(t,'比较两次测验')
  await t.getByText(/共同作答 5 人.*60%.*80%/).waitFor()
  await t.getByText('变化 20 个百分点').waitFor()
  await capture(t.locator('section.teach'), 'comparison')
  await click(t,'诊断与二测')
  await t.getByText(/2 轮.*6 人.*8 \/ 11 份正确/).waitFor()
  await capture(t.locator('section.teach'), 'diagnostics')
  if (process.argv.includes('--screenshots')) {
    await click(t,'监控看板')
    await t.locator('section.teach .metrics:visible').waitFor()
    await capture(t.locator('section.teach'), 'dashboard')
  }
  console.log('PASS comparison and diagnostics')
  await t.getByRole('link',{name:/课堂回放/}).click()
  await t.locator('#jump').waitFor()
  const history=t.locator('[data-replay-round]')
  const check = async (forcedReplay=false) => {
    const views=[]
    for (const [label,seq] of Object.entries(checkpoints)) {
      const body=await seek(t,seq)
      const card=await history.innerText()
      assert.ok(!body.includes('本轮不参与作答'))
      assert.equal(await history.getAttribute('data-replay-round'),label==='second'?second:original)
      assert.ok(card.includes(label==='second' ? followUp : explanation),label+' 缺少教师可见的答案解析')
      const [eligible,n,ok]=label==='second'?[6,6,5]:label==='open'?[5,0,0]:[5,5,3]
      assert.ok(card.includes('已作答 '+n+' / '+eligible+' 人'),card)
      assert.ok(card.includes('正确 '+ok+' 人'),card)
      for(const [id,count] of [['opt_a',ok],['opt_b',n-ok]]) {
        assert.equal(await history.locator('[data-option="'+id+'"] b').innerText(),count+' 次')
      }
      assert.equal(body.includes('举手队列'),label==='hand',label)
      if(label==='invite') assert.ok(body.includes('邀请中'))
      if(label==='text') assert.ok(body.includes('课堂留言'+tag))
      if(label==='closed') assert.ok(card.includes('仅教师可见'))
      if(label==='revealed') assert.ok(card.includes('已公布'))
      if (label==='revealed' && !forcedReplay) await capture(history, 'replay')
      views.push(body)
    }
    return views
  }
  const sources=[]
  const remember=response=>{
    if(response.url().includes('/replay/snapshot?')) sources.push(response.json().then(({data})=>data))
  }
  t.on('response',remember)
  const normal=await check()
  t.off('response',remember)
  const bases=await Promise.all(sources)
  console.log('API-43 snapshotSeq',bases.map(v=>[v.requestedSeq,v.snapshotSeq]))
  assert.equal(bases.length,Object.keys(checkpoints).length)
  assert.ok(bases.some(v=>BigInt(v.snapshotSeq)>0n && BigInt(v.snapshotSeq)<BigInt(v.requestedSeq)),
    '没有验证非零快照加增量事件')
  // 保留同一真实事件流，强制每次定位以 API-43 返回的初始快照为起点。
  const initial=await post(room+'/replay/snapshot?atSeq=0')
  assert.equal(initial.snapshotSeq,'0')
  let forced=0
  await t.route('**/replay/snapshot?*',route=>{
    forced++
    const atSeq = new URL(route.request().url()).searchParams.get('atSeq')
    return route.fulfill({json:{code:'OK',data:{...initial,requestedSeq:atSeq},serverTime:new Date().toISOString(),requestId:randomUUID()}})
  })
  assert.deepEqual(await check(true),normal)
  assert.equal(forced,Object.keys(checkpoints).length)
  const student=await openPage(students[0].context,'/student'+room+'/replay')
  const before=await seek(student,checkpoints.closed)
  assert.ok(!before.includes(explanation) && !before.includes('仅教师可见'))
  assert.ok((await seek(student,checkpoints.revealed)).includes(explanation))
  assert.deepEqual(errors,[])
  console.log('PASS teacher replay: eight checkpoints, two sources, student visibility')
} finally {
  await browser.close()
}
