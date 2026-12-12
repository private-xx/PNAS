import assert from 'node:assert/strict'
import { once } from 'node:events'
import { createServer } from 'node:http'
import { test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { createPinia, setActivePinia } from 'pinia'
import { createServer as createViteServer } from 'vite'

test('匿名会话探测把登录导航交给路由守卫', async (t) => {
  const api = createServer((_request, response) => {
    response.writeHead(401, { 'Content-Type': 'application/json' })
    response.end('{"code":"unauthorized"}')
  }).listen(0, '127.0.0.1')
  t.after(() => new Promise((resolve) => api.close(resolve)))
  await once(api, 'listening')

  const vite = await createViteServer({
    root: fileURLToPath(new URL('..', import.meta.url)),
    server: { middlewareMode: true, hmr: false },
  })
  t.after(() => vite.close())
  const { http } = await vite.ssrLoadModule('/src/api/http.ts')
  const { fetchSession } = await vite.ssrLoadModule('/src/api/auth.ts')
  http.defaults.baseURL = `http://127.0.0.1:${api.address().port}/api/v1`

  setActivePinia(createPinia())
  const location = { pathname: '/security', href: '/security' }
  globalThis.document = { cookie: '' }
  globalThis.window = { location }
  t.after(() => {
    delete globalThis.document
    delete globalThis.window
  })

  assert.equal(await fetchSession(), null)
  assert.equal(location.href, '/security')
  await assert.rejects(http.get('/users'), { status: 401 })
  assert.equal(location.href, '/login')
})
