import assert from 'node:assert/strict'
import { join } from 'node:path'
import { run } from './harness.mjs'

const stamp = '2026-12-10T08:00:00Z'
const id = 'job-' + '1234567890abcdef'.repeat(8)
const error = '处理失败：' + 'abcdef0123456789'.repeat(15)
const detail = { text: '<b>原样展示</b>', nested: { value: '1234567890abcdef'.repeat(45) } }
const event = { id: 'first', at: stamp, actorId: 'reader', actorUsername: '测试操作员', action: 'NODE_RENAME',
  resourceType: 'NODE', resourceId: 'resource-' + id, ip: '2001:db8::1', detail }
const job = { id, type: 'storage.gc', state: 'DEAD', attempt: 3, maxAttempts: 3, priority: 0,
  payload: { dryRun: false }, error, startedAt: stamp, finishedAt: stamp, nextRunAt: stamp,
  result: { scanned: 26, candidates: 4, protected: 22, failed: 1, deleted: 3, deletedBytes: 42 } }
const button = (page, name) => page.getByRole('button', { name, exact: true })
const paint = page => page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))))
async function navigate(page, target) {
  await page.evaluate(path => {
    history.pushState({}, '', path)
    dispatchEvent(new PopStateEvent('popstate'))
  }, target)
  await page.waitForURL(target)
}
async function layout({ page, width, fit }, name) {
  await fit()
  const issues = await page.locator('main').evaluate(el => [...el.querySelectorAll('table,td,pre,button,a,select')].flatMap(node => {
    const r = node.getBoundingClientRect()
    if (!r.width) return []
    if (r.left < 0 || r.right > innerWidth || node.scrollWidth > node.clientWidth + 1 ||
      (innerWidth <= 740 && node.matches('button,a,select') && Math.min(r.width, r.height) < 44)) return [node.tagName]
    return []
  }))
  assert.deepEqual(issues, [], '长内容应换行，手机触控区至少 44px')
  if (process.env.QA_SHOTS && [360, 1440].includes(width)) {
    await page.screenshot({ path: join(process.env.QA_SHOTS, `t12-${name}-${width}.png`), animations: 'disabled' })
  }
}
async function setup({ page, setMock }, role = 'ADMIN') {
  // 模拟成功、拒绝和迟到；从不读取或写入系统剪贴板。
  await page.addInitScript(() => {
    Object.defineProperty(navigator, 'clipboard', { value: { async writeText(text) {
      if (window.rejectCopy) throw new Error('denied')
      if (window.deferCopy) await new Promise(resolve => { window.releaseCopy = resolve })
      window.copied = text
    } } })
  })
  const data = { jobs: [job, { ...job, id: 'index', type: 'media.reindex', state: 'RUNNING', attempt: 1,
    finishedAt: null, result: null, error: null, payload: {} }, { ...job, id: 'busy', type: 'trash.expire',
    state: 'RUNNING', payload: { dryRun: true }, finishedAt: null, error: null, result: null }],
    states: [], audit: [], posts: [] }
  setMock(async ({ path, method, url }) => {
    if (method === 'POST') {
      data.posts.push(path)
      if (data.postFailure) return { status: data.postFailure, json: { message: '维护策略已变更' } }
      if (data.holdPost) await data.holdPost.promise
      if (path === '/api/v1/media/reindex') return { json: { jobId: 'new-index' } }
      if (path === `/api/v1/jobs/${id}/retry`) {
        data.jobs[0] = { ...job, state: 'RUNNING', error: null, finishedAt: null }
        return { status: 409, json: { message: '相同维护任务正在排队或执行' } }
      }
      if (path === '/api/v1/jobs/index/cancel') {
        data.jobs[1] = { ...data.jobs[1], state: 'DEAD', error: 'cancelled by admin', finishedAt: stamp }
        return { json: data.jobs[1] }
      }
      return
    }
    if (method !== 'GET') return
    switch (path) {
      case '/api/v1/auth/session': return { json: { username: 'operator', displayName: '测试', role } }
      case '/api/v1/notifications/unread-count': return { json: { unreadCount: 0 } }
      case '/api/v1/media/timeline':
      case '/api/v1/media/albums/dates': return { json: [] }
      case '/api/v1/jobs': {
        const state = url.searchParams.get('state')
        data.states.push(state)
        if (data.jobFailure) return { status: data.jobFailure }
        const rows = data.jobs.filter(j => !state || j.state === state)
        if (data.holdList) {
          const gate = data.holdList
          data.holdList = null
          data.listStarted.resolve()
          await gate.promise
        }
        return { json: rows }
      }
      case '/api/v1/audit': {
        const { action, cursor } = Object.fromEntries(url.searchParams)
        data.audit.push({ action, cursor })
        if (data.auditFailure) return { status: data.auditFailure }
        if (cursor && data.holdMore) await data.holdMore.promise
        const item = cursor ? { ...event, id: 'second', actorUsername: '第二页' }
          : action ? { ...event, action, id: 'filtered', actorUsername: null } : event
        return { json: { items: data.empty ? [] : [item], nextCursor: cursor || action || data.empty ? null : 'more+1' } }
      }
    }
  })
  return data
}

await run(async env => {
  const { page, open, width } = env
  const data = await setup(env)
  const main = page.locator('main')
  const btn = name => button(main, name)
  if (width === 820 || width === 390) await page.emulateMedia({ colorScheme: 'dark' })
  await open(`/admin/jobs?id=${id}`)
  await main.getByText('storage.gc', { exact: true }).waitFor()
  assert.equal(await main.getByText('media.reindex').count(), 0)
  assert.equal(await btn('展开任务详情').count(), 1, '窄屏须能展开任务摘要')
  await btn('展开任务详情').click()
  await main.getByText(/累计实际删除 3 个/).waitFor()
  assert.match(await main.innerText(), /尝试 3\/3/)
  await layout(env, 'jobs')
  for (const [label, expected] of [['复制任务 ID', id], ['复制错误', error]]) {
    await btn(label).click()
    await page.waitForFunction(value => window.copied === value, expected)
  }
  await main.getByRole('link', { name: '全部任务' }).click()
  await main.getByText('media.reindex').waitFor()
  assert.equal(await btn('取消任务 trash.expire busy').count(), 0)
  if (width <= 740) assert((await main.innerText()).includes(id.slice(0, 8)), '手机摘要须能区分同类型任务')
  await layout(env, 'list')
  if (width === 360 || width === 1440) {
    const retry = btn('重试任务 storage.gc job-1234')
    const dialog = page.getByRole('dialog')
    await retry.click()
    await dialog.getByText(/永久删除.*无法恢复/).waitFor()
    await page.keyboard.press('Enter')
    await dialog.waitFor({ state: 'hidden' })
    assert.deepEqual(data.posts, [])
    assert(await retry.evaluate(node => document.activeElement === node))
    await retry.click()
    const reads = data.states.length
    await button(dialog, '确认重试').dblclick()
    await main.getByText(/相同维护任务正在排队或执行/).waitFor()
    await retry.waitFor({ state: 'detached' })
    assert(data.states.length > reads, '409 后重新读取最新任务')
    assert.equal(await btn('取消任务 storage.gc job-1234').count(), 0)
    await btn('取消任务 media.reindex index').click()
    await main.getByText('已取消', { exact: true }).first().waitFor()
    await btn('重建媒体索引').click()
    await main.getByText(/已触发重建媒体索引/).waitFor()
    await main.getByLabel('筛选状态').selectOption('SUCCESS')
    await main.getByText(/没有匹配/).waitFor()
    assert.equal(data.states.at(-1), 'SUCCESS')
    assert.deepEqual(data.posts, [`/api/v1/jobs/${id}/retry`, '/api/v1/jobs/index/cancel', '/api/v1/media/reindex'])
  }
  await navigate(page, '/admin/audit')
  await btn('展开审计详情').click()
  const pre = main.locator('pre')
  assert.deepEqual(JSON.parse(await pre.innerText()), detail)
  assert.equal(await pre.locator('*').count(), 0)
  for (const field of [event.actorUsername, event.resourceId, event.action, event.ip]) assert((await main.innerText()).includes(field))
  await layout(env, 'audit')
  if (width <= 740) {
    const last = btn('加载更多')
    await last.evaluate(node => node.scrollIntoView({ block: 'end' }))
    assert(await last.evaluate(node => node.getBoundingClientRect().bottom <= document.querySelector('.dock').getBoundingClientRect().top))
  }
  await btn('复制资源 ID').click()
  await page.waitForFunction(value => window.copied === value, event.resourceId)
  await btn('复制详情').click()
  await page.waitForFunction(text => window.copied === text, await pre.textContent())
  await page.evaluate(() => { window.rejectCopy = true })
  await btn('复制详情').click()
  await main.getByText(/手动复制/).waitFor()
  if (width !== 360 && width !== 1440) return
  data.holdMore = Promise.withResolvers()
  const sent = page.waitForRequest(r => r.url().includes('cursor='))
  const response = page.waitForResponse(r => r.url().includes('cursor='))
  try {
    await btn('加载更多').click()
    await sent
    await main.getByLabel('筛选动作').selectOption('JOB_RETRY')
    await main.getByText('reader', { exact: true }).waitFor()
  } finally { data.holdMore.resolve() }
  await (await response).finished()
  await paint(page)
  assert.deepEqual(data.audit, [{}, { cursor: 'more+1' }, { action: 'JOB_RETRY' }].map(x => ({ action: undefined, cursor: undefined, ...x })))
  assert.equal(await main.getByText('第二页').count(), 0)
  assert.equal(await pre.count(), 0)
  data.empty = true
  await main.getByLabel('筛选动作').selectOption('STORAGE_MAINTENANCE')
  await main.getByText(/没有匹配/).waitFor()
  await main.getByLabel('筛选动作').selectOption('')
  await main.getByText('暂无审计日志').waitFor()
  data.empty = false
  await btn('刷新').click()
  await btn('加载更多').click()
  await main.getByText('第二页').waitFor()
  data.auditFailure = 503
  await btn('刷新').click()
  await main.getByText(/可能已过期/).waitFor()
  assert(await main.getByText('第二页').isVisible())
  data.auditFailure = 403
  await btn('重试').click()
  await main.getByText(/无权/).waitFor()
  assert(!(await main.innerText()).includes(event.actorUsername))
}, [360, 1440, 820, 1024, 390])

await run(async env => {
  const { open, page, calls } = env
  await setup(env, 'USER')
  for (const path of ['/admin/jobs', '/admin/audit']) {
    await open(path)
    await page.waitForURL('/media')
  }
  assert(!calls.some(c => /\/(jobs|audit)$/.test(c.path)))
}, [360])

await run(async env => {
  const { open, page } = env
  const data = await setup(env)
  const main = page.locator('main')
  await page.clock.install()
  await open('/admin/jobs')
  const retry = button(main, '重试任务 storage.gc job-1234')
  await retry.click()
  data.jobs[0] = { ...job, state: 'FAILED' }
  await page.clock.fastForward(5100)
  await main.getByText(/状态已变化/).waitFor()
  assert.equal(await page.getByRole('dialog').count(), 0)
  assert.deepEqual(data.posts, [])
  // 轮询在写前发出，写后才返回；即使 409 补读仍是同状态也不重放。
  const gate = Promise.withResolvers()
  data.holdList = gate
  data.listStarted = Promise.withResolvers()
  const oldResponse = page.waitForResponse(r => r.url().endsWith('/jobs'))
  await page.clock.fastForward(5100)
  try {
    await data.listStarted.promise
    data.postFailure = 409
    data.jobs[0] = { ...data.jobs[0], error: '补读后的任务' }
    await retry.click()
    await button(page.getByRole('dialog'), '确认重试').click()
    await main.getByText(/维护策略已变更/).waitFor()
    await button(main, '展开任务详情').first().click()
    await main.getByText(/补读后的任务/).waitFor()
  } finally { gate.resolve() }
  await (await oldResponse).finished()
  await paint(page)
  assert(await main.getByText(/补读后的任务/).isVisible())
  assert.deepEqual(data.posts, [`/api/v1/jobs/${id}/retry`])
  // 同一任务刷新为另一条错误时，迟到的复制结果不能描述新内容。
  await page.evaluate(() => { window.deferCopy = true })
  await button(main, '复制错误').click()
  await page.waitForFunction(() => !!window.releaseCopy)
  data.jobs[0] = { ...data.jobs[0], error: '轮询更新后的错误' }
  await page.clock.fastForward(5100)
  await main.getByText(/轮询更新后的错误/).waitFor()
  await page.evaluate(() => { window.releaseCopy(); delete window.releaseCopy; window.deferCopy = false })
  await paint(page)
  assert.equal(await main.getByText(/已复制/).count(), 0, '旧内容的复制回执不能标记新错误')
  data.postFailure = 0
  data.jobFailure = 503
  await button(main, '刷新').click()
  await main.getByText(/可能已过期/).waitFor()
  assert(await retry.isDisabled())
  data.jobFailure = 403
  await button(main, '重试').click()
  await main.getByText(/无权/).waitFor()
  assert.equal(await retry.count(), 0)
  const reads = data.states.length
  await page.clock.fastForward(11000)
  await paint(page)
  assert.equal(data.states.length, reads)
  data.jobFailure = 0
  await navigate(page, '/admin/audit')
  await button(main, '展开审计详情').click()
  await page.evaluate(() => { window.deferCopy = true })
  await button(main, '复制详情').click()
  await page.waitForFunction(() => !!window.releaseCopy)
  await navigate(page, '/admin/jobs')
  await retry.waitFor()
  await page.evaluate(() => window.releaseCopy())
  await paint(page)
  assert.equal(await page.getByText(/已复制/).count(), 0)
  data.holdPost = Promise.withResolvers()
  const request = page.waitForRequest(r => r.url().endsWith('/retry'))
  const response = page.waitForResponse(r => r.url().endsWith('/retry'))
  try {
    await retry.click()
    await button(page.getByRole('dialog'), '确认重试').click()
    await request
    await navigate(page, '/admin/audit')
    await button(main, '展开审计详情').waitFor()
  } finally { data.holdPost.resolve() }
  await (await response).finished()
  await page.clock.fastForward(11000)
  await paint(page)
  assert.equal(data.states.length, reads + 1, '离页后不补拉、不轮询')
  assert.equal(await page.getByText(/相同维护任务|已重新排队/).count(), 0)
  await navigate(page, '/admin/jobs')
  data.postFailure = 403
  await button(main, '重建媒体索引').click()
  await main.getByText(/无权/).waitFor()
  assert.equal(await main.getByText('storage.gc').count(), 0)
  assert.equal(data.states.length, reads + 2)
}, [1440])
