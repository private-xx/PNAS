import assert from 'node:assert/strict'
import { join } from 'node:path'
import { run } from './harness.mjs'

const stamp = '2026-12-12T08:01:00Z'
const button = (root, name) => root.getByRole('button', { name, exact: true })
const region = (page, name) => page.getByRole('region', { name, exact: true })
const dialog = page => page.locator('dialog[open]').last()
const widths = [1440, 360, 390, 820, 1024]
const policyPath = '/admin/storage/policy'
const hookPath = '/admin/settings/webhook'
function mock(setMock, role) {
  const self = { id: 'a', username: 'tester', displayName: '测试', role, status: 'ACTIVE', createdAt: stamp, activeSessionCount: 2 }
  const here = { id: 'local', userAgent: '本地浏览器', current: true, createdAt: stamp, lastSeenAt: stamp, expiresAt: stamp }
  const users = [self, { ...self, id: 'b', username: 'reader', displayName: '阅读者', role: 'MEMBER' }]
  const groups = [{ id: 'study', name: '读书会', members: [users[1]] }]
  const jobs = []
  const state = {
    sessions: [here, { ...here, id: 'tablet', current: false, userAgent: '平板浏览器' }],
    policy: { retentionDays: 30, trashEnabled: true, gcEnabled: false },
    maintenance: [], failures: {}, puts: 0, hookTests: 0, hookSaved: false,
  }
  setMock(async ({ method, path, request }) => {
    const api = path.slice('/api/v1'.length)
    if (state.failures[api]) return { status: state.failures[api] }
    if (api === '/auth/session') return { json: self }
    if (api === '/auth/login' && method === 'POST') return { status: 204 }
    if ((api === '/auth/sessions/local' && method === 'DELETE') ||
        (api === '/users/a/revoke-sessions' && method === 'POST' && role === 'ADMIN')) {
      await state.revoke.promise
      return { json: { revoked: 1 } }
    }
    if (api === '/notifications/unread-count') return { json: { unreadCount: 0 } }
    if (api === '/auth/sessions') return { json: state.sessions }
    if (api === '/auth/sessions/revoke-others' || api === '/auth/sessions/tablet') {
      state.sessions = [here]
      return { json: { revoked: 1 } }
    }
    if (role !== 'ADMIN') return
    if (api === '/users' && method === 'GET') return { json: users }
    if (api === '/users' && method === 'POST') {
      const { username, displayName, password } = request.postDataJSON()
      assert(username === 'guest' && password.length >= 8)
      const created = { ...users[1], id: 'c', username, displayName, activeSessionCount: 0 }
      users.push(created)
      return { json: created }
    }
    if (api === '/users/b/status' && method === 'PATCH') {
      users[1].status = request.postDataJSON().status
      return { status: 204 }
    }
    if (api === '/users/b/revoke-sessions' && method === 'POST') {
      users[1].activeSessionCount = 0
      return { json: { revoked: 2 } }
    }
    if (api === '/users/b' && method === 'PATCH') {
      Object.assign(users[1], request.postDataJSON())
      return { json: users[1] }
    }
    if (api === '/groups/study' && method === 'DELETE') return { status: 409, json: { message: '此变更会扩大历史子树权限' } }
    if (api === '/groups' && method === 'GET') return { json: groups }
    if (api === '/groups' && method === 'POST') {
      const body = request.postDataJSON()
      assert.deepEqual(body, { name: '摄影' })
      const created = { id: 'photo', name: body.name, members: [] }
      groups.push(created)
      return { json: created }
    }
    if (api === '/groups/photo' && method === 'PATCH') {
      const body = request.postDataJSON()
      assert.deepEqual(body, { name: '影像' })
      groups[1].name = body.name
      return { json: groups[1] }
    }
    if (api === '/groups/photo/members' && method === 'POST') {
      assert.deepEqual(request.postDataJSON(), { userId: 'b' })
      groups[1].members.push(users[1])
      return { json: groups[1] }
    }
    if (api === '/groups/photo/members/b' && method === 'DELETE') {
      assert.equal(request.postData(), null)
      groups[1].members = groups[1].members.filter(m => m.id !== 'b')
      return { json: groups[1] }
    }
    if (api === hookPath) {
      const config = { enabled: true, minLevel: 'INFO', url: 'https://m6b.invalid/notify', hasSecret: true, allowPrivateAddresses: false }
      if (method === 'PUT') {
        const body = request.postDataJSON()
        state.hookSaved = !('secret' in body) && body.url === config.url
      }
      return { json: config }
    }
    if (api === hookPath + '/test' && method === 'POST') {
      state.hookTests++
      return { json: { ok: true, statusCode: 204, message: '' } }
    }
    if (api === policyPath) {
      if (method === 'PUT') {
        state.puts++
        assert.equal(request.headers()['if-match'], '"v1"')
        if (state.conflict) return { status: 412 }
        state.policy = request.postDataJSON()
      } else if (state.hold) await state.hold.promise
      return { json: state.policy, headers: { etag: '"v1"' } }
    }
    if (api === '/admin/storage/maintenance' && method === 'POST') {
      const payload = request.postDataJSON()
      state.maintenance.push(payload)
      const id = 'task-' + jobs.length
      jobs.push({ id, type: payload.type === 'TRASH' ? 'trash.expire' : 'storage.gc', payload, state: 'SUCCESS',
        result: { dryRun: payload.dryRun, failed: 0, scanned: 5, protected: 2, candidates: 3, deleted: 0, deletedBytes: 0, candidateBytes: 0 } })
      return { json: { jobId: id } }
    }
    if (api === '/jobs') return { json: jobs.map(job => state.queued ? { ...job, state: 'QUEUED', result: null } : job) }
  })
  return state
}
async function layout(page, width, shot) {
  const issues = await page.locator('.security, .security :is(section, article, dialog[open], input, select, button, a)').evaluateAll((rows, phone) => rows.flatMap(el => {
    const { width, height, left, right } = el.getBoundingClientRect()
    if (!width) return []
    if (left < 0 || right > innerWidth || (!el.matches('input,select') && el.scrollWidth > el.clientWidth + 1) ||
      (phone && el.matches('button, input, select, a') && Math.min(width, height) < 44)) return [el.tagName + '.' + el.className]
    return []
  }), width <= 740)
  assert.deepEqual(issues, [])
  if (shot && process.env.QA_SHOTS && [360, 1440].includes(width)) {
    assert(!await page.locator('.security input[type=password]').evaluateAll(inputs => inputs.some(input => input.value)))
    await page.screenshot({ path: join(process.env.QA_SHOTS, `t11-${shot}-${width}.png`), animations: 'disabled' })
  }
}
await run(async ({ page, width, setMock, open, calls }) => {
  const state = mock(setMock, 'MEMBER')
  await open('/security')
  await page.getByText('平板浏览器', { exact: true }).first().waitFor()
  const here = region(page, '本机'), others = region(page, '其他设备')
  assert.equal(await here.count(), 1, '应单独分组显示本机会话')
  assert.match(await here.innerText(), /本地浏览器/)
  assert.match(await others.innerText(), /平板浏览器/)
  assert.doesNotMatch(await page.locator('main').innerText(), /用户账号|用户组|Webhook|存储策略/)
  await layout(page, width, 'sessions')
  state.sessions[1].userAgent = 'Browser'.repeat(100)
  await button(page, '刷新会话').click()
  await others.getByText(state.sessions[1].userAgent).waitFor()
  await layout(page, width)
  await button(others, '吊销').click()
  await page.keyboard.press('Escape')
  await page.waitForFunction(() => document.activeElement?.textContent.trim() === '吊销')
  assert(!calls.some(c => c.method !== 'GET'))
  await button(others, '注销其他设备').click()
  await button(dialog(page), '注销').click()
  await others.getByText('暂无其他设备').waitFor()
  state.failures['/auth/sessions'] = 503
  await button(page, '刷新会话').click()
  await page.getByText(/数据可能已过期/).waitFor()
  state.failures['/auth/sessions'] = 403
  await button(page, '刷新会话').click()
  await page.getByText(/无权/).waitFor()
  assert.equal(await here.count(), 0)
  assert(!calls.some(c => /users|admin|groups|jobs/.test(c.path)))
}, widths)

await run(async ({ page, width, setMock, open, calls }) => {
  const state = mock(setMock, 'ADMIN')
  await page.emulateMedia({ colorScheme: 'dark' })
  await open('/security')
  const secret = page.getByLabel('签名密钥', { exact: true })
  await secret.waitFor()
  assert(!await secret.inputValue())
  assert.match(await secret.getAttribute('placeholder'), /留空保持/)
  assert(!await page.locator('.security').evaluate(el => el.innerHTML.includes('m6b.invalid/notify')))
  const self = page.locator('article').filter({ hasText: 'tester' })
  assert(await button(self, '禁用').isDisabled())
  await button(self, '编辑').click()
  assert(await dialog(page).getByLabel('角色').isDisabled())
  await button(dialog(page), '取消').click()
  const reader = page.locator('article').filter({ hasText: 'reader' }).first()
  await button(reader, '编辑').click()
  await dialog(page).getByLabel('角色').selectOption('ADMIN')
  await button(dialog(page), '保存账号').click()
  await dialog(page).getByText(/设备令牌和播放票据/).waitFor()
  await button(dialog(page), '确认变更').click()
  await reader.getByText(/管理员/).waitFor()
  await button(page, '删除组').click()
  await dialog(page).getByText(/组 ACL.*个人授权仍保留/).waitFor()
  await page.keyboard.press('Escape')
  assert(!calls.some(c => c.method === 'DELETE'))
  await button(page, '保存配置').click()
  await button(dialog(page), '确认保存').click()
  await page.getByText('已保存 Webhook 配置').waitFor()
  assert(state.hookSaved)
  await button(page, '发送测试通知').click()
  assert.equal(state.hookTests, 0)
  await button(dialog(page), '确认发送').click()
  await page.getByText(/测试通知发送成功/).waitFor()
  assert.equal(state.hookTests, 1)
  const days = page.getByLabel('回收站保留天数')
  await days.fill('7')
  const save = button(page, '保存存储策略')
  assert(await save.isDisabled())
  await button(page, '试算到期数量').click()
  await page.getByText(/预览完成.*候选 3/).waitFor()
  assert.deepEqual(state.maintenance, [{ type: 'TRASH', dryRun: true, retentionDays: 7 }])
  assert.equal(state.puts, 0)
  assert.equal(await page.getByRole('link', { name: /task-0/ }).getAttribute('href'), '/admin/jobs?id=task-0')
  await region(page, '存储策略').evaluate(el => el.scrollIntoView())
  assert(await region(page, '存储策略').evaluate(el => el.getBoundingClientRect().top >= document.querySelector('.top').getBoundingClientRect().bottom))
  await layout(page, width, 'storage')
  state.conflict = true
  await save.click()
  await button(dialog(page), '确认缩短').click()
  await page.getByText(/策略已变化/).waitFor()
  assert.equal(await days.count(), 0)
  assert.equal(state.puts, 1)
  await button(page, '重载策略').click()
  await days.waitFor()
  assert.equal(await days.inputValue(), '30')
  const purge = button(page, '清除到期项')
  await purge.press('Enter')
  await dialog(page).getByText(/无法恢复.*不会立即释放磁盘/).waitFor()
  await layout(page, width)
  assert(await button(dialog(page), '取消').evaluate(el => el === document.activeElement))
  for (let i = 0; i < 4; i++) await page.keyboard.press('Enter')
  assert.equal(state.maintenance.length, 1)
  if (await dialog(page).isVisible()) await page.keyboard.press('Escape')
  state.failures[policyPath] = 503
  await button(page, '重载策略').click()
  await page.getByText(/可能已过期/).waitFor()
  assert(await purge.isDisabled())
  state.failures[policyPath] = 403
  await button(page, '重载策略').click()
  await page.getByText(/无权/).waitFor()
  assert.equal(await days.count(), 0)
  assert.equal(await self.count(), 0)
  assert.equal(await secret.count(), 0)
  assert.equal(state.maintenance.length, 1)
}, widths)

async function leave(page, path = '/login') {
  await page.evaluate(target => {
    history.pushState({}, '', target)
    dispatchEvent(new PopStateEvent('popstate'))
  }, path)
  await page.locator('.security').waitFor({ state: 'detached' })
}
await run(async ({ page, setMock, open, calls }) => {
  const state = mock(setMock, 'ADMIN')
  state.policy.trashEnabled = false
  await open('/security')
  await page.getByRole('switch', { name: '回收站元数据实删' }).click()
  await page.getByRole('switch', { name: '物理回收实删' }).click()
  await button(page, '试算到期数量').click()
  await button(page, '预览物理回收').click()
  await button(page, '保存存储策略').click()
  await dialog(page).getByText('启用回收站元数据实删').waitFor()
  await button(dialog(page), '确认启用').dblclick()
  await dialog(page).getByText('启用物理回收实删').waitFor()
  assert(await button(dialog(page), '取消').evaluate(el => el === document.activeElement))
  await page.keyboard.press('Escape')
  await page.waitForFunction(() => document.activeElement?.textContent.trim() === '保存存储策略')
  assert.equal(state.puts, 0)
  await button(page, '保存存储策略').click()
  await button(dialog(page), '确认启用').click()
  await dialog(page).getByText('启用物理回收实删').waitFor()
  const before = calls.length
  await leave(page)
  assert.equal(await page.locator('dialog[open]').count(), 0)
  assert.equal(calls.length, before)
  assert.equal(state.puts, 0)
  assert.deepEqual(state.maintenance, [{ type: 'TRASH', dryRun: true, retentionDays: 30 }, { type: 'GC', dryRun: true }])
}, [360, 1440])

await run(async ({ page, setMock, open }) => {
  const state = mock(setMock, 'ADMIN')
  await open('/security')
  await button(page, '清除到期项').click()
  state.hold = Promise.withResolvers()
  try {
    const checking = page.waitForRequest(r => r.url().endsWith(policyPath))
    await button(dialog(page), '确认实删').click()
    await checking
    await leave(page)
  } finally { state.hold.resolve() }
  await page.waitForLoadState('networkidle')
  assert.deepEqual(state.maintenance, [])
  assert.equal(await page.locator('.el-message').count(), 0)
}, [1440])

await run(async ({ page, setMock, open }) => {
  const state = mock(setMock, 'ADMIN')
  state.queued = true
  await open('/security')
  const preview = button(page, '试算到期数量'), purge = button(page, '清除到期项')
  async function reloadQueued(id) {
    const reload = button(page, '重载策略')
    const response = page.waitForResponse(r => r.url().endsWith(policyPath))
    await reload.click()
    await (await response).finished()
    await page.getByRole('button', { name: '重载策略', disabled: false }).waitFor()
    assert(await preview.isDisabled() && await purge.isDisabled(), `重载策略不能解除 ${id} 的防重`)
    assert.equal(await page.getByRole('link', { name: `任务中心 · ${id}` }).count(), 1)
  }
  await preview.click()
  await page.getByText(/等待结果/).waitFor()
  assert(await preview.isDisabled() && await purge.isDisabled(), '排队时不能再次提交同类任务')
  await reloadQueued('task-0')
  state.queued = false
  await button(page, '刷新任务').click()
  await page.getByText(/预览完成/).waitFor()
  state.queued = true
  await purge.click()
  await button(dialog(page), '确认实删').dblclick()
  await page.getByRole('link', { name: /task-1/ }).waitFor()
  await reloadQueued('task-1')
  assert.deepEqual(state.maintenance, [{ type: 'TRASH', dryRun: true, retentionDays: 30 }, { type: 'TRASH', dryRun: false }])
  state.failures['/jobs'] = 403
  await button(page, '刷新任务').click()
  await page.getByText(/无权/).waitFor()
  assert.equal(await region(page, '用户组').count(), 0)
  assert.equal(await page.getByRole('link', { name: /task-1/ }).count(), 0)
}, [360])

await run(async ({ page, setMock, open, calls }) => {
  const state = mock(setMock, 'ADMIN')
  state.failures['/groups'] = 503
  await open('/security')
  await page.getByText(/请刷新组后重试/).waitFor()
  state.failures['/groups'] = 0
  await button(page, '刷新组').click()
  await button(page, '删除组').click()
  await button(dialog(page), '确认删组').click()
  await region(page, '用户组').getByText(/此变更会扩大历史子树权限/).waitFor()
  assert.equal(await page.getByLabel('组名', { exact: true }).inputValue(), '读书会')
  const create = button(page, '新建成员')
  await create.click()
  await dialog(page).getByLabel('用户名').fill('guest')
  await dialog(page).getByLabel('密码').evaluate(input => {
    input.value = crypto.randomUUID()
    input.dispatchEvent(new Event('input', { bubbles: true }))
  })
  await button(dialog(page), '创建').click()
  await page.locator('article').filter({ hasText: 'guest' }).waitFor()
  await page.waitForFunction(() => document.activeElement?.textContent.trim() === '新建成员')
  assert(!await page.locator('.security input[type=password]').evaluateAll(inputs => inputs.some(input => input.value)))
  assert.equal(calls.filter(c => c.method === 'POST' && c.path.endsWith('/users')).length, 1)
  const row = page.locator('article').filter({ hasText: 'reader' })
  await button(row, '强制下线').click()
  await button(dialog(page), '强制下线').click()
  await row.getByText(/活跃会话 0/).waitFor()
  await button(row, '禁用').click()
  await dialog(page).getByText(/吊销全部登录会话与设备令牌/).waitFor()
  await button(dialog(page), '禁用').click()
  await row.getByText(/已禁用/).waitFor()
  state.failures[hookPath + '/test'] = 403
  await button(page, '发送测试通知').click()
  await button(dialog(page), '确认发送').click()
  await page.getByText(/无权/).waitFor()
  assert.equal(await row.count(), 0)
  assert.equal(await page.locator('.security input[type=password]').count(), 0)
}, [360])

// 离开安全页而不退出：同一代次的成功回执仍需清掉登录；同名重新登录则相反。
async function delayedRevoke({ page, setMock, open }, force, relogin) {
  const state = mock(setMock, 'ADMIN')
  state.revoke = Promise.withResolvers()
  await open('/security')
  const target = force ? page.locator('article').filter({ hasText: 'tester' }) : region(page, '本机')
  const action = force ? '强制下线' : '吊销'
  const path = force ? '/users/a/revoke-sessions' : '/auth/sessions/local'
  await button(target, action).click()
  const requested = page.waitForRequest(r => r.url().endsWith(path))
  let received
  try {
    await button(dialog(page), action).click()
    await requested
    await leave(page, relogin ? '/login?redirect=/admin/jobs' : '/admin/jobs')
    if (relogin) {
      await page.locator('[autocomplete=username]').fill('tester')
      await page.locator('[autocomplete=current-password]').evaluate(input => { input.value = crypto.randomUUID() })
      await button(page, '登录').click()
    }
    await page.waitForURL('/admin/jobs')
    await page.locator('main').waitFor()
    received = page.waitForResponse(r => r.url().endsWith(path))
  } finally { state.revoke.resolve() }
  await (await received).finished()
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))))
  if (relogin) {
    assert.equal(new URL(page.url()).pathname, '/admin/jobs')
    assert(await page.locator('main').isVisible())
  } else {
    await page.waitForURL('/login')
    await page.locator('.login-card').waitFor()
    assert.equal(await page.locator('main').count(), 0)
  }
}
await run(async ctx => {
  for (const force of [false, true]) {
    await delayedRevoke(ctx, force, false)
    await delayedRevoke(ctx, force, true)
  }
}, [1440])

await run(async ({ page, setMock, open, calls }) => {
  mock(setMock, 'ADMIN')
  await open('/security')
  const panel = region(page, '用户组')
  const selected = panel.getByLabel('当前组').locator('option:checked')
  const choices = panel.getByLabel('待添加账号')
  const writes = () => calls.filter(c => c.path.includes('/groups') && c.method !== 'GET')
  await panel.getByLabel('新组名').fill('  摄影  ')
  await button(panel, '新建组').click()
  await selected.filter({ hasText: '摄影（0）' }).waitFor({ state: 'attached' })
  await panel.getByLabel('组名', { exact: true }).fill('影像')
  await button(panel, '改组名').click()
  await selected.filter({ hasText: '影像（0）' }).waitFor({ state: 'attached' })
  await choices.selectOption('b')
  await button(panel, '添加成员').click()
  await dialog(page).getByText(/reader.*加入.*影像/).waitFor()
  assert.equal(writes().length, 2)
  await button(dialog(page), '添加成员').click()
  await panel.getByText('reader', { exact: true }).waitFor()
  assert.equal(await selected.textContent(), '影像（1）')
  assert.equal(await choices.locator('option[value=b]').count(), 0)
  await button(panel, '移除成员').click()
  await dialog(page).getByText(/reader.*移出.*影像/).waitFor()
  assert.equal(writes().length, 3)
  await button(dialog(page), '移除成员').click()
  await panel.getByText('暂无组成员').waitFor()
  assert.equal(await selected.textContent(), '影像（0）')
  assert.equal(await choices.locator('option[value=b]').count(), 1)
  assert.deepEqual(writes(), [
    { method: 'POST', path: '/api/v1/groups' },
    { method: 'PATCH', path: '/api/v1/groups/photo' },
    { method: 'POST', path: '/api/v1/groups/photo/members' },
    { method: 'DELETE', path: '/api/v1/groups/photo/members/b' },
  ])
}, [360])
