import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import { setTimeout as wait } from 'node:timers/promises'

const env = process.env, api = env.CONSOLE_URL, stub = env.STUB_URL, relay = env.RELAY_URL
const headers = { 'Content-Type': 'application/json', 'X-TokenFuse-Console': '1' }
const stats = () => fetch(stub + '/stats').then(r => r.json())
const tag = randomUUID().slice(0,8)
const log = (...args) => console.log(tag, ...args)
async function session(name, password) {
  const res = await fetch(api+'/api/login',{method:'POST',headers,body:JSON.stringify({name,password})})
  assert.equal(res.status,200,'login '+name)
  const cookie = res.headers.get('set-cookie').split(';')[0]
  return async (path,body,code=200,method=body?'POST':'GET') => {
    const r = await fetch(api+'/api/'+path,{headers:{...headers,cookie},method,body:JSON.stringify(body)})
    const raw = await r.text()
    assert.equal(r.status,code,path+' '+raw.slice(0,220))
    return raw && JSON.parse(raw)
  }
}
async function until(read, match, timeout=12000) {
  const end = Date.now()+timeout
  do {
    const value = await read()
    if (match(value)) return value
    await wait(250)
  } while (Date.now()<end)
  throw new Error('timed out: '+match)
}
const user = await session('sales',env.SALES_PASSWORD)
const care = await session('care',env.CARE_PASSWORD)
const viewer = await session('viewer',env.VIEW_PASSWORD)
const config = await user('config')
assert.equal(config.endpoints.length,1,'test requires only a local simulator')
assert.ok([stub,'http://stub:8082'].includes(config.endpoints[0]),'refusing a non-simulator upstream')
const secret = randomUUID()
const params = { label:'模拟供应商 '+tag,endpoint:config.endpoints[0],secret }
await viewer('providers',params,403)
const {id:provider} = await user('providers',params)
const rule = {label:'售前试用 '+tag,provider,enabled:true,daily:0,burst:0,rpm:0,policy:'BLOCK',
  model:'deepseek-chat',backup:'qwen-turbo',detectJson:false,primaryChannel:'primary',
  escalationChannel:'secondary',escalateMinutes:1,sandbox:true}
const create = extra => user('lines',{...rule,...extra})
const list = (line,kind='calls') => user(kind+'?line='+line.id)
async function chat(line, mode='hello', {visitor='a',stream=false,code=200,key=randomUUID()}={}) {
  const r = await fetch(relay+'/v1/chat/completions',{method:'POST',
    headers:{'Content-Type':'application/json','Authorization':'Bearer '+line.plainSubKey,
      'X-End-User-Id':visitor,'Idempotency-Key':key},
    body:JSON.stringify({stream,messages:[{role:'user',content:mode}]})})
  const text = await r.text()
  assert.equal(r.status,code,mode+' '+text.slice(0,120))
  if (stream && mode==='hello') assert.match(text,/\[DONE\]/)
  return {id:r.headers.get('x-request-id'),model:r.headers.get('x-tokenfuse-actual-model'),
    fallback:r.headers.get('x-tokenfuse-fallback'),text}
}
const base = await create({})
await care('lines/'+base.id,rule,403,'PUT')
for (const kind of ['calls','incidents','deliveries']) await care(kind+'?line='+base.id,undefined,403)
assert.ok(!(await care('config')).lines.some(l=>l.id===base.id))
const saved = JSON.stringify(await user('config'))
assert.ok(!saved.includes(secret) && !saved.includes(base.plainSubKey))
await user('lines/'+base.id,rule,200,'PUT')
const before = (await stats()).calls.length
await chat({plainSubKey:'bad'},'hello',{code:401})
assert.equal((await stats()).calls.length,before)
log('A02 A03 permissions and secret boundaries passed')
const simple = await chat(base)
const stream = await chat(base,'hello',{stream:true})
assert.notEqual(simple.id,stream.id)
const both = await until(()=>list(base),v=>v.length===2 && v.every(c=>c.cost===6000))
assert.equal(both.reduce((s,c)=>s+c.cost,0),12000)
log('A04',simple.id,stream.id)
const rpm = await create({rpm:2})
await chat(rpm); await chat(rpm); await chat(rpm,'hello',{code:429}); await chat(rpm,'hello',{visitor:'b'})
for (const [field,reason] of [['daily','DAILY'],['burst','BURST']]) {
  const line = await create({[field]:6000})
  await chat(line)
  const n = (await stats()).calls.length
  const blocked = await chat(line,'hello',{code:429})
  assert.ok(blocked.text.includes(reason))
  assert.equal((await stats()).calls.length,n)
}
const vip = await create({policy:'FALLBACK',daily:2000})
const discounted = await chat(vip)
assert.equal(discounted.model,'qwen-turbo')
assert.equal(discounted.fallback,'true')
assert.equal((await stats()).calls.at(-1).model,discounted.model)
assert.equal((await list(vip))[0].cost,2000)
await chat(vip,'hello',{code:429})
log('A05 A06',discounted.id)
const concurrent = await create({daily:6000})
const jobs = await Promise.all(Array.from({length:10},(_,i)=>fetch(relay+'/v1/chat/completions',{
  method:'POST',headers:{...headers,'X-End-User-Id':'c'+i,Authorization:'Bearer '+concurrent.plainSubKey},
  body:JSON.stringify({messages:[{role:'user',content:'hello'}]})})))
assert.equal(jobs.filter(r=>r.status===200).length,1)
assert.equal(jobs.filter(r=>r.status===429).length,9)
await until(()=>list(concurrent,'deliveries'),v=>v[0]?.status==='DELIVERED')
const incident = async line => (await list(line,'incidents'))[0]
const delayed = await incident(concurrent)
await fetch(stub+'/fail-once',{method:'POST'})
const broken = await create({detectJson:true})
const key=randomUUID()
await chat(broken,'broken',{key})
await chat(broken,'broken',{key,code:409})
await chat(broken,'broken')
assert.equal(await incident(broken),undefined)
await chat(broken,'broken'); await chat(broken,'broken')
assert.equal((await list(broken)).length,4)
const first=await incident(broken)
assert.equal(first.hits,4)
assert.equal((await user('incidents?line='+broken.id+'&state=OPEN')).length,1)
assert.equal((await user('calls?line='+broken.id+'&state=SETTLED&reason=BAD_JSON&visitor=a')).length,4)
const action = (item,name,code) => user('incidents/'+item.id+'/'+name,{},code)
await action(first,'ack')
await action(first,'ack',409)
await action(first,'resolve')
assert.equal((await list(broken,'incidents'))[0].state,'RESOLVED')
const delivery = (await until(()=>list(broken,'deliveries'),v=>v[0]?.status==='DELIVERED'))[0]
assert.equal(delivery.attempts,2)
assert.equal((await stats()).receipts.filter(d=>d.id===delivery.id).length,1)
log('A07 A09',first.id,delivery.batch)
for(let i=0;i<3;i++) await chat(broken,'broken')
const next=await incident(broken)
assert.notEqual(next.id,first.id)
await action(next,'ack')
for (const [scenario,count] of [['FREE_BURST_BLOCK',15],['VIP_FALLBACK_SAVE',8],['SILENT_BROKEN_JSON',12]]) {
  const {line} = await user('drills/'+scenario+'?provider='+provider,{})
  const calls = await list({id:line})
  assert.equal(calls.length,count)
  if(count===15) assert.equal(calls.filter(c=>c.state==='BLOCKED').length,13)
  if(count===8) assert.ok(calls.every(c=>c.downgraded && c.cost===2000))
  const entry = await incident({id:line})
  assert.equal(entry.hits,count===15?13:count)
  const [job]=await until(()=>list({id:line},'deliveries'),v=>v[0]?.status==='DELIVERED')
  assert.ok((await stats()).receipts.some(r=>r.batch===job.batch))
  await action(entry,'ack')
}
log('A10 three isolated drills passed')
const failure = await create({})
await chat(failure,'timeout',{code:504})
await chat(failure,'unknown')
await chat(failure,'cut',{stream:true})
await chat(failure,'error',{code:502})
const response = await fetch(relay+'/v1/chat/completions',{method:'POST',
  headers:{...headers,'X-End-User-Id':'d',Authorization:'Bearer '+failure.plainSubKey},
  body:JSON.stringify({stream:true,messages:[{role:'user',content:'slow'}]})})
const reader = response.body.getReader()
await reader.read(); await reader.cancel()
await until(()=>list(failure),v=>v.length===5 && v.every(c=>c.state==='REVIEW' && c.cost===null && c.reserved===6000),70000)
log('A11 timeout, missing usage, interrupted streams passed')
await until(()=>list(concurrent,'deliveries'),v=>v.some(d=>d.level_no===2 && d.status==='DELIVERED'),75000)
await action(delayed,'ack'); await action(delayed,'resolve')
assert.ok(!(await list(broken,'deliveries')).some(d=>d.incident_id===first.id && d.level_no===2))
await user('providers/'+provider,undefined,200,'DELETE')
await chat(base,'hello',{code:403})
log('A08 scheduled escalation and resolution passed',delayed.id)
log('PASS')
