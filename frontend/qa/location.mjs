import assert from 'node:assert/strict'
import { join } from 'node:path'
import { run } from './harness.mjs'

await run(async ({ page, width, open, calls, setMock, fit }) => {
  const phone = width <= 740
  const drawer = width < 990
  const dir = (id, name, parentId = null) => ({
    id, name, parentId, kind: 'DIR', ownerDisplayName: '测试成员', capabilities: ['READ'],
  })
  const root = dir('shared', '协作目录')
  const child = dir('child', '项目资料', root.id)
  let shared = [root]
  const reads = []
  setMock(({ path, url }) => {
    switch (path) {
      case '/api/v1/auth/session': return { json: { username: 'tester', role: 'USER' } }
      case '/api/v1/notifications/unread-count': return { json: { unreadCount: 0 } }
      case '/api/v1/media/timeline': return { json: [] }
      case '/api/v1/nodes/home': return { json: { id: 'home' } }
      case '/api/v1/nodes/shared-with-me': return { json: shared }
      case '/api/v1/nodes': {
        if (url.searchParams.get('trash') === 'true') return { json: [dir('old', '已删除目录')] }
        const parent = url.searchParams.get('parentId')
        if (parent === 'home') return { json: [dir('mine', '个人目录', parent)] }
        assert.equal(url.searchParams.get('shareRootId'), root.id)
        reads.push(parent)
        return { json: parent === root.id ? [child] : [dir('leaf', '下级目录', parent)] }
      }
    }
  })
  const button = name => page.getByRole('button', { name, exact: true })
  const nav = page.getByRole('navigation', { name: '主导航' })
  const main = name => page.locator('main .entry').getByText(name, { exact: true }).first()
  const current = name => page.locator('#page-path [aria-current=page]').filter({ hasText: name })
  const back = button('后退'), forward = button('前进'), up = button('返回上级')
  async function enter(name) {
    if (drawer) await button('显示侧栏').click()
    await nav.getByText(name, { exact: true }).click()
    if (drawer) await nav.waitFor({ state: 'hidden' })
  }
  await open('/media')
  await enter('共享给我')
  await page.waitForURL('/')
  await main(root.name).waitFor()
  await current('共享给我').waitFor()
  assert.equal(calls.filter(c => c.path === '/api/v1/nodes/shared-with-me').length, 1)
  assert(!calls.some(c => c.path === '/api/v1/nodes/home'))
  assert.equal(await page.locator('main').getByRole('button', { name: '共享给我' }).count(), 0)
  if (!phone) assert(await back.isDisabled() && await forward.isDisabled())
  await main(root.name).click()
  await main(child.name).click()
  await main('下级目录').waitFor()
  await current(child.name).waitFor()
  await page.locator('main .loading').waitFor({ state: 'hidden' })
  await fit()
  if (process.env.QA_SHOTS) await page.screenshot({
    path: join(process.env.QA_SHOTS, `location-${width}.png`), animations: 'disabled',
  })
  if (phone) {
    const box = await up.boundingBox()
    assert(box.width >= 44 && box.height >= 44)
    await up.click()
    await main(child.name).waitFor()
    await up.click()
    await main(root.name).waitFor()
    assert(await up.isDisabled())
    await main(root.name).click()
  } else {
    await page.locator('#page-path').getByRole('button', { name: root.name }).click()
    await main(child.name).waitFor()
    await back.click()
    await main('下级目录').waitFor()
    await forward.click()
    await main(child.name).waitFor()
  }
  await enter('共享给我')
  await main(root.name).waitFor()
  await enter('回收站')
  await main('已删除目录').waitFor()
  await current('回收站').waitFor()
  if (!phone) {
    await back.click()
    await main(root.name).waitFor()
    if (!drawer) assert.equal(await nav.locator('[aria-current=page]').innerText(), '共享给我')
    const count = reads.length
    shared = [{ ...root, id: 'new' }]
    await back.click()
    await page.getByText(/权限已变更/).waitFor()
    assert.equal(reads.length, count)
    assert(await back.isDisabled())
    assert.equal(await page.locator('main').getByText(child.name, { exact: true }).count(), 0)
  }
  await page.reload()
  await main('个人目录').waitFor()
  await current('我的文件').waitFor()
  if (!phone) assert(await back.isDisabled() && await forward.isDisabled())
}, [1440, 820, 390])
