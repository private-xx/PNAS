import assert from 'node:assert/strict'
import { readdir } from 'node:fs/promises'
import { join, relative } from 'node:path'
import { fileURLToPath } from 'node:url'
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

export async function run(check, widths = [1440, 390]) {
  const files = await staticFiles()
  const browser = await chromium.launch({ channel: 'chrome', args: ['--host-resolver-rules=MAP * ~NOTFOUND'] })
  try {
    for (const width of widths) {
      const ctx = await browser.newContext({
        viewport: { width, height: width > 740 ? 900 : 844 },
        baseURL: origin, serviceWorkers: 'block', offline: true,
      })
      try {
        await checkViewport(ctx, width, files, check)
        console.log(`✓ ${width}px`)
      } finally {
        await ctx.close()
      }
    }
  } finally {
    await browser.close()
  }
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
  const page = await ctx.newPage()
  const open = path => page.goto(path)
  const fit = async () => {
    const overflow = await page.evaluate(() => {
      const root = document.documentElement
      return root.scrollWidth - root.clientWidth
    })
    assert(overflow <= 0, `${width}px 页面横向溢出 ${overflow}px`)
  }
  try {
    await check({ page, ctx, width, open, setMock, calls, fit })
    await fit()
    // 在关闭上下文前收齐已开始的异步处理，避免漏报迟到的桩错误。
    let timer
    try {
      await Promise.race([
        ctx.unrouteAll({ behavior: 'wait' }),
        new Promise((_, reject) => {
          timer = setTimeout(() => reject(new Error('等待请求处理结束超时')), 5000)
        }),
      ])
    } finally {
      clearTimeout(timer)
    }
  } catch (error) {
    errors.push(error)
  }
  if (errors.length) throw new AggregateError(errors, `${width}px QA 失败`)
}
