import assert from 'node:assert/strict'
import { join } from 'node:path'
import { run } from './harness.mjs'

const updatedAt = '2026-12-01T12:00:00Z', trashedAt = '2026-12-02T12:00:00.123456+08:00'
const row = (id, name, kind, capabilities) => ({ id, name, kind, updatedAt, sizeBytes: 1024, ownerDisplayName: '测试成员', capabilities })
const docs = row('docs', '项目资料', 'DIR', ['READ', 'CREATE', 'SHARE', 'MOVE', 'COPY', 'TRASH', 'HISTORY'])
const file = row('note', '讨论记录.txt', 'FILE', ['READ', 'HISTORY', 'ROLLBACK', 'RENAME', 'MOVE', 'COPY', 'TRASH', 'SHARE'])
const limited = row('limited', '仅复制.txt', 'FILE', ['COPY'])
const shared = row('team', '协作目录', 'DIR', ['READ', 'UPLOAD', 'COPY', 'TRASH', 'RENAME'])
const deleted = { ...docs, trashedAt, capabilities: ['READ', 'RESTORE', 'PERMANENT', 'MOVE', 'SHARE'] }
const group = { principalType: 'GROUP', principalId: 'qa-group', perms: 'rd', inherit: false }
const user = { principalType: 'USER', principalId: 'qa-user', perms: '-', inherit: true }

function controls(page, width) {
  const button = (name, root = page) => root.getByRole('button', { name, exact: true })
  const menu = page.getByRole('dialog', { name: '文件操作' })
  const modal = page.locator('.el-dialog:visible')
  const grid = page.locator('.file-grid, .file-list')
  const more = async node => {
    if (width > 740) await button(node.name, grid).hover()
    await button(`更多：${node.name}`).click()
    await menu.waitFor()
  }
  const choose = async (node, action) => {
    await more(node)
    await button(action, menu).click()
  }
  const navigate = async name => {
    if (width < 990) await button('显示侧栏').click()
    await button(name, page.getByRole('navigation', { name: '主导航' })).click()
  }
  return { button, menu, modal, grid, more, choose, navigate }
}

// 刷新只应淘汰失权的待重试项，不能把成功移出的源或尚未返回的请求当作失败。
await run(async ({ page, width, open, setMock, calls }) => {
  const { button, modal, grid, choose, navigate } = controls(page, width)
  const softDelete = row('other', '他人文件.txt', 'FILE', ['TRASH'])
  const moving = ['a', 'b', 'c'].map(id => row(id, `移动项${id}.txt`, 'FILE', ['READ', 'MOVE']))
  let home = [docs, ...moving], team = [softDelete, file, limited]
  const conflict = { status: 409, json: { code: 'name_conflict', message: '旧冲突详情' } }
  const chunk = Promise.withResolvers(), retry = Promise.withResolvers()
  const revoke = Promise.withResolvers(), copy = Promise.withResolvers()
  let sharedUpload = false, revokeOnConflict = false, failRefresh = false
  setMock(({ path, url, request }) => {
    switch (path) {
      case '/api/v1/auth/session': return { json: { username: 'tester', role: 'USER' } }
      case '/api/v1/notifications/unread-count': return { json: { unreadCount: 0 } }
      case '/api/v1/nodes/home': return { json: { id: 'home' } }
      case '/api/v1/nodes/shared-with-me': return { json: team ? [shared] : [] }
      case '/api/v1/nodes': {
        const parent = url.searchParams.get('parentId')
        if (parent === 'team' && failRefresh) {
          failRefresh = false
          return { status: 500, json: { message: '目录暂时不可用' } }
        }
        if (parent === 'team') return { json: team }
        if (parent === 'docs') return { json: [] }
        assert.equal(parent, 'home')
        return { json: home }
      }
      case '/api/v1/nodes/note/copy': return sharedUpload ? copy.promise : { json: {} }
      case '/api/v1/nodes/limited/copy':
        failRefresh = !revokeOnConflict
        team = revokeOnConflict ? null : [file, { ...limited, capabilities: ['READ'] }]
        return conflict
      case '/api/v1/nodes/a/move': home = [docs, ...moving.slice(1)]; return { json: {} }
      case '/api/v1/nodes/b/move': return request.postDataJSON().name ? retry.promise : conflict
      case '/api/v1/nodes/c/move': return conflict
      case '/api/v1/uploads':
        sharedUpload = request.postDataJSON().destParentId === 'team'
        return { json: { uploadId: sharedUpload ? 'revoke' : 'refresh' } }
      case '/api/v1/uploads/revoke/chunks/0': return revoke.promise
      case '/api/v1/uploads/revoke/complete': team = null; return { json: {} }
      case '/api/v1/uploads/refresh/chunks/0': return chunk.promise
      case '/api/v1/uploads/refresh/complete':
        home = [docs, moving[1], { ...moving[2], capabilities: ['READ'] }, row('new', '新增.txt', 'FILE', ['READ'])]
        return { json: {} }
    }
  })
  await open('/')
  await navigate('共享给我')
  await button(shared.name, grid).click()
  await choose(softDelete, '移入回收站')
  await button('确认移入回收站', modal).waitFor()
  const warning = await modal.innerText()
  assert.match(warning, /只有.*所有者或管理员可以从回收站恢复/)
  assert.doesNotMatch(warning, /你可以稍后/)
  await button('取消', modal).click()
  await choose(file, '选择')
  await choose(limited, '选择')
  await button('批量复制').click()
  await button('确认复制', modal).click()
  await button('重新核实目录', modal).waitFor()
  await modal.getByRole('textbox', { name: '新的名称' }).fill('不应发出.txt')
  assert(await button('改名重试', modal).isDisabled())
  await button('重新核实目录', modal).click()
  await page.getByText('第 1 项：成功；第 2 项：失败').waitFor()
  assert.equal(await button('改名重试').count(), 0)
  assert.doesNotMatch(await page.locator('body').innerText(), /仅复制|讨论记录|旧冲突详情/)
  assert.equal(calls.filter(c => c.path.endsWith('/copy')).length, 2)

  await navigate('我的文件')
  const upload = page.waitForRequest('**/refresh/chunks/0')
  await page.locator('input[type=file]').setInputFiles({ name: '新增.txt', mimeType: 'text/plain', buffer: Buffer.from('abc') })
  await upload
  for (const item of moving) await choose(item, '选择')
  await button('批量移动').click()
  await button(docs.name, modal).click()
  await button('确认移动', modal).click()
  await modal.getByText('成功').waitFor()
  await grid.getByText(moving[0].name).waitFor({ state: 'hidden' })
  assert.equal(await button('改名重试', modal).count(), 2)
  await modal.getByRole('textbox').first().fill('改名.txt')
  const started = page.waitForRequest('**/nodes/b/move')
  await button('改名重试', modal).first().click()
  await started
  chunk.resolve({ json: {} })
  await grid.getByText('新增.txt').waitFor()
  assert.doesNotMatch(await modal.innerText(), /移动项|旧冲突详情|改名重试/)
  assert.equal(await modal.getByRole('textbox').count(), 0)
  retry.resolve({ json: {} })
  await page.getByText('第 1 项：成功；第 2 项：成功；第 3 项：失败').waitFor()
  assert.equal(calls.filter(c => c.path.endsWith('/move')).length, 4)

  // 目录整体失权：分别让刷新发生在回执之后（批次触发）和之前（上传触发）。
  const enterTeam = async () => {
    team = [file, limited]
    await navigate('共享给我')
    await button(shared.name, grid).click()
  }
  const copyAll = async () => {
    await choose(file, '选择')
    await button('全选').click()
    await button('批量复制').click()
    await button('确认复制', modal).click()
  }
  await enterTeam()
  revokeOnConflict = true
  await copyAll()
  await page.getByText('暂无共享目录').waitFor()
  await page.getByText('第 1 项：成功；第 2 项：失败').waitFor()

  await enterTeam()
  const uploading = page.waitForRequest('**/revoke/chunks/0')
  await page.locator('input[type=file]').setInputFiles({ name: '更新.txt', mimeType: 'text/plain', buffer: Buffer.from('xyz') })
  await uploading
  const copying = page.waitForRequest('**/nodes/note/copy')
  await copyAll()
  await copying
  revoke.resolve({ json: {} })
  await page.getByText('暂无共享目录').waitFor()
  copy.resolve({ json: {} })
  await page.getByText('第 1 项：成功；第 2 项：跳过').waitFor()
  assert.equal(calls.filter(c => c.path.endsWith('/copy')).length, 5)
})

await run(async ({ page, width, open, setMock, calls, fit }) => {
  const { button, menu, modal, grid, more, choose, navigate } = controls(page, width)
  const behind = async name => {
    // 模拟路由命令（含遮罩下的页内切换），不能靠遮罩拦截鼠标来代替守卫。
    await page.locator('nav[aria-label=主导航] button').filter({ hasText: name }).evaluate(b => b.click())
    await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))))
  }
  const shot = async name => {
    await fit()
    if (await modal.count()) assert(await modal.evaluate(el => el.scrollWidth <= el.clientWidth))
    if (process.env.QA_SHOTS) await page.screenshot({ path: join(process.env.QA_SHOTS, `t6-${name}-${width}.png`), animations: 'disabled' })
  }
  const prompt = () => page.evaluate(() => !dispatchEvent(new Event('beforeunload', { cancelable: true })))
  const saves = [], rollbacks = [], deletes = [], copies = [], moves = [], dialogs = []
  const rollback = Promise.withResolvers(), trash = Promise.withResolvers(), upload = Promise.withResolvers()
  let revoked = false, expired = false, downgrade = false
  page.on('dialog', async d => { dialogs.push(d.type()); await d.dismiss() })
  setMock(async ({ path, method, request, url }) => {
    switch (path) {
      case '/api/v1/auth/session': return { json: { username: 'tester', role: 'USER' } }
      case '/api/v1/notifications/unread-count': return { json: { unreadCount: 0 } }
      case '/api/v1/nodes/home': return { json: { id: 'home' } }
      case '/api/v1/nodes/shared-with-me': return { json: revoked ? [] : [shared] }
      case '/api/v1/nodes':
        if (url.searchParams.has('trash')) return { json: [deleted, { ...deleted, id: 'old', name: '缺少时间', trashedAt: null }] }
        if (url.searchParams.get('parentId') === 'team') {
          assert.equal(url.searchParams.get('shareRootId'), 'team')
          return { json: [file, limited] }
        }
        if (url.searchParams.get('parentId') === 'docs') return { json: [] }
        assert.equal(url.searchParams.get('parentId'), 'home')
        return { json: downgrade ? [docs, { ...file, capabilities: ['READ'] }] : [docs, file, limited] }
      case '/api/v1/nodes/docs/acl':
        if (method === 'GET') return { headers: { etag: saves.length ? '"two"' : '"one"' }, json: saves.length ? [user] : [group, user] }
        assert.equal(method, 'PUT')
        saves.push([request.headers()['if-match'], request.postDataJSON()])
        return saves.length === 1 ? { status: 412, json: {} } : { json: {} }
      case '/api/v1/nodes/docs/share-targets': return { json: [{ ...group, displayName: '测试小组' }, { ...user, displayName: '测试用户' }] }
      case '/api/v1/nodes/note/versions': return { json: [1, rollbacks.length ? 4 : 3].map(versionNo => ({ versionNo, createdAt: updatedAt, sizeBytes: 123 })) }
      case '/api/v1/nodes/note/versions/1/rollback': rollbacks.push(request.postDataJSON()); return rollback.promise
      case '/api/v1/nodes/docs/permanent':
        assert.equal(method, 'DELETE')
        deletes.push(url.searchParams.get('trashedAt'))
        return { json: {} }
      case '/api/v1/nodes/old/restore':
        assert.equal(method, 'POST')
        return { json: {} }
      case '/api/v1/nodes/note/move':
        moves.push(request.postDataJSON())
        return moves.length === 1 ? { status: 409, json: { code: 'name_conflict' } } : { json: {} }
      case '/api/v1/nodes/note/copy':
        copies.push(request.postDataJSON())
        revoked = true
        return { status: 403, json: { message: '不应保留的详情' } }
      case '/api/v1/uploads': return { json: { uploadId: 'pending' } }
      case '/api/v1/uploads/pending/chunks/0': return upload.promise
      case '/api/v1/uploads/pending/complete': return { json: {} }
      case '/api/v1/nodes/docs':
        assert.equal(method, 'DELETE')
        return expired ? { status: 401, json: {} } : trash.promise
    }
  })
  await open('/')
  const actions = ['快速查看', '选择', '下载', '版本', '重命名', '移动', '复制', '移入回收站']
  const labels = () => menu.locator('button').allTextContents()
  await button(file.name, grid).click({ button: 'right' })
  await menu.waitFor()
  assert.deepEqual(await labels(), actions)
  await page.keyboard.press('Escape')
  await more(file)
  assert.deepEqual(await labels(), actions)
  await shot('menu')
  await page.keyboard.press('Escape')
  await button('列表视图').click()
  await button(file.name, grid).press('Shift+F10')
  await menu.waitFor()
  assert.deepEqual(await labels(), actions)
  await page.keyboard.press('ArrowDown')
  assert(await button('选择', menu).evaluate(b => b === document.activeElement))
  await page.keyboard.press('Enter')
  await button('全选').click()
  assert.deepEqual(await page.locator('.selection .el-button').allTextContents(), ['批量复制'])
  await button('取消选择').click()
  await more(docs)
  assert.deepEqual(await labels(), ['打开', '选择', '共享', '移动', '复制', '移入回收站'])
  await button('共享', menu).click()
  await modal.getByText('原权限 rd').waitFor()
  await modal.getByText('拒绝 (-)').waitFor()
  await modal.getByText('向下继承', { exact: true }).first().click()
  await button('保存', modal).click()
  await button('重新加载', modal).waitFor()
  assert(await button('保存', modal).isDisabled())
  assert.deepEqual(saves, [['"one"', [{ ...group, inherit: true }, user]]])
  await button('重新加载', modal).click()
  await modal.getByText(/本地草稿（仅供比对）/).waitFor()
  await shot('acl')
  await button('保存', modal).click()
  await modal.waitFor({ state: 'hidden' })
  assert.deepEqual(saves[1], ['"two"', [user]])

  await choose(file, '版本')
  await modal.getByText(/v3（当前）/).waitFor()
  assert.equal(await modal.locator('a[download]').last().getAttribute('href'), '/api/v1/nodes/note/versions/1/content')
  await button('回滚', modal).click()
  await button('确认回滚', modal).click()
  await modal.getByText('正在处理…').waitFor()
  await page.keyboard.press('Escape')
  await behind('照片')
  assert(await modal.isVisible())
  assert(await prompt())
  rollback.resolve({ status: 409, json: {} })
  await modal.getByText(/v4（当前）/).waitFor()
  await modal.getByText(/当前版本已变化/).waitFor()
  assert.deepEqual(rollbacks, [{ expectedCurrentVersionNo: 3 }])
  await shot('versions')
  await page.keyboard.press('Escape')
  await modal.waitFor({ state: 'hidden' })
  assert(!await prompt())
  assert(await button(`更多：${file.name}`).evaluate(b => b === document.activeElement), '关闭版本弹窗应恢复焦点')

  await button('切换深色').click()
  await choose(file, '移动')
  await button(docs.name, modal).click()
  await button('确认移动', modal).click()
  await modal.getByText(/目标冲突/).waitFor()
  await modal.getByRole('textbox').fill('改名后的记录.txt')
  await shot('move-dark')
  await button('改名重试', modal).click()
  await modal.getByText('成功').waitFor()
  await button('完成', modal).click()
  assert.deepEqual(moves, [{ destParentId: 'docs' }, { destParentId: 'docs', name: '改名后的记录.txt' }])
  await button('切换浅色').click()

  // 上传引起的同目录刷新也可能撤销已打开弹窗的权限。
  await choose(file, '版本')
  await modal.getByText(/v4（当前）/).waitFor()
  downgrade = true
  await button('刷新目录').evaluate(b => b.click())
  await modal.waitFor({ state: 'hidden' })
  assert.equal(await page.locator('a[download]').count(), 0)
  downgrade = false

  await navigate('回收站')
  await button('缺少时间', grid).waitFor()
  assert(await button(docs.name, grid).isDisabled())
  await more({ name: '缺少时间' })
  assert.deepEqual(await labels(), ['选择', '恢复'])
  await button('恢复', menu).click()
  await button('确认恢复', modal).click()
  await modal.getByText('成功').waitFor()
  await button('完成', modal).click()
  await more(docs)
  assert.deepEqual(await labels(), ['选择', '恢复', '永久删除'])
  await button('永久删除', menu).click()
  await button('继续永久删除', modal).dblclick()
  await button('确认永久删除', modal).or(button('完成', modal)).waitFor()
  assert.deepEqual(deletes, [], '双击不能跳过第二阶段确认')
  await modal.getByText(/再次确认/).waitFor()
  assert(await button('取消', modal).evaluate(b => b === document.activeElement))
  assert.deepEqual(deletes, [])
  assert(!await button('确认永久删除', modal).evaluate(b => b === document.activeElement))
  await shot('purge')
  await button('取消', modal).click()
  await choose(docs, '永久删除')
  await button('继续永久删除', modal).focus()
  await page.keyboard.down('Enter')
  await button('确认永久删除', modal).click({ trial: true })
  await page.keyboard.down('Enter')
  await page.keyboard.up('Enter')
  assert(await button('取消', modal).evaluate(b => b === document.activeElement))
  assert.deepEqual(deletes, [])
  await button('确认永久删除', modal).click()
  await button('完成', modal).click()
  assert.deepEqual(deletes, [trashedAt])

  await navigate('共享给我')
  await grid.getByText('来自测试成员').waitFor()
  await grid.getByText(/可上传/).waitFor()
  await more(shared)
  assert.deepEqual(await labels(), ['打开', '选择', '复制'])
  await button('打开', menu).click()
  await page.getByText(/新增内容归测试成员所有/).waitFor()
  await choose(limited, '选择')
  await button('全选').click()
  await button('批量复制').click()
  await button('确认复制', modal).click()
  await page.getByText(/第 1 项：失败；第 2 项：跳过/).waitFor()
  await grid.waitFor({ state: 'hidden' })
  await page.getByText('暂无共享目录').waitFor()
  assert.doesNotMatch(await page.locator('body').innerText(), /讨论记录|仅复制|协作目录|不应保留/)
  assert.deepEqual(copies, [{ destParentId: 'home' }])

  await navigate('我的文件')
  const start = page.waitForRequest('**/pending/chunks/0')
  await page.locator('input[type=file]').setInputFiles({ name: '资料.txt', mimeType: 'text/plain', buffer: Buffer.from('abc') })
  await start
  const batch = async () => {
    await choose(docs, '选择')
    await choose(file, '选择')
    await button('批量移入回收站').click()
    await button('确认移入回收站', modal).click()
  }
  await batch()
  await button('取消未开始项').waitFor()
  await page.keyboard.press('Escape')
  await behind('照片')
  assert.equal(await page.getByRole('dialog', { name: '中断上传并离开？' }).count(), 0)
  await behind('回收站')
  await page.locator('button.exit').evaluate(b => b.click())
  assert(await modal.isVisible())
  assert.equal(calls.filter(c => c.path.endsWith('/auth/logout')).length, 0)
  assert(await prompt())
  await button('取消未开始项').click()
  trash.resolve({ status: 409, json: { message: '本项未删除' } })
  await modal.getByText(/本项未删除/).waitFor()
  await modal.getByText('跳过').waitFor()
  await shot('batch')
  await button('完成').click()
  await navigate('照片')
  await button('留在此页').click()
  upload.resolve({ json: {} })
  await page.getByText('已完成', { exact: true }).waitFor()
  await page.locator('.selection').waitFor({ state: 'hidden' })
  assert(!await prompt())
  expired = true
  await batch()
  await page.waitForURL('/login')
  assert.deepEqual(dialogs, [])
  assert.equal(calls.filter(c => c.method === 'DELETE' && c.path.endsWith('/nodes/docs')).length, 2)
  assert(!calls.some(c => c.path.endsWith('/nodes/note')))
}, [1440, 1024, 820, 390, 360])

// 普通错误不是同名冲突，但刷新确认源已被撤回后也不能保留详情。
await run(async ({ page, width, open, setMock, calls }) => {
  const { button, modal, choose, navigate } = controls(page, width)
  const first = { ...shared, id: 'first', name: '已撤回资料' }
  let roots = [first, shared]
  setMock(({ path }) => {
    switch (path) {
      case '/api/v1/auth/session': return { json: { username: 'tester', role: 'USER' } }
      case '/api/v1/notifications/unread-count': return { json: { unreadCount: 0 } }
      case '/api/v1/nodes/home': return { json: { id: 'home' } }
      case '/api/v1/nodes': return { json: [] }
      case '/api/v1/nodes/shared-with-me': return { json: roots }
      case '/api/v1/nodes/first/copy': return { status: 500, json: { message: '旧错误详情' } }
      case '/api/v1/nodes/team/copy': roots = [shared]; return { json: {} }
    }
  })
  await open('/')
  await navigate('共享给我')
  await choose(first, '选择')
  await choose(shared, '选择')
  await button('批量复制').click()
  await button('确认复制', modal).click()
  await page.getByText('第 1 项：失败；第 2 项：成功').waitFor()
  assert.doesNotMatch(await page.locator('body').innerText(), /已撤回资料|旧错误详情/)
  assert.equal(calls.filter(c => c.path.endsWith('/copy')).length, 2)
})
