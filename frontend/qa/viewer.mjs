import assert from 'node:assert/strict'
import { join } from 'node:path'
import { run } from './harness.mjs'

const rows = Array.from({ length: 42 }, (_, i) => ({
  assetId: `a${i}`, nodeId: `n${i}`, name: i % 2 ? `山间-${i}.${i === 7 ? 'webm' : 'jpg'}` : `林地-${i}.jpg`,
  takenAt: '2026-06-07T07:08:09Z', kind: i === 7 ? 'VIDEO' : 'IMAGE', thumbStatus: 'READY',
  sizeBytes: 2936013, width: 1200, height: 800, durationMs: i === 7 ? 81000 : null,
}))
function picture(i) {
  return { contentType: 'image/svg+xml', body: `<svg xmlns="http://www.w3.org/2000/svg" width="1200" height="800">
    <linearGradient id="sky" x2="0" y2="1"><stop stop-color="hsl(${190 + i * 8},50%,60%)"/><stop offset="1" stop-color="#fae8bb"/></linearGradient>
    <rect width="1200" height="800" fill="url(#sky)"/><circle cx="${180 + i * 37 % 840}" cy="220" r="70" fill="#fff3c9"/>
    <path fill="#537686" d="M0 430L215 259L480 416L790 198L1200 457V800H0Z"/>
    <path fill="#204954" d="M0 335L470 493L880 367L1200 250V800H0Z"/>
    <path fill="#398285" d="M0 515H1200V800H0Z"/><path stroke="#dfebe6" stroke-width="5" d="M250 600h250m-310 31h260m255 46h290m-380 34h203"/></svg>` }
}

await run(async ({ page, ctx, width, open, setMock, calls, fit }) => {
  let data = rows, badThumb = true, denied, broken, stale, video, original, more
  const asset = id => `/api/v1/media/assets/a${id}`
  const listing = '/api/v1/media/timeline'
  const contents = () => calls.filter(c => c.path.endsWith('/content')).map(c => c.path)
  let decodeFailure = false
  setMock(({ path, url, request }) => {
    if (path === '/api/v1/auth/session') return { json: { username: 'tester', role: 'USER' } }
    if (path === '/api/v1/notifications/unread-count') return { json: { unreadCount: 0 } }
    if (path === listing) return url.searchParams.has('cursor') ? more.promise : { json: data }
    if (path === '/api/v1/nodes/home') return { json: { id: 'home' } }
    if (path === '/api/v1/nodes') return { json: data.map(r => ({ ...r, id: r.nodeId, parentId: 'home', kind: 'FILE', capabilities: ['READ'] })) }
    const match = path.match(/^\/api\/v1\/media\/assets\/a(\d+)(?:\/(content|thumb))?$/)
    if (!match) return
    const i = Number(match[1])
    if (match[2] === 'thumb') return badThumb && i === 1 ? { status: 500 } : picture(i)
    if (match[2] === 'content') {
      if (i === 7 && decodeFailure && request.headers().range === 'bytes=0-0') {
        return { status: 206, headers: { 'Content-Range': 'bytes 0-0/3' }, body: 'a' }
      }
      if (i === 7) return video.promise
      if (i === broken) return { contentType: 'image/jpeg', body: 'invalid' }
      if (i === 3 && original) return original.promise
      if (i === 11) return { status: 404 }
      return picture(i)
    }
    if (i === 7 && decodeFailure) return { status: 500, json: {} }
    if (i === 5 && stale) return stale.promise
    return i === denied ? { status: 403, json: {} } : { json: { ...rows[i], width: 2400, height: 1600 } }
  })
  const button = name => page.getByRole('button', { name, exact: true })
  const tile = i => button(rows[i].name)
  const viewer = page.getByRole('dialog')
  const strip = viewer.getByRole('group', { name: '预览序列' })
  const download = viewer.getByRole('link', { name: '下载原件' })
  const current = async i => {
    await viewer.getByText(rows[i].name, { exact: true }).waitFor()
    await strip.locator('[aria-current=true]').waitFor()
    assert((await strip.locator('[aria-current=true]').getAttribute('aria-label')).includes(rows[i].name))
  }
  const checkBoundary = async (name, i) => {
    await button(name).click()
    await current(i)
    assert(await button(name).isDisabled())
    // 等待浏览器处理禁用按钮引发的失焦，避免方向键恰好赶在失焦之前。
    assert(await viewer.evaluate(async el => {
      await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)))
      return el.contains(document.activeElement)
    }), `${name}禁用后焦点应留在灯箱内`)
  }
  const close = async () => {
    await page.keyboard.press('Escape')
    await viewer.waitFor({ state: 'hidden' })
  }
  const swipe = async () => viewer.locator('.stage').evaluate(el => {
    for (const [type, clientX] of [['touchstart', 283], ['touchend', 46]]) {
      const touch = new Touch({ identifier: 1, target: el, clientX, clientY: 256 })
      el.dispatchEvent(new TouchEvent(type, { bubbles: true, changedTouches: [touch], touches: type === 'touchstart' ? [touch] : [] }))
    }
  })
  await open('/media')
  await tile(1).getByText('缩略图加载失败').waitFor()
  await page.getByRole('searchbox').fill('山间')
  await tile(3).click()
  await viewer.getByText(rows[3].name, { exact: true }).waitFor()
  assert.equal(await strip.count(), 1, '过滤后第二张应显示底部预览序列')
  await current(3)
  await viewer.locator('.full-layer').evaluate(img => img.decode())
  await viewer.getByText(/2400×1600/).waitFor()
  assert.equal(await download.getAttribute('href'), `${asset(3)}/content`)
  assert.deepEqual(contents(), [`${asset(3)}/content`])
  await strip.locator('img[src*="/a3/"]').evaluate(img => img.decode())
  await strip.locator('img[src*="/a1/"][hidden]').waitFor({ state: 'attached' })
  assert.equal(await strip.locator('img[src*="/a41/"]').count(), 0, '未进入序列视口不加载')
  assert.equal(await page.locator('.dock').count(), 0)
  await fit()
  if (process.env.QA_SHOTS) await page.screenshot({ path: join(process.env.QA_SHOTS, `t8-viewer-${width}.png`) })
  await button('旋转').click()
  await page.waitForFunction(() => {
    const img = document.querySelector('.full-layer')
    const box = img.getBoundingClientRect()
    return Math.abs(box.height - img.offsetWidth) < 1 && Math.abs(box.width - img.offsetHeight) < 1
  })
  await page.keyboard.press('ArrowLeft')
  await current(1)
  assert(await button('上一张').isDisabled())
  await button('下一张').click()
  await current(3)
  await checkBoundary('上一张', 1)
  await page.keyboard.press('ArrowRight')
  await current(3)
  stale = Promise.withResolvers()
  const started = page.waitForRequest(`**${asset(5)}`)
  await swipe()
  await started
  await current(5)
  video = Promise.withResolvers()
  await swipe()
  await current(7)
  const player = viewer.locator('video')
  await player.focus()
  const element = await player.elementHandle()
  await page.keyboard.press('ArrowRight')
  await current(7)
  const late = page.waitForResponse(`**${asset(5)}`)
  stale.resolve({ status: 403, json: {} })
  await late
  stale = undefined
  await close()
  assert(await element.evaluate(v => v.paused && !v.hasAttribute('src')))
  video.resolve({ status: 500 })
  assert.equal(calls.filter(c => c.path === listing).length, 1)
  assert(await tile(3).evaluate(el => document.activeElement === el))
  if (width <= 740) await page.locator('.dock').waitFor()

  await tile(39).scrollIntoViewIfNeeded()
  const y = await page.evaluate(() => window.scrollY)
  assert(y > 0)
  await tile(39).click()
  await current(39)
  await strip.locator('img[src*="/a41/"]').waitFor()
  await page.mouse.wheel(0, -700)
  await swipe()
  await current(41)
  await page.keyboard.press('ArrowLeft')
  await current(39)
  await checkBoundary('下一张', 41)
  await page.keyboard.press('ArrowLeft')
  await current(39)
  await close()
  assert.equal(await page.evaluate(() => window.scrollY), y)
  assert(await tile(39).evaluate(el => document.activeElement === el))

  // 同一 CSS 宽度跨屏，模拟 resolution 查询失配与重新订阅。
  if (width === 1440) {
    const cdp = await ctx.newCDPSession(page)
    for (const deviceScaleFactor of [2, 1]) {
      await cdp.send('Emulation.setDeviceMetricsOverride', { width, height: 900, mobile: false, deviceScaleFactor })
      // CDP 单改 DPR 不派发媒体查询事件；刷新媒体环境，不改变视口宽度。
      await page.emulateMedia({ reducedMotion: deviceScaleFactor === 1 ? 'no-preference' : 'reduce' })
      await tile(39).locator(`img[src$="size=${deviceScaleFactor === 2 ? 512 : 256}"]`).waitFor()
    }
  }
  original = Promise.withResolvers()
  await tile(3).click()
  await viewer.locator('.stage img[src*="/thumb"]').waitFor()
  original.resolve(picture(3))
  await viewer.locator('.full-layer').evaluate(img => img.decode())
  await close()
  broken = 9
  await tile(9).click()
  await viewer.getByText(/无法预览/).waitFor()
  assert.equal(await download.getAttribute('href'), `${asset(9)}/content`)
  await button('关闭预览').click()
  await viewer.waitFor({ state: 'hidden' })

  // 无元数据也能凭成功的 Range 复核保留授权下载。
  decodeFailure = true
  video = { promise: Promise.resolve({ contentType: 'video/mp4', body: 'bad' }) }
  await tile(7).click()
  await viewer.getByText(/无法播放/).waitFor()
  assert.equal(await download.count(), 1)
  assert.equal(await download.getAttribute('href'), `${asset(7)}/content`)
  await close()
  decodeFailure = false

  // 详情 403 和原件 404 分别清旧内容、重读；同 ID 曾失败的缩略图可以恢复。
  badThumb = false
  for (const i of [9, 11, 7]) {
    if (i === 7) video = { promise: Promise.resolve({ status: 403 }) }
    denied = i === 9 ? i : undefined
    data = data.filter(row => row !== rows[i])
    const refreshed = page.waitForResponse(r => new URL(r.url()).pathname === listing)
    await tile(i).click()
    await refreshed
    await viewer.waitFor({ state: 'hidden' })
    await tile(1).locator('img').waitFor()
    assert.equal(await tile(i).count(), 0)
    assert.equal(await page.locator('a[download]').count(), 0)
  }
  // 续页分组在打开项前插入一张图，不能短暂打开错误原件。
  const extra = Array.from({ length: 58 }, (_, i) => ({ ...rows[0], assetId: `extra-${i}`, thumbStatus: 'PENDING' }))
  data = [rows[1], ...extra, { ...rows[3], takenAt: '2026-06-06T07:08:09Z' }]
  more = Promise.withResolvers()
  await open('/media')
  await page.getByRole('searchbox').fill('山间')
  await button('加载更多').click()
  await tile(3).click()
  await viewer.locator('.full-layer').waitFor()
  const before = contents()
  more.resolve({ json: [rows[5]] })
  await strip.getByRole('button').nth(2).waitFor()
  await current(3)
  assert.deepEqual(contents(), before)
  assert(await button('下一张').isDisabled())
  await strip.getByRole('button').first().click()
  await current(1)
  await close()

  data = [rows[3]]
  await open('/')
  await page.locator('.file-grid').getByText(rows[3].name).click()
  await button('预览').click()
  await viewer.locator('.full-layer').waitFor()
  assert.equal(await page.locator('dialog[open], .el-overlay [role=dialog]:visible').count(), 1)
  await page.keyboard.press('Escape')
  await page.getByRole('dialog', { name: '快速查看' }).waitFor()
  assert(await button('预览').evaluate(el => document.activeElement === el))
  denied = 3
  data = []
  await button('预览').click()
  await page.getByText('这里什么都没有').waitFor()
  assert.equal(await viewer.count(), 0)
  assert.equal(await page.locator('a[download]').count(), 0)
})
