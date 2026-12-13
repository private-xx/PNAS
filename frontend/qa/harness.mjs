import assert from 'node:assert/strict'
import { readdir } from 'node:fs/promises'
import { join, relative } from 'node:path'
import { fileURLToPath } from 'node:url'
import { spawnSync } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { chromium } from 'playwright-core'

const origin = 'https://m6b.invalid'
const dist = fileURLToPath(new URL('../dist/', import.meta.url))

// 静态资源只查本轮构建文件表，不用请求拼接磁盘路径。
async function staticFiles() {
  const files = new Map()
  for (const entry of await readdir(dist, { recursive: true, withFileTypes: true })) {
    if (!entry.isFile()) continue
    const file = join(entry.parentPath, entry.name)
    files.set('/' + relative(dist, file), file)
  }
  assert(files.has('/index.html'), '请先执行 npm run build')
  return files
}

const hung = new Error('Chrome 初始化超时')
async function initialize(browser, options) {
  let timer
  try {
    return await Promise.race([
      browser.newContext(options).then(async ctx => { await ctx.newPage(); return ctx }),
      new Promise((_, reject) => { timer = setTimeout(() => reject(hung), 15000) }),
    ])
  } finally { clearTimeout(timer) }
}

// 首个空白页也可能随 Chrome 初始化卡住。超时先正常关闭，兜底仅限本进程带本次标记的直接子进程。
async function closeBrowser(browser, tag) {
  const timer = setTimeout(() => {
    const result = spawnSync('pgrep', ['-P', String(process.pid), '-f', tag], { encoding: 'utf8' })
    const pid = result.stdout?.trim()
    if (result.status === 0 && /^[1-9]\d+$/.test(pid)) {
      try { process.kill(Number(pid), 'SIGKILL') } catch (error) { if (error.code !== 'ESRCH') throw error }
    }
  }, 4000)
  try { await browser.close() } finally { clearTimeout(timer) }
}

export async function withBrowser(options, check, retry = () => console.warn('首次 Chrome 初始化超时，已清理，重试一次')) {
  for (let attempt = 0; ; attempt++) {
    const tag = `m6b-qa-${randomUUID()}`
    let browser, first
    try {
      browser = await chromium.launch({ channel: 'chrome', timeout: 15000,
        args: [`--${tag}`, '--no-proxy-server', '--host-resolver-rules=MAP * ~NOTFOUND'] })
      first = await initialize(browser, options)
    } catch (error) {
      if (browser) await closeBrowser(browser, tag)
      if (attempt || !(error === hung || (!browser && error.name === 'TimeoutError'))) throw error
      retry()
      continue
    }
    // 不在重试范围内：包括后续宽度的上下文、页面导航和全部场景断言。
    try { return await check(first, options => initialize(browser, options)) }
    finally { await closeBrowser(browser, tag) }
  }
}

export async function run(check, widths = [1440, 390]) {
  const files = await staticFiles()
  const options = width => ({
    viewport: { width, height: width > 740 ? 900 : 844 },
    baseURL: origin, serviceWorkers: 'block', offline: true,
  })
  await withBrowser(options(widths[0]), async (first, next) => {
    for (const [index, width] of widths.entries()) {
      const ctx = index ? await next(options(width)) : first
      try {
        await checkViewport(ctx, width, files, check)
        console.log(`✓ ${width}px`)
      } finally {
        await ctx.close()
      }
    }
  })
}

async function checkViewport(ctx, width, files, check) {
  const errors = []
  const calls = []
  let mock
  const setMock = handler => { mock = handler }
  ctx.setDefaultTimeout(5000)
  ctx.on('weberror', event => errors.push(event.error()))
  await ctx.routeWebSocket('**/*', socket => {
    errors.push(new Error('禁止 WebSocket 连接'))
    return socket.close()
  })
  await ctx.route('**/*', async route => {
    const request = route.request()
    const url = new URL(request.url())
    const method = request.method()
    try {
      assert(url.origin === origin, '禁止其他源')
      if (/^\/api(?:\/|$)/.test(url.pathname)) {
        const path = url.pathname
        calls.push({ method, path })
        const response = await mock?.({ method, path, url, request })
        assert(response, `未匹配 API: ${method} ${path}`)
        await route.fulfill(response)
      } else {
        const path = request.resourceType() === 'document' ? '/index.html' : url.pathname
        assert(method === 'GET' && files.has(path), `未匹配静态资源: ${path}`)
        await route.fulfill({ path: files.get(path) })
      }
    } catch (error) {
      errors.push(error)
      await route.abort().catch(() => {})
    }
  })
  const [page] = ctx.pages()
  const assertClean = () => { if (errors.length) throw errors[0] }
  const open = path => {
    assertClean()
    return page.goto(path)
  }
  const fit = async () => {
    assertClean()
    const overflow = await page.evaluate(() => {
      const root = document.documentElement
      return root.scrollWidth - root.clientWidth
    })
    assertClean()
    assert(overflow <= 0, `${width}px 页面横向溢出 ${overflow}px`)
  }
  try {
    await check({ page, ctx, width, open, setMock, calls, fit, assertClean })
    await fit()
  } catch (error) {
    if (!errors.includes(error)) errors.push(error)
  }
  // 即使当前格已失败，也要在关闭上下文前收齐已开始的异步处理。
  let timer
  try {
    await Promise.race([
      ctx.unrouteAll({ behavior: 'wait' }),
      new Promise((_, reject) => {
        timer = setTimeout(() => reject(new Error('等待请求处理结束超时')), 5000)
      }),
    ])
  } catch (error) {
    errors.push(error)
  } finally {
    clearTimeout(timer)
  }
  if (errors.length) throw new AggregateError(errors, `${width}px QA 失败`)
}
