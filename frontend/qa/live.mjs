// 仅供 restore-drill.sh --m6b 启动。没有 CLI、标准输入或环境指定目标的入口。
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { closeSync, fstatSync, readFileSync } from 'node:fs'
import { open, readdir, rename, rm } from 'node:fs/promises'
import { join, relative } from 'node:path'
import { fileURLToPath } from 'node:url'

let stage = '私有管道'
function refuse() {
  console.log(stage)
  process.exit(2)
}

function fromParent() {
  const fd = Number(process.env.M6B_FD)
  if (process.argv.length !== 2 || !Number.isInteger(fd) || fd < 3 || !fstatSync(fd).isFIFO()) refuse()
  const data = JSON.parse(readFileSync(fd, 'utf8'))
  closeSync(fd)
  delete process.env.M6B_FD
  assert.deepEqual(Object.keys(data).sort(), ['admin', 'member', 'pid', 'tag'])
  assert(Number.isSafeInteger(data.pid) && data.pid > 1 && process.ppid > 1)
  assert.match(data.tag, /^pnas-[0-9a-f]{32}$/)
  for (const password of [data.member, data.admin]) assert.match(password, /^[0-9a-f]{32}$/)
  return data
}

// 从本轮同父的 Java 进程取唯一监听地址，而不是用调用者提供的地址做连通性探测。
function listener({ pid, tag }) {
  const ps = execFileSync('ps', ['-ww', '-p', String(pid), '-o', 'ppid=,args='], { encoding: 'utf8' })
  const [parent, ...args] = ps.trim().split(/\s+/)
  assert.equal(Number(parent), process.ppid)
  assert(args.includes(`--server.server-header=${tag}`) && args.includes('--server.address=127.0.0.1'))
  const sockets = execFileSync('lsof', ['-nP', '-a', '-p', String(pid), '-iTCP', '-sTCP:LISTEN', '-Fn'], { encoding: 'utf8' })
  // Darwin 的 -Fn 在 PID 和名称之间还返回文件描述符 f<数字>。
  const [, port] = sockets.trim().match(new RegExp(`^p${pid}\\n(?:f\\d+\\n)?n127\\.0\\.0\\.1:(\\d+)$`))
  assert(Number(port) > 1024 && Number(port) <= 65535 && !['5432', '8080', '18080'].includes(port))
  assert(args.includes(`--server.port=${port}`))
  return `http://127.0.0.1:${port}`
}

let run, origin
try {
  run = fromParent()
  stage = '监听身份'
  origin = listener(run)
} catch { refuse() }

stage = '启动'
async function check(browser) {
  const dist = fileURLToPath(new URL('../dist/', import.meta.url))
  const files = new Map()
  for (const entry of await readdir(dist, { recursive: true, withFileTypes: true })) {
    if (!entry.isFile()) continue
    const file = join(entry.parentPath, entry.name)
    files.set('/' + relative(dist, file), file)
  }
  assert(files.has('/index.html'))
  const ctx = await browser.newContext({ baseURL: origin, viewport: { width: 1440, height: 900 },
    offline: true, serviceWorkers: 'block', colorScheme: 'light', reducedMotion: 'reduce' })
  ctx.setDefaultTimeout(8000)
  let failed = false, unsafe = false
  ctx.on('weberror', () => { failed = true })
  await ctx.routeWebSocket('**/*', socket => { unsafe = true; return socket.close() })
  await ctx.route('**/*', async route => {
    const request = route.request()
    const url = new URL(request.url())
    try {
      if (url.origin !== origin || url.username || url.password) unsafe = true
      assert(!unsafe)
      if (url.pathname.startsWith('/api/v1/')) {
        // 浏览器本身离线；仅转送同源原请求，禁止跟随重定向。标记不符则不把响应交给页面。
        try { assert.equal(listener(run), origin) } catch { unsafe = true; throw new Error() }
        const response = await route.fetch({ maxRedirects: 0, timeout: 8000 })
        if (response.headers().server !== run.tag || response.status() >= 300 && response.status() < 400) unsafe = true
        assert(!unsafe && response.ok())
        await route.fulfill({ response })
      } else {
        const path = request.resourceType() === 'document' ? '/index.html' : url.pathname
        assert(request.method() === 'GET' && !/^\/api(?:\/|$)/.test(url.pathname) && files.has(path))
        await route.fulfill({ path: files.get(path) })
      }
    } catch {
      failed = true
      await route.abort().catch(() => {})
    }
  })
  try {
    await scenarios(await ctx.newPage())
  } finally {
    await ctx.unrouteAll({ behavior: 'wait' })
    await ctx.close()
    if (unsafe) process.exitCode = 2
    assert(!unsafe && !failed)
  }
}

async function scenarios(page) {
  const button = name => page.getByRole('button', { name, exact: true })
  const nav = page.getByRole('navigation', { name: '主导航' })
  const main = page.locator('main')
  const empty = main.getByText('这里什么都没有')
  const recent = main.locator('.recent-card b')
  const grid = main.locator('.file-grid')
  const list = main.locator('.file-list')
  const username = page.locator('[autocomplete=username]')
  const password = page.locator('[autocomplete=current-password]')
  const shot = async name => {
    // 断点会替换侧栏元素；等样式重排完成再验证真实布局，不以截图时禁用动画代替检查。
    await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))))
    assert(await page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth))
    if (!process.env.QA_SHOTS) return
    const path = join(process.env.QA_SHOTS, `t4a-${name}-${page.viewportSize().width}.png`)
    const image = await page.screenshot({ animations: 'disabled' })
    const tmp = `${path}.${process.pid}.tmp`
    const file = await open(tmp, 'wx')
    try {
      try { await file.writeFile(image) } finally { await file.close() }
      await rename(tmp, path)
    } catch (error) {
      await rm(tmp, { force: true })
      throw error
    }
  }
  async function login(admin) {
    await username.fill(admin ? 'admin' : 'live-member')
    await password.fill(admin ? run.admin : run.member)
    await button('登录').click()
    await page.waitForURL('/')
    await empty.waitFor()
    assert.equal(await recent.count(), 0)
    assert.equal(await nav.locator('[aria-current=page]').innerText(), '我的文件')
    for (const label of ['任务', '审计']) assert.equal(await nav.getByText(label, { exact: true }).isVisible(), admin)
  }

  stage = '成员登录'
  await page.goto('/login')
  assert.equal(await username.inputValue(), '')
  assert.equal(await password.inputValue(), '')
  await shot('login')
  await login(false)
  await page.getByText('临时成员', { exact: true }).waitFor()
  await shot('empty')
  stage = '导航'
  await nav.getByText('共享给我').click()
  await main.getByText('暂无共享目录').waitFor()
  await nav.getByText('我的文件').click()
  await empty.waitFor()

  stage = '新建目录'
  const folder = '项目归档'
  await button('新建目录').click()
  await page.getByPlaceholder('新目录名').fill(folder)
  await page.getByRole('dialog').getByRole('button', { name: '创建' }).click()
  await grid.getByText(folder).waitFor()
  assert.equal(await recent.count(), 0)

  stage = '文件上传'
  const names = ['初稿.txt', '周报.txt', '采购清单.txt', '会议记录.txt', '校对清单.txt']
  for (const name of names) {
    await page.locator('input[type=file]').setInputFiles({ name, mimeType: 'text/plain', buffer: Buffer.from(`验收：${name}\n`) })
    await grid.getByText(name, { exact: true }).waitFor()
  }
  stage = '最近修改'
  await page.reload()
  await grid.getByText(folder).waitFor()
  assert.deepEqual(await recent.allTextContents(), names.slice(-4).reverse())
  const all = [folder, ...names].sort()
  const entries = view => view.locator('.item b').allTextContents().then(items => items.sort())
  assert.deepEqual(await entries(grid), all)
  await shot('grid')

  stage = '过滤和双视图'
  const search = page.getByRole('searchbox')
  await search.fill('清单')
  assert.deepEqual(await entries(grid), names.filter(name => name.includes('清单')).sort())
  assert.equal(await recent.count(), 0)
  await search.fill('不应命中')
  await main.getByText('没有匹配的文件').waitFor()
  await search.fill('')
  await button('列表视图').click()
  assert.deepEqual(await entries(list), all)
  await shot('list')
  await page.setViewportSize({ width: 390, height: 844 })
  await page.getByRole('navigation', { name: '底部导航' }).waitFor()
  await shot('list')
  await button('网格视图').click()
  assert.deepEqual(await entries(grid), all)
  await shot('grid')

  stage = '退出并切换管理员'
  await page.setViewportSize({ width: 1440, height: 900 })
  await button('账户与外观').click()
  await button('退出登录').click()
  await page.waitForURL('/login')
  await login(true)
  assert.equal(await page.getByText('临时成员', { exact: true }).count(), 0)
  assert.equal(await main.getByText(folder).count(), 0)
  await shot('admin')
}

try {
  const { chromium } = await import('playwright-core')
  const browser = await chromium.launch({ channel: 'chrome', args: ['--no-proxy-server', '--host-resolver-rules=MAP * ~NOTFOUND'] })
  try { await check(browser) } finally { await browser.close() }
  console.log('PASS')
} catch {
  // 不输出异常、Playwright 调用记录、请求或响应；阶段名均为本文件常量。
  console.log(stage)
  process.exitCode ||= 1
}
