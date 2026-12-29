export const money = n => n == null ? '待核对' : '¥' + (Number(n) / 1e6).toFixed(6)
export const time = value => value ? new Date(value).toLocaleString('zh-CN', { hour12:false, timeZone:'Asia/Shanghai' }) : '—'
export const blank = () => ({
  provider:'', label:'', model:'deepseek-chat', backup:'qwen-turbo',
  daily:1000000, burst:100000, rpm:30, policy:'BLOCK', enabled:true,
  detectJson:false, primaryChannel:'primary', escalationChannel:'secondary', escalateMinutes:5, sandbox:false
})
export const edit = l => ({
  ...blank(), provider:l.provider_id, label:l.label, daily:l.daily, burst:l.burst, rpm:l.rpm,
  policy:l.policy, model:l.model, backup:l.backup, enabled:l.enabled, detectJson:l.detect_json,
  escalateMinutes:l.escalate_minutes, sandbox:l.sandbox
})
export const status = {
  OPEN:'待认领', ACK:'处理中', RESOLVED:'已恢复', PENDING:'等待投递', SENDING:'投递中',
  DELIVERED:'渠道已接收', FAILED:'投递失败', REVIEW:'待核对', SETTLED:'已估算',
  BLOCKED:'已阻断', RESERVED:'已预扣', RPM:'访客限频', BURST:'突发超限', DAILY:'日预算超限',
  FALLBACK:'模型降级', BAD_JSON:'格式异常', EMPTY:'空回复', TIMEOUT:'超时', TRUNCATED:'流中断',
  EXPIRED:'预扣超时', MISSING_USAGE:'缺少用量', UPSTREAM:'上游错误', INTERRUPTED:'连接中断'
}
export async function api(path, data, method=data?'POST':'GET') {
  const r = await fetch('/api/'+path, {
    method, headers:{'Content-Type':'application/json','X-TokenFuse-Console':'1'},
    body:data ? JSON.stringify(data) : undefined
  })
  if (r.status===401) window.dispatchEvent(new Event('signed-out'))
  if (!r.ok) throw new Error(({400:'请检查表单和策略参数',401:'登录已失效或账号密码错误',
    403:'没有该操作权限',409:'状态已变化，请刷新后重试'})[r.status] || '请求失败 · '+r.status)
  const text = await r.text()
  return text ? JSON.parse(text) : null
}
