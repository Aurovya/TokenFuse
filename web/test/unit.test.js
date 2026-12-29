import test from 'node:test'
import assert from 'node:assert/strict'
import { blank, edit, money } from '../src/lib.js'

test('micro amounts and unknowns remain distinguishable',()=>{
  assert.equal(money(6000),'¥0.006000')
  assert.equal(money(null),'待核对')
  assert.equal(money(0),'¥0.000000')
})
test('editing preserves detection, sandbox and escalation settings without credentials',()=>{
  const policy=edit({provider_id:'a',sandbox:true,detect_json:true,escalate_minutes:8,hint:'abc'})
  assert.equal(policy.provider,'a')
  assert.equal(policy.detectJson,true)
  assert.equal(policy.escalateMinutes,8)
  assert.ok(policy.sandbox && !blank().sandbox && !policy.hint)
})
