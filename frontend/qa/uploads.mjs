import assert from 'node:assert/strict'
import { join } from 'node:path'
import { run } from './harness.mjs'

await run(async ({ page, width, open, calls, setMock, fit }) => {
  const button = name => page.getByRole('button', { name, exact: true })
  const input = page.locator('input[type=file]')
  const queue = page.getByRole('region', { name: '上传队列' })
  const leave = page.getByRole('dialog', { name: '中断上传并离开？' })
  const navigate = async name => {
    if (width < 990) await button('显示侧栏').click()
    await page.getByRole('navigation', { name: '主导航' }).getByText(name, { exact: true }).click()
  }
  const shot = async name => {
    await fit()
    if (process.env.QA_SHOTS) await page.screenshot({ path: join(process.env.QA_SHOTS, `t5-${name}-${width}.png`), animations: 'disabled' })
  }
  const promptOnRefresh = () => page.evaluate(() => !dispatchEvent(new Event('beforeunload', { cancelable: true })))
  const drop = async (names, selector = '.files') => page.locator(selector).evaluate((target, names) => {
    const transfer = new DataTransfer()
    for (const name of names) {
      const data = name === '资料包.zip' ? new Uint8Array(4 * 1024 * 1024 + 1) : name
      transfer.items.add(new File([data], name, { lastModified: 10 }))
    }
    for (const type of ['dragover', 'drop']) {
      target.dispatchEvent(new DragEvent(type, { bubbles: true, cancelable: true, dataTransfer: transfer }))
    }
  }, names)
  const readonly = { id: 'ro', name: '只读资料', kind: 'DIR', ownerDisplayName: '测试成员', capabilities: ['READ'] }
  const uploads = [], dialogs = []
  const chunk = Promise.withResolvers(), expired = Promise.withResolvers()
  let conflict = true
  page.on('dialog', async dialog => { dialogs.push(dialog.type()); await dialog.dismiss() })
  setMock(async ({ path, url, method, request }) => {
    switch (path) {
      case '/api/v1/auth/session': return { json: { username: 'tester', role: 'USER' } }
      case '/api/v1/notifications/unread-count': return { json: { unreadCount: 0 } }
      case '/api/v1/media/timeline': return { json: [] }
      case '/api/v1/nodes/home': return { json: { id: 'home' } }
      case '/api/v1/nodes/shared-with-me': return { json: [readonly] }
      case '/api/v1/nodes': return { json: url.searchParams.get('parentId') === 'home'
        ? [{ ...readonly, id: 'docs', name: '工作资料', parentId: 'home', capabilities: ['READ', 'UPLOAD'] }] : [] }
      case '/api/v1/uploads': {
        assert.equal(method, 'POST')
        uploads.push(request.postDataJSON())
        return { json: { uploadId: String(uploads.length) } }
      }
    }
    const match = path.match(/^\/api\/v1\/uploads\/(\d+)\/(chunks\/\d+|complete|cancel)$/)
    if (!match) return
    const [, id, op] = match
    const { filename } = uploads[Number(id) - 1]
    if (!op.startsWith('chunks/')) {
      assert.equal(method, 'POST')
      return { json: {} }
    }
    assert.equal(method, 'PUT')
    assert.match(request.headers()['x-sha256'], /^[0-9a-f]{64}$/)
    if (filename === '资料包.zip' && op === 'chunks/1') return chunk.promise
    if (filename === '失效.txt') return expired.promise
    if (filename === '重试.txt' && conflict) {
      conflict = false
      return { status: 409, json: { message: '请重试上传' } }
    }
    if (filename === '取消.txt') return { status: 409, json: { message: '文件冲突' } }
    return { json: {} }
  })
  const count = suffix => calls.filter(call => call.path.endsWith(suffix)).length
  await open('/')
  await button('上传文件').click()
  const picker = page.getByRole('dialog', { name: '上传文件' })
  await picker.getByText('也可以把文件拖到这里').waitFor()
  await shot('picker')
  const choose = page.waitForEvent('filechooser')
  await button('选择文件').click()
  const file = { name: '周报.txt', mimeType: 'text/plain', buffer: Buffer.from('测试') }
  await (await choose).setFiles(file)
  await picker.waitFor({ state: 'hidden' })
  await queue.getByText('已完成', { exact: true }).waitFor()
  assert.equal(await input.inputValue(), '')
  await button('清理已完成').click()
  await queue.waitFor({ state: 'hidden' })
  await input.setInputFiles(file) // 保持 T4a 无需打开弹层即可直接选择。
  await queue.getByText('已完成', { exact: true }).waitFor()
  assert.equal(count('/complete'), 2)
  assert.equal(await promptOnRefresh(), false)
  await button('清理已完成').click()

  await button('上传文件').click()
  await drop(['资料包.zip', '重试.txt', '取消.txt'], '.drop')
  await queue.getByText('请重试上传').waitFor()
  await queue.getByText('文件冲突').waitFor()
  await queue.getByRole('progressbar', { name: '资料包.zip' }).and(page.locator('[value="50"]')).waitFor()
  assert(await promptOnRefresh())
  if (width === 1440) {
    // 原生提示选择留在页面后，原队列必须继续驻留，不能提前执行中断。
    await Promise.all([page.waitForEvent('dialog'), page.evaluate(() => location.reload())])
    assert.deepEqual(dialogs.splice(0), ['beforeunload'])
    assert(await promptOnRefresh())
  }
  await shot('queue')
  const retryError = queue.getByText('请重试上传')
  const color = () => retryError.evaluate(el => getComputedStyle(el).color)
  const light = await color()
  await button('切换深色').click()
  await button('切换浅色').waitFor()
  assert.notEqual(await color(), light, '深色下错误提示应使用高对比色')
  await shot('queue-dark')
  await button('切换浅色').click()
  await queue.getByRole('listitem').filter({ hasText: '取消.txt' }).getByRole('button', { name: '取消' }).click()
  await queue.getByText('已取消').waitFor()
  await button('重试').click()
  await queue.getByText('已完成', { exact: true }).waitFor()
  await button('清理已完成').click()
  await button('收起上传队列').click()
  await page.locator('.file-grid').getByText('工作资料').click()
  await page.getByRole('heading', { name: '工作资料' }).waitFor()
  await button('展开上传队列').click()
  await queue.getByText('资料包.zip').waitFor()
  await navigate('共享给我')
  await page.locator('.file-grid').getByText(readonly.name).click()
  await page.getByText(/只读目录/).waitFor()
  assert.equal(await button('上传文件').count(), 0)
  assert.equal(await input.count(), 0)
  await drop(['禁止.txt'])
  assert.equal(await queue.getByRole('listitem').count(), 1)
  await navigate('照片')
  await leave.waitFor()
  await shot('leave')
  await page.keyboard.press('Enter')
  await leave.waitFor({ state: 'hidden' })
  await page.getByText(/只读目录/).waitFor()
  assert(await promptOnRefresh())
  await navigate('照片')
  await button('中断并离开').click()
  await page.waitForURL('/media')
  assert.equal(await promptOnRefresh(), false)
  chunk.resolve({ json: {} })
  await page.waitForFunction(() => Object.values(JSON.parse(localStorage.getItem('pnas-upload-resume'))).some(r => r.next === 2))
  assert.equal(count('/cancel'), 1)
  assert.equal(count('/complete'), 3)
  await navigate('我的文件')
  await button('上传文件').waitFor()
  await drop(['资料包.zip'])
  await queue.getByText('已完成', { exact: true }).waitFor()
  assert.equal(count('/complete'), 4)
  assert.equal(count('/chunks/1'), 1)
  assert.equal(uploads.length, 5)
  assert(uploads.every(item => item.destParentId === 'home'))
  assert.equal(await promptOnRefresh(), false)

  // 有未决离页弹窗时收到 401，不得被路由守卫或 beforeunload 卡在文件页。
  const put = page.waitForRequest(request => request.url().endsWith('/uploads/6/chunks/0'))
  await drop(['失效.txt'])
  await put
  await navigate('照片')
  await leave.waitFor()
  expired.resolve({ status: 401, json: {} })
  await page.waitForURL('/login')
  assert.deepEqual(dialogs, [])
  assert.equal(await queue.count(), 0)
  assert.equal(count('/cancel'), 1)
  assert.equal(count('/complete'), 4)
})
