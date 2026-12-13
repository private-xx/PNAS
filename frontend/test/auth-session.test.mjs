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

test('切号隔离迟到的成功、401 和会话探测；当前会话 401 仍清理并跳转', async (t) => {
  const vite = await createViteServer({
    root: fileURLToPath(new URL('..', import.meta.url)),
    server: { middlewareMode: true, hmr: false, ws: false },
  })
  t.after(() => vite.close())
  const { http } = await vite.ssrLoadModule('/src/api/http.ts')
  const { useSessionStore } = await vite.ssrLoadModule('/src/stores/session.ts')
  setActivePinia(createPinia())
  const session = useSessionStore()
  const location = { pathname: '/media', href: '/media' }
  globalThis.document = { cookie: '' }
  globalThis.window = { location }
  t.after(() => {
    delete globalThis.document
    delete globalThis.window
  })

  const late = Promise.withResolvers()
  const probe = Promise.withResolvers()
  let user = 'first'
  http.defaults.adapter = async config => {
    const response = { config, status: 200, headers: {} }
    if (config.url === '/auth/login') return { ...response, headers: { 'x-csrf-token': user } }
    if (config.url === '/auth/session') {
      const username = user
      if (username === 'first') await probe.promise
      return { ...response, data: { username, role: 'USER', displayName: '' } }
    }
    await late.promise
    if (config.url === '/success') return { ...response, data: 'old' }
    throw Object.assign(new Error('unauthorized'), { config, response: { ...response, status: 401 } })
  }
  session.username = user
  const old401 = http.get('/expired')
  const oldSuccess = http.get('/success').then(() => 'returned', () => 'ignored')
  const oldRefresh = session.refresh()
  await Promise.resolve()
  user = 'second'
  await session.login(user, 'test-only')
  late.resolve()
  await assert.rejects(old401)
  assert.equal(location.href, '/media', '旧请求 401 不能把新用户踢回登录页')
  assert.equal(await oldSuccess, 'ignored')
  probe.resolve()
  assert.equal(await oldRefresh, false)
  assert.equal(session.username, user)
  assert.equal(session.csrf, user)
  await assert.rejects(http.get('/expired'))
  assert.equal(location.href, '/login')
  assert.equal(session.username, '')
  assert.equal(session.csrf, '')
})

test('登录中不能探测到旧用户，登录后身份不符不能进入框架', async (t) => {
  const vite = await createViteServer({
    root: fileURLToPath(new URL('..', import.meta.url)),
    server: { middlewareMode: true, hmr: false, ws: false },
  })
  t.after(() => vite.close())
  const { http } = await vite.ssrLoadModule('/src/api/http.ts')
  const { useSessionStore } = await vite.ssrLoadModule('/src/stores/session.ts')
  setActivePinia(createPinia())
  globalThis.document = { cookie: '' }
  t.after(() => { delete globalThis.document })
  const wait = Promise.withResolvers()
  http.defaults.adapter = async config => {
    if (config.url === '/auth/login') await wait.promise
    return { config, status: 200, headers: {}, data: { username: 'old', displayName: '', role: 'ADMIN' } }
  }
  const session = useSessionStore()
  const login = session.login('new', 'test-only')
  assert.equal(await session.refresh(), false, '路由探测不得在新登录期间恢复旧 Cookie 身份')
  assert.equal(session.isAdmin, false)
  wait.resolve()
  await assert.rejects(login, /无法读取会话信息/)
  assert.equal(session.isLoggedIn, false)
  assert.equal(session.isAdmin, false)
})
