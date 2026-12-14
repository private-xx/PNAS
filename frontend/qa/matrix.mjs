import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { once } from 'node:events'
import { join } from 'node:path'
import { run } from './harness.mjs'

assert.equal(process.argv.length, 2, '矩阵不接受参数')
const suites = ['login', 'shell', 'navigation', 'location', 'files', 'uploads', 'actions', 'photos', 'viewer',
  'cinema', 'backup', 'security', 'admin']
for (const name of suites) {
  console.log(`桩场景：${name}`)
  const child = spawn(process.execPath, [`qa/${name}.mjs`], { stdio: 'inherit' })
  // 先让 Playwright 的 SIGTERM 处理器关闭该子进程自己的 Chrome。
  let kill, expired = false
  const timer = setTimeout(() => {
    expired = true
    child.kill('SIGTERM')
    kill = setTimeout(() => child.kill('SIGKILL'), 15000)
  }, 240000)
  try {
    const [code, signal] = await once(child, 'exit')
    assert(!expired && code === 0, `${name} 失败：${expired ? '超时' : signal ?? code}`)
  } finally {
    clearTimeout(timer)
    clearTimeout(kill)
  }
}

const routes = new Map([
  ['/login', '让时光，有处停泊。'], ['/', '这里什么都没有'], ['/media', '还没有照片或视频'],
  ['/media/albums', '暂无相册'], ['/cinema', '暂无可访问的媒体库'], ['/backup', '暂无备份设备'],
  ['/security', '暂无其他设备'], ['/admin/jobs', '暂无任务'], ['/admin/audit', '暂无审计日志'],
])
const empty = ['/nodes', '/media/timeline', '/media/albums/dates', '/libraries', '/devices',
  '/backup/runs', '/backup/scrub/runs', '/backup/outbound/targets', '/auth/sessions', '/users', '/groups', '/jobs']
const data = new Map([
  ...empty.map(key => [key, []]),
  ['/auth/session', { id: 'self', username: 'tester', displayName: '布局测试', role: 'ADMIN' }],
  ['/notifications/unread-count', { unreadCount: 0 }], ['/nodes/home', { id: 'home' }],
  ['/admin/settings/webhook', { enabled: false, minLevel: 'INFO', url: '', hasSecret: false }],
  ['/admin/storage/policy', { retentionDays: 30, trashEnabled: true, gcEnabled: false }],
  ['/audit', { items: [], nextCursor: null }],
].map(([key, json]) => ['/api/v1' + key, json]))

await run(async ({ page, width, open, setMock, fit, assertClean }) => {
  const desktop = width >= 990, phone = width <= 740
  const side = page.getByRole('navigation', { name: '主导航' })
  const dock = page.getByRole('navigation', { name: '底部导航' })
  const long = '跨页回归' + 'VeryLongName'.repeat(14) + '.txt'
  let populated = false
  setMock(({ method, path }) => {
    if (method !== 'GET' || !data.has(path)) return
    if (populated && path === '/api/v1/nodes') return { json: Array.from({ length: 48 }, (_, i) => ({
      id: `file${i}`, parentId: 'home', name: `${i}-${long}`, kind: 'FILE', sizeBytes: 10,
      updatedAt: '2026-12-12T08:00:00Z', capabilities: ['READ', 'TRASH'],
    })) }
    return { json: data.get(path), headers: { etag: '"v1"' } }
  })
  for (const colorScheme of ['light', 'dark']) {
    await page.emulateMedia({ colorScheme, reducedMotion: 'reduce' })
    for (const [path, ready] of routes) {
      assertClean()
      console.log(`矩阵 ${width} ${colorScheme} ${path}`)
      await open(path)
      await page.getByText(ready, { exact: true }).waitFor()
      assert.equal(new URL(page.url()).pathname, path)
      assert.equal(await page.locator('html').getAttribute('data-theme'), colorScheme)
      assert.equal(await page.getByRole('alert').count(), 0)
      assert.equal(await side.isVisible(), desktop && path !== '/login')
      assert.equal(await dock.isVisible(), phone && path !== '/login')
      await fit()
      assert(await page.locator(path === '/login' ? 'form' : 'main').evaluate(el => el.scrollWidth <= el.clientWidth))
      if (process.env.QA_SHOTS && [1440, 390].includes(width)) await page.screenshot({
        path: join(process.env.QA_SHOTS, `t13-${path.slice(1).replace('/', '-') || 'home'}-${colorScheme}-${width}.png`),
      })
      assertClean()
      if (path !== '/') continue
      if (desktop) {
        assert(Math.abs((await page.locator('aside.side').boundingBox()).width - Math.max(218, width * .178)) < 1)
      } else {
        const toggle = phone ? dock.getByText('我的') : page.getByRole('button', { name: '显示侧栏' })
        await toggle.click()
        await side.waitFor()
        await fit()
        await page.keyboard.press('Escape')
        await side.waitFor({ state: 'hidden' })
        assert(await toggle.evaluate(el => el === document.activeElement))
      }
      populated = true
      await open('/')
      for (const view of ['.file-grid', '.file-list']) {
        if (view === '.file-list') await page.getByRole('button', { name: '列表视图' }).click()
        const last = page.locator(view).getByText(`47-${long}`, { exact: true })
        await last.scrollIntoViewIfNeeded()
        assert(await last.evaluate(el => {
          const rect = el.getBoundingClientRect()
          return rect.top >= 0 && rect.bottom <= innerHeight
        }))
        await fit()
      }
      populated = false
    }
  }
}, [1440, 1024, 820, 390, 360, 740, 741, 989, 990])
