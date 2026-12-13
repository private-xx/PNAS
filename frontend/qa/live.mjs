// 仅供 restore-drill.sh --m6b 启动。没有 CLI、标准输入或环境指定目标的入口。
import assert from 'node:assert/strict'
import { setTimeout as sleep } from 'node:timers/promises'
import { execFileSync } from 'node:child_process'
import { closeSync, fstatSync, readFileSync, statSync } from 'node:fs'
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
const options = { baseURL: origin, viewport: { width: 1440, height: 900 },
  offline: true, serviceWorkers: 'block', colorScheme: 'light', reducedMotion: 'reduce' }
const results = []
let gate, deniedListing, allowedOriginal, cinema = false, budget = 0

// 共享响应体预算（十进制 5 Mbps）。API 先真实回环读取，再限速交付；不以拦截耗时推算网速。
async function pace(bytes) {
  budget = Math.max(budget, performance.now()) + bytes * 8 / 5000
  await sleep(Math.max(0, Math.ceil(budget - performance.now())))
}

async function guarded(ctx, scenario, next) {
  const dist = fileURLToPath(new URL('../dist/', import.meta.url))
  const files = new Map()
  for (const entry of await readdir(dist, { recursive: true, withFileTypes: true })) {
    if (!entry.isFile()) continue
    const file = join(entry.parentPath, entry.name)
    files.set('/' + relative(dist, file), file)
  }
  assert(files.has('/index.html'))
  ctx.setDefaultTimeout(15000)
  const delivered = []
  let failed = false, unsafe = false
  let epoch = 0
  ctx.on('weberror', () => { failed = true })
  await ctx.routeWebSocket('**/*', socket => { unsafe = true; return socket.close() })
  await ctx.route('**/*', async route => {
    const request = route.request()
    const url = new URL(request.url())
    try {
      if (url.origin !== origin || url.username || url.password) unsafe = true
      assert(!unsafe)
      const path = url.pathname, method = request.method()
      if (request.resourceType() === 'document') epoch++
      const navigation = epoch
      const api = path.startsWith('/api/v1/')
      let bytes, assets
      if (api) {
        // 全程在转发前拦截原件，包括冷启快照之后、翻页和滚动期间。
        if (/\/content\/?$/.test(path)) {
          assert(stage === '灯箱' && method === 'GET' && path === allowedOriginal && !url.search)
          allowedOriginal = undefined
          assert(await ctx.pages()[0].locator('dialog.viewer[open] strong[title="封面.jpg"]').isVisible())
        }
        if (path.endsWith('/direct')) assert(cinema)
        // 即使 UI 回归也不能外发、永久删除、修改策略或执行物理回收。
        if (method !== 'GET') {
          if (path === '/api/v1/admin/storage/maintenance') {
            const body = request.postDataJSON()
            assert(method === 'POST' && body.dryRun === true && body.type === 'TRASH')
          } else {
            assert(!/\/(admin|backup|jobs)\/|\/permanent$/.test(path))
          }
        }
        try { assert.equal(listener(run), origin) } catch { unsafe = true; throw new Error() }
        const response = await route.fetch({ maxRedirects: 0, timeout: 15000 })
        const status = response.status()
        if (response.headers().server !== run.tag || status >= 300 && status < 400) unsafe = true
        assert(!unsafe)
        if (deniedListing && method === 'GET' && url.pathname + url.search === deniedListing) {
          assert.equal(stage, '撤权')
          assert.equal(status, 403)
          deniedListing = undefined
        } else assert(response.ok())
        const body = await response.body()
        bytes = body.length
        if (path.endsWith('/direct')) {
          assert(cinema && bytes > 0 && (status === 200 || status === 206))
          if (status === 206) assert.match(response.headers()['content-range'], /^bytes \d+-\d+\/\d+$/)
        }
        if (path === '/api/v1/media/timeline') {
          assert.equal(url.searchParams.get('limit'), '60')
          if (stage === '首页冷启' || stage === '照片冷启') assert(!url.searchParams.has('cursor'))
          assets = JSON.parse(body).map(r => r.assetId)
        }
        if (gate?.matches(path)) await gate.hold()
        await pace(bytes)
        await route.fulfill({ response })
        await response.dispose()
      } else {
        const file = request.resourceType() === 'document' ? '/index.html' : path
        assert(method === 'GET' && !/^\/api(?:\/|$)/.test(path) && files.has(file))
        assert(cinema || !/\/(CinemaView|VideoPlayerDialog|hls)-.*\.js$/.test(path))
        bytes = statSync(files.get(file)).size
        await pace(bytes)
        await route.fulfill({ path: files.get(file) })
      }
      delivered.push({ api, path, bytes, assets, method, navigation })
    } catch {
      failed = true
      await route.abort().catch(() => {})
    }
  })
  try {
    await scenario(ctx.pages()[0], delivered, next)
  } finally {
    await ctx.unrouteAll({ behavior: 'wait' })
    await ctx.close()
    if (unsafe) process.exitCode = 2
    if (failed && !unsafe) stage = '请求检查'
    assert(!unsafe && !failed)
  }
}

async function scenarios(page, delivered, next) {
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
  await uploads(page, delivered)
  await shared(page, next)
  await media(page, delivered)
  await manage(page)
}

const button = (root, name) => root.getByRole('button', { name, exact: true })
const grid = page => page.locator('.file-grid')
const navigate = (page, name) => page.getByRole('navigation', { name: '主导航' }).getByText(name, { exact: true }).click()
const input = page => page.locator('input[type=file]')

// 暂缓一条成功响应交付，不伪造服务结果；即使操作失败也释放在途请求。
async function pending(matches, start, action) {
  const ready = Promise.withResolvers(), release = Promise.withResolvers()
  let timer
  gate = { matches, hold() { ready.resolve(); return release.promise } }
  try {
    await start()
    await Promise.race([ready.promise, new Promise((_, reject) => { timer = setTimeout(reject, 15000) })])
    await action()
  } finally {
    clearTimeout(timer)
    gate = undefined
    release.resolve()
  }
}

async function uploads(page, delivered) {
  stage = '分片中断'
  const start = delivered.length
  const name = '续传.bin'
  const select = () => input(page).evaluate((el, name) => {
    const files = new DataTransfer()
    files.items.add(new File([new Uint8Array(4194305)], name, { lastModified: 123456789 }))
    el.files = files.files
    el.dispatchEvent(new Event('change', { bubbles: true }))
  }, name)
  await pending(path => path.endsWith('/chunks/0'), select, async () => {
    await navigate(page, '照片')
    await button(page, '中断并离开').click()
    await page.waitForURL('/media')
  })
  stage = '续传'
  await page.waitForFunction(() => Object.values(JSON.parse(localStorage.getItem('pnas-upload-resume'))).some(r => r.next === 1))
  await navigate(page, '我的文件')
  await button(page, '上传文件').waitFor()
  await select()
  await grid(page).getByText(name).waitFor()
  const paths = delivered.slice(start).filter(r => r.path.startsWith('/api/v1/uploads')).map(r => r.path)
  const base = paths[1].split('/chunks/')[0]
  assert.deepEqual(paths, ['/api/v1/uploads', base + '/chunks/0', base + '/chunks/1', base + '/complete'])
  stage = '版本'
  await button(page, '清理已完成').click()
  await input(page).setInputFiles({ name, mimeType: 'application/octet-stream', buffer: Buffer.from('v2') })
  await page.locator('.queue').getByText('已完成', { exact: true }).waitFor()
  await button(page, '清理已完成').click()
  const modal = page.locator('.el-dialog:visible')
  const choose = async action => {
    await button(grid(page), name).hover()
    await button(page, '更多：' + name).click()
    await button(page.getByRole('dialog', { name: '文件操作' }), action).click()
  }
  await choose('版本')
  await modal.getByText(/v2（当前）/).waitFor()
  stage = '回滚'
  await button(modal, '回滚').click()
  await button(modal, '确认回滚').click()
  await modal.getByText(/v3（当前）/).waitFor()
  await button(modal, '完成').click()
  stage = '回收'
  await choose('移入回收站')
  await button(modal, '确认移入回收站').click()
  await modal.getByText('成功', { exact: true }).waitFor()
  await button(modal, '完成').click()
  await grid(page).getByText(name).waitFor({ state: 'hidden' })
  await navigate(page, '回收站')
  stage = '恢复'
  await choose('恢复')
  await button(modal, '确认恢复').click()
  await modal.getByText('成功', { exact: true }).waitFor()
  await button(modal, '完成').click()
  await modal.waitFor({ state: 'hidden' })
  await navigate(page, '我的文件')
  await grid(page).getByText(name).waitFor()
}

// 仅作本轮夹具布置和状态核对。与 UI 请求走相同的离线 context、归属校验和响应预算。
async function api(page, path, method = 'GET', data, match) {
  return page.evaluate(async ({ path, method, data, match }) => {
    const headers = { 'Content-Type': 'application/json' }
    if (match) headers['If-Match'] = match
    if (method !== 'GET') headers['X-CSRF'] = decodeURIComponent(document.cookie.split('; ').find(c => c.startsWith('PNAS_CSRF=')).slice(10))
    const r = await fetch('/api/v1' + path, { method, headers, body: JSON.stringify(data) })
    if (!r.ok) throw Error()
    if (path.endsWith('/acl')) return r.headers.get('etag')
    return r.json()
  }, { path, method, data, match })
}

async function shared(page, next) {
  stage = '授权'
  const id = (await api(page, '/nodes', 'POST', { name: '临时共享' })).id
  await api(page, '/nodes', 'POST', { parentId: id, name: '共享子目录' })
  const member = (await api(page, '/users')).find(u => u.username === 'live-member')
  const path = `/nodes/${id}/acl`
  const grant = async entries => {
    const etag = await api(page, path)
    assert(etag)
    await api(page, path, 'PUT', entries, etag)
  }
  await grant([{ principalType: 'USER', principalId: member.id, perms: 'r', inherit: true }])
  stage = '共享入口'
  await guarded(await next(options), async guest => {
    await guest.goto('/login')
    await guest.locator('[autocomplete=username]').fill('live-member')
    await guest.locator('[autocomplete=current-password]').fill(run.member)
    await button(guest, '登录').click()
    await navigate(guest, '共享给我')
    await grid(guest).getByText('临时共享').click()
    await grid(guest).getByText('共享子目录').waitFor()
    stage = '撤权'
    await grant([])
    deniedListing = `/api/v1/nodes?parentId=${id}&shareRootId=${id}`
    assert.equal(await guest.evaluate(async path => (await fetch(path)).status, deniedListing), 403)
    assert(!deniedListing)
    await button(guest, '刷新目录').click()
    await guest.getByText('暂无共享目录').waitFor()
    assert.equal(await guest.getByText('共享子目录').count(), 0)
    assert.equal(await guest.getByText('临时共享').count(), 0)
  })
}
async function eventually(test) {
  const end = performance.now() + 90000
  while (!await test()) {
    assert(performance.now() < end)
    await sleep(500)
  }
}

async function cold(page, delivered, path, ready) {
  await page.waitForLoadState('networkidle')
  const start = delivered.length
  await page.goto(path)
  await ready()
  await page.waitForLoadState('networkidle')
  const batch = delivered.slice(start)
  const doc = batch.find(r => !r.api && r.path === path)
  assert(doc)
  const requests = batch.filter(r => r.navigation === doc.navigation)
  const calls = requests.filter(r => r.api)
  const count = suffix => calls.filter(r => r.path.endsWith(suffix)).length
  stage = '时间线请求'
  assert.equal(count('/timeline'), 1)
  stage = '目录请求'
  assert.equal(count('/nodes'), path === '/' ? 1 : 0)
  stage = '原件请求'
  assert.equal(count('/content'), 0)
  stage = path === '/' ? '首页缩略图' : '照片缩略图'
  const { assets } = calls.find(r => r.path.endsWith('/timeline'))
  assert.equal(assets.length, 60)
  // 照片只应向视口附近的图片提供地址，不能把整页交给原生 lazy 预取。
  const thumbs = calls.filter(r => r.path.endsWith('/thumb'))
  assert(thumbs.length > 0 && (path === '/' ? thumbs.length <= 2 : thumbs.length < assets.length))
  assert(thumbs.every(r => assets.includes(r.path.split('/').at(-2))))
  if (path === '/media') assert(await page.locator('.tile img').evaluateAll(imgs => imgs.every(img => img.loading === 'lazy')))
  stage = '首屏白名单'
  assert(calls.every(r => r.method === 'GET' && /^\/api\/v1\/(auth\/session|notifications\/unread-count|nodes(\/home)?|media\/(timeline|assets\/[^/]+\/thumb))$/.test(r.path)))
  assert(requests.some(r => /\/index-.*\.js$/.test(r.path)))
  results.push([false, true].flatMap(api => {
    const rows = requests.filter(r => r.api === api)
    return [rows.length, rows.reduce((total, r) => total + r.bytes, 0)]
  }).concat(thumbs.length).join(' '))
}

async function media(page, delivered) {
  stage = '样本上传'
  const dir = (await api(page, '/nodes', 'POST', { name: '素材' })).id
  await button(page, '刷新目录').click()
  await grid(page).getByText('素材').click()
  await page.getByRole('heading', { name: '素材' }).waitFor()
  const sample = readFileSync(join(process.env.TMPDIR, 'sample.jpg'))
  const photo = name => ({ name, mimeType: 'image/jpeg', buffer: sample })
  await input(page).setInputFiles([{ name: '测试短片 (2026).mp4', mimeType: 'video/mp4', buffer: readFileSync(join(process.env.TMPDIR, 'sample.mp4')) },
    ...Array.from({ length: 61 }, (_, i) => photo(`样本${i}.jpg`))])
  await page.locator('.queue li').getByText('已完成', { exact: true }).nth(61).waitFor({ timeout: 120000 })
  await button(page, '清理已完成').click()
  await navigate(page, '我的文件')
  await grid(page).getByText('素材').waitFor()
  await input(page).setInputFiles(photo('封面.jpg'))
  await grid(page).getByText('封面.jpg').waitFor()
  stage = '媒体索引'
  let coverId
  await eventually(async () => {
    const rows = await api(page, '/media/timeline?limit=60')
    coverId = rows.find(r => r.kind === 'IMAGE' && r.name === '封面.jpg')?.assetId
    return rows.length === 60 && coverId && rows.every(r => r.kind !== 'IMAGE' || r.thumbStatus === 'READY')
  })
  stage = '封面'
  await pending(path => path.endsWith('/media/timeline'), () => button(page, '刷新目录').click(), async () => {
    await grid(page).getByText('素材').click()
    await grid(page).getByText('样本0.jpg').waitFor()
  })
  stage = '首页冷启'
  await cold(page, delivered, '/', () => page.locator('.recent-card img').first().waitFor())
  stage = '照片冷启'
  await cold(page, delivered, '/media', () => page.locator('.tile img[src]').first().waitFor())
  stage = '分页'
  const tiles = page.locator('button.tile')
  assert.equal(await tiles.count(), 60)
  await button(page, '加载更多').click()
  await tiles.nth(61).waitFor()
  const cover = button(page, '封面.jpg')
  await cover.scrollIntoViewIfNeeded()
  stage = '灯箱'
  const original = `/api/v1/media/assets/${coverId}/content`
  allowedOriginal = original
  try {
    const [response] = await Promise.all([
      page.waitForResponse(r => r.request().method() === 'GET' && r.url() === origin + original),
      cover.click(),
    ])
    assert.equal(response.status(), 200)
    assert((await response.body()).equals(sample))
    const full = page.locator('dialog.viewer[open] img.full-layer[alt="封面.jpg"]')
    await full.waitFor()
    assert(await full.evaluate(img => img.complete && img.naturalWidth === 960 && img.naturalHeight === 540))
  } finally {
    allowedOriginal = undefined
  }
  await button(page, '关闭预览').click()
  stage = '日期相册'
  await page.goto('/media/albums')
  await page.locator('main time').first().waitFor()
  stage = '建库'
  const library = await api(page, '/libraries', 'POST', { name: '临时电影', type: 'MOVIE', rootNodeId: dir })
  const base = `/libraries/${library.id}`
  stage = '扫描'
  await api(page, base + '/scan', 'POST')
  await eventually(async () => (await api(page, base + '/items')).some(item => item.title === '测试短片'))
  stage = '影音'
  cinema = true
  await page.goto('/cinema')
  const play = button(page, '播放 测试短片')
  await play.click()
  await page.getByText('直放', { exact: true }).first().waitFor({ timeout: 45000 })
  stage = '解码'
  const video = page.locator('video')
  await video.evaluate(async el => { el.muted = true; await el.play() })
  await page.waitForFunction(() => {
    const el = document.querySelector('video')
    return el.videoWidth === 320 && el.currentTime >= 2.5 && el.getVideoPlaybackQuality().totalVideoFrames > 10
  })
  assert(delivered.some(r => r.path.endsWith('/direct') && r.bytes > 0))
  stage = '进度写入'
  const saved = page.waitForResponse(r => r.request().method() === 'PUT' && new URL(r.url()).pathname.includes('/stream/progress/'))
  await video.evaluate(el => el.pause())
  const progress = await (await saved).json()
  assert(progress.positionSec >= 2 && !progress.completed)
  await button(page, '关闭播放器').click()
  stage = '续播'
  await page.reload()
  await play.click()
  await page.getByText(/已定位至/).waitFor()
  assert(Math.abs(await video.evaluate(el => el.currentTime) - progress.positionSec) < 0.5)
  await video.evaluate(async el => { el.muted = true; await el.play() })
  await page.waitForFunction(pos => document.querySelector('video').currentTime > pos + 0.5, progress.positionSec)
  await button(page, '关闭播放器').click()
  await page.waitForLoadState('networkidle')
}

async function manage(page) {
  stage = '设备'
  await page.goto('/backup')
  const dialog = page.getByRole('dialog')
  await button(page, '新建设备').click()
  await page.getByPlaceholder('例如 MacBook Pro').fill('临时设备')
  await dialog.getByLabel('平台').selectOption('WINDOWS')
  await button(dialog, '创建').click()
  await button(dialog, '我已保存令牌').click()
  await button(page, '吊销设备 临时设备').click()
  await button(dialog, '吊销').click()
  await page.getByText('已吊销', { exact: true }).first().waitFor()
  stage = '会话'
  await page.goto('/security')
  const others = page.getByRole('region', { name: '其他设备' })
  await button(others, '吊销').first().waitFor()
  await button(others, '注销其他设备').click()
  await button(dialog, '注销').click()
  await others.getByText('暂无其他设备').waitFor()
  assert.deepEqual((await api(page, '/auth/sessions')).map(s => s.current), [true])
  stage = '存储试算'
  await button(page, '试算到期数量').click()
  await page.getByText(/预览完成：/).waitFor({ timeout: 45000 })
  stage = '任务定位'
  await page.getByRole('link', { name: /任务中心 ·/ }).click()
  await page.waitForURL('**/admin/jobs?id=*')
  const id = new URL(page.url()).searchParams.get('id')
  assert(id)
  const table = page.getByRole('table', { name: '任务列表' })
  await table.getByText(id, { exact: true }).waitFor()
  await table.getByText('trash.expire').waitFor()
  await table.getByText('执行结束', { exact: true }).waitFor()
  const job = (await api(page, '/jobs')).find(row => row.id === id)
  assert(job.state === 'SUCCESS' && job.payload.dryRun === true && job.result.failed === 0)
  stage = '审计'
  await page.goto('/admin/audit')
  const audit = page.getByRole('table', { name: '审计日志' })
  await button(page, '加载更多').waitFor()
  const firstPage = await audit.locator('tbody').count()
  assert.equal(firstPage, 50)
  await button(page, '加载更多').click()
  await audit.locator('tbody').nth(firstPage).waitFor()
  await audit.getByText('UPLOAD_COMPLETE', { exact: true }).first().waitFor()
}

try {
  const { withBrowser } = await import('./harness.mjs')
  await withBrowser(options, (ctx, next) => guarded(ctx, scenarios, next), () => console.log('RETRY'))
  for (const result of results) console.log(result)
  console.log('PASS')
} catch {
  // 不输出异常、Playwright 调用记录、请求或响应；阶段名均为本文件常量。
  console.log(stage)
  process.exitCode ||= 1
}
