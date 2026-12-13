import assert from 'node:assert/strict'
import { join } from 'node:path'
import { run } from './harness.mjs'

const names = ['工作资料', '家庭相册', '旅行手记', '设计项目', '影视资源', '个人备份',
  '湖畔.jpg', '旅行计划.key', '海岸.mov', '日落.jpg', '财务报表.xlsx', '年度计划.pdf', '会议记录.docx']
const rows = names.map((name, i) => ({
  id: `n${i}`, name, kind: i < 6 ? 'DIR' : 'FILE', parentId: 'home', ownerDisplayName: '测试用户',
  sizeBytes: i < 6 ? 0 : 345678 * i, updatedAt: new Date(Date.now() - i * 3600000).toISOString(),
  capabilities: ['READ', 'COPY', 'MOVE', 'RENAME', 'TRASH', ...(i < 6 ? ['SHARE'] : ['HISTORY'])],
}))
const media = [6, 8, 9].map(i => ({
  ...rows[i], nodeId: rows[i].id, assetId: `a${i}`, thumbStatus: 'READY',
  kind: i === 8 ? 'VIDEO' : 'IMAGE', durationMs: i === 8 ? 135000 : null,
}))
function landscape(id) {
  const [sky, horizon, water] = {
    a6: ['#85c3f9','#fff7d5','#018a93'], a8: ['#9fc8d5','#fbe4d7','#175579'], a9: ['#818bc1','#ffc175','#b35c47'],
  }[id]
  return { contentType: 'image/svg+xml', body: `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 480 260">
    <linearGradient id="s" x2="0" y2="1"><stop stop-color="${sky}"/><stop offset=".58" stop-color="${horizon}"/><stop offset="1" stop-color="${water}"/></linearGradient>
    <rect width="480" height="260" fill="url(#s)"/><circle cx="320" cy="101" r="27" fill="#fffadc"/>
    <path d="M0 61L123 132L207 77L330 154L480 84V178H0" fill="${water}" opacity=".55"/>
    <path d="M0 84L102 118L236 168L383 129L480 140V178H0" fill="${water}"/>
    <path d="M0 184H480M126 201H370M295 209H349M40 229H165" stroke="white" opacity=".54" stroke-width="3"/></svg>` }
}
await run(async ({ page, width, open, setMock, fit, calls }) => {
  const button = name => page.getByRole('button', { name, exact: true })
  const main = page.locator('main')
  const grid = main.locator('.file-grid')
  const search = page.getByRole('searchbox')
  const shot = async name => {
    await fit()
    if (process.env.QA_SHOTS) await page.screenshot({ path: join(process.env.QA_SHOTS, `t4-${name}-${width}.png`), animations: 'disabled' })
  }
  let data = rows, delay, fail = false, preview = false
  const timelines = () => calls.filter(c => c.path.endsWith('/timeline')).length
  setMock(async ({ path, url }) => {
    switch (path) {
      case '/api/v1/auth/session': return { json: { username: 'tester', displayName: '测试用户', role: 'USER' } }
      case '/api/v1/notifications/unread-count': return { json: { unreadCount: 0 } }
      case '/api/v1/nodes/home': return { json: { id: 'home' } }
      case '/api/v1/nodes': {
        const parent = url.searchParams.get('parentId')
        if (parent === 'n0') return { json: [rows[6]] }
        assert.equal(parent, 'home')
        return fail ? { status: 500, json: { message: '目录暂不可用' } } : { json: data }
      }
      case '/api/v1/media/timeline':
        assert.equal(url.search, '?limit=60')
        if (delay) {
          const pending = delay
          delay = null
          return pending.promise
        }
        return { json: media }
      case '/api/v1/media/assets/a6': assert(preview); return { json: media[0] }
      case '/api/v1/media/assets/a6/content': assert(preview); return landscape('a6')
    }
    if (path.endsWith('/thumb')) return landscape(path.split('/').at(-2))
  })
  await open('/')
  await main.getByText(names[0], { exact: true }).first().waitFor()
  assert.equal(await grid.count(), 1, '文件首页应默认展示网格')
  assert.equal(await grid.evaluate(el => getComputedStyle(el).gridTemplateColumns.split(' ').length), width === 1440 ? 6 : 3)
  assert.equal(await main.locator('.recent-card').count(), 4)
  assert.equal(await main.locator('.recents').evaluate(el => el.scrollWidth > el.clientWidth), width === 390)
  await main.locator('.recent-card img').first().waitFor()
  await page.evaluate(() => Promise.all(Array.from(document.images, img => img.decode())))
  await shot('files')
  if (width === 390) assert(!calls.some(c => c.path.includes('/a9/')), '未滚入视口的缩略图不应加载')
  await button('切换深色').click()
  await button('列表视图').click()
  assert(!await main.getByText('0 B', { exact: true }).count())
  await shot('list')
  await button('网格视图').click()
  await button('切换浅色').click()
  if (width > 740) await grid.getByText(names[0]).hover()
  await button(`更多：${names[0]}`).click()
  await button('选择').click()
  await main.getByText('已选 1 项').waitFor()
  await button('列表视图').click()
  assert(await page.getByRole('checkbox', { name: `选择：${names[0]}` }).isChecked())
  await search.fill('计划')
  await main.getByText('已选 1 项').waitFor({ state: 'hidden' })
  assert.equal(await main.locator('.recent-card').count(), 0)
  const plan = main.getByText('旅行计划.key', { exact: true })
  await plan.click({ button: 'right' })
  const menu = page.getByRole('dialog', { name: '文件操作' })
  await menu.waitFor()
  assert.deepEqual(await menu.locator('button').allTextContents(),
    ['快速查看', '选择', '下载', '版本', '重命名', '移动', '复制', '移入回收站'])
  await button('选择').click()
  await button('全选').click()
  await main.getByText('已选 2 项').waitFor()
  await button('取消选择').click()
  await plan.click()
  const quick = page.getByRole('dialog', { name: '快速查看' })
  await quick.waitFor()
  assert.equal(await quick.getByRole('link', { name: '下载' }).getAttribute('href'), '/api/v1/nodes/n7/content')
  assert.equal(await button('预览').count(), 0)
  await shot('quick-look')
  await page.keyboard.press('Escape')
  await quick.waitFor({ state: 'hidden' })
  await search.fill('不存在')
  await main.getByText('没有匹配的文件').waitFor()
  await search.fill('')
  await button('排序').click()
  await page.getByRole('menuitem', { name: '大小' }).click()
  await button('网格视图').click()
  assert.equal(timelines(), 1)
  assert.equal(calls.filter(c => c.path.endsWith('/nodes')).length, 1)
  await main.locator('.recent-card').first().click()
  await button('预览').waitFor()
  assert(!calls.some(c => c.path.endsWith('/content')))
  preview = true
  await button('预览').click()
  await page.locator('.viewer .full-layer').waitFor()
  await page.keyboard.press('Escape')
  await page.locator('.viewer').waitFor({ state: 'hidden' })
  assert(await quick.isVisible())
  await page.keyboard.press('Escape')
  await quick.waitFor({ state: 'hidden' })

  // 两次根加载使用相同节点 ID，过期封面既不能覆盖刷新，也不能落入子目录。
  for (const leave of [false, true]) {
    delay = Promise.withResolvers()
    const delayed = delay
    const started = page.waitForRequest('**/timeline?limit=60')
    await button('刷新目录').click()
    await started
    await main.locator('.recent-card').first().waitFor()
    if (leave) {
      await grid.getByText(names[0]).click()
      await page.locator('#page-path [aria-current=page]').getByText(names[0]).waitFor()
      await grid.getByText(names[6]).waitFor()
    } else {
      await button('刷新目录').click()
      await main.locator('.recent-card img').first().waitFor()
    }
    const received = page.waitForResponse('**/timeline?limit=60')
    delayed.resolve({ json: [{ ...media[0], assetId: 'stale' }] })
    await (await received).finished()
    await page.evaluate(() => new Promise(r => requestAnimationFrame(() => requestAnimationFrame(r))))
    assert(!calls.some(c => c.path.includes('stale')))
    if (leave) assert.equal(await main.locator('img,.recent-card').count(), 0)
    else assert(await main.locator('.recent-card img[src*=a6]').isVisible())
  }
  assert.equal(timelines(), 4)
  data = []
  await button('刷新目录').click()
  await main.getByText(/权限已变更/).waitFor()
  await main.getByText('这里什么都没有').waitFor()
  fail = true
  await button('刷新目录').click()
  await button('重试').waitFor()
  assert.equal(await main.getByText('这里什么都没有').count(), 0)
  fail = false
  data = [{ ...rows[6], capabilities: ['COPY'] }, rows[7]]
  await button('重试').click()
  await grid.getByText(names[6]).click({ button: 'right' })
  await menu.waitFor()
  assert.deepEqual(await menu.locator('button').allTextContents(), ['快速查看', '选择', '复制'])
  await button('选择').click()
  await button('全选').click()
  await main.getByText('已选 2 项').waitFor()
  assert.deepEqual(await main.locator('.selection .el-button').allTextContents(), ['批量复制'])
  await button('刷新目录').click()
  await grid.getByText(names[6]).click()
  assert.equal(await main.locator('.selection').count(), 0)
  await quick.waitFor()
  assert.equal(await quick.getByRole('link').count(), 0)
  assert.equal(timelines(), 4)

  await page.keyboard.press('Escape')
  await quick.waitFor({ state: 'hidden' })
  await grid.getByText(names[7]).click({ button: 'right' })
  await button('重命名').click()
  const rename = page.getByRole('dialog', { name: '重命名' })
  await rename.waitFor()
  data = [{ ...rows[7], capabilities: ['READ'] }]
  // 模拟在弹窗背后由上传完成回调触发的同目录刷新。
  await button('刷新目录').evaluate(el => el.click())
  await rename.waitFor({ state: 'hidden' })
  await page.getByText('文件已变更或权限已失效，请重新选择').waitFor()
  assert(!calls.some(call => call.method === 'PATCH'))
})
