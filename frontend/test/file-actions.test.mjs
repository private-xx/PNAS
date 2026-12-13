import assert from 'node:assert/strict'
import { after, before, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { createPinia, setActivePinia } from 'pinia'
import { createSSRApp, effectScope } from 'vue'
import { renderToString } from 'vue/server-renderer'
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
const failure = (status, code = 'conflict') => ({ response: { status, data: { code, message: '操作冲突' } } })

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

test('批量操作执行中不能直接关闭，取消余项仍刷新已成功项并展示结果', async () => {
  const { default: Dialog } = await vite.ssrLoadModule('/src/components/TransferDialog.vue')
  const started = Promise.withResolvers(), pending = Promise.withResolvers(), changed = Promise.withResolvers()
  let calls = 0, closed = 0, footer, requestClose
  http.defaults.adapter = async () => { calls++; started.resolve(); return pending.promise }
  const app = createSSRApp(Dialog, {
    rows: files, op: 'trash', sourceArea: 'home', sourcePath: [],
    onClose: () => closed++, onChanged: changed.resolve,
  })
  // 仅替换控件，实际调用弹窗绑定的确认、关闭和取消回调。
  for (const name of ['el-tag', 'el-input', 'el-button', 'el-button-group', 'el-alert']) app.component(name, () => null)
  app.component('el-dialog', {
    props: ['beforeClose'],
    setup(props, { slots }) {
      requestClose = props.beforeClose
      footer = () => slots.footer().flatMap(v => Array.isArray(v.children) ? v.children : v)
      return () => null
    },
  })
  await renderToString(app)
  footer().find(v => v.props.type === 'danger').props.onClick()
  await started.promise
  requestClose()
  assert.equal(closed, 0)
  footer()[0].props.onClick()
  pending.resolve({ data: {} })
  await changed.promise
  assert.equal(calls, 1)
  requestClose()
  assert.equal(closed, 1)
})

test('同名冲突必须显式改名，只重试冲突项并固定目标', async () => {
  const { useFileBatch } = await actions()
  const calls = []
  http.defaults.adapter = async ({ url, data }) => {
    const body = JSON.parse(data)
    calls.push([url, body])
    if (url === '/nodes/b/copy' && !body.name) throw failure(409, 'name_conflict')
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

test('权属或版本冲突不提示改名，并清除上一次同名错误的重试入口', async () => {
  const { useFileBatch } = await actions()
  for (const op of ['move', 'copy']) {
    const scope = effectScope()
    const batch = scope.run(() => useFileBatch(files.slice(0, 2), op, assert.fail, assert.fail))
    http.defaults.adapter = async ({ url, data }) => {
      if (url === `/nodes/a/${op}` && !JSON.parse(data).name) throw failure(409, 'name_conflict')
      throw failure(409)
    }
    await batch.start('album')
    assert.equal(batch.canRetry('a', '新名'), true)
    assert.equal(batch.canRetry('b', '新名'), false)
    await batch.retry('a', '新名')
    assert.equal(batch.canRetry('a', '又一新名'), false)
    assert.equal(batch.results.value[0].reason, '操作冲突')
    scope.stop()
  }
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

const directory = id => ({ id, name: '同名目录', kind: 'DIR', capabilities: ['READ', 'CREATE'] })
const album = directory('album'), trip = directory('trip'), other = directory('other')

async function targetFixture(t) {
  const { useTransferTarget } = await actions()
  const scope = effectScope()
  t.after(() => scope.stop())
  let lost = 0
  const target = scope.run(() => useTransferTarget({
    op: 'copy', rows: files, sourceArea: 'shared', sourcePath: [album, trip],
  }, () => lost++))
  return { target, losses: () => lost, scope }
}

test('目标浏览：当前共享目录或其祖先失权时通知源视图退出', async t => {
  for (const [path, status] of [[[album, trip], 403], [[album], 404]]) {
    const { target, losses } = await targetFixture(t)
    http.defaults.adapter = async () => { throw failure(status) }
    await target.browse('shared', path)
    assert.equal(losses(), 1)
    assert.equal(target.destination.value, null)
    assert.deepEqual(target.crumbs.value, [])
  }
})

test('目标浏览：按实际请求的父级判断撤权，入口或父列表缺少源路径时停止后续请求', async t => {
  for (const [path, refresh, status] of [
    [[album, trip], true, 200], [[album], true, 200], [[album], false, 200],
    [[album, other], true, 403],
  ]) {
    const { target, losses } = await targetFixture(t)
    const calls = []
    http.defaults.adapter = async ({ url, params }) => {
      calls.push(params?.parentId ?? url)
      if (status !== 200) throw failure(status)
      return { data: [other] }
    }
    await target.browse('shared', path, refresh)
    assert.equal(losses(), 1)
    assert.deepEqual(calls, [path.length === 1 && refresh ? '/nodes/shared-with-me' : 'album'])
    assert.equal(target.destination.value, null)
  }
})

test('目标浏览：无关目标、不同入口的同一节点、仅目标消失或非失权错误均保留源视图', async t => {
  const { target, losses } = await targetFixture(t)
  http.defaults.adapter = async () => { throw failure(403) }
  for (const path of [[other], [album, other], [trip], [album, trip, other]]) {
    await target.browse('shared', path)
    assert.equal(losses(), 0)
    assert.match(target.error.value, /不可用/)
  }
  await target.browse('home')
  http.defaults.adapter = async () => ({ data: [trip] })
  await target.browse('shared', [album, other], true)
  assert.match(target.error.value, /不可用/)
  http.defaults.adapter = async () => { throw failure(500) }
  await target.browse('shared', [album])
  assert.equal(losses(), 0)
})

test('目标浏览：切换或关闭之后，旧失权及旧父列表缺项不能清理源路径', async t => {
  for (const closed of [false, true]) {
    for (const refresh of [false, true]) {
      const { target, losses, scope } = await targetFixture(t)
      const started = Promise.withResolvers(), pending = Promise.withResolvers()
      http.defaults.adapter = async ({ params }) => {
        if (params?.parentId === 'other') return { data: [] }
        started.resolve()
        return pending.promise
      }
      const old = target.browse('shared', [album, trip], refresh)
      await started.promise
      if (closed) scope.stop()
      else await target.browse('shared', [other])
      if (refresh) pending.resolve({ data: [] })
      else pending.reject(failure(404))
      await old
      assert.equal(losses(), 0)
      if (!closed) assert.equal(target.destination.value, other.id)
    }
  }
})

test('代次已切换但组件尚未卸载，停止批次和后续请求，不发布旧结果', async t => {
  const { useSessionStore } = await vite.ssrLoadModule('/src/stores/session.ts')
  const { useFileBatch, useVersionHistory, useTransferTarget } = await actions()
  const session = useSessionStore()
  for (const kind of ['batch', 'version', 'target']) {
    const scope = effectScope()
    t.after(() => scope.stop())
    const pending = Promise.withResolvers()
    const calls = [], events = []
    const notify = () => events.push(kind)
    http.defaults.adapter = async config => {
      calls.push(config.url)
      if (kind === 'version' && calls.length === 1) return { data: [{ versionNo: 2 }, { versionNo: 1 }] }
      return pending.promise
    }
    const batch = scope.run(() => useFileBatch(files, 'trash', notify, notify))
    const history = scope.run(() => useVersionHistory('a', notify, notify))
    const target = scope.run(() => useTransferTarget({ rows: files, op: 'copy', sourcePath: [], sourceArea: 'home' }, notify))
    if (kind === 'version') await history.load()
    const operation = kind === 'batch' ? batch.start(null) : kind === 'version' ? history.restore(1) : target.browse('home')
    const before = [...calls]
    assert(before.length)
    session.clear()
    session.csrf = 'csrf'
    if (kind === 'version') pending.reject(failure(409))
    else pending.resolve({ data: { id: 'home' } })
    await operation
    assert.deepEqual(calls, before, kind)
    assert.deepEqual(events, [])
    assert.deepEqual(batch.results.value, [])
    assert.equal(history.notice.value, '')
    assert.equal(target.destination.value, null)
    scope.stop()
  }
})
