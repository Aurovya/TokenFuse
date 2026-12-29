<script setup>
import { ref, computed, onMounted } from 'vue'
import { api, money } from './lib'
import Policies from './Policies.vue'
import Audit from './Audit.vue'

const routes = {overview:'运营总览',guardrails:'业务线与红线',incidents:'事故与调用'}
const user = ref(), config = ref(), overview = ref(), error = ref(''), busy = ref(false)
const sandbox = ref(false), login = ref({name:'',password:''}), ready = ref(false)
const route = ref(location.hash)
const path = computed(()=>route.value.slice(2).split('?')[0] || 'overview')
const title = computed(()=>routes[path.value] || routes.overview)
const canWrite = computed(()=>user.value.role!=='VIEWER')
const metrics = computed(()=>Object.entries({calls:'今日请求',cost:'估算成本',pending:'预扣待核对',blocked:'阻断次数',fallback:'降级次数',incidents:'活跃事故'})
  .map(([key,label])=>{
    const n = overview.value.lines.reduce((a,l)=>a+Number(l[key]),0)
    return {label,value:['cost','pending'].includes(key) ? money(n) : n}
  }))
function clear() {
  user.value=null
  config.value=null
  overview.value=null
  sandbox.value=false
  login.value.password=''
}
window.addEventListener('signed-out',clear)
window.addEventListener('hashchange',()=>{ route.value=location.hash; refresh() })
async function run(fn) {
  busy.value=true
  error.value=''
  try { await fn() } catch(e) { error.value=e.message }
  finally { busy.value=false }
}
async function load() {
  if(!user.value) return
  config.value=await api('config')
  overview.value=await api('overview?sandbox='+sandbox.value)
}
function refresh() { return run(load) }
function signIn() {
  run(async()=>{
    user.value=await api('login',login.value)
    login.value.password=''
    await load()
  })
}
async function signOut() {
  await run(async()=>{ await api('logout',{}); clear(); location.hash='' })
}
onMounted(async()=>{
  try { user.value=await api('me') } catch { /* no session */ }
  ready.value=true
  if(user.value) await refresh()
})
</script>

<template>
  <section v-if="ready && !user" class="login">
    <form @submit.prevent="signIn">
      <strong class="brand"><i></i>TokenFuse</strong>
      <h1>登录控制台</h1>
      <label>账号<input v-model.trim="login.name" required autocomplete="username"></label>
      <label>密码<input v-model="login.password" required type="password" autocomplete="current-password"></label>
      <p v-if="error" role="alert">{{error}}</p>
      <button class="primary" :disabled="busy">登录</button>
    </form>
  </section>
  <template v-if="user">
    <aside>
      <strong class="brand"><i></i>TokenFuse</strong>
      <nav><a v-for="(name,key) in routes" :key="key" :class="{selected:name===title}" :href="'#/'+key">{{name}}</a></nav>
      <span class="account">{{user.name}} · {{user.role}} <button @click="signOut">退出</button></span>
    </aside>
    <main>
      <header><div><small>成本止损 / 异常值班</small><h1>{{title}}</h1></div>
        <button :disabled="busy" @click="refresh">刷新数据</button>
      </header>
      <p v-if="error" role="alert">{{error}}</p>
      <template v-if="config && overview">
        <Policies v-if="path==='guardrails'" :config="config" :user="user" :write="canWrite" @refresh="refresh"/>
        <Audit v-else-if="path==='incidents'" :config="config" :user="user" :write="canWrite" :key="route"/>
        <template v-else>
          <div class="bar"><strong>今日工作台 · 北京时间</strong>
            <label class="check" v-if="user.sandbox"><input type="checkbox" v-model="sandbox" @change="refresh">仅演练数据</label>
          </div>
          <section class="metrics"><article v-for="m in metrics" :key="m.label"><small>{{m.label}}</small><b>{{m.value}}</b></article></section>
          <article>
            <div class="bar"><h2>业务线消耗</h2><a href="#/guardrails">管理红线 →</a></div>
            <div class="scroll"><table><thead><tr><th>业务线</th><th>请求</th><th>估算成本</th><th>预扣待核对</th><th>阻断 / 降级</th><th>活跃事故</th></tr></thead>
              <tbody><tr v-for="l in overview.lines" :key="l.id">
                <td><a :href="'#/incidents?kind=calls&line='+l.id">{{l.label}}</a></td>
                <td>{{l.calls}}</td><td>{{money(l.cost)}}</td><td>{{money(l.pending)}}</td><td>{{l.blocked}} / {{l.fallback}}</td>
                <td><a :href="'#/incidents?line='+l.id">{{l.incidents}}</a></td>
              </tr></tbody></table></div>
            <p v-if="!overview.lines.length">暂无业务线。请先在「业务线与红线」添加上游和业务线。</p>
          </article>
          <article>
            <h2>访客成本前五</h2>
            <div class="bar" v-for="v in overview.visitors" :key="v.visitor">
              <span>{{v.visitor}}</span><span>{{v.calls}} 次　{{money(v.cost)}}</span>
            </div>
            <p v-if="!overview.visitors.length">暂无调用记录</p>
          </article>
          <small>按本地模型参考价估算。未知用量保留预扣，金额不作为结算账单。</small>
        </template>
      </template>
    </main>
  </template>
</template>
