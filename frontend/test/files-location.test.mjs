import assert from 'node:assert/strict'
import { after, before, beforeEach, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { createPinia, setActivePinia } from 'pinia'
import { createServer } from 'vite'

let vite, http, useUploader, session
before(async () => {
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)),
    server: { middlewareMode: true, hmr: false, ws: false },
  })
  ;({ http } = await vite.ssrLoadModule('/src/api/http.ts'))
  ;({ useUploader } = await vite.ssrLoadModule('/src/components/ChunkUploader.ts'))
  setActivePinia(createPinia())
  const { useSessionStore } = await vite.ssrLoadModule('/src/stores/session.ts')
  session = useSessionStore()
  session.csrf = 'csrf'
})
beforeEach(() => {
  session.username = 'alice'
  const storage = new Map()
  globalThis.localStorage = { getItem: k => storage.get(k), setItem: (k, v) => storage.set(k, v) }
})
after(async () => {
  delete globalThis.localStorage
  await vite.close()
})

function failure(status, code = 'forbidden') {
  return Object.assign(new Error(code), { response: { status, data: { code } } })
}

const home = { id: 'private-root' }
const root = { id: 'album', name: '家庭相册', kind: 'DIR', parentId: null,
  ownerDisplayName: '甲', capabilities: ['READ', 'CREATE', 'UPLOAD'] }
const child = { ...root, id: 'trip', parentId: 'album', name: '旅行', capabilities: ['READ'] }

test('emptyHomeAndLateNavigation', async () => {
  const { useFileLocation } = await vite.ssrLoadModule('/src/components/useFileLocation.ts')
  const location = useFileLocation()
  const upload = useUploader(() => location.uploadParentId.value, () => {})
  const file = new File(['a'], '照片')
  const started = Promise.withResolvers(), completion = Promise.withResolvers()
  const listing = Promise.withResolvers(), requested = Promise.withResolvers()
  const requests = []
  http.defaults.adapter = async ({ url, params, data }) => {
    requests.push([url, params])
    if (url === '/nodes/home') return { data: home }
    if (url === '/uploads') {
      started.resolve(JSON.parse(data))
      return { data: { uploadId: 'upload' } }
    }
    if (url === '/uploads/upload/complete') return completion.promise
    if (url === '/nodes/shared-with-me') return { data: [root] }
    if (params?.parentId === root.id) {
      requested.resolve()
      return listing.promise
    }
    return { data: [] }
  }
  await upload.enqueue([file])
  assert.equal(upload.tasks.value.length, 0)
  await location.reload()
  assert.deepEqual(requests, [['/nodes/home', undefined], ['/nodes', { parentId: home.id }]])
  assert.equal(location.canCreate.value, true)
  const pending = upload.enqueue([file])
  assert.equal((await started.promise).destParentId, home.id)
  const [task] = upload.tasks.value
  await location.switchArea('shared')
  assert.equal(location.currentParentId.value, null)
  assert.equal(location.canCreate.value, false)
  await upload.enqueue([new File([], '不应入队')])
  assert.equal(upload.tasks.value.length, 1)
  const late = location.openDir(location.nodes.value[0])
  await requested.promise
  await location.switchArea('trash')
  assert.equal(location.uploadParentId.value, null)
  assert.deepEqual(requests.at(-1), ['/nodes', { trash: true }])
  listing.resolve({ data: [child] })
  await late
  assert.deepEqual(location.nodes.value, [])
  assert.equal(location.area.value, 'trash')
  assert.equal(task.parentId, home.id)
  completion.resolve({ data: {} })
  await pending
  assert.equal(task.status, 'done')
})

test('共享子目录携带入口，按能力写入，失权清空并退回虚拟入口', async () => {
  const { useFileLocation } = await vite.ssrLoadModule('/src/components/useFileLocation.ts')
  const location = useFileLocation()
  let revoked = false
  const visits = []
  http.defaults.adapter = async ({ url, params }) => {
    if (url === '/nodes/shared-with-me') return { data: revoked ? [] : [root] }
    visits.push(params)
    if (revoked) throw failure(403)
    return { data: params.parentId === root.id ? [child] : [{ id: 'secret' }] }
  }
  await location.switchArea('shared')
  await location.openDir(root)
  assert.equal(location.uploadParentId.value, root.id)
  await location.openDir(child)
  assert.deepEqual(visits, [{ parentId: 'album', shareRootId: 'album' }, { parentId: 'trip', shareRootId: 'album' }])
  assert.equal(location.nodes.value[0].id, 'secret')
  assert.equal(location.uploadParentId.value, null)
  assert.equal(location.canCreate.value, false)
  await location.goCrumb(-1)
  assert.equal(location.currentParentId.value, null)
  await location.openDir(root)
  revoked = true
  await location.reload()
  assert.equal(location.area.value, 'shared')
  assert.deepEqual(location.crumbs.value, [])
  assert.deepEqual(location.nodes.value, [])
  assert.equal(location.uploadParentId.value, null)
  assert.ok(location.error.value)
})

test('晚到的 home 和失权均不得改写新位置', async () => {
  const { useFileLocation } = await vite.ssrLoadModule('/src/components/useFileLocation.ts')
  const location = useFileLocation()
  const slowHome = Promise.withResolvers(), slowRoot = Promise.withResolvers()
  const visits = []
  http.defaults.adapter = async ({ url, params }) => {
    if (url === '/nodes/home') return slowHome.promise
    if (url === '/nodes/shared-with-me') return { data: [root] }
    visits.push(params)
    if (params.parentId) return slowRoot.promise
    return { data: [{ id: 'deleted' }] }
  }
  const first = location.reload()
  await location.switchArea('shared')
  slowHome.resolve({ data: home })
  await first
  assert.deepEqual(visits, [])
  assert.equal(location.nodes.value[0].id, 'album')
  const second = location.openDir(root)
  await location.switchArea('trash')
  slowRoot.reject(failure(404))
  await second
  assert.equal(location.nodes.value[0].id, 'deleted')
  assert.equal(location.area.value, 'trash')
  assert.equal(location.error.value, '')
})

test('零字节上传直接完成，不发送空块', async () => {
  const urls = []
  http.defaults.adapter = async ({ url }) => {
    urls.push(url)
    return { data: { uploadId: 'zero' } }
  }
  const upload = useUploader(() => 'dir', () => {})
  await upload.enqueue([new File([], '空文件')])
  assert.deepEqual(urls, ['/uploads', '/uploads/zero/complete'])
  assert.equal(upload.tasks.value[0].progress, 100)
  assert.equal(upload.tasks.value[0].status, 'done')
})

for (const status of [403, 409, 404, 400, '断网']) {
  test(`完成探测返回 ${status} 不得自动重建，重试仍使用原会话`, async () => {
    let starts = 0, probes = 0
    http.defaults.adapter = async ({ url }) => {
      if (url === '/uploads') return { data: { uploadId: `session${++starts}` } }
      if (url.endsWith('/complete')) {
        probes++
        throw status === '断网' ? new Error(status) : failure(status, '不可用')
      }
      throw failure(400, 'upload_session_invalid')
    }
    const upload = useUploader(() => 'shared', () => {})
    await upload.enqueue([new File(['a'], '文件')])
    const [task] = upload.tasks.value
    assert.equal(starts, 1)
    assert.equal(probes, 1)
    assert.equal(task.status, 'error')
    assert.equal(task.uploadId, 'session1')
    assert.equal(task.message, status === '断网' ? status : '不可用')
    await upload.retryTask(task.id)
    assert.equal(starts, 1)
    assert.equal(probes, 2)
  })
}

test('探测明确会话失效仅重建一次，期间取消不复活', async () => {
  for (const cancel of [false, true]) {
    const probe = Promise.withResolvers(), probing = Promise.withResolvers()
    let starts = 0
    http.defaults.adapter = async ({ url }) => {
      if (url === '/uploads') return { data: { uploadId: `id${++starts}` } }
      if (url.endsWith('/cancel')) return { data: {} }
      if (url === '/uploads/id1/complete') {
        probing.resolve()
        return probe.promise
      }
      throw failure(400, 'upload_session_invalid')
    }
    const upload = useUploader(() => 'album', () => {})
    const pending = upload.enqueue([new File(['a'], `文件${cancel}`)])
    await probing.promise
    const [task] = upload.tasks.value
    if (cancel) await upload.cancelTask(task.id)
    probe.reject(failure(400, 'upload_session_invalid'))
    await pending
    assert.equal(starts, cancel ? 1 : 2)
    assert.equal(task.status, cancel ? 'cancelled' : 'error')
    if (cancel) assert.equal(task.uploadId, 'id1')
  }
})

test('刷新重新取得共享根的写入能力，失败时不沿用旧授权', async () => {
  const { useFileLocation } = await vite.ssrLoadModule('/src/components/useFileLocation.ts')
  const location = useFileLocation()
  let current = root
  http.defaults.adapter = async ({ url }) => ({ data: url === '/nodes/shared-with-me' ? [current] : [] })
  await location.switchArea('shared')
  await location.openDir(root)
  current = { ...root, capabilities: ['READ', 'CREATE'] }
  await location.reload()
  assert.equal(location.uploadParentId.value, null)
  assert.equal(location.canCreate.value, true)
  http.defaults.adapter = async () => { throw failure(404) }
  await location.reload()
  assert.equal(location.canCreate.value, false)
  assert.equal(location.currentParentId.value, null)
  assert.deepEqual(location.crumbs.value, [])
})

test('并发创建会话不得覆盖其他任务的续传记录，刷新后探测仍绑定原会话', async () => {
  const first = new File([], '一'), second = new File([], '二')
  const starts = [], probes = []
  http.defaults.adapter = async ({ url, data }) => {
    if (url === '/uploads') {
      const { filename } = JSON.parse(data)
      starts.push(filename)
      return { data: { uploadId: filename } }
    }
    probes.push(url)
    throw failure(409, 'conflict')
  }
  await useUploader(() => 'album', () => {}).enqueue([first, second])
  await useUploader(() => 'album', () => {}).enqueue([first, second])
  // 两个清单摘要可按任意次序算完，但不能重建会话或漏探测其中一个结果。
  assert.deepEqual(starts.sort(), ['一', '二'])
  assert.deepEqual(probes.sort(), ['/uploads/一/complete', '/uploads/一/complete', '/uploads/二/complete', '/uploads/二/complete'])
})

for (const phase of ['开始', '分块']) {
  test(`${phase}请求在取消后才返回时不得恢复续传记录`, async () => {
    const pending = Promise.withResolvers(), reached = Promise.withResolvers()
    const calls = []
    http.defaults.adapter = async ({ url }) => {
      calls.push(url)
      if (url.endsWith('/cancel')) return { data: {} }
      if (phase === '分块' && url === '/uploads') return { data: { uploadId: 'old' } }
      reached.resolve()
      return pending.promise
    }
    const upload = useUploader(() => 'dir', () => {})
    const queue = upload.enqueue([new File(['a'], '文件')])
    await reached.promise
    const [task] = upload.tasks.value
    await upload.cancelTask(task.id)
    pending.resolve({ data: { uploadId: 'old' } })
    await queue
    assert.equal(task.status, 'cancelled')
    assert.deepEqual(JSON.parse(localStorage.getItem('pnas-upload-resume')), {})
    assert.equal(calls.at(-1), '/uploads/old/cancel')
    assert.ok(!calls.includes('/uploads/old/complete'))
  })
}

test('连续入队不重复领取等待中的任务，切换目录后仍按各自目标上传', async () => {
  const starts = [], finishes = []
  const busy = Promise.withResolvers()
  let parent = 'album'
  http.defaults.adapter = async ({ url, data }) => {
    if (url === '/uploads') {
      const { destParentId, filename } = JSON.parse(data)
      starts.push(`${destParentId}/${filename}`)
      await busy.promise
      return { data: { uploadId: filename } }
    }
    finishes.push(url)
    return { data: {} }
  }
  const upload = useUploader(() => parent, () => {})
  const first = upload.enqueue(['1','2','3','4'].map(name => new File([], name)))
  parent = 'home'
  const second = upload.enqueue([new File([], '5')])
  busy.resolve()
  await Promise.all([first, second])
  assert.equal(finishes.length, 5)
  assert.deepEqual(starts.sort(), ['album/1', 'album/2', 'album/3', 'album/4', 'home/5'])
})

for (const status of [200, 403, 404]) {
  test(`不同共享根进入同一目录，旧上传迟到的 ${status} 不刷新也不退出新视图`, async () => {
    const { useFileLocation } = await vite.ssrLoadModule('/src/components/useFileLocation.ts')
    const location = useFileLocation()
    const trip = { ...child, capabilities: ['READ', 'UPLOAD'] }
    const direct = { ...trip, parentId: null }
    const reached = Promise.withResolvers(), complete = Promise.withResolvers()
    const lists = [], targets = [], effects = []
    http.defaults.adapter = async ({ url, params, data }) => {
      if (url === '/uploads') {
        targets.push(JSON.parse(data).destParentId)
        return { data: { uploadId: 'old' } }
      }
      if (url === '/uploads/old/complete') {
        reached.resolve()
        return complete.promise
      }
      lists.push([url, params])
      if (url === '/nodes/shared-with-me') return { data: [root, direct] }
      if (params.parentId === 'album') return { data: [trip] }
      return { data: [{ id: `来自-${params.shareRootId}` }] }
    }
    const upload = useUploader(
      () => location.uploadParentId.value,
      () => effects.push(location.reload()),
      () => effects.push(location.backToEntry()),
      location.crumbs,
    )
    await location.switchArea('shared')
    await location.openDir(root)
    await location.openDir(trip)
    const pending = upload.enqueue([new File([], '旧任务')])
    await reached.promise
    await location.goCrumb(-1)
    await location.openDir(direct)
    assert.equal(location.currentParentId.value, 'trip')
    const listCount = lists.length
    if (status === 200) complete.resolve({ data: {} })
    else complete.reject(failure(status))
    await pending
    await Promise.all(effects)
    const [task] = upload.tasks.value
    assert.equal(task.status, status === 200 ? 'done' : 'error')
    assert.equal(task.parentId, 'trip')
    if (status !== 200) await upload.retryTask(task.id)
    assert.deepEqual(targets, ['trip'])
    assert.equal(location.shareRootId.value, 'trip')
    assert.equal(location.nodes.value[0].id, '来自-trip')
    assert.equal(lists.length, listCount)
    assert.equal(effects.length, 0)
  })
}

test('同视图并发完成均可刷新，先发的刷新晚到不覆盖末次结果', async () => {
  const { useFileLocation } = await vite.ssrLoadModule('/src/components/useFileLocation.ts')
  const location = useFileLocation()
  const firstRefresh = Promise.withResolvers(), secondComplete = Promise.withResolvers()
  const refreshing = Promise.withResolvers(), effects = []
  let reads = 0
  http.defaults.adapter = async ({ url, data }) => {
    if (url === '/uploads') return { data: { uploadId: JSON.parse(data).filename } }
    if (url === '/uploads/second/complete') return secondComplete.promise
    if (url === '/uploads/first/complete') return { data: {} }
    if (url === '/nodes/shared-with-me') return { data: [root] }
    if (++reads === 2) {
      refreshing.resolve()
      return firstRefresh.promise
    }
    return { data: [{ id: `列表${reads}` }] }
  }
  await location.switchArea('shared')
  await location.openDir(root)
  const upload = useUploader(
    () => location.uploadParentId.value,
    () => effects.push(location.reload()),
    undefined,
    location.crumbs,
  )
  const pending = upload.enqueue([new File([], 'first'), new File([], 'second')])
  await refreshing.promise
  secondComplete.resolve({ data: {} })
  await pending
  assert.equal(effects.length, 2)
  await effects[1]
  firstRefresh.resolve({ data: [{ id: '旧列表' }] })
  await effects[0]
  assert.equal(location.nodes.value[0].id, '列表3')
  assert.deepEqual(upload.tasks.value.map(task => task.status), ['done', 'done'])
})


for (const change of ['用户', '内容']) {
  test(`刷新后同名同大小同 mtime 文件换${change}不拼接，原会话仍能续传`, async () => {
    const requests = []
    let starts = 0, interrupted = true
    const file = value => new File([new Uint8Array(4 * 1024 * 1024).fill(value), 'z'], '相同', { lastModified: 10 })
    http.defaults.adapter = async ({ url }) => {
      requests.push(url)
      if (url === '/uploads') return { data: { uploadId: `id${++starts}` } }
      if (url.endsWith('/chunks/1') && interrupted) throw failure(403)
      return { data: {} }
    }
    const upload = bytes => useUploader(() => 'dir', () => {}).enqueue([file(bytes)])
    await upload(1)
    interrupted = false
    if (change === '用户') session.username = 'bob'
    await upload(change === '内容' ? 2 : 1)
    session.username = 'alice'
    await upload(1)
    assert.deepEqual(requests, [
      '/uploads', '/uploads/id1/chunks/0', '/uploads/id1/chunks/1',
      '/uploads', '/uploads/id2/chunks/0', '/uploads/id2/chunks/1', '/uploads/id2/complete',
      '/uploads/id1/chunks/1', '/uploads/id1/complete',
    ])
  })
}

test('不信任只有序号的旧进度；同名但内容不同的两个任务互不删除进度', async () => {
  localStorage.setItem('pnas-upload-resume', JSON.stringify({ 'dir:同名:1:10': { uploadId: 'old', sent: [0] } }))
  const commits = []
  let starts = 0
  http.defaults.adapter = async ({ url }) => {
    if (url === '/uploads') return { data: { uploadId: `new${++starts}` } }
    if (url.endsWith('/complete')) {
      commits.push(url)
      if (commits.length <= 2) throw failure(409)
    }
    return { data: {} }
  }
  const file = v => new File([v], '同名', { lastModified: 10 })
  const first = useUploader(() => 'dir', () => {})
  await first.enqueue([file('a'), file('b')])
  assert.equal(starts, 2)
  assert.equal(first.tasks.value.length, 2)
  await first.cancelTask(first.tasks.value[0].id)
  await useUploader(() => 'dir', () => {}).enqueue([file('b')])
  assert.equal(starts, 2)
  assert.equal(commits.at(-1), `/uploads/${first.tasks.value[1].uploadId}/complete`)
})

test('队列满时重选在途文件只提交一次；清理已完成项不丢判重，完成后可再次主动上传', async () => {
  const gates = new Map(['a', 'b', 'c'].map(name => [name, Promise.withResolvers()]))
  const full = Promise.withResolvers(), finished = Promise.withResolvers()
  const starts = [], commits = []
  http.defaults.adapter = async ({ url, data }) => {
    if (url === '/uploads') {
      const { filename } = JSON.parse(data)
      starts.push(filename)
      return { data: { uploadId: `${filename}-${starts.length}` } }
    }
    if (url.endsWith('/complete')) {
      const name = url.split('/')[2].split('-')[0]
      commits.push(name)
      if (commits.length === 3) full.resolve()
      await gates.get(name).promise
    }
    return { data: {} }
  }
  const file = name => new File([name], name, { lastModified: 10 })
  const upload = useUploader(() => 'dir', () => {
    upload.clearFinished()
    finished.resolve()
  })
  const original = upload.enqueue(['a', 'b', 'c'].map(file))
  await full.promise
  const duplicate = upload.enqueue([file('a')]) // 另一个 File 对象，入队时 a 尚未提交成功
  gates.get('a').resolve()
  await finished.promise
  gates.get('b').resolve()
  gates.get('c').resolve()
  await Promise.all([original, duplicate])
  assert.deepEqual(starts.sort(), ['a', 'b', 'c'])
  assert.deepEqual(commits.sort(), ['a', 'b', 'c'])
  assert.equal(upload.tasks.value.length, 0)
  await upload.enqueue([file('a')])
  assert.deepEqual(commits, ['a', 'b', 'c', 'a'])
})
