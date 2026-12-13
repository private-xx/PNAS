import assert from 'node:assert/strict'
import { join } from 'node:path'
import { run } from './harness.mjs'

// 仅供离线桩：按编号画天空、远山、水面，不读取照片或原型资源。
function scenery(n) {
  const [sky, light, ridge, lake] = [
    ['#78b8ec', '#fff1d5', '#365474', '#089e9b'], ['#9ab3bc', '#ffecd9', '#38575b', '#468481'],
    ['#dc9099', '#ffcf9a', '#653d58', '#44778a'], ['#8ab1c9', '#eee7dd', '#43586e', '#8abbbd'],
    ['#233469', '#ffa46e', '#332f59', '#434e79'], ['#73baf4', '#fffaeb', '#496849', '#8eaa62'],
  ][n % 6]
  const range = (offset, amplitude) => Array.from({ length: 21 }, (_, i) =>
    `${i * 24},${offset - Math.abs(Math.sin(i * .31 + n)) * amplitude - (i * (n + 3)) % 23}`).join(' ')
  return { contentType: 'image/svg+xml', body: `<svg xmlns="http://www.w3.org/2000/svg" width="480" height="400">
    <linearGradient id="s" x2="0" y2="1"><stop stop-color="${sky}"/><stop offset=".56" stop-color="${light}"/><stop offset="1" stop-color="${lake}"/></linearGradient>
    <rect width="480" height="400" fill="url(#s)"/><circle cx="${105 + n * 83 % 260}" cy="108" r="32" fill="#fff6d8"/>
    <g fill="${ridge}"><polygon points="0,237 ${range(198, 98)} 480,237" opacity=".53"/>
    <polygon points="0,237 ${range(236, 68)} 480,237"/><polygon points="0,237 ${range(249, -83)} 480,237" opacity=".32"/></g>
    <path d="M0 238h480M76 267h140m55 3h98M92 310h310M59 332h89M236 354h189" stroke="white" stroke-width="2" opacity=".54"/>
    <path d="M0 400V${285 + n * 19 % 74}L312 400 M480 400V${312 + n * 27 % 85}L174 400" fill="${ridge}"/>
  </svg>` }
}
const rows = Array.from({ length: 60 }, (_, i) => ({
  assetId: `a${i}`, nodeId: `n${i}`, name: i === 9 ? '短片.mov' : `随拍-${i}.jpg`,
  takenAt: new Date(2026, 5, i < 10 ? 21 : i < 15 ? 14 : 7, 12, 0, 60 - i).toISOString(),
  thumbStatus: ['PENDING', 'FAILED', 'SKIPPED'][i - 20] ?? 'READY',
  kind: i === 9 ? 'VIDEO' : 'IMAGE', durationMs: i === 9 ? 83000 : null, sizeBytes: 1024,
}))
const more = [1, 2, 3].map(i => ({ ...rows[59], assetId: `b${i}`, nodeId: `b${i}`, name: i === 2 ? '其他.jpg' : `新图-${i}.JPG` }))
const months = [{ year: 2026, months: [{ period: '2026-06', count: 63 }, { period: '2026-02', count: 12 }] },
  { year: 2025, months: [{ period: '2025-11', count: 7 }] }]

await run(async ({ page, width, open, setMock, fit, calls }) => {
  const phone = width <= 740
  const main = page.locator('main')
  const button = name => main.getByRole('button', { name, exact: true })
  const search = page.getByRole('searchbox', { name: '搜索已加载的照片和视频' })
  const shot = async name => {
    await fit()
    if (process.env.QA_SHOTS) await page.screenshot({ path: join(process.env.QA_SHOTS, `t7-${name}-${width}.png`), animations: 'disabled' })
  }
  let albums = { json: [] }
  let pages = 0
  const thumbs = []
  const requests = []
  setMock(({ method, path, url }) => {
    assert.equal(method, 'GET')
    switch (path) {
      case '/api/v1/auth/session': return { json: { username: 'tester', displayName: '测试成员', role: 'USER' } }
      case '/api/v1/notifications/unread-count': return { json: { unreadCount: 1 } }
      case '/api/v1/media/albums/dates': return albums
      case '/api/v1/media/timeline': {
        const query = Object.fromEntries(url.searchParams)
        requests.push(query)
        assert.equal(query.limit, '60')
        if (query.kind) return { json: query.kind === 'VIDEO' ? [rows[9]] : [] }
        if (!query.cursor) return { json: rows }
        assert.equal(query.cursor, `${rows[59].takenAt}|a59`)
        if (++pages === 1) return { status: 503, json: { message: '稍后再试' } }
        return { json: more }
      }
    }
    const asset = [...rows, ...more].find(row => path === `/api/v1/media/assets/${row.assetId}/thumb`)
    if (asset) {
      assert.equal(asset.thumbStatus, 'READY')
      thumbs.push([asset.assetId, url.searchParams.get('size')])
      return asset.assetId === 'a23' ? { status: 500 } : scenery(Number(asset.assetId.slice(1)))
    }
    for (const i of [1, 3]) {
      if (path === `/api/v1/media/assets/b${i}`) return { json: more[i - 1] }
      if (path === `/api/v1/media/assets/b${i}/content`) return scenery(i)
    }
  })
  await open('/media')
  await main.getByText('全部', { exact: true }).waitFor()
  assert(await search.isVisible(), '顶栏应标明只搜索已加载的照片和视频')
  await page.keyboard.press('Control+k')
  assert(await search.evaluate(el => el === document.activeElement))
  await search.blur()
  const wall = main.locator('.wall').first()
  const columns = () => wall.evaluate(el => getComputedStyle(el).gridTemplateColumns.split(' ').length)
  await main.getByText('10 项').waitFor()
  assert.equal(await columns(), phone ? 3 : 5)
  if (width === 1440 || width === 390) {
    const tile = await wall.getByRole('button').first().boundingBox()
    const target = phone ? [14, 162, 118, 118] : [308, 207, 211, 173]
    for (const [i, key] of ['x', 'y', 'width', 'height'].entries()) {
      assert(Math.abs(tile[key] - target[i]) < 1, `首张缩略图 ${key} 偏离原型：${tile[key]}`)
    }
  }
  await page.waitForFunction(() => {
    const first = [...document.querySelectorAll('main img')].slice(0, 15)
    return first.length === 15 && first.every(img => img.naturalWidth)
  })
  assert.deepEqual(thumbs.find(([id]) => id === 'a0'), ['a0', '256'])
  assert.equal(await main.locator('img:not([loading=lazy])').count(), 0)
  assert.equal(await main.locator('img:not([data-src*="/a23/"])').count(), 56)
  assert.equal(await main.locator('img[src*="/a59/"]').count(), 0, '未接近视口的末行不得提前请求')
  assert(!thumbs.some(([id]) => id === 'a59'))
  assert(await main.getByText('1:23').isVisible())
  await shot('photos')
  if (!phone) {
    await button('放大缩略图').click()
    assert.equal(await columns(), 4)
    if (width === 1440) await page.locator('main img[src$="a0/thumb?size=512"]').waitFor()
    await button('缩小缩略图').click()
    assert.equal(await columns(), 5)
    await main.getByRole('slider').press('ArrowRight')
    assert.equal(await columns(), 4)
  } else {
    for (const name of ['筛选全部', '筛选照片', '筛选视频']) {
      const rect = await button(name).boundingBox()
      assert(rect.width >= 44 && rect.height >= 44)
    }
  }
  await button('随拍-23.jpg').scrollIntoViewIfNeeded()
  for (const text of ['生成中…', '缩略图生成失败', '暂不支持缩略图', '缩略图加载失败']) {
    await main.getByText(text, { exact: true }).waitFor()
  }
  assert(!calls.some(c => c.path.endsWith('/content')))
  const toggle = name => page.getByRole('button', { name, exact: true }).click()
  await toggle('切换深色')
  await shot('states-dark')
  await toggle('切换浅色')
  await search.fill('新图')
  await main.getByText(/已加载的 60 项中没有匹配/).waitFor()
  await page.evaluate(() => window.dispatchEvent(new Event('scroll')))
  await main.getByRole('button', { name: '加载更多' }).waitFor()
  await shot('no-match')
  assert.deepEqual(requests, [{ limit: '60' }])
  await button('加载更多').click()
  await main.getByRole('alert').getByText(/稍后再试/).waitFor()
  await button('重试').click()
  await button('新图-3.JPG').waitFor()
  assert.deepEqual(requests[2], requests[1])
  assert.equal(await wall.getByRole('button').count(), 2)
  const content = page.waitForRequest('**/assets/b3/content')
  await button('新图-3.JPG').click()
  await content
  await page.getByRole('dialog').waitFor()
  const previous = page.waitForRequest('**/assets/b1/content')
  await page.keyboard.press('ArrowLeft')
  await previous
  await page.keyboard.press('Escape')
  await page.getByRole('dialog').waitFor({ state: 'hidden' })
  await search.clear()
  await main.getByText('48 项').waitFor()
  await search.fill('随拍')
  await button('筛选照片').click()
  await main.getByText('还没有照片').waitFor()
  assert.equal(await search.inputValue(), '')
  await button('筛选视频').click()
  await main.getByText('1 项', { exact: true }).waitFor()
  assert.deepEqual(requests.slice(-2), [{ limit: '60', kind: 'IMAGE' }, { limit: '60', kind: 'VIDEO' }])
  await main.getByRole('link', { name: '日期相册' }).click()
  await main.getByText('暂无相册').waitFor()
  assert(!await search.count())
  await main.getByRole('link', { name: '查看时间线' }).click()
  await main.getByText('10 项').waitFor()
  const nextPage = page.waitForResponse(r => r.url().includes('timeline?') && r.url().includes('cursor='))
  await page.evaluate(() => window.scrollTo(0, document.documentElement.scrollHeight))
  await nextPage
  await main.locator('img[src*="/a59/"]').evaluate(img => img.decode())
  assert(thumbs.some(([id]) => id === 'a59'))
  await main.getByText('48 项').waitFor()
  albums = { status: 403, json: {} }
  await open('/media/albums')
  await main.getByRole('alert').getByText(/无权/).waitFor()
  albums = { json: months }
  await button('重试').click()
  await main.getByText('63 项').waitFor()
  await main.getByText('2025 年').waitFor()
  assert.equal(await main.locator('li').count(), 3)
  assert.equal(await main.locator('li :is(button,a), li[tabindex]').count(), 0)
  await toggle('切换深色')
  await shot('albums-dark')
}, [1440, 390, 1024, 820, 360])
