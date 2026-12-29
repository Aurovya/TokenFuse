import { createServer } from 'node:http'
import { setTimeout as delay } from 'node:timers/promises'

const calls = [], receipts = [], delivered = new Set()
let failures = 0
createServer(async (req, res) => {
  const send = (data, status = 200) => {
    res.writeHead(status, { 'content-type': 'application/json' })
    res.end(JSON.stringify(data))
  }
  if (req.url === '/stats') return send({ calls, receipts })
  if (req.method !== 'POST') return send({}, 404)
  let raw = ''
  for await (const chunk of req) raw += chunk
  if (req.url === '/fail-once') { failures++; return send({}) }
  let body
  try { body = JSON.parse(raw) } catch { return send({}, 400) }
  if (['/primary', '/secondary'].includes(req.url)) {
    const id = req.headers['idempotency-key']
    if (!id || !body.text?.content) return send({}, 400)
    if (failures) {
      failures--
      return send({ errcode: 1 })
    }
    if (!delivered.has(id)) {
      delivered.add(id)
      receipts.push({ id, channel: req.url, batch: req.headers['x-dispatch-id'], text: body.text.content })
    }
    return send({ errcode: 0 })
  }
  if (req.url !== '/v1/chat/completions') return send({}, 404)
  const mode = body.messages.at(-1).content
  calls.push({ id: req.headers['x-request-id'], model: body.model })
  if (mode === 'error') return send({}, 503)
  if (mode === 'timeout') await delay(65000)
  const content = mode === 'broken' ? '{"answer":' : mode === 'empty' ? '' : '{"answer":"已为您查询订单"}'
  const usage = mode === 'unknown' ? undefined : { prompt_tokens: 1000, completion_tokens: 500, total_tokens: 1500 }
  if (!body.stream) return send({ choices: [{ message: { role: 'assistant', content } }], usage })
  res.writeHead(200, { 'content-type': 'text/event-stream' })
  const emit = data => res.write('data: ' + JSON.stringify(data) + '\n\n')
  emit({ choices: [{ delta: { content: content.slice(0, 5) } }] })
  if (mode === 'slow') await delay(4000)
  if (mode === 'cut') return res.end()
  emit({ choices: [{ delta: { content: content.slice(5) } }] })
  emit({ choices: [], usage })
  res.end('data: [DONE]\n\n')
}).listen(Number(process.env.STUB_PORT || 8082), process.env.STUB_BIND || '127.0.0.1')
