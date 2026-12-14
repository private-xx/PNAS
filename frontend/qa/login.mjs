import assert from 'node:assert/strict'
import { join } from 'node:path'
import { run } from './harness.mjs'

await run(async ({ page, width, open, setMock, calls, fit }) => {
  const username = page.locator('input[autocomplete="username"]')
  const password = page.locator('input[autocomplete="current-password"]')
  const button = name => page.getByRole('button', { name, exact: true })
  const theme = value => page.locator(`html[data-theme="${value}"]`).waitFor()
  const shot = async mode => {
    await theme(mode)
    await fit()
    const palette = await page.evaluate(() => {
      const style = getComputedStyle(document.body)
      return ['--el-bg-color-overlay', '--el-color-primary', '--el-text-color-primary']
        .map(key => style.getPropertyValue(key).trim())
    })
    assert.deepEqual(palette, mode === 'dark' ? ['#242528', '#0a82ff', '#f5f5f7'] : ['#fff', '#097cfa', '#1c1d21'])
    if (process.env.QA_SHOTS) {
      await page.screenshot({ path: join(process.env.QA_SHOTS, `login-${width}-${mode}.png`), animations: 'disabled' })
    }
  }

  // 首次路由分块加载失败后，重新请求页面以绕过失败的模块缓存。
  if (width === 1440) {
    const chunk = /\/assets\/LoginView-[^/]+\.js$/
    await page.route(chunk, route => route.abort())
    await open('/login')
    const retry = page.getByRole('alert').getByRole('button', { name: '重新加载' })
    await retry.waitFor()
    await page.unroute(chunk)
    await retry.click()
    await password.waitFor()
  }

  // 在应用模块执行前捕获首帧外观。
  await page.emulateMedia({ colorScheme: 'light' })
  const seed = await page.addInitScript(() => {
    localStorage.setItem('pnas.appearance', 'dark')
    const observer = new MutationObserver(() => {
      if (!document.getElementById('app')) return
      const root = document.documentElement
      window.initialTheme = [root.dataset.theme, root.style.colorScheme]
      observer.disconnect()
    })
    observer.observe(document, { subtree: true, childList: true })
  })
  await open('/login')
  await seed.dispose()
  assert.deepEqual(await page.evaluate(() => window.initialTheme), ['dark', 'dark'], '应用加载前应命中深色偏好')
  await password.waitFor()
  assert.equal(await password.getAttribute('type'), 'password')
  assert.equal(await page.title(), '云泊 · 个人云空间')
  await page.getByRole('heading', { level: 1, name: '云泊', exact: true }).waitFor()
  await page.getByText('让时光，有处停泊。', { exact: true }).waitFor()
  const logo = page.locator('form img[alt=""]')
  await logo.evaluate(img => img.decode())
  assert.equal(await logo.getAttribute('src'), '/brand/yunbo.svg')
  assert.equal((await logo.boundingBox()).width, 75)
  if (width === 1440) {
    assert.equal(await page.locator('meta[name="apple-mobile-web-app-title"]').getAttribute('content'), '云泊')
    for (const [rel, size, file] of [
      ['icon', 16, 'yunbo-16.png'], ['icon', 32, 'yunbo-32.png'],
      ['apple-touch-icon', 180, 'apple-touch-icon.png'],
    ]) {
      const link = page.locator(`link[rel="${rel}"][sizes="${size}x${size}"]`)
      assert.equal(await link.getAttribute('href'), `/brand/${file}`)
      assert.deepEqual(await link.evaluate(async el => {
        const img = new Image()
        img.src = el.href
        await img.decode()
        return [img.naturalWidth, img.naturalHeight]
      }), [size, size])
    }
  }
  assert.equal(await username.inputValue(), '')
  assert.equal(await password.inputValue(), '')
  await shot('dark')
  await button('显示密码').click()
  assert.equal(await password.getAttribute('type'), 'text')
  await button('隐藏密码').click()
  assert.equal(await password.getAttribute('type'), 'password')
  await button('跟随系统').click()
  await shot('light')
  await page.emulateMedia({ colorScheme: 'dark' })
  await theme('dark')
  await button('浅色').click()
  await theme('light')
  await button('深色').click()
  assert.equal(await page.evaluate(() => localStorage.getItem('pnas.appearance')), 'dark')
  await page.emulateMedia({ colorScheme: 'light' })
  await page.reload()
  await password.waitFor()
  await theme('dark')

  await page.addInitScript(() => {
    Object.defineProperty(window, 'localStorage', { get() { throw new DOMException('禁用存储', 'SecurityError') } })
  })
  await page.emulateMedia({ colorScheme: 'light' })
  await open('/login')
  await theme('light')
  await button('深色').click()
  await theme('dark')
  if (width <= 740) {
    const viewport = page.viewportSize()
    await page.setViewportSize({ width, height: 360 })
    await password.focus()
    const submit = await button('登录').boundingBox()
    assert(submit.y >= 0 && submit.y + submit.height <= 360, '短视口下登录按钮应可见')
    await button('登录').click()
    await page.getByRole('alert').waitFor()
    await fit()
    await page.setViewportSize(viewport)
  }

  let role = 'ADMIN'
  let signedIn = false
  let rejected = true
  const gate = Promise.withResolvers()
  setMock(async ({ path, method, request }) => {
    if (method === 'POST' && path === '/api/v1/auth/login') {
      const body = request.postDataJSON()
      assert(body.username === 'tester' && body.password === 'test-only', '应使用表单当前值')
      if (rejected) {
        await gate.promise
        return { status: 401, json: { message: '用户名或密码错误' } }
      }
      signedIn = true
      return { status: 204 }
    }
    if (method !== 'GET') return
    switch (path) {
      case '/api/v1/auth/session': return signedIn ? { json: { username: 'tester', displayName: '', role } } : { status: 401 }
      case '/api/v1/notifications/unread-count': return { json: { unreadCount: 0 } }
      case '/api/v1/nodes/home': return { json: { id: 'root' } }
      case '/api/v1/nodes':
      case '/api/v1/jobs':
      case '/api/v1/media/timeline': return { json: [] }
    }
  })
  async function enter() {
    await username.fill('tester')
    await password.fill('test-only')
    await password.press('Enter')
  }
  const jobs = '/admin/jobs?id=42'
  await open(jobs)
  await password.waitFor()
  await button('深色').click()
  // 模拟密码管理器直接填入，故意不触发 input/change 事件。
  await username.evaluate(node => { node.value = 'tester' })
  await password.evaluate(node => { node.value = 'test-only' })
  try {
    await password.press('Enter')
    await page.keyboard.press('Enter')
    await page.keyboard.press('Enter')
    assert(await page.locator('button[type=submit]').isDisabled())
  } finally {
    gate.resolve()
  }
  await page.getByText('用户名或密码错误', { exact: true }).waitFor()
  const attempts = () => calls.filter(call => call.path === '/api/v1/auth/login').length
  assert.equal(attempts(), 1, '回车连按只提交一次')
  await fit()
  rejected = false
  await password.press('Enter')
  await page.waitForURL(jobs)
  assert.equal(attempts(), 2)
  assert.equal(calls.filter(call => call.path === '/api/v1/auth/session').length, 2, '匿名探测及登录后刷新')
  await theme('dark')

  for (const target of ['https://other.invalid/admin/jobs', '//other.invalid', '/login?redirect=/', '/LOGIN/', 'admin/jobs', '/unknown']) {
    await open('/login?redirect=' + encodeURIComponent(target))
    await enter()
    await page.waitForURL('/')
  }
  role = 'USER'
  await open('/login?redirect=' + encodeURIComponent(jobs))
  await enter()
  await page.waitForURL('/media')
}, [1440, 1024, 820, 390, 360])

// 用例结束时仍在处理的未匹配请求也必须让 QA 失败。
await assert.rejects(run(async ({ page, setMock, open }) => {
  await open('/login')
  const started = Promise.withResolvers()
  setMock(async () => {
    started.resolve()
    await new Promise(resolve => setTimeout(resolve, 120))
  })
  await page.evaluate(() => { void fetch('/api/v1/unmatched').catch(() => {}) })
  await started.promise
}, [390]), error => error.errors?.some(e => e.message.includes('未匹配 API')))
