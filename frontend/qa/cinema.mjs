import assert from 'node:assert/strict'
import { join } from 'node:path'
import { run } from './harness.mjs'

const rootNodeId = '11000000-0000-4000-8000-000000000001'
const progress = { positionSec: 26, durationSec: 100, completed: false }
const fresh = { positionSec: 0, durationSec: null, completed: false }
const media = { profiles: [], videoCodec: null, audioCodec: null, width: null, height: null, durationMs: 100000 }
const library = (id, name, type, itemCount) => ({ id, name, type, itemCount, rootNodeId, options: {} })
const movies = ['海上来信', '夜行列车', '孤岛', '秋日来客', '夏天的尾声', '风的方向', '沿岸漫步', '日落之后'].map((title, i) => ({
  id: `i${i}`, libraryId: 'a', nodeId: `n${i}`, title, releaseYear: 2025 - i, seasonNo: null, episodeNo: null,
  overview: '', posterSha: i === 4 ? null : `sha${i}`, meta: {}, manualOverride: false, durationMs: 100000,
  hasThumb: false, transcodeStatus: ['DIRECT', null, 'PENDING', 'READY'][i % 4],
  progress: i === 0 ? progress : i === 3 ? { ...progress, completed: true } : fresh,
}))
const photo = { ...movies[4], id: 'p', libraryId: 'b', nodeId: 'photo', durationMs: null, transcodeStatus: null, title: '远山' }
function art(i) {
  return { contentType: 'image/svg+xml', body: `<svg xmlns="http://www.w3.org/2000/svg" width="400" height="600">
    <linearGradient id="g" x2="0" y2="1"><stop stop-color="hsl(${211 + i * 37},45%,42%)"/><stop offset="1" stop-color="#ffdca0"/></linearGradient>
    <rect width="400" height="600" fill="url(#g)"/><circle cx="${130 + i * 21}" cy="205" r="82" fill="#fff1d7"/>
    <path fill="#24294b" opacity=".62" d="M0 360L${90 + i * 23} 251L280 335L400 225V600H0Z"/>
    <path fill="#152646" d="M0 290Q200 460 400 340V600H0Z"/><path fill="#fff" d="M0 405H400V409H0Z" opacity=".45"/>
  </svg>` }
}

await run(async ({ page, width, open, setMock, calls, fit }) => {
  const mobile = width <= 740
  const shot = async name => {
    if (process.env.QA_SHOTS) await page.screenshot({ path: join(process.env.QA_SHOTS, `t9-${name}-${width}.png`), animations: 'disabled' })
  }
  const button = name => page.getByRole('button', { name, exact: true })
  const text = value => page.getByText(value, { exact: true }).first()
  const dialog = page.getByRole('dialog')
  const dock = page.getByRole('navigation', { name: '底部导航' })
  const video = page.locator('video')
  const count = suffix => calls.filter(c => c.path.endsWith(suffix)).length
  const queries = [], writes = [], chunks = []
  page.on('request', request => { if (request.resourceType() === 'script') chunks.push(new URL(request.url()).pathname) })
  let username = 'tester', invalidTicket = false, admin = false, mode = 'DIRECT', listing, blockWrite, stored = progress, status = 'RUNNING', edited
  let expectedTitle = '远山', detailGate
  let libraries = [library('a', '放映室', 'MOVIE', movies.length), library('b', '摄影集', 'PHOTO', 1)]
  const late = Promise.withResolvers()
  const direct = Promise.withResolvers()
  setMock(async ({ method, path, url, request }) => {
    const api = path.slice('/api/v1'.length)
    if (api === '/auth/login') return { status: 204 }
    if (api === '/auth/session') return { json: { username, displayName: '测试', role: admin ? 'ADMIN' : 'USER' } }
    if (api === '/notifications/unread-count') return { json: { unreadCount: 0 } }
    if (api === '/nodes') return { json: [{ id: rootNodeId, kind: 'DIR', name: '本地目录' }] }
    if (api === '/libraries' && method === 'POST') {
      assert.deepEqual(request.postDataJSON(), { name: '新片', rootNodeId, type: 'MOVIE' })
      const created = library('c', '新片', 'MOVIE', 0)
      libraries.push(created)
      return { json: created }
    }
    if (api === '/libraries') return { json: libraries }
    if (api === '/libraries/c/scan' && method === 'POST') return { json: { jobId: 'job' } }
    if (api === '/libraries/c' && method === 'DELETE') {
      libraries = libraries.slice(0, 2)
      return { status: 204 }
    }
    if (api.endsWith('/items')) {
      const q = url.searchParams.get('q')
      queries.push([api, q])
      if (q === '迟到') return late.promise
      if (listing) return listing
      if (api === '/libraries/b/items') return { json: [photo] }
      if (api === '/libraries/c/items') return { json: [] }
      const rows = [edited ?? movies[0], ...movies.slice(1)]
      return { json: q ? rows.filter(item => item.title.includes(q)) : rows }
    }
    if (api === '/libraries/a/items/i0') {
      if (method === 'GET' && detailGate) await detailGate.promise
      if (method === 'PATCH') {
        assert.deepEqual(request.postDataJSON(), { title: expectedTitle })
        edited = { ...movies[0], ...request.postDataJSON(), progress: fresh, transcodeStatus: null }
      }
      return { json: edited ?? movies[0] }
    }
    if (api.endsWith('/poster')) {
      if (method === 'PUT') {
        assert.equal(request.headers()['content-type'], 'image/png')
        edited = { ...edited, posterSha: 'new' }
        return { json: edited }
      }
      assert(url.searchParams.has('v'))
      const i = Number(api.match(/i(\d+)\/poster/)[1])
      return i === 1 ? { status: 404 } : art(i)
    }
    if (api === '/nodes/photo/content') return art(3)
    if (api === '/stream/ticket') {
      const { nodeId, forceTranscode } = request.postDataJSON()
      assert.equal(forceTranscode, false)
      const base = `/api/v1/stream/${nodeId}/`
      return { json: { ...media, mode, ticket: 'offline', expiresAt: '2030-01-01T00:00:00Z',
        transcodeStatus: mode === 'HLS' ? 'READY' : mode === 'TRANSCODING' ? 'PENDING' : 'DIRECT',
        directUrl: invalidTicket ? 'https://other.invalid/direct' : `${base}direct?ticket=offline`, hlsUrl: mode === 'HLS' ? `${base}master.m3u8?ticket=offline` : null } }
    }
    if (api.endsWith('/direct')) return direct.promise
    if (api.endsWith('/master.m3u8')) return { contentType: 'application/vnd.apple.mpegurl', body: '#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=500000,RESOLUTION=640x360\nlow.m3u8?ticket=offline\n' }
    if (api.endsWith('/low.m3u8')) return direct.promise
    if (api.endsWith('/transcode')) return { json: { jobId: 'job' } }
    if (api.endsWith('/status')) return { json: { ...media, transcodeStatus: status, error: status === 'FAILED' ? '内部详情' : null } }
    if (api.startsWith('/stream/progress/')) {
      if (method === 'PUT') {
        const body = request.postDataJSON()
        writes.push(body)
        const failure = await blockWrite?.promise
        if (failure) return { status: failure }
        stored = body
      }
      return { json: stored }
    }
  })
  await page.addInitScript(() => {
    window.playCalls = 0
    HTMLMediaElement.prototype.play = async function () { window.playCalls++ }
  })
  const prepare = async (id = 'n0') => {
    await page.waitForSelector(`video[src*="/stream/${id}/direct"]`)
    await video.evaluate(el => {
      window.lastVideo = el
      Object.defineProperties(el, { duration: { value: 100 }, currentTime: { value: 0, writable: true } })
      el.dispatchEvent(new Event('loadedmetadata'))
    })
    assert.equal(await page.evaluate(() => window.playCalls), 0)
  }
  const event = (type, time) => video.evaluate((el, [type, time]) => {
    el.currentTime = time
    el.dispatchEvent(new Event(type))
  }, [type, time])
  const close = async () => {
    await page.keyboard.press('Escape')
    await dialog.waitFor({ state: 'hidden' })
    if (mobile) await dock.waitFor()
  }
  const waitForWrite = async () => {
    const request = page.waitForRequest(r => r.method() === 'PUT' && r.url().includes('/stream/progress/'))
    await event('play', 30)
    await event('pause', 40)
    await request
  }
  try {
    await open('/cinema')
    await text('已观看 26%').waitFor()
    const search = page.locator('#page-search input')
    assert.equal(await search.count(), 1, '影音搜索应接入顶栏插槽')
    assert(!chunks.some(name => /VideoPlayerDialog|hls-/.test(name)))
    assert.equal(count('/stream/ticket'), 0)
    assert.equal(await page.getByRole('button', { name: /编辑|新建媒体库|删除当前库|扫描当前库/ }).count(), 0)
    await page.locator('article').filter({ hasText: '夜行列车' }).locator('.placeholder').waitFor()
    await text('已看完').waitFor()
    await shot('wall')
    const player = /\/assets\/VideoPlayerDialog-[^/]+\.js$/
    await page.route(player, route => route.abort())
    await button('播放 海上来信').click()
    const retry = page.getByRole('alert').filter({ hasText: '播放器加载失败' }).getByRole('button', { name: '重新加载' })
    await retry.waitFor()
    assert(await retry.evaluate(b => b === document.activeElement), '屏幕下方选片失败也应能找到重试按钮')
    assert.equal(count('/stream/ticket'), 0)
    const attempts = chunks.filter(name => player.test(name)).length
    assert(attempts > 0)
    await page.unroute(player)
    await retry.click()
    await text('已观看 26%').waitFor()
    assert.equal(chunks.filter(name => player.test(name)).length, attempts, '刷新后仍应按需加载')
    await page.keyboard.press('Control+k')
    assert(await search.evaluate(el => el === document.activeElement))
    const query = async q => { await search.fill(q); await search.press('Enter') }
    await query('无结果')
    await text('没有匹配的条目').waitFor()
    await search.fill('')
    await text('已观看 26%').waitFor()
    const pending = page.waitForRequest(r => new URL(r.url()).searchParams.get('q') === '迟到')
    await query('迟到')
    await pending
    const select = page.getByRole('combobox', { name: '媒体库', exact: true })
    await select.selectOption('b')
    await button('查看 远山').waitFor()
    assert.equal(await search.inputValue(), '')
    assert.deepEqual(queries.at(-1), ['/libraries/b/items', null])
    const returned = page.waitForResponse(r => new URL(r.url()).searchParams.get('q') === '迟到')
    late.resolve({ json: movies })
    await returned
    await button('查看 远山').click()
    await page.waitForFunction(() => document.querySelector('dialog[open] img')?.naturalWidth > 0)
    assert.equal(count('/nodes/photo/content'), 1)
    assert.equal(count('/stream/ticket'), 0)
    await close()
    await select.selectOption('a')
    const play = button('播放 海上来信')
    await play.click()
    await prepare()
    assert.equal(await video.evaluate(el => el.currentTime), 26)
    assert.equal(await video.getAttribute('poster'), '/api/v1/libraries/a/items/i0/poster?v=sha0')
    if (mobile) assert.equal(await dock.count(), 0)
    await fit()
    await shot('player')
    await close()
    assert(await play.evaluate(el => el === document.activeElement))
    assert(await page.evaluate(() => !lastVideo.isConnected && !lastVideo.hasAttribute('src')))
    assert.equal(writes.length, 0)
    if (width === 1440) {
      invalidTicket = true
      await play.click()
      await button('重新加载').waitFor()
      assert.equal(await video.count(), 0)
      invalidTicket = false
      await page.evaluate(() => { window.detached = window.lastVideo })
      await button('重新加载').click()
      await prepare()
      await page.evaluate(() => {
        detached.dispatchEvent(new Event('play'))
        detached.dispatchEvent(new Event('ended'))
      })
      await button('关闭播放器').click()
      await dialog.waitFor({ state: 'hidden' })
      assert(await play.evaluate(el => el === document.activeElement))
      await page.waitForTimeout(100)
      assert.equal(writes.length, 0, '旧视频的迟到事件不能把新视频标为已看完')
    }
    listing = { status: 500 }
    await button('刷新').click()
    await page.getByText(/可能已过期/).waitFor()
    assert(await play.isVisible())
    listing = { status: 403 }
    await button('重试').click()
    await page.getByText(/访问权限/).waitFor()
    assert.equal(await play.count(), 0)
    listing = null
    admin = true
    await open('/cinema')
    await button('新建媒体库').waitFor()
    await button('切换深色').click()
    await play.waitFor()
    await shot('admin')
    if (mobile) {
      const small = await page.locator('main button:visible, main select:visible').evaluateAll(nodes => nodes.filter(el => el.offsetHeight < 44 || el.offsetWidth < 44).map(el => el.outerHTML.slice(0, 100)))
      assert.deepEqual(small, [])
    }
    if (![1440, 360].includes(width)) return
    await query('海上')
    await page.locator('article').nth(1).waitFor({ state: 'detached' })
    await button('编辑 海上来信').click()
    await dialog.getByLabel('标题').fill('远山')
    await button('保存').click()
    await dialog.waitFor({ state: 'hidden' })
    await page.getByText('正在加载…').waitFor({ state: 'hidden' })
    assert.equal(await button('播放 远山').count(), 0, '改名后不匹配的条目不应留在搜索结果')
    await text('没有匹配的条目').waitFor()
    assert.equal(queries.filter(([, q]) => q === '海上').length, 2, '编辑后应向服务端复核当前搜索')
    // 服务器恢复标题；不改变关键词时也应允许主动重搜。
    edited = undefined
    expectedTitle = '海上来信 · 修订'
    await search.press('Enter')
    await play.waitFor()
    await search.fill('')
    await button('播放 夜行列车').waitFor()

    // 暂停失败后直接关闭，同一位置仍应补写；成功后关闭则不能重复写。
    await play.click()
    await prepare()
    blockWrite = Promise.withResolvers()
    await waitForWrite()
    blockWrite.resolve(500)
    // request 事件可能早于 route 处理；收到失败提示后才能撤掉本次响应桩。
    await dialog.getByText(/进度暂未同步/).waitFor()
    blockWrite = undefined
    await close()
    await play.click()
    await prepare() // 再次取进度是同节点保存队列的屏障。
    assert.deepEqual(writes.map(w => w.positionSec), [40, 40], '暂停 500 后关闭应重试')
    assert.equal(await video.evaluate(el => el.currentTime), 40)
    await event('play', 40)
    await event('pause', 40) // 重开读到的服务端进度也已确认。
    await event('play', 45)
    await event('pause', 52)
    await text('已观看 52%').waitFor({ state: 'attached' })
    await close()
    await play.click()
    await prepare()
    assert.deepEqual(writes.map(w => w.positionSec), [40, 40, 52], '成功快照不重复 PUT')
    await close()
    writes.length = 0
    stored = progress

    // 最后一笔写入在播放器关闭后才失权，不能依赖此时的当前 nodeId。
    const delayFinalWrite = async (queueMore = false) => {
      await play.click()
      await prepare()
      blockWrite = Promise.withResolvers()
      const sent = page.waitForRequest(r => r.method() === 'PUT' && r.url().endsWith('/progress/n0'))
      if (queueMore) await waitForWrite()
      await event('play', 33)
      await close()
      await sent
    }
    const denyWrite = async () => {
      const result = page.waitForResponse(r => r.status() === 403 && r.url().endsWith('/progress/n0'))
      blockWrite.resolve(403)
      await (await result).finished()
      await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))))
      blockWrite = undefined
    }
    await delayFinalWrite()
    await denyWrite()
    assert.equal(await play.count(), 0, '关闭后的进度 403 必须移除失权内容')
    await page.getByText(/访问权限/).waitFor()
    await button('重试').click()
    await delayFinalWrite(true)
    await button('播放 夜行列车').click()
    await page.waitForSelector('video[src*="/stream/n1/direct"]')
    await denyWrite()
    assert.equal(await video.count(), 1, '旧节点的 403 不应关掉另一部影片')
    await close()
    assert.equal(await play.count(), 0)
    assert.equal(writes.length, 2, '失权后不能发送已排队的旧节点进度')
    await button('刷新').click()
    // 两次关闭，后一部的失权先到，不能连同监听者一起卸载而漏掉第一部。
    await delayFinalWrite()
    const firstWrite = blockWrite
    const second = button('播放 夜行列车')
    await second.click()
    await prepare('n1')
    blockWrite = Promise.withResolvers()
    const sentSecond = page.waitForRequest(r => r.method() === 'PUT' && r.url().endsWith('/progress/n1'))
    await event('play', 35)
    await close()
    await sentSecond
    blockWrite.resolve(403)
    await second.waitFor({ state: 'detached' })
    blockWrite = firstWrite
    await denyWrite()
    assert.equal(await play.count(), 0, '两次关闭后的失权回执乱序到达，两个节点都须移除')
    await button('刷新').click()
    await delayFinalWrite()
    detailGate = Promise.withResolvers()
    await button('编辑 海上来信').click()
    await dialog.getByText('正在加载…').waitFor()
    await denyWrite()
    detailGate.resolve()
    assert.equal(await dialog.count(), 0, '失权时也要取消仍在加载详情的同一条目编辑器')
    await button('刷新').click()
    await delayFinalWrite()
    await select.selectOption('b')
    await button('查看 远山').waitFor()
    await denyWrite()
    assert(await button('查看 远山').isVisible(), '旧库的 403 不应清空新库')
    await select.selectOption('a')
    writes.length = 0

    await button('新建媒体库').click()
    await dialog.getByLabel('名称').fill('新片')
    await dialog.getByPlaceholder('输入 UUID 或使用快捷选择').fill(rootNodeId)
    await button('创建').click()
    await text('媒体库暂无条目').waitFor()
    await button('扫描当前库').click()
    await page.getByText(/扫描任务已提交/).waitFor()
    await button('删除当前库').click()
    await dialog.getByText(/「新片」/).waitFor()
    await page.keyboard.press('Enter')
    await dialog.waitFor({ state: 'hidden' })
    assert.equal(count('/libraries/c'), 0)
    await button('删除当前库').click()
    await button('删除').click()
    await play.waitFor()
    await page.clock.install()
    mode = 'TRANSCODING'
    await button('播放 孤岛').click()
    await dialog.getByText(/排队/).waitFor()
    await page.clock.fastForward(3100)
    await dialog.getByText(/正在转码/).waitFor()
    status = 'FAILED'
    await page.clock.fastForward(3100)
    await button('重试转码').waitFor()
    assert(!await dialog.innerText().then(s => s.includes('内部详情')))
    await button('重试转码').click()
    await dialog.getByText(/排队/).waitFor()
    await close()
    const polls = count('/status')
    await page.clock.fastForward(6500)
    assert.equal(count('/status'), polls)
    mode = 'HLS'
    await button('播放 秋日来客').click()
    await dialog.getByLabel('清晰度').waitFor()
    assert.equal(count('/master.m3u8'), 1)
    await dialog.getByLabel('清晰度').selectOption('0')
    await close()
    mode = 'DIRECT'
    await query('海上')
    await button('播放 夜行列车').waitFor({ state: 'detached' })
    await play.click()
    await prepare()
    blockWrite = Promise.withResolvers()
    await waitForWrite()
    await event('play', 40)
    await event('ended', 100)
    await close()
    await button('编辑 海上来信').click()
    await dialog.getByLabel('标题').fill('海上来信 · 修订')
    await dialog.getByLabel('选择海报').setInputFiles({ name: 'cover.png', mimeType: 'image/png', buffer: Buffer.from('offline') })
    await shot('edit')
    assert.equal(writes.length, 1, '首笔未返回时不应并行保存')
    blockWrite.resolve()
    const first = page.locator('article').first()
    await first.getByText('已看完').waitFor()
    // 条目仍然匹配，服务端列表也可能带回早于播放回执的进度与转码状态。
    const rechecked = page.waitForResponse(r => new URL(r.url()).searchParams.get('q') === '海上')
    await button('保存').click()
    await (await rechecked).finished()
    await page.getByText('正在加载…').waitFor({ state: 'hidden' })
    await first.getByText('海上来信 · 修订', { exact: true }).waitFor()
    await first.locator('img[src$="v=new"]').waitFor()
    assert(await first.getByText('已看完').isVisible())
    assert(await first.getByText('可直放').isVisible())
    assert.deepEqual(writes.map(w => [w.positionSec, w.completed]), [[40, false], [100, true]])
    await button('播放 海上来信 · 修订').click()
    await prepare()
    assert.equal(await video.evaluate(el => el.currentTime), 0)
    // 未暂停直接关闭后立即重开，读取必须排在上一会话的最后一次保存之后。
    blockWrite = Promise.withResolvers()
    const before = count('/progress/n0')
    const closingWrite = page.waitForRequest(r => r.method() === 'PUT' && r.url().includes('/stream/progress/'))
    await event('play', 17)
    await close()
    await closingWrite
    await button('播放 海上来信 · 修订').click()
    await dialog.getByText(/正在读取/).waitFor()
    assert.equal(count('/progress/n0'), before + 1)
    blockWrite.resolve()
    await prepare()
    assert.equal(await video.evaluate(el => el.currentTime), 17)
    blockWrite = Promise.withResolvers()
    await waitForWrite()
    // 旧写入跨越登录页：不允许卸载补写或换号后继续发送。
    await event('play', 45)
    await event('pause', 50)
    await event('play', 55)
    await page.evaluate(() => {
      history.pushState({}, '', '/login?redirect=/cinema')
      dispatchEvent(new PopStateEvent('popstate'))
    })
    await button('登录').waitFor()
    assert(await page.evaluate(() => !lastVideo.hasAttribute('src')))
    if (width === 1440) {
      edited = undefined
      username = 'member'
      admin = false
      await page.locator('[autocomplete=username]').fill(username)
      await page.locator('[autocomplete=current-password]').fill('offline')
      await button('登录').click()
      await play.waitFor()
      assert.equal(await button('新建媒体库').count(), 0)
    }
    const oldWrite = page.waitForResponse(r => r.request().method() === 'PUT' && r.url().includes('/stream/progress/'))
    blockWrite.resolve()
    await (await oldWrite).finished()
    await page.waitForTimeout(100)
    assert.equal(writes.length, 4, '退出后不得写入旧进度')
  } finally {
    late.resolve({ json: [] })
    direct.resolve({ status: 204 })
    blockWrite?.resolve()
    detailGate?.resolve()
  }
}, [1440, 360, 390, 820, 1024])
