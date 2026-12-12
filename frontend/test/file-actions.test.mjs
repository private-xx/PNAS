import assert from 'node:assert/strict'
import { after, before, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { createPinia, setActivePinia } from 'pinia'
import { effectScope } from 'vue'
import { createServer } from 'vite'

let vite, http, nodes
before(async () => {
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)),
    server: { middlewareMode: true, hmr: false, ws: false },
  })
  ;({ http } = await vite.ssrLoadModule('/src/api/http.ts'))
  nodes = await vite.ssrLoadModule('/src/api/nodes.ts')
  setActivePinia(createPinia())
  const { useSessionStore } = await vite.ssrLoadModule('/src/stores/session.ts')
  useSessionStore().csrf = 'csrf'
})
after(() => vite.close())

const actions = () => vite.ssrLoadModule('/src/components/fileBatch.ts')
const failure = status => ({ response: { status, data: { message: '操作冲突' } } })

test('cancelStopsOnlyPendingRows', async () => {
  const { runBatch } = await actions()
  const controller = new AbortController()
  const started = Promise.withResolvers()
  const pending = Promise.withResolvers()
  const calls = []
  const batch = runBatch(['a', 'b', 'c'], async id => {
    calls.push(id)
    if (id === 'b') {
      started.resolve()
      await pending.promise
    }
  }, controller.signal)
  await started.promise
  controller.abort()
  pending.reject(failure(409))
  const results = await batch
  assert.deepEqual(calls, ['a', 'b'])
  assert.deepEqual(results.map(row => row.id), ['a', 'b', 'c'])
  assert.deepEqual(results.map(row => row.status), ['success', 'failed', 'skipped'])
  assert.equal(results[1].reason, '操作冲突')
})

test('单项失败不重放成功项，也不阻止后续项', async () => {
  const { runBatch } = await actions()
  const calls = []
  const results = await runBatch(['1', '2', '3'], async id => {
    calls.push(id)
    if (id === '2') throw failure(409)
  }, new AbortController().signal)
  assert.deepEqual(calls, ['1', '2', '3'])
  assert.deepEqual(results.map(row => row.status), ['success', 'failed', 'success'])
})

test('keepsOriginalDeletionPrecision', async () => {
  const trashedAt = '2026-12-12T04:00:00.123456+08:00'
  http.defaults.adapter = async ({ method, url, params, headers }) => {
    assert.equal(method, 'delete')
    assert.equal(url, '/nodes/a/permanent')
    assert.deepEqual(params, { trashedAt })
    assert.equal(headers.get('X-CSRF'), 'csrf')
    return { status: 204 }
  }
  await nodes.purge('a', trashedAt)
})

test('移动复制仅带真实目标和显式名称，版本下载绑定文件及版本', async () => {
  const calls = []
  http.defaults.adapter = async ({ method, url, data }) => {
    calls.push([method, url, JSON.parse(data)])
    return { data: { id: 'dest' } }
  }
  await nodes.transfer('a', 'move', 'album')
  assert.deepEqual(await nodes.transfer('b', 'copy', 'home', '副本'), { id: 'dest' })
  assert.deepEqual(calls, [
    ['post', '/nodes/a/move', { destParentId: 'album' }],
    ['post', '/nodes/b/copy', { destParentId: 'home', name: '副本' }],
  ])
  assert.equal(nodes.versionContentUrl('b', 7), '/api/v1/nodes/b/versions/7/content')
})

test('staleRollbackReloads', async () => {
  const { useVersionHistory } = await actions()
  const scope = effectScope()
  const calls = []
  http.defaults.adapter = async ({ method, url, data }) => {
    calls.push([method, url, data && JSON.parse(data)])
    if (method === 'post') throw failure(409)
    return { data: [{ versionNo: 1 }, { versionNo: calls.length === 1 ? 3 : 4 }] }
  }
  const history = scope.run(() => useVersionHistory('file', assert.fail, assert.fail))
  await history.load()
  assert.equal(history.current.value, 3)
  await history.restore(3)
  await history.restore(1)
  assert.equal(history.current.value, 4)
  assert.match(history.notice.value, /重新确认/)
  assert.deepEqual(calls, [
    ['get', '/nodes/file/versions', undefined],
    ['post', '/nodes/file/versions/1/rollback', { expectedCurrentVersionNo: 3 }],
    ['get', '/nodes/file/versions', undefined],
  ])
  scope.stop()
})

test('关闭后忽略历史、回滚的迟到成功、失权和冲突，不再发请求', async () => {
  const { useVersionHistory } = await actions()
  for (const rollback of [false, true]) {
    for (const status of [200, 403, 404, 409]) {
      const scope = effectScope()
      const pending = Promise.withResolvers()
      const started = Promise.withResolvers()
      let requests = 0, effects = 0
      http.defaults.adapter = async () => {
        if (++requests === 1 && rollback) return { data: [{ versionNo: 1 }, { versionNo: 2 }] }
        started.resolve()
        return pending.promise
      }
      const history = scope.run(() => useVersionHistory('a', () => effects++, () => effects++))
      if (rollback) await history.load()
      const operation = rollback ? history.restore(1) : history.load()
      await started.promise
      scope.stop()
      if (status === 200) pending.resolve({ data: rollback ? { versionNo: 3 } : [{ versionNo: 4 }] })
      else pending.reject(failure(status))
      await operation
      assert.equal(requests, rollback ? 2 : 1)
      assert.equal(effects, 0)
      assert.equal(history.current.value, rollback ? 2 : undefined)
    }
  }
})

const files = ['a', 'b', 'c'].map(id => ({ id, name: `${id}.txt`, capabilities: ['COPY'] }))

test('同名冲突必须显式改名，只重试冲突项并固定目标', async () => {
  const { useFileBatch } = await actions()
  const calls = []
  http.defaults.adapter = async ({ url, data }) => {
    const body = JSON.parse(data)
    calls.push([url, body])
    if (url === '/nodes/b/copy' && !body.name) throw failure(409)
    return { data: {} }
  }
  const scope = effectScope()
  const batch = scope.run(() => useFileBatch(files, 'copy', assert.fail, () => {}))
  await batch.start(null)
  assert.deepEqual(calls, [])
  await batch.start('album')
  assert.deepEqual(batch.results.value.map(row => row.status), ['success', 'failed', 'success'])
  await batch.start('home')
  await batch.retry('a', '新文件')
  for (const name of ['', '  ', 'b.txt', '..', '.', 'a/b', 'a\\b', 'a\nb']) await batch.retry('b', name)
  assert.equal(calls.length, 3)
  await batch.retry('b', '新文件')
  assert.equal(calls.length, 4)
  assert.deepEqual(calls.at(-1), ['/nodes/b/copy', { destParentId: 'album', name: '新文件' }])
  assert.deepEqual(batch.results.value.map(row => row.status), ['success', 'success', 'success'])
  scope.stop()
})

test('批量执行中防重入，离开后不再提交或干扰新操作；当前失权即停止待处理项', async () => {
  const { useFileBatch } = await actions()
  for (const [disposed, status] of [[true, 200], [true, 403], [false, 404]]) {
    const scope = effectScope()
    const started = Promise.withResolvers(), pending = Promise.withResolvers()
    let requests = 0, lost = 0, changed = 0
    http.defaults.adapter = async () => {
      requests++
      started.resolve()
      return pending.promise
    }
    const batch = scope.run(() => useFileBatch(files, 'copy', () => lost++, () => changed++))
    const operation = batch.start('album')
    await started.promise
    const duplicate = batch.start('home')
    if (disposed) scope.stop()
    if (status === 200) pending.resolve({ data: {} })
    else pending.reject(failure(status))
    await Promise.all([operation, duplicate])
    assert.equal(requests, 1)
    assert.equal(lost, disposed ? 0 : 1)
    assert.equal(changed, 0)
    if (!disposed) assert.deepEqual(batch.results.value.map(row => row.status), ['failed', 'skipped', 'skipped'])
    scope.stop()
  }
})
