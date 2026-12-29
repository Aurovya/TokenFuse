<script setup>
import { ref, computed } from 'vue'
import { api, blank, edit, money } from './lib'

const props = defineProps(['config','user','write'])
const emit = defineEmits(['refresh'])
const modal=ref(), form=ref(blank()), editing=ref(), owner=ref(), provider=ref({})
const token=ref(''), mode=ref(''), error=ref(''), busy=ref(false), notice=ref('')
const sources=computed(()=>props.config.providers.filter(p=>p.enabled && p.owner===owner.value))
const drill=ref('FREE_BURST_BLOCK'), source=ref('')
function open(kind,line) {
  mode.value=kind
  error.value=notice.value=token.value=''
  owner.value=line?.owner || props.user.name
  editing.value=line?.id
  provider.value={label:'',secret:'',endpoint:props.config.endpoints[0]}
  form.value=line ? edit(line) : {...blank(),provider:sources.value[0]?.id || ''}
  modal.value.showModal()
}
async function run(fn) {
  error.value=notice.value=''
  busy.value=true
  try { await fn(); emit('refresh') } catch(e) { error.value=e.message }
  finally { busy.value=false }
}
function save() {
  run(async()=>{
    if(mode.value==='provider') {
      await api('providers',provider.value)
      notice.value='上游已添加'
    } else if(editing.value) {
      await api('lines/'+editing.value,form.value,'PUT')
      notice.value='策略已更新'
    } else {
      const result=await api('lines',form.value)
      token.value=result.plainSubKey
      mode.value='key'
      return
    }
    modal.value.close()
  })
}
function disable(p) {
  if(confirm('停用后，所有关联业务线将无法继续请求该上游。确认停用？'))
    run(()=>api('providers/'+p.id,undefined,'DELETE'))
}
function simulate() {
  run(async()=>{
    const result=await api('drills/'+drill.value+'?provider='+source.value,{})
    location.hash='/incidents?line='+result.line
  })
}
</script>
<template>
  <p v-if="notice">{{notice}}</p>
  <p v-if="error && !modal?.open" role="alert">{{error}}</p>
  <article>
    <div class="bar"><h2>模型上游</h2><button v-if="write" @click="open('provider')">添加上游</button></div>
    <p v-if="!config.providers.length">添加允许列表中的模拟上游，即可配置业务线。</p>
    <div class="bar row" v-for="p in config.providers" :key="p.id">
      <span>{{p.label}} · {{p.owner}}　<small>{{p.endpoint}}</small></span>
      <button v-if="p.enabled && write" @click="disable(p)" :disabled="busy">停用</button>
      <small v-else>{{p.enabled?'可用':'已停用'}}</small>
    </div>
  </article>
  <article>
    <div class="bar"><h2>业务线策略</h2><button v-if="write" class="primary" @click="open('line')">新建业务线</button></div>
    <div class="scroll"><table><thead><tr><th>业务线 / 子凭证</th><th>主模型</th><th>日预算 / 5 分钟</th><th>访客 RPM</th><th>超额策略</th><th>状态</th><th>操作</th></tr></thead>
      <tbody><tr v-for="l in config.lines" :key="l.id">
        <td><a :href="'#/incidents?line='+l.id">{{l.label}}</a> {{l.sandbox?'· 演练':''}}<br><small>•••• {{l.hint}}</small></td>
        <td>{{l.model}}</td><td>{{l.daily?money(l.daily):'不限'}} / {{l.burst?money(l.burst):'不限'}}</td><td>{{l.rpm||'不限'}}</td>
        <td>{{l.policy==='BLOCK'?'阻断':'降级为 '+l.backup}}</td>
        <td>{{!l.enabled?'已停用':config.providers.find(p=>p.id===l.provider_id)?.enabled?'启用':'上游停用'}}</td>
        <td><a :href="'#/incidents?kind=calls&line='+l.id">调用</a>
          <template v-if="write">
            <button @click="open('line',l)">编辑</button>
            <button :disabled="busy" @click="run(async()=>{await api('lines/'+l.id+'/test',{});notice='测试已排队，可在投递记录中查看'})">测试告警</button>
          </template>
        </td>
      </tr></tbody></table></div>
    <p v-if="!config.lines.length">暂无业务线</p>
  </article>
  <article v-if="user.sandbox && write">
    <h2>沙箱演练</h2>
    <p>每次演练生成独立业务线，结束后自动停用。仅支持本人配置的模拟上游。</p>
    <div class="controls">
      <select v-model="source" aria-label="模拟上游"><option value="">选择模拟上游</option>
        <option v-for="p in config.providers.filter(p=>p.enabled && p.owner===user.name)" :value="p.id" :key="p.id">{{p.label}}</option></select>
      <select v-model="drill" aria-label="演练方案"><option value="FREE_BURST_BLOCK">免费线突发阻断</option>
        <option value="VIP_FALLBACK_SAVE">VIP 线降级</option><option value="SILENT_BROKEN_JSON">静默 JSON 异常</option></select>
      <button @click="simulate" :disabled="!source||busy">开始演练</button>
    </div>
  </article>
  <dialog @cancel="busy && $event.preventDefault()" ref="modal" @close="token='';provider.secret=''">
    <form v-if="mode==='key'" method="dialog"><h2>子凭证仅展示一次</h2>
      <code data-testid="token">{{token}}</code><button class="primary">已保存</button></form>
    <form v-else @submit.prevent="save">
      <template v-if="mode==='provider'">
        <h2>添加上游</h2>
        <label>上游名称<input v-model.trim="provider.label" maxlength="64" required></label>
        <label>地址<select v-model="provider.endpoint"><option v-for="url in config.endpoints" :key="url">{{url}}</option></select></label>
        <label>上游密钥<input type="password" autocomplete="new-password" v-model.trim="provider.secret" required></label>
      </template>
      <template v-else>
        <h2>{{editing?'编辑业务线':'新建业务线'}}</h2>
        <div class="fields">
          <label>业务线名称<input v-model.trim="form.label" maxlength="64" required></label>
          <label>模型上游<select v-model="form.provider" required><option v-for="p in sources" :value="p.id" :key="p.id">{{p.label}}</option></select></label>
          <label>主模型<select v-model="form.model" @change="form.policy='BLOCK'"><option v-for="(_,name) in config.models" :key="name">{{name}}</option></select></label>
          <label>日预算超额<select v-model="form.policy"><option value="BLOCK">阻断</option><option value="FALLBACK" :disabled="form.model===form.backup">降级为 qwen-turbo</option></select></label>
          <label>日预算（微元）<input v-model.number="form.daily" type="number" min="0" required></label>
          <label>5 分钟限额（微元）<input v-model.number="form.burst" type="number" min="0" required></label>
          <label>每访客每分钟次数<input v-model.number="form.rpm" type="number" min="0" max="100000" required></label>
          <label>未认领升级（分钟）<input v-model.number="form.escalateMinutes" type="number" min="1" max="1440" required></label>
          <label class="check"><input type="checkbox" v-model="form.enabled">启用</label>
          <label class="check"><input type="checkbox" v-model="form.detectJson">检查 JSON 回复</label>
          <label v-if="user.sandbox" class="check"><input type="checkbox" v-model="form.sandbox" :disabled="!!editing">仅用于演练</label>
        </div>
        <small>限额与频次填 0 表示不限。1 元 = 100 万微元。降级可使用日预算的 150%，突发限额始终生效。告警从一级通道升级至二级。</small>
      </template>
      <p v-if="error" role="alert">{{error}}</p>
      <div class="bar"><button type="button" :disabled="busy" @click="modal.close()">取消</button>
        <button class="primary" :disabled="busy">保存</button></div>
    </form>
  </dialog>
</template>
