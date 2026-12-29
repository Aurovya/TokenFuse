<script setup>
import { ref, reactive, watch, onMounted } from 'vue'
import { api, money, time, status } from './lib'

const props=defineProps(['config','user','write'])
const query=new URLSearchParams(location.hash.split('?')[1])
const tabs={incidents:'事故',calls:'调用明细',deliveries:'通知投递'}
const kind=ref(Object.hasOwn(tabs,query.get('kind')) ? query.get('kind') : 'incidents')
const filters=reactive({line:query.get('line')||'',visitor:'',reason:'',state:'',incident:'',page:1})
const rows=ref([]), error=ref(''), loading=ref(false)
let generation=0
async function load(page=1) {
  const current=++generation
  filters.page=page
  loading.value=true
  error.value=''
  try {
    const data=await api(kind.value+'?'+new URLSearchParams(filters))
    if(current===generation) rows.value=data
  } catch(e) { error.value=e.message }
  finally { if(current===generation) loading.value=false }
}
function tab(name,id='') {
  kind.value=name
  Object.assign(filters,{state:'',visitor:'',reason:'',incident:id})
  rows.value=[]
  load()
}
async function act(item,action) {
  try {
    await api('incidents/'+item.id+'/'+action,{})
    await load(filters.page)
  } catch(e) { await load(filters.page); error.value=e.message }
}
onMounted(()=>load())
watch(()=>props.config,()=>load(filters.page))
</script>
<template>
  <article>
    <div class="controls">
      <button v-for="(name,key) in tabs" :key="key" :class="{primary:kind===key}" @click="tab(key)">{{name}}</button>
    </div>
    <form class="controls" @submit.prevent="load()">
      <select v-model="filters.line" aria-label="筛选业务线" @change="filters.incident='';load()">
        <option value="">全部业务线</option><option v-for="l in config.lines" :value="l.id" :key="l.id">{{l.label}}</option>
      </select>
      <select v-if="kind!=='deliveries'" v-model="filters.reason" aria-label="异常类型">
        <option value="">全部原因</option>
        <option v-for="key in ['RPM','DAILY','BURST','BAD_JSON','EMPTY','FALLBACK','MISSING_USAGE','TIMEOUT','TRUNCATED','INTERRUPTED','UPSTREAM','EXPIRED']" :key="key" :value="key">{{status[key]}}</option>
      </select>
      <select v-if="kind!=='deliveries'" v-model="filters.state" aria-label="状态">
        <option value="">全部状态</option>
        <option v-for="key in kind==='calls'?['BLOCKED','SETTLED','REVIEW','RESERVED']:['OPEN','ACK','RESOLVED']" :key="key" :value="key">{{status[key]}}</option>
      </select>
      <input v-if="kind==='calls'" v-model.trim="filters.visitor" placeholder="访客编号">
      <button>查询</button>
      <button v-if="filters.incident" type="button" @click="tab(kind)">清除事故筛选 ×</button>
    </form>
    <p role="alert" v-if="error">{{error}}</p>
    <div class="scroll" v-if="kind==='calls'">
      <table><thead><tr><th>请求号 / 时间</th><th>业务线 / 访客</th><th>模型</th><th>状态 / 原因</th><th>输入 / 输出</th><th>预扣 / 估算成本</th></tr></thead>
        <tbody><tr v-for="r in rows" :key="r.id">
          <td>{{r.id}}<br><small>{{time(r.started)}}</small></td><td>{{r.label}} / {{r.visitor}}</td>
          <td>{{r.model}} {{r.downgraded?'· 降级':''}}</td>
          <td>{{status[r.state]}} / {{status[r.reason]||'—'}}</td><td>{{r.input_tokens??'—'}} / {{r.output_tokens??'—'}}</td>
          <td>{{money(r.reserved)}} / {{money(r.cost)}}</td>
        </tr></tbody>
      </table>
    </div>
    <div class="scroll" v-else-if="kind==='deliveries'">
      <table><thead><tr><th>业务线</th><th>通知 / 批次</th><th>通道</th><th>尝试</th><th>状态</th><th>完成时间</th></tr></thead>
        <tbody><tr v-for="r in rows" :key="r.id">
          <td>{{r.label}}</td><td>{{r.id}}<br><small>{{r.batch||'—'}}</small></td><td>{{r.channel}}</td>
          <td>{{r.attempts}}</td><td>{{status[r.status]}}</td><td>{{time(r.completed)}}</td>
        </tr></tbody>
      </table>
    </div>
    <section v-else v-for="r in rows" :key="r.id" class="incident">
      <div class="bar"><strong>{{r.label}} · {{status[r.reason]}} × {{r.hits}}</strong><b>{{status[r.state]}} {{r.assigned}}</b></div>
      <p>{{r.summary}} · {{r.id}}</p>
      <small>建单 {{time(r.opened)}}　升级 {{time(r.escalated)}}　认领 {{time(r.acknowledged)}}　恢复 {{time(r.resolved)}}</small>
      <div class="controls">
        <button @click="tab('calls',r.id)">关联调用</button><button @click="tab('deliveries',r.id)">投递记录</button>
        <button v-if="write && r.state==='OPEN'" class="primary" @click="act(r,'ack')">认领</button>
        <button v-if="write && r.state==='ACK' && (r.assigned===user.name || user.role==='ADMIN')" class="primary" @click="act(r,'resolve')">恢复</button>
        <button v-if="write && user.sandbox && r.sandbox && !r.escalated && r.state==='OPEN'" @click="act(r,'escalate')">模拟升级</button>
      </div>
    </section>
    <p v-if="loading">正在加载…</p>
    <p v-else-if="!rows.length">没有符合条件的记录</p>
    <div class="bar">
      <button :disabled="filters.page<=1" @click="load(filters.page-1)">上一页</button>第 {{filters.page}} 页
      <button :disabled="rows.length<25" @click="load(filters.page+1)">下一页</button>
    </div>
  </article>
</template>
