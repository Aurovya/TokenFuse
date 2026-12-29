import { test, expect } from '@playwright/test'
import { randomUUID } from 'node:crypto'

test.use({baseURL:process.env.WEB_URL || 'http://127.0.0.1:8088'})
test('operator follows a model call through incident resolution',async({page,request})=>{
  const tag=randomUUID().slice(0,8)
  const click=name=>page.getByRole('button',{name,exact:true}).click()
  const fill=(label,text)=>page.getByLabel(label,{exact:true}).fill(text)
  await page.goto('/#/guardrails')
  await fill('账号','care')
  await fill('密码',process.env.CARE_PASSWORD)
  await click('登录')
  await click('添加上游')
  await fill('上游名称','local-'+tag)
  await fill('上游密钥',randomUUID())
  await click('保存')
  await expect(page.getByText('上游已添加')).toBeVisible()
  await click('新建业务线')
  await fill('业务线名称','客服演示-'+tag)
  await page.getByRole('combobox',{name:'模型上游',exact:true}).selectOption({label:'local-'+tag})
  await page.getByLabel('检查 JSON 回复').check()
  await click('保存')
  const token=await page.getByTestId('token').innerText()
  await click('已保存')
  await page.reload()
  await expect(page.getByText('客服演示-'+tag)).toBeVisible()
  await expect(page.getByText(token)).toHaveCount(0)
  for(let n=0;n<3;n++) {
    const r=await request.post('/v1/chat/completions',{
      headers:{Authorization:'Bearer '+token,'X-End-User-Id':tag},
      data:{messages:[{role:'user',content:'broken'}]}
    })
    expect(r.status()).toBe(200)
    console.log('request',r.headers()['x-request-id'])
  }
  await page.getByText('客服演示-'+tag).click()
  await expect(page.getByText(/格式异常 × 3/)).toBeVisible()
  await click('认领')
  await click('恢复')
  await expect(page.getByText(/已恢复 care/)).toBeVisible()
  await click('投递记录')
  await expect(async()=>{
    await click('刷新数据')
    await expect(page.getByText('渠道已接收')).toBeVisible({timeout:1500})
  }).toPass({timeout:10000})
  await page.getByRole('link',{name:'运营总览'}).click()
  await expect(page.getByText('客服演示-'+tag)).toBeVisible()
  await click('退出')
  await expect(page.getByRole('button',{name:'登录'})).toBeVisible()
})
