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

await run(async ({ page, width, open, setMock, calls, fit }) => {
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
  await button('继续永久删除', modal).click()
  await modal.getByText(/再次确认/).waitFor()
  assert.deepEqual(deletes, [])
  assert(!await button('确认永久删除', modal).evaluate(b => b === document.activeElement))
  await shot('purge')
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
  assert(await modal.isVisible())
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
