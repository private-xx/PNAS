import assert from 'node:assert/strict'
import { run } from './harness.mjs'

// 每例独立文档，确保目标分块没有在前一次导航中加载过。
for (const scenario of ['route', 'cancel', 'logout', 'login']) await run(async ({ page, width, open, calls, setMock }) => {
  const button = name => page.getByRole('button', { name, exact: true })
  const side = async () => { if (width < 990) await button('显示侧栏').click() }
  const exit = async () => { await side(); await button('退出登录').click() }
  const count = suffix => calls.filter(c => c.path.endsWith(suffix)).length
  const chunk = Promise.withResolvers(), logout = Promise.withResolvers()
  const finishChunk = async () => {
    chunk.resolve({ json: {} })
    await page.waitForFunction(() => Object.values(JSON.parse(localStorage.getItem('pnas-upload-resume'))).some(r => r.next === 1))
    assert.equal(count('/complete'), 0, '确认中断后不能再提交旧队列')
  }
  setMock(({ path }) => {
    switch (path) {
      case '/api/v1/auth/session': return { json: { username: 'tester', role: 'USER' } }
      case '/api/v1/auth/logout': return scenario === 'logout' ? logout.promise : { status: 204 }
      case '/api/v1/notifications/unread-count': return { json: { unreadCount: 0 } }
      case '/api/v1/media/timeline': return { json: [] }
      case '/api/v1/nodes/home': return { json: { id: 'home' } }
      case '/api/v1/nodes': return { json: [] }
      case '/api/v1/uploads': return { json: { uploadId: 'pending' } }
      case '/api/v1/uploads/pending/chunks/0': return chunk.promise
      case '/api/v1/uploads/pending/complete': return { json: {} }
    }
  })
  if (scenario === 'login') {
    const login = /\/assets\/LoginView-[^/]+\.js$/
    await page.route(login, route => route.abort())
    await open('/media')
    const failed = page.waitForEvent('requestfailed', request => login.test(request.url()))
    await exit()
    await failed
    const retry = page.getByRole('alert').getByRole('button', { name: '重新加载登录页' })
    await retry.waitFor()
    assert.equal(await page.locator('.shell').count(), 0)
    assert.equal(count('/auth/logout'), 1)
    await page.unroute(login)
    await retry.click()
    await page.waitForURL('/login')
    await button('登录').waitFor()
    assert.equal(count('/auth/session'), 1, '不得重新探测旧页面会话')
    return
  }
  await open('/')
  const drop = () => page.locator('.files').evaluate(target => {
    const dataTransfer = new DataTransfer()
    dataTransfer.items.add(new File(['abc'], '测试.txt', { lastModified: 10 }))
    target.dispatchEvent(new DragEvent('drop', { bubbles: true, cancelable: true, dataTransfer }))
  })
  try {
    const put = page.waitForRequest('**/pending/chunks/0')
    await drop()
    await put
    if (scenario === 'logout') {
      await exit()
      await button('留在此页').waitFor()
      assert.equal(count('/auth/logout'), 0)
      await page.keyboard.press('Enter')
      await page.getByRole('progressbar', { name: '测试.txt' }).waitFor()
      assert.equal(count('/auth/logout'), 0)
      await exit()
      const sent = page.waitForRequest('**/auth/logout')
      await button('中断并退出').click()
      await sent
      await finishChunk()
      logout.resolve({ status: 204 })
      await button('登录').waitFor()
      assert.equal(count('/auth/logout'), 1)
      assert.equal(count('/complete'), 0)
      return
    }
    const media = /\/assets\/MediaTimelineView-[^/]+\.js$/
    await page.route(media, async route => {
      if (scenario === 'route') return route.abort()
      // 模拟加载分块期间第二次导航取消第一次，不依赖页面遮罩拦截。
      await page.locator('nav[aria-label=主导航] button').filter({ hasText: '影音' }).evaluate(b => b.click())
      await route.fallback()
    })
    await side()
    await page.getByRole('navigation', { name: '主导航' }).getByText('照片', { exact: true }).click()
    await button('中断并离开').click()
    await finishChunk()
    await page.getByText(scenario === 'route' ? /页面加载失败/ : /导航已取消/).waitFor()
    await page.waitForURL('/')
    const refreshed = page.waitForRequest('**/nodes?*')
    await drop()
    await refreshed
    await page.getByText('已完成', { exact: true }).waitFor()
    assert.equal(count('/complete'), 1)
    assert.equal(count('/chunks/0'), 1)
    assert.equal(count('/uploads'), 1)
  } finally {
    chunk.resolve({ json: {} })
    logout.resolve({ status: 204 })
  }
})

// 已发出的完成请求先结算、目标分块随后失败：原页要消费回执，不能保留失权目录。
for (const denied of [true, false]) await run(async ({ page, open, setMock, calls }) => {
  const complete = Promise.withResolvers(), failNavigation = Promise.withResolvers()
  const media = /\/assets\/MediaTimelineView-[^/]+\.js$/
  const shared = { id: 'share', name: '共享项目', kind: 'DIR', capabilities: ['READ', 'UPLOAD'] }
  const file = name => ({ id: name, name, kind: 'FILE', sizeBytes: 8, capabilities: ['READ'] })
  const grid = page.locator('.file-grid')
  let settled = false
  setMock(({ path }) => {
    switch (path) {
      case '/api/v1/auth/session': return { json: { username: 'tester', role: 'USER' } }
      case '/api/v1/notifications/unread-count': return { json: { unreadCount: 0 } }
      case '/api/v1/nodes/home': return { json: { id: 'home' } }
      case '/api/v1/nodes/shared-with-me': return { json: settled && denied ? [] : [shared] }
      case '/api/v1/nodes': return { json: settled ? [file('新增.txt')] : [file('旧条目.txt')] }
      case '/api/v1/uploads': return { json: { uploadId: 'receipt' } }
      case '/api/v1/uploads/receipt/chunks/0': return { json: {} }
      case '/api/v1/uploads/receipt/complete': return complete.promise
    }
  })
  await page.route(media, async route => { await failNavigation.promise; await route.abort() })
  try {
    await open('/')
    const nav = page.getByRole('navigation', { name: '主导航' })
    await nav.getByText('共享给我').click()
    await grid.getByText(shared.name).click()
    await grid.getByText('旧条目.txt').waitFor()
    const sent = page.waitForRequest('**/receipt/complete')
    const reply = page.waitForResponse('**/receipt/complete')
    await page.locator('input[type=file]').setInputFiles({ name: '新增.txt', mimeType: 'text/plain', buffer: Buffer.from('12345678') })
    await sent
    const blocked = page.waitForRequest(media)
    await nav.getByText('照片', { exact: true }).click()
    await page.getByRole('button', { name: '中断并离开' }).click()
    await blocked
    settled = true
    complete.resolve(denied ? { status: 403, json: {} } : { json: {} })
    await (await reply).finished()
    await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))))
    failNavigation.resolve()
    await page.getByText(/页面加载失败/).waitFor()
    await page.locator('main').getByText(denied ? '暂无共享目录' : '新增.txt', { exact: true }).waitFor()
    assert.equal(await grid.getByText('旧条目.txt').count(), 0)
    assert.equal(calls.filter(c => c.path.endsWith('/complete')).length, 1)
  } finally {
    complete.resolve({ json: {} })
    failNavigation.resolve()
  }
}, [1440])
