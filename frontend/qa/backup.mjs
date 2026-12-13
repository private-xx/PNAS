import assert from 'node:assert/strict'
import { join } from 'node:path'
import { run } from './harness.mjs'

const stamp = '2026-12-12T08:01:00Z'
const device = { id: 'desk', name: '工作室电脑', platform: 'MAC', createdAt: stamp, lastSeenAt: stamp, revoked: false }
const runRow = { id: 'r1', deviceId: device.id, mode: 'REALTIME', status: 'PARTIAL', startedAt: stamp, finishedAt: stamp,
  filesSeen: 23, filesUploaded: 16, filesSkipped: 5, filesFailed: 2, bytesUploaded: 1536, error: '无法读取：' + 'file'.repeat(100) }
const target = { id: 'a', name: '本地归档', kind: 'LOCAL_DIR', path: '/archive', enabled: true,
  retentionCount: 7, intervalHours: 24, createdAt: stamp, updatedAt: stamp, lastRunAt: null, lastRun: null }
const outbound = '/backup/outbound/targets'
const scrub = { id: 's1', status: 'CORRUPTED', startedAt: stamp, finishedAt: stamp,
  blobsChecked: 324, blobsMissing: 1, blobsCorrupted: 2, detail: { missing: ['chunk'.repeat(60)] }, error: null }
const history = { id: 'h1', targetId: 'a', status: 'FAILED', triggerMode: 'MANUAL', startedAt: stamp, finishedAt: stamp,
  snapshotId: null, dbBytes: 1536, blobsTotal: 4, blobsCopied: 2, blobsSkipped: 1, bytesCopied: 1234, prunedSnapshots: 0, error: '归档目录不可写' }
const button = (root, name) => root.getByRole('button', { name, exact: true })
const text = (root, value) => root.getByText(value, { exact: true }).first()
function mock(setMock, role, respond) {
  setMock(({ path, method, request, url }) => {
    const api = path.slice('/api/v1'.length)
    if (api === '/auth/session') return { json: { username: 'tester', displayName: '测试', role } }
    if (api === '/notifications/unread-count') return { json: { unreadCount: 0 } }
    if (api === '/nodes/home') return { json: { id: 'root' } }
    if (api === '/nodes') return { json: [] }
    if (api === '/backup/runs') assert.equal(url.searchParams.get('limit'), '50')
    return respond(api, method, request)
  })
}
async function layout(page, width) {
  const defects = await page.locator('.backup, .backup :is(section, article, li, pre, dialog[open], button, summary, input, select)').evaluateAll((els, phone) => els.flatMap(el => {
    const { width, height, left, right } = el.getBoundingClientRect()
    if (!width) return []
    if (left < 0 || right > innerWidth || el.scrollWidth > el.clientWidth + 1 ||
      (phone && el.matches('button, summary, input, select') && Math.min(width, height) < 44)) return [el.tagName + '.' + el.className]
    return []
  }), width <= 740)
  assert.deepEqual(defects, [])
}
async function shot(page, width, name) {
  await layout(page, width)
  assert.equal(await page.locator('.backup-token-dialog').count(), 0)
  if (process.env.QA_SHOTS) await page.screenshot({ path: join(process.env.QA_SHOTS, `t10-${name}-${width}.png`), animations: 'disabled' })
}
const widths = [1440, 360, 390, 820, 1024]
await run(async ({ page, width, open, setMock, calls }) => {
  let devices = [device, { ...device, name: '旅行笔记本', id: 'travel', platform: 'WINDOWS', revoked: true }]
  let runs = [runRow, { ...runRow, id: 'r2', deviceId: 'travel', status: 'FAILED', error: '连接中断', mode: 'SCHEDULED', startedAt: '2026-12-10T09:00:00Z' }]
  let failure = 0
  mock(setMock, 'USER', api => {
    if (api === '/devices') return { json: devices }
    if (api === '/backup/runs') return failure ? { status: failure } : { json: runs }
  })
  await open('/backup')
  await text(page, '部分成功').waitFor()
  const timeline = page.getByRole('list', { name: '运行时间线' })
  assert.equal(await timeline.count(), 1, '运行记录应按时间线呈现')
  const first = timeline.getByRole('listitem').first()
  for (const value of ['工作室电脑', '实时', '部分成功', '已见 23', '已传 16', '跳过 5', '失败 2', 'KB']) assert((await first.innerText()).includes(value))
  await shot(page, width, 'devices')
  await first.locator('summary').click()
  await text(first, runRow.error).waitFor()
  await layout(page, width)
  failure = 503
  await button(page, '刷新运行记录').click()
  await page.getByText(/刷新失败，数据可能已过期/).waitFor()
  await text(first, '部分成功').waitFor()
  failure = 403
  await button(page, '刷新运行记录').click()
  await page.getByText(/无权/).waitFor()
  assert.equal(await page.getByText('工作室电脑').count(), 0)
  failure = 0
  devices = runs = []
  await button(page, '重试').click()
  await text(page, '暂无备份设备').waitFor()
  await text(page, '暂无运行记录').waitFor()
  assert.doesNotMatch(await page.locator('main').innerText(), /成功|出站|巡检/)
  assert(!calls.some(c => /outbound|scrub/.test(c.path)))
}, widths)

function deferred(page, suffix) {
  const start = Promise.withResolvers(), result = Promise.withResolvers()
  return {
    hold() { start.resolve(); return result.promise },
    async wait() {
      let timer
      try {
        await Promise.race([start.promise, new Promise((_, reject) => {
          timer = setTimeout(() => reject(new Error(`未收到 ${suffix} 请求`)), 5000)
        })])
      } finally { clearTimeout(timer) }
    },
    async release(response) {
      const received = page.waitForResponse(r => new URL(r.url()).pathname.endsWith(suffix))
      result.resolve(response)
      await (await received).finished()
      await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))))
    },
  }
}
await run(async ({ page, width, open, setMock, calls }) => {
  await page.clock.install()
  await page.emulateMedia({ colorScheme: 'dark' })
  let targets = [target, { ...target, id: 'b', name: '每周副本', enabled: false, path: '/data/' + 'folder'.repeat(38), intervalHours: 168 }]
  const scrubs = [scrub, { ...scrub, id: 's2', status: 'FAILED', detail: {}, error: '读取失败' }]
  let deny = false, conflict = false, delayed = false
  const late = deferred(page, '/a/runs')
  const pending = deferred(page, '/scrub/run')
  const initial = deferred(page, '/scrub/runs')
  let first = true
  mock(setMock, 'ADMIN', (api, method, request) => {
    if (api === '/devices' || api === '/backup/runs') return { json: [] }
    if (api === '/backup/scrub/runs' && first) { first = false; return initial.hold() }
    if (api === '/backup/scrub/runs') return deny ? { status: 403 } : { json: scrubs }
    if (api === '/backup/scrub/run' && method === 'POST') return delayed ? pending.hold() : conflict ? { status: 409 } : { json: { jobId: 'check' } }
    if (api === outbound && method === 'GET') return { json: targets }
    if (api === outbound && method === 'POST') {
      const data = request.postDataJSON()
      assert.deepEqual(data, { name: '新增', path: '/local', kind: 'LOCAL_DIR', enabled: true, retentionCount: 7, intervalHours: 24 })
      const row = { ...target, ...data, id: 'c' }
      targets.push(row)
      return { json: row }
    }
    if (api === outbound + '/c' && method === 'PATCH') {
      Object.assign(targets[2], request.postDataJSON())
      assert.equal(targets[2].retentionCount, 3)
      assert.equal(targets[2].enabled, false)
      return { json: targets[2] }
    }
    if (api === outbound + '/c' && method === 'DELETE') { targets.pop(); return { status: 204 } }
    if (api === outbound + '/a/run' && method === 'POST') return { json: { jobId: 'queued' } }
    if (api === outbound + '/a/runs') return late.hold()
    if (api === outbound + '/b/runs') return { json: [{ ...history, targetId: 'b' }] }
  })
  await open('/backup')
  await initial.wait()
  const disabledBeforeLoad = await button(page, '立即巡检').isDisabled()
  await initial.release({ json: scrubs })
  assert(disabledBeforeLoad, '首次巡检列表未返回时不允许提交')
  const admin = page.locator('.outbound-backup')
  const row = name => admin.locator('article').filter({ has: text(page, name) })
  await text(admin, '发现损坏').waitFor()
  await text(admin, '执行失败').waitFor()
  await text(admin, '每周副本').waitFor()
  await admin.evaluate(el => window.scrollBy(0, el.getBoundingClientRect().top - 84))
  await shot(page, width, 'admin-dark')
  if (width <= 740) {
    await page.evaluate(() => window.scrollTo(0, document.documentElement.scrollHeight))
    await shot(page, width, 'scrub-dark')
  }
  await text(admin, '查看详情').click()
  await admin.locator('pre').getByText(/chunk/).waitFor()
  await layout(page, width)
  if (width !== 1440 && width !== 360) return
  await button(row('本地归档'), '运行历史').click()
  await late.wait()
  await button(row('每周副本'), '运行历史').click()
  await text(admin.locator('.history'), history.error).waitFor()
  await late.release({ json: [{ ...history, error: '过期历史' }] })
  assert.equal(await text(page, '过期历史').count(), 0)
  await text(admin.locator('.history'), history.error).waitFor()
  await layout(page, width)
  await button(row('本地归档'), '立即备份').click()
  await page.getByText(/备份任务已入队/).waitFor()
  conflict = true
  await button(page, '立即巡检').click()
  await page.getByText(/已有完整性巡检任务/).waitFor()
  const check = button(page, '立即巡检')
  const records = page.getByRole('list', { name: '巡检记录' })
  const refreshed = () => page.getByRole('button', { name: '刷新巡检记录', disabled: false }).waitFor()
  await refreshed()
  assert(await check.isDisabled(), '409 后仍是原终态记录时不能再次巡检')
  scrubs.unshift({ ...scrub, id: 's3', status: 'RUNNING', finishedAt: null, detail: {} })
  await page.clock.fastForward(5100)
  await text(records, '进行中').waitFor()
  assert(await check.isDisabled())
  scrubs[0] = { ...scrubs[0], status: 'FAILED', finishedAt: stamp, error: '巡检中断' }
  await page.clock.fastForward(5100)
  await text(records, '巡检中断').waitFor()
  assert(await check.isEnabled())
  assert.equal(calls.filter(c => c.path.endsWith('/scrub/run')).length, 1)

  // 第二次冲突始终没有新记录，等待到期后不再轮询或锁住按钮。
  await check.click()
  await refreshed()
  assert(await check.isDisabled())
  await page.clock.fastForward(65000)
  await refreshed()
  assert(await check.isEnabled())
  const afterTimeout = calls.length
  await page.clock.fastForward(5100)
  assert(!calls.slice(afterTimeout).some(c => c.path.endsWith('/scrub/runs')))
  conflict = false
  await check.click()
  await page.getByText(/巡检任务已入队/).waitFor()
  assert.doesNotMatch(await page.locator('body').innerText(), /成功/)
  const dialog = page.getByRole('dialog')
  await button(page, '新建目标').click()
  await dialog.getByLabel('名称').fill('新增')
  await dialog.getByLabel('路径').fill('/local')
  await layout(page, width)
  await button(dialog, '保存').click()
  await button(row('新增'), '编辑').click()
  await dialog.getByLabel('保留份数').fill('3')
  await dialog.getByLabel('启用').uncheck()
  await button(dialog, '保存').click()
  await text(admin, '已更新备份目标').waitFor()
  await button(row('新增'), '编辑').and(page.locator(':enabled')).waitFor()
  assert(await button(row('新增'), '编辑').evaluate(el => document.activeElement === el), '编辑关闭后应归还焦点')
  await button(row('新增'), '删除').click()
  await page.keyboard.press('Enter')
  await dialog.waitFor({ state: 'hidden' })
  assert.equal(targets.length, 3)
  await button(row('新增'), '删除').click()
  await button(dialog, '删除').click()
  await text(page, '新增').waitFor({ state: 'hidden' })
  assert.equal(targets.length, 2)
  deny = true
  await button(page, '刷新巡检记录').click()
  await page.getByText(/无权/).waitFor()
  assert.doesNotMatch(await page.locator('main').innerText(), /本地归档|归档目录不可写|读取失败|chunk/)
  deny = false
  await button(page, '重试').click()
  delayed = true
  await button(page, '立即巡检').click()
  await pending.wait()
  assert(await button(page, '立即巡检').isDisabled())
  await leave(page, width)
  const n = calls.length
  await pending.release({ status: 409 })
  assert.equal(calls.slice(n).filter(c => c.path.includes('/backup/')).length, 0)
  assert.equal(await page.getByText(/已有完整性巡检任务/).count(), 0)
}, widths)

async function leave(page, width) {
  const nav = page.getByRole('navigation', { name: width <= 740 ? '底部导航' : '主导航' })
  await text(nav, width <= 740 ? '文件' : '我的文件').click()
  await page.waitForURL('/')
  await page.locator('.backup').waitFor({ state: 'detached' })
}

// 单独的上下文，不截图；剪贴板和旧式复制均截断，测试不会写入系统剪贴板。
await run(async ({ page, width, open, setMock, calls }) => {
  const sample = 'mock-' + 'x'.repeat(100)
  let revoked = false, late = false
  const gate = deferred(page, '/devices')
  mock(setMock, 'USER', (api, method, request) => {
    if (api === '/devices' && method === 'POST') {
      assert.deepEqual(request.postDataJSON(), { name: '测试设备', platform: 'WINDOWS' })
      return { json: { device, token: sample } }
    }
    if (api === '/devices') return late ? gate.hold() : { json: [{ ...device, revoked }] }
    if (api === '/devices/desk' && method === 'DELETE') { revoked = true; return { status: 204 } }
    if (api === '/backup/runs') return { json: [] }
  })
  await page.addInitScript(() => {
    Object.defineProperty(navigator, 'clipboard', { value: { async writeText() { throw new Error() } } })
    document.execCommand = () => { throw new Error() }
  })
  await open('/backup')
  const dialog = page.getByRole('dialog')
  const create = async () => {
    await button(page, '新建设备').click()
    await page.getByPlaceholder('例如 MacBook Pro').fill('测试设备')
    await dialog.getByLabel('平台').selectOption('WINDOWS')
    await button(dialog, '创建').click()
  }
  const clean = async () => assert(await page.evaluate(value => ![document.body.innerHTML, JSON.stringify(localStorage), JSON.stringify(sessionStorage),
    ...[...document.querySelectorAll('input, textarea')].map(el => el.value)].some(s => s.includes(value)), sample))
  await create()
  await page.locator('.backup-token-dialog').waitFor()
  assert(await dialog.evaluate((el, value) => el.innerText.includes(value), sample))
  await layout(page, width)
  assert(await page.evaluate(value => ![localStorage, sessionStorage].some(s => JSON.stringify(s).includes(value)), sample))
  await button(dialog, '复制令牌').click()
  await dialog.getByText(/手动/).waitFor()
  await page.evaluate(() => {
    navigator.clipboard.writeText = () => new Promise((_, reject) => { window.rejectCopy = reject })
    document.execCommand = () => { window.legacyCopy = true; return true }
  })
  await button(dialog, '复制令牌').click()
  await button(dialog, '我已保存令牌').click()
  await page.evaluate(() => window.rejectCopy(new Error()))
  assert(!await page.evaluate(() => window.legacyCopy), '关闭后迟到的复制失败不能再触发降级复制')
  await clean()
  assert(await button(page, '新建设备').evaluate(el => el === document.activeElement))
  await button(page, '吊销设备 工作室电脑').click()
  await page.keyboard.press('Enter')
  await dialog.waitFor({ state: 'hidden' })
  assert(!revoked)
  await button(page, '吊销设备 工作室电脑').click()
  await button(dialog, '吊销').click()
  await text(page, '已吊销').waitFor()
  await button(page, '新建设备').and(page.locator(':enabled')).waitFor()
  assert(await button(page, '新建设备').evaluate(el => document.activeElement === el), '吊销按钮消失后应归还焦点')
  late = true
  await create()
  await gate.wait()
  await leave(page, width)
  await gate.release({ status: 503 })
  assert.equal(await page.locator('.backup-token-dialog').count(), 0)
  await clean()
  assert(!calls.some(c => /outbound|scrub/.test(c.path)))
}, [1440, 360])

await run(async ({ page, open, calls, setMock }) => {
  await page.clock.install()
  let delay = false
  const gate = deferred(page, '/backup/runs')
  mock(setMock, 'USER', api => {
    if (api === '/devices') return { json: [device] }
    if (api === '/backup/runs') return delay ? gate.hold() : { json: [{ ...runRow, status: 'RUNNING', finishedAt: null, error: null }] }
  })
  const count = () => calls.filter(c => c.path.endsWith('/backup/runs')).length
  await open('/backup')
  await text(page, '进行中').waitFor()
  delay = true
  await page.clock.fastForward(5100)
  await gate.wait()
  await page.clock.fastForward(5100)
  assert.equal(count(), 2, '慢响应时不得堆叠轮询')
  await gate.release({ status: 503 })
  await page.getByText(/刷新失败，数据可能已过期/).waitFor()
  await leave(page, 1440)
  const n = calls.length
  await page.clock.fastForward(11000)
  assert(!calls.slice(n).some(c => /devices|backup/.test(c.path)))
}, [1440])

// 入队早于运行落地；历史展开时也要跟进该目标，完成后停止管理轮询。
await run(async ({ page, open, calls, setMock }) => {
  await page.clock.install()
  let status, copied = 2
  mock(setMock, 'ADMIN', (api, method) => {
    const lastRun = status && { ...history, blobsCopied: copied, status, error: null, finishedAt: status === 'RUNNING' ? null : stamp }
    if (api === '/devices' || api === '/backup/runs') return { json: [] }
    if (api === outbound) return { json: [{ ...target, lastRun: lastRun ?? null }] }
    if (api === outbound + '/a/runs') return { json: lastRun ? [lastRun] : [] }
    if (api === '/backup/scrub/runs') return { json: status ? [{ ...scrub, status, detail: {}, blobsMissing: 0, blobsCorrupted: 0 }] : [] }
    if (method === 'POST' && [outbound + '/a/run', '/backup/scrub/run'].includes(api)) return { json: { jobId: 'job' } }
  })
  await open('/backup')
  await button(page, '运行历史').click()
  await text(page, '暂无出站备份运行记录').waitFor()
  await button(page, '立即备份').click()
  await button(page, '立即巡检').click()
  await page.getByText(/巡检任务已入队/).waitFor()
  const refresh = async () => {
    const queries = ['刷新备份目标', '刷新巡检记录', '刷新运行历史']
    for (const name of queries) await page.getByRole('button', { name, disabled: false }).waitFor()
    await page.clock.fastForward(5100)
  }
  const occurrences = value => page.locator('.outbound-backup').getByText(value, { exact: true })
  assert.equal(await occurrences('成功').count(), 0)
  assert(await button(page, '立即备份').isDisabled() && await button(page, '立即巡检').isDisabled())
  status = 'RUNNING'
  await refresh()
  await occurrences('进行中').nth(2).waitFor({ timeout: 1500 })
  assert(await button(page, '立即备份').isDisabled() && await button(page, '立即巡检').isDisabled())
  copied = 3
  await refresh()
  await page.locator('.history').getByText(/复制 3 块/).waitFor({ timeout: 1500 })
  status = 'SUCCESS'
  await refresh()
  await occurrences('成功').nth(2).waitFor()
  const n = calls.length
  await refresh()
  assert(!calls.slice(n).some(c => /outbound|scrub/.test(c.path)))
}, [1440])

// 目标首屏后才启动定时任务。历史先得知运行，目标接口仍可能短暂滞后。
async function scheduledBackup({ page, open, calls, setMock }) {
  await page.clock.install()
  const other = { ...target, id: 'b', name: '异地副本' }
  const scheduled = { ...history, id: 'h2', triggerMode: 'SCHEDULED', status: 'RUNNING',
    startedAt: '2026-12-12T09:00:00Z', finishedAt: null, error: null }
  let latest = history, entry = scheduled
  mock(setMock, 'ADMIN', api => {
    if (api === '/devices' || api === '/backup/runs' || api === '/backup/scrub/runs') return { json: [] }
    if (api === outbound) return { json: [{ ...target, lastRun: latest }, other] }
    if (api === outbound + '/a/runs') return { json: [entry, history] }
    if (api === outbound + '/b/runs') return { json: [] }
  })
  await open('/backup')
  const row = name => page.locator('.outbound-backup article').filter({ has: text(page, name) })
  const a = row(target.name), b = row(other.name)
  const start = button(a, '立即备份')
  const summary = a.locator('p.line')
  await text(summary, '执行失败').waitFor()
  await button(a, '运行历史').click()
  await text(a.locator('.history'), '进行中').waitFor()
  assert(await start.isDisabled(), '历史已经在运行，不能再次备份')
  await text(summary, '进行中').waitFor()
  assert(await button(b, '立即备份').isEnabled())
  await button(b, '运行历史').click()
  await text(b, '暂无出站备份运行记录').waitFor()
  assert(await start.isDisabled(), '切换历史不能解除原目标的防重')
  assert(await button(b, '立即备份').isEnabled())
  latest = scheduled
  const nextList = page.waitForResponse(r => r.url().endsWith(outbound))
  await page.clock.fastForward(5100)
  await (await nextList).finished()
  await text(summary, '进行中').waitFor()
  assert.equal(await b.getByText('进行中').count(), 0)
  await button(a, '运行历史').click()
  await text(a.locator('.history'), '进行中').waitFor()
  // 本轮目标接口仍返回进行中，但同一运行在历史中已结束，不得退回旧状态。
  entry = { ...scheduled, status: 'SUCCESS', finishedAt: '2026-12-12T09:04:00Z' }
  await page.clock.fastForward(5100)
  await text(a.locator('.history'), '成功').waitFor()
  await page.getByRole('button', { name: '刷新备份目标', disabled: false }).waitFor()
  assert(await start.isEnabled(), '历史终态不能残留防重标记')
  await text(summary, '成功').waitFor()
  latest = entry
  const done = calls.length
  await page.clock.fastForward(5100)
  assert(!calls.slice(done).some(c => c.path.includes('/outbound/')))
}
await run(scheduledBackup, [1440, 360])

async function quietRefresh({ page, open, setMock }) {
  await page.clock.install()
  const initial = Promise.withResolvers(), gate = Promise.withResolvers()
  let delay = false
  mock(setMock, 'USER', async api => {
    if (api !== '/devices' && api !== '/backup/runs') return
    await (delay ? gate : initial).promise
    return { json: [] }
  })
  await open('/backup')
  try {
    await text(page, '正在加载设备…').waitFor()
    await text(page, '正在加载运行记录…').waitFor()
  } finally { initial.resolve() }
  await text(page, '暂无备份设备').waitFor()
  await text(page, '暂无运行记录').waitFor()
  delay = true
  try {
    const requests = ['/devices', '/backup/runs'].map(path => page.waitForRequest(r => new URL(r.url()).pathname.endsWith(path)))
    await page.clock.fastForward(5100)
    await Promise.all(requests)
    assert.deepEqual(await page.locator('.backup .empty').allTextContents(), ['暂无备份设备', '暂无运行记录'], '静默刷新不应切回加载文案')
  } finally { gate.resolve() }
}
await run(quietRefresh, [1440, 360])
