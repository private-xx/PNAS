import assert from 'node:assert/strict'
import { join } from 'node:path'
import { run } from './harness.mjs'

if (!process.argv.includes('--review')) await run(async ({ page, width, open, setMock, calls, fit }) => {
  const desktop = width >= 990
  const phone = width <= 740
  const button = name => page.getByRole('button', { name, exact: true })
  const nav = page.getByRole('navigation', { name: '主导航' })
  const dock = page.getByRole('navigation', { name: '底部导航' })
  const toggle = button('显示侧栏')
  const bell = page.getByRole('button', { name: /^通知/ })
  const panel = page.getByRole('dialog', { name: '站内通知' })
  const shot = async name => {
    await fit()
    if (process.env.QA_SHOTS) await page.screenshot({
      path: join(process.env.QA_SHOTS, `shell-${width}-${name}.png`), animations: 'disabled',
    })
  }
  async function showNav() {
    if (!desktop) await (phone ? dock.getByText('我的') : toggle).click()
    await nav.waitFor()
  }
  let admin = false
  let fail = true
  let delay = false
  let denied = false
  const pending = Promise.withResolvers()
  const started = Promise.withResolvers()
  const oldCount = Promise.withResolvers()
  const notes = ['INFO', 'WARN', 'CRITICAL'].map((level, i) => ({
    id: String(i), level, category: '测试', title: `测试通知 ${i}`, body: '通知内容',
    createdAt: '2026-12-12T09:00:00Z', readAt: i === 0 ? '2026-12-12T10:00:00Z' : null,
  }))
  setMock(async ({ method, path, url }) => {
    if (method === 'POST') {
      switch (path) {
        case '/api/v1/auth/logout': return { status: 204 }
        case '/api/v1/auth/login': admin = true; return { status: 204 }
        case '/api/v1/notifications/1/read':
          notes[1].readAt = notes[0].readAt
          return { json: notes[1] }
        case '/api/v1/notifications/read-all':
          notes[2].readAt = notes[0].readAt
          return { json: { updated: 1 } }
      }
      return
    }
    switch (path) {
      case '/api/v1/auth/session': return { json: admin
        ? { username: 'tester', displayName: '', role: 'ADMIN' }
        : { username: 'member', displayName: '测试成员', role: 'USER' } }
      case '/api/v1/media/timeline':
      case '/api/v1/media/albums/dates':
      case '/api/v1/nodes': return { json: [] }
      case '/api/v1/nodes/home': return { json: { id: 'root' } }
      case '/api/v1/notifications/unread-count':
        if (delay) {
          oldCount.resolve()
          await pending.promise
          return { status: 401 }
        }
        return { json: { unreadCount: admin ? 1 : notes.filter(item => !item.readAt).length } }
      case '/api/v1/notifications': {
        if (denied) return { status: 403 }
        if (delay) {
          started.resolve()
          await pending.promise
          return { json: { items: [{ ...notes[0], title: '上一账号的通知' }], nextCursor: null } }
        }
        if (admin) return { json: { items: [{ ...notes[2], title: '新账号的通知', readAt: null }], nextCursor: null } }
        if (fail) { fail = false; return { status: 503 } }
        const unread = url.searchParams.get('unreadOnly') === 'true'
        const more = url.searchParams.get('cursor') === 'more'
        const items = notes.filter(item => !unread || !item.readAt)
        return { json: { items: more ? items.slice(1) : items.slice(0, 1), nextCursor: !more && items.length > 1 ? 'more' : null } }
      }
    }
  })
  // 直接访问二级路由，确保品牌图标不依赖当前路径，且桌面和抽屉入口都能回到首页。
  await open('/media/albums')
  await page.getByText('暂无相册', { exact: true }).waitFor()
  await showNav()
  const brand = button('云泊')
  assert.equal(await brand.count(), 1, '侧栏应有唯一的云泊按钮')
  const mark = brand.locator('img[alt=""]')
  await mark.evaluate(img => img.decode())
  assert.equal(await mark.getAttribute('src'), '/brand/yunbo.svg')
  assert.equal((await mark.boundingBox()).width, 36)
  await brand.click()
  await page.waitForURL('/')
  await page.getByText('这里什么都没有', { exact: true }).waitFor()
  if (!desktop) await nav.waitFor({ state: 'hidden' })

  if (width === 1440) await page.clock.install()
  await open('/admin/jobs')
  await page.waitForURL('/media')
  assert.equal(calls.some(c => c.path === '/api/v1/jobs'), false)
  assert.equal(await nav.isVisible(), desktop, '宽屏应显示常驻主侧栏')
  assert.equal(await dock.isVisible(), phone)
  await button('通知，2 条未读').waitFor()
  if (phone) assert.deepEqual(await dock.locator('button').allTextContents(), ['文件', '照片', '影音', '我的'])
  await shot('light')
  const countPolls = () => calls.filter(c => c.path === '/api/v1/notifications/unread-count').length
  if (width === 1440) {
    const initial = countPolls()
    const poll = page.waitForResponse(res => res.url().endsWith('/notifications/unread-count'))
    await page.clock.fastForward(30_000)
    await poll
    assert.equal(countPolls(), initial + 1)
  }
  if (desktop) {
    assert(Math.abs((await page.locator('aside').boundingBox()).width - Math.max(218, width * .178)) < 1)
    await button('收起侧栏').click()
    await nav.waitFor({ state: 'hidden' })
    await toggle.click()
  } else {
    await showNav()
    await shot('drawer')
    await page.keyboard.press('Escape')
    await nav.waitFor({ state: 'hidden' })
    assert(await (phone ? dock.getByText('我的') : toggle).evaluate(el => el === document.activeElement))
  }
  await showNav()
  assert.equal(await nav.getByText('管理').count(), 0)
  assert.equal(await nav.getByText('任务').count(), 0)
  assert.equal(await nav.locator('[aria-current=page]').innerText(), '照片')
  await page.getByText('测试成员', { exact: true }).waitFor()
  await nav.getByText('日期相册').click()
  await page.waitForURL('/media/albums')
  if (!desktop) await nav.waitFor({ state: 'hidden' })
  if (phone) assert.equal(await dock.locator('[aria-current=page]').innerText(), '照片')
  await button('切换深色').click()
  await shot('dark')
  await showNav()
  await button('账户与外观').click()
  await page.keyboard.press('Tab')
  assert(await button('浅色').evaluate(el => document.activeElement === el), '打开账户选项后 Tab 应进入外观选择')
  await button('跟随系统').click()
  if (!desktop) await button('关闭侧栏').click()

  // T3 前没有页面接入 PageTools：用临时输入框验证快捷键的作用域，不替换实际页面。
  const probe = await page.evaluate(() => {
    const target = document.querySelector('#page-search')
    if (target.childElementCount) return false
    const input = document.createElement('input')
    input.type = 'search'
    input.id = 'qa-search'
    input.value = '测试'
    target.append(input)
    return true
  })
  const shortcut = () => page.evaluate(() => !document.activeElement.dispatchEvent(new KeyboardEvent('keydown', {
    key: 'k', ctrlKey: true, bubbles: true, cancelable: true,
  })))
  assert(await shortcut())
  assert(await page.locator('#page-search input').first().evaluate(el => el === document.activeElement))
  await bell.click()
  assert.equal(await shortcut(), false, '通知弹层中不拦截快捷键')
  if (probe) await page.locator('#qa-search').evaluate(el => el.remove())
  await panel.getByRole('alert').waitFor()
  await button('重试').click()
  await panel.getByText('测试通知 0').waitFor()
  if (width === 1440) {
    fail = true
    await button('刷新').click()
    await panel.getByText(/内容可能已过期/).waitFor()
    assert(await panel.getByText('测试通知 0').isVisible())
    denied = true
    await button('重试').click()
    await panel.getByText('无权查看通知').waitFor()
    assert.equal(await panel.getByText('测试通知 0').count(), 0)
    assert.equal(await panel.getByText('2 条未读').count(), 0, '确认失权后清除旧计数')
    denied = false
    await button('重试').click()
    await panel.getByText('测试通知 0').waitFor()
  }
  await button('仅看未读').click()
  await panel.getByText('测试通知 1').waitFor()
  assert.equal(await panel.getByText('测试通知 0').count(), 0)
  await button('加载更多').click()
  await panel.getByText('严重', { exact: true }).waitFor()
  const bg = () => panel.evaluate(el => getComputedStyle(el).backgroundColor)
  const light = await bg()
  await page.emulateMedia({ colorScheme: 'dark' })
  await page.waitForSelector('html[data-theme=dark]')
  assert.notEqual(await bg(), light)
  if (phone) assert.equal((await panel.boundingBox()).width, width)
  await shot('notifications')
  await button('标为已读').first().click()
  await panel.getByText('测试通知 1').waitFor({ state: 'hidden' })
  await button('全部已读').click()
  await panel.getByText('暂无未读通知').waitFor()
  await page.keyboard.press('Escape')
  await button('通知').waitFor()
  assert(await bell.evaluate(el => el === document.activeElement))

  delay = true
  await bell.click()
  await Promise.all([started.promise, oldCount.promise])
  delay = false
  await button('关闭通知').click()
  await showNav()
  await button('账户与外观').click()
  await button('退出登录').click()
  await page.waitForURL('/login')
  assert.equal(await bell.count(), 0)
  assert.equal(await nav.count(), 0)
  if (width === 1440) {
    const stopped = countPolls()
    await page.clock.fastForward(60_000)
    assert.equal(countPolls(), stopped, '登录页不应继续轮询')
  }
  await page.locator('[autocomplete=username]').fill('tester')
  await page.locator('[autocomplete=current-password]').fill('test-only')
  await button('登录').click()
  await page.waitForURL('/')
  await button('通知，1 条未读').click()
  await panel.getByText('新账号的通知').waitFor()
  const late = ['/api/v1/notifications', '/api/v1/notifications/unread-count'].map(path =>
    page.waitForResponse(res => new URL(res.url()).pathname === path).then(res => res.finished()))
  pending.resolve()
  await Promise.all(late)
  await panel.getByText('新账号的通知').waitFor()
  assert.equal(await page.getByText('上一账号的通知').count(), 0)
  await button('关闭通知').click()
  await showNav()
  await nav.getByText('任务').waitFor()
  await nav.getByText('审计').waitFor()
  await page.getByText('tester', { exact: true }).waitFor()
  await shot('admin')
}, [1440, 1024, 820, 390, 360])

// node qa/shell.mjs --review：只跑首次挂载与三个延迟响应交互，不依赖截图或页面注入。
await run(async ({ page, open, setMock }) => {
  const button = name => page.getByRole('button', { name, exact: true })
  const observed = {}
  let username = 'operator'
  let read = false
  let created = false
  function deferred(path) {
    const gate = Promise.withResolvers()
    const started = Promise.withResolvers()
    return {
      async hold(response) {
        started.resolve()
        await gate.promise
        return response
      },
      started: started.promise,
      async release() {
        const received = page.waitForResponse(res => new URL(res.url()).pathname === path)
        gate.resolve()
        await (await received).finished()
        await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))))
      },
    }
  }
  const count = deferred('/api/v1/notifications/unread-count')
  const job = deferred('/api/v1/media/reindex')
  const devices = deferred('/api/v1/devices')
  setMock(({ method, path, request }) => {
    switch (`${method} ${path}`) {
      case 'GET /api/v1/auth/session':
        return { json: { username, displayName: '', role: username === 'operator' ? 'ADMIN' : 'USER' } }
      case 'POST /api/v1/auth/logout': return { status: 204 }
      case 'POST /api/v1/auth/login': username = request.postDataJSON().username; return { status: 204 }
      case 'GET /api/v1/nodes/home': return { json: { id: 'root' } }
      case 'GET /api/v1/nodes':
      case 'GET /api/v1/jobs':
      case 'GET /api/v1/backup/runs': return { json: [] }
      case 'POST /api/v1/media/reindex': return job.hold({ json: { jobId: 'test-job' } })
      case 'GET /api/v1/devices': return created ? devices.hold({ status: 503 }) : { json: [] }
      case 'POST /api/v1/devices': created = true; return { json: { token: 'fixture-only' } }
      case 'GET /api/v1/notifications/unread-count':
        if (username !== 'operator') return { json: { unreadCount: 0 } }
        return read ? count.hold({ json: { unreadCount: 0 } }) : { json: { unreadCount: 1 } }
      case 'GET /api/v1/notifications': return { json: { nextCursor: null, items: [
        { id: 'note', title: '测试', category: '测试', level: 'INFO', readAt: null, createdAt: '2026-12-12T08:00:00Z' },
      ] } }
      case 'POST /api/v1/notifications/note/read':
        read = true
        return { json: { id: 'note', readAt: '2026-12-12T09:00:00Z' } }
    }
  })
  async function switchTo(name) {
    await button('退出登录').click()
    await page.locator('[autocomplete=username]').fill(name)
    await page.locator('[autocomplete=current-password]').fill('test-only')
    await button('登录').click()
    await page.waitForURL('/')
    await page.getByText(name, { exact: true }).waitFor()
  }
  await open('/admin/jobs')
  await button('重建媒体索引').waitFor()
  observed.path = (await page.locator('#page-path').textContent()).replace(/\s/g, '')
  await button('通知，1 条未读').click()
  await button('标为已读').click()
  await count.started
  await button('关闭通知').click()
  await count.release()
  observed.bell = await page.locator('.bell').getAttribute('aria-label')
  await button('重建媒体索引').click()
  await job.started
  await switchTo('member-one')
  await job.release()
  observed.jobMessages = await page.locator('.el-message').count()
  await page.getByRole('navigation', { name: '主导航' }).getByText('备份').click()
  await button('新建设备').click()
  await page.getByPlaceholder('例如 MacBook Pro').fill('测试设备')
  await button('创建').click()
  await devices.started
  await switchTo('member-two')
  await devices.release()
  observed.tokenDialogs = await page.locator('.backup-token-dialog').count()
  assert.deepEqual(observed, { path: '管理任务', bell: '通知', jobMessages: 0, tokenDialogs: 0 })
}, [1440])
