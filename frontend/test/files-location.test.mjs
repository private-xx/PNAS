import assert from 'node:assert/strict'
import { after, before, beforeEach, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { createPinia, setActivePinia } from 'pinia'
import { watch } from 'vue'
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

async function directoryTree() {
  const { useFileLocation } = await vite.ssrLoadModule('/src/components/useFileLocation.ts')
  const location = useFileLocation()
  const visits = []
  const tree = {
    home, [home.id]: [{ ...root, parentId: home.id }], shared: [root],
    [root.id]: [child], [child.id]: [{ id: 'leaf', name: '目录内容' }], trash: [{ id: 'deleted' }],
  }
  http.defaults.adapter = async ({ url, params }) => {
    const key = url === '/nodes/home' ? 'home' : url === '/nodes/shared-with-me' ? 'shared'
      : params.trash ? 'trash' : params.parentId
    visits.push([key, params?.shareRootId])
    const data = tree[key]
    if (data instanceof Error) throw data
    return { data: await data }
  }
  await location.reload()
  return { location, tree, visits }
}

test('前进后退从对应入口逐层读取 ID，重新取得每级名称和授权', async () => {
  const { location: l, visits, tree } = await directoryTree()
  await l.openDir(root)
  await l.openDir(child)
  await l.switchArea('shared')
  await l.openDir(root)
  await l.openDir(child)
  await l.switchArea('trash')
  visits.length = 0
  tree.shared = [{ ...root, name: '入口新名' }]
  tree.album = [{ ...child, name: '子级新名', capabilities: ['READ', 'UPLOAD'] }]
  await l.back()
  assert.deepEqual(visits, [['shared', undefined], ['album', 'album'], ['trip', 'album']])
  assert.deepEqual(l.crumbs.value.map(c => c.name), ['入口新名', '子级新名'])
  assert.equal(l.uploadParentId.value, child.id)
  await l.forward()
  assert.equal(l.nodes.value[0].id, 'deleted')
  assert.equal(l.canForward.value, false)
  for (let i = 0; i < 3; i++) await l.back()
  visits.length = 0
  await l.back()
  assert.deepEqual(visits, [['home', undefined], [home.id, undefined], ['album', undefined], ['trip', undefined]])
  assert.equal(l.shareRootId.value, undefined)
  assert.equal(l.area.value, 'home')
})

for (const [reason, replacement] of [
  ['同名替换', [{ ...root, id: 'other' }]], ['失去 READ', [{ ...root, capabilities: ['CREATE'] }]],
  ['变为文件', [{ ...root, kind: 'FILE' }]], ['403', failure(403)], ['404', failure(404)],
]) {
  test(`共享根${reason}：不能直达后代，退回入口并删除关联历史`, async () => {
    const { location: l, visits, tree } = await directoryTree()
    await l.switchArea('shared')
    await l.openDir(root)
    await l.openDir(child)
    await l.switchArea('trash')
    tree.shared = replacement
    visits.length = 0
    await l.back()
    assert.equal(l.area.value, 'shared')
    assert.ok(l.error.value)
    assert.deepEqual(l.crumbs.value, [])
    assert.equal(l.uploadParentId.value, null)
    assert.ok(!l.nodes.value.some(n => n.id === 'leaf'))
    assert.ok(visits.every(([key]) => key === 'shared'))
    tree.shared = [root]
    await l.back()
    assert.equal(l.area.value, 'home', '不再重放失效的根及其后代，保留无关历史')
    assert.equal(l.canBack.value, false)
  })
}

test('重载时祖先失权立即销毁旧视图；批处理回调同步换路径且不再二次清空结果', async () => {
  const { location: l, tree } = await directoryTree()
  await l.switchArea('shared')
  await l.openDir(root)
  await l.openDir(child)
  const view = l.crumbs.value
  await l.reload()
  assert.equal(l.crumbs.value, view)
  tree.shared = []
  await l.reload()
  assert.notEqual(l.crumbs.value, view)
  assert.deepEqual(l.crumbs.value, [])
  assert.deepEqual(l.nodes.value, [])
  tree.shared = [root]
  await l.switchArea('shared')
  await l.openDir(root)
  const returning = l.backToEntry()
  const entry = l.crumbs.value
  assert.deepEqual(entry, [])
  await returning
  assert.equal(l.crumbs.value, entry)
  await l.back()
  assert.equal(l.area.value, 'home')
})

test('网络错误不移动历史游标，重试后可前进；后退后另开分支截断前进', async () => {
  const { location: l, tree } = await directoryTree()
  await l.openDir(root)
  await l.switchArea('trash')
  tree.album = failure(503, '暂不可用')
  await l.back()
  assert.match(l.error.value, /暂不可用/)
  assert.equal(l.canForward.value, false)
  assert.equal(l.canBack.value, true)
  tree.album = [child]
  await l.back()
  assert.equal(l.current.value.id, root.id)
  assert.equal(l.canForward.value, true)
  await l.openDir(child)
  assert.equal(l.canForward.value, false)
  await l.forward()
  assert.equal(l.current.value.id, child.id)
})

test('慢历史请求被区域命令取代后，不继续读取下一级，也不覆盖历史', async () => {
  const { location: l, tree, visits } = await directoryTree()
  await l.openDir(root)
  await l.switchArea('trash')
  const slow = Promise.withResolvers()
  tree[home.id] = slow.promise
  const pending = l.back()
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(visits.at(-1)[0], home.id)
  await l.switchArea('shared')
  slow.resolve([root])
  await pending
  assert.equal(visits.at(-1)[0], 'shared')
  assert.equal(l.area.value, 'shared')
  await l.back()
  assert.equal(l.area.value, 'trash')
})

test('重复区域命令回根不堆叠，手机上级沿路径而非上次访问位置', async () => {
  const { location: l } = await directoryTree()
  await l.switchArea('shared')
  await l.openDir(root)
  await l.openDir(child)
  await l.switchArea('shared')
  await l.switchArea('shared')
  assert.deepEqual(l.crumbs.value, [])
  await l.back()
  assert.equal(l.current.value.id, child.id)
  await l.goCrumb(l.crumbs.value.length - 2)
  assert.equal(l.current.value.id, root.id)
  await l.goCrumb(-1)
  assert.equal(l.currentParentId.value, null)
  assert.equal(l.area.value, 'shared')
})

test('子目录失权不影响另一共享根的同 ID 目录；入口重试成功前不切换历史游标', async () => {
  const { location: l, tree } = await directoryTree()
  const direct = { ...child, parentId: null, name: '独立共享' }
  tree.shared = [root, direct]
  await l.switchArea('shared')
  await l.openDir(root)
  await l.openDir(child)
  await l.switchArea('shared')
  await l.openDir(direct)
  await l.back()
  tree.album = [{ ...child, capabilities: [] }]
  await l.back()
  assert.ok(l.error.value)
  assert.equal(l.current.value, undefined)
  assert.equal(l.uploadParentId.value, null)
  await l.forward()
  assert.equal(l.shareRootId.value, child.id)
  assert.equal(l.current.value.name, '独立共享')
  tree.shared = failure(503, '服务繁忙')
  await l.back()
  assert.equal(l.canForward.value, false)
  assert.equal(l.area.value, 'shared')
  assert.equal(l.current.value.name, '独立共享')
  tree.shared = [direct]
  await l.reload()
  assert.equal(l.current.value, undefined)
  assert.equal(l.canForward.value, true)
  assert.equal(l.error.value, '')
})

test('历史重验途中切换会话，不继续发送下一层请求', async () => {
  const { location: l, tree, visits } = await directoryTree()
  await l.openDir(root)
  await l.switchArea('trash')
  const slow = Promise.withResolvers()
  tree[home.id] = slow.promise
  const pending = l.back()
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(visits.at(-1)[0], home.id)
  session.generation++
  slow.resolve([root])
  await pending
  assert.equal(visits.at(-1)[0], home.id)
  assert.equal(l.area.value, 'trash')
  assert.equal(l.canForward.value, false)
})

test('后退遭拒且回退入口断网，不提前把原位置放进前进栈', async () => {
  const { location: l, tree } = await directoryTree()
  await l.switchArea('shared')
  await l.openDir(root)
  await l.switchArea('trash')
  let reads = 0
  Object.defineProperty(tree, 'shared', { get: () => ++reads === 2 ? failure(503) : [root] })
  tree.album = failure(403)
  await l.back()
  assert.deepEqual(l.crumbs.value, [])
  assert.equal(l.canForward.value, false)
  await l.reload()
  assert.equal(l.area.value, 'shared')
  assert.equal(l.canForward.value, true)
  assert.equal(l.error.value, '')
  await l.forward()
  assert.equal(l.area.value, 'trash')
})

test('当前共享入口失权后，后退到本人根不再能前进到无权入口', async () => {
  const { location: l, tree } = await directoryTree()
  await l.switchArea('shared')
  await l.openDir(root)
  tree.shared = failure(403)
  await l.reload()
  assert.ok(l.canBack.value)
  await l.back()
  assert.equal(l.area.value, 'home')
  assert.equal(l.canForward.value, false)
})

test('当前区域失权，仍能前进到不相关的位置且不重放失效入口', async () => {
  const { location: l, tree } = await directoryTree()
  await l.switchArea('shared')
  await l.switchArea('trash')
  await l.back()
  tree.shared = failure(404)
  await l.reload()
  await l.forward()
  assert.equal(l.area.value, 'trash')
  await l.back()
  assert.equal(l.area.value, 'home')
})

const resumes = () => Object.values(JSON.parse(localStorage.getItem('pnas-upload-resume') ?? '{}'))
const sample = () => new File(['内容'], '资料.txt', { lastModified: 10 })

// 阻塞指定的一次读块：第一次是清单指纹，第二次是 PUT 前的校验和。
function pauseRead(file, at) {
  const reached = Promise.withResolvers(), release = Promise.withResolvers()
  const slice = file.slice.bind(file)
  let reads = 0
  file.slice = (...args) => {
    const blob = slice(...args)
    if (++reads === at) {
      const read = blob.arrayBuffer.bind(blob)
      blob.arrayBuffer = async () => {
        reached.resolve()
        await release.promise
        return read()
      }
    }
    return blob
  }
  return { reached: reached.promise, release: release.resolve }
}

test('指纹中断同步关闭队列，不再领取等待项或后续入队，重复中断不空转', async () => {
  const calls = [], files = ['a', 'b', 'c', 'd', 'e'].map(n => new File([n], n))
  const gates = files.slice(0, 3).map(file => pauseRead(file, 1))
  http.defaults.adapter = async ({ url }) => { calls.push(url); return { data: { uploadId: 'unexpected' } } }
  const upload = useUploader(() => 'dir', () => {})
  const queue = upload.enqueue(files)
  await Promise.all(gates.map(g => g.reached))
  assert.deepEqual(upload.tasks.value.map(t => t.status), ['uploading', 'uploading', 'uploading', 'pending', 'pending'])
  const pending = upload.hasPending.value
  const stopped = upload.interrupt()
  gates.forEach(g => g.release())
  await Promise.all([queue, stopped, upload.interrupt(), upload.enqueue([sample()])])
  assert.deepEqual(calls, [])
  assert.equal(pending, true)
  assert.equal(upload.hasPending.value, false)
})

for (const at of [1, 2]) {
  test(`同名重登隔离第 ${at} 次读块、排队项与旧队列操作`, async () => {
    const calls = [], effects = []
    const files = ['a', 'b', 'c', 'd'].map(n => new File([n], n))
    const gates = files.slice(0, 3).map(file => pauseRead(file, at))
    http.defaults.adapter = async ({ url, data }) => {
      calls.push(url)
      return { data: url === '/uploads' ? { uploadId: JSON.parse(data).filename } : {} }
    }
    const upload = useUploader(() => 'dir', id => effects.push(id), id => effects.push(id))
    const queue = upload.enqueue(files)
    await Promise.all(gates.map(g => g.reached))
    const before = calls.slice()
    session.generation++
    gates.forEach(g => g.release())
    await queue
    await upload.retryTask(upload.tasks.value[0].id)
    await upload.cancelTask(upload.tasks.value[0].id)
    await upload.enqueue([sample()])
    assert.deepEqual(calls, before)
    assert.deepEqual(effects, [])
    assert.equal(upload.hasPending.value, false)
  })
}

for (const phase of ['开始', 'PUT 前校验', '分块', '分块失效', '断网']) {
  test(`${phase}期间中断不重发、不探测、不取消，新实例重选从已确认位置续传`, async () => {
    const calls = [], reached = Promise.withResolvers(), release = Promise.withResolvers()
    const file = sample()
    const read = phase === 'PUT 前校验' && pauseRead(file, 2)
    let blocked = true
    http.defaults.adapter = async ({ url }) => {
      calls.push(url)
      if (blocked && (phase === '开始' ? url === '/uploads' : url.endsWith('/chunks/0'))) {
        reached.resolve()
        await release.promise
        if (phase === '分块失效') throw failure(400, 'upload_session_invalid')
        if (phase === '断网') throw new Error('断网')
      }
      return { data: { uploadId: 'one' } }
    }
    const upload = useUploader(() => 'dir', () => {})
    const queue = upload.enqueue([file])
    await (read ? read.reached : reached.promise)
    const stopped = upload.interrupt()
    read && read.release()
    release.resolve()
    await Promise.all([queue, stopped])
    const sent = phase !== '开始' && !read
    const put = '/uploads/one/chunks/0'
    assert.deepEqual(calls, sent ? ['/uploads', put] : ['/uploads'])
    const next = phase === '分块' ? 1 : 0
    assert.deepEqual(resumes(), [{ uploadId: 'one', next }])
    assert.equal(upload.hasPending.value, false)
    blocked = false
    calls.length = 0
    await useUploader(() => 'dir', () => {}).enqueue([sample()])
    assert.deepEqual(calls, [...(next ? [] : [put]), '/uploads/one/complete'])
    assert.deepEqual(resumes(), [])
  })
}

for (const result of ['成功', '会话失效', '取消', '同名重登', '探测成功']) {
  test(`已发完成请求在中断后返回：${result}，只结算一次且不重建`, async () => {
    const calls = [], effects = [], reached = Promise.withResolvers(), reply = Promise.withResolvers()
    http.defaults.adapter = async ({ url }) => {
      calls.push(url)
      if (url.endsWith('/complete')) {
        reached.resolve()
        return reply.promise
      }
      if (result === '探测成功' && url.endsWith('/chunks/0')) throw failure(400, 'upload_session_invalid')
      return { data: { uploadId: 'one' } }
    }
    const upload = useUploader(() => 'dir', () => effects.push('完成'), () => effects.push('失败'))
    const queue = upload.enqueue([sample()])
    await reached.promise
    const [task] = upload.tasks.value
    if (result === '取消') await upload.cancelTask(task.id)
    if (result === '同名重登') session.generation++
    const stopped = upload.interrupt()
    if (result === '会话失效') reply.reject(failure(400, 'upload_session_invalid'))
    else reply.resolve({ data: {} })
    await Promise.all([stopped, queue])
    await upload.retryTask(task.id)
    assert.deepEqual(calls, ['/uploads', '/uploads/one/chunks/0', '/uploads/one/complete',
      ...(result === '取消' ? ['/uploads/one/cancel'] : [])])
    const done = result.endsWith('成功')
    assert.equal(task.status === 'done', done)
    if (result === '取消') assert.equal(task.status, 'cancelled')
    if (result === '会话失效') assert.equal(task.status, 'error')
    assert.deepEqual(effects, done ? ['完成'] : result === '会话失效' ? ['失败'] : [])
    assert.equal(resumes().length, done || result === '取消' ? 0 : 1)
    assert.equal(upload.hasPending.value, false)
  })
}

test('并发中断分别收尾创建、分块和完成，不把迟到的创建错误传给新页面', async () => {
  const gate = Promise.withResolvers(), ready = Promise.withResolvers()
  const calls = [], effects = []
  let held = 0
  http.defaults.adapter = async ({ url, data }) => {
    const id = url === '/uploads' ? JSON.parse(data).filename : url.split('/')[2]
    calls.push(`${id}:${url}`)
    if (url === '/uploads' && id !== 'start') return { data: { uploadId: id } }
    if (++held === 3) ready.resolve()
    await gate.promise
    if (id === 'start') throw failure(403)
    return { data: {} }
  }
  const upload = useUploader(() => 'dir', () => effects.push('完成'), () => effects.push('失权'))
  const queue = upload.enqueue([new File([], 'start'), new File(['a'], 'put'), new File([], 'commit'), sample()])
  await ready.promise
  const before = calls.slice()
  const stopped = upload.interrupt()
  gate.resolve()
  await Promise.all([queue, stopped])
  assert.deepEqual(calls, before)
  assert.deepEqual(effects, ['完成'])
  assert.deepEqual(resumes(), [{ uploadId: 'put', next: 1 }])
  assert.equal(upload.hasPending.value, false)
})

async function interruptDuringCommit() {
  const calls = [], reached = Promise.withResolvers(), reply = Promise.withResolvers()
  let starts = 0
  http.defaults.adapter = async ({ url }) => {
    calls.push(url)
    if (url === '/uploads') return { data: { uploadId: `id${++starts}` } }
    if (url === '/uploads/id1/complete' && calls.length === 3) {
      reached.resolve()
      return reply.promise
    }
    return { data: {} }
  }
  const old = useUploader(() => 'dir', () => {})
  const first = old.enqueue([sample()])
  await reached.promise
  return { calls, reply, stopped: Promise.all([first, old.interrupt()]) }
}

for (const order of ['回执先到', '指纹先完成', '指纹先完成且回执失败']) {
  test(`跨实例重选与在途提交重叠：${order}，不重复提交且允许后续主动上传`, async () => {
    const { calls, reply, stopped } = await interruptDuringCommit()
    const current = useUploader(() => 'dir', () => {})
    const file = sample(), read = pauseRead(file, 1)
    const selected = current.enqueue([file])
    await read.reached
    const [task] = current.tasks.value
    const failed = order.endsWith('失败')
    if (order !== '回执先到') {
      const identified = Promise.withResolvers()
      watch(() => task.fingerprint, identified.resolve, { once: true })
      read.release()
      await identified.promise
    }
    if (failed) reply.reject(failure(409, '冲突'))
    else reply.resolve({ data: {} })
    await stopped
    if (order === '回执先到') {
      assert.deepEqual(resumes(), [])
      read.release()
    }
    await selected
    assert.deepEqual(calls, ['/uploads', '/uploads/id1/chunks/0', '/uploads/id1/complete'])
    assert.equal(task.status, failed ? 'error' : 'done')
    if (failed) {
      assert.deepEqual(resumes(), [{ uploadId: 'id1', next: 1 }])
      await current.retryTask(task.id)
      assert.deepEqual(calls.slice(3), ['/uploads/id1/complete'])
      assert.equal(task.status, 'done')
    }
    assert.deepEqual(resumes(), [])
    current.clearFinished()
    await current.enqueue([sample()])
    assert.deepEqual(calls.slice(-3), ['/uploads', '/uploads/id2/chunks/0', '/uploads/id2/complete'])
  })
}

test('199/200 块在首传和续传均显示 99%，最后一块回执后才显示 100%', async () => {
  // 虚拟文件只模拟分块数量，避免分配 800 MiB。
  const file = sample()
  Object.defineProperty(file, 'size', { value: 200 * 4 * 1024 * 1024 })
  const progress = []
  let upload, fail = true
  http.defaults.adapter = async ({ url }) => {
    if (url === '/uploads') return { data: { uploadId: 'large' } }
    if (url.endsWith('/chunks/199') || url.endsWith('/complete')) {
      progress.push(upload.tasks.value[0].progress)
      if (fail) throw failure(409)
    }
    return { data: {} }
  }
  upload = useUploader(() => 'dir', () => {})
  await upload.enqueue([file])
  assert.deepEqual(resumes(), [{ uploadId: 'large', next: 199 }])
  fail = false
  upload = useUploader(() => 'dir', () => {})
  await upload.enqueue([file])
  assert.deepEqual(progress, [99, 99, 100])
})

test('putChunk 可复用预计算摘要，旧调用仍自行计算', async () => {
  const { putChunk, sha256Hex } = await vite.ssrLoadModule('/src/api/uploads.ts')
  const blob = new Blob(['测试']), digest = await sha256Hex(blob), headers = []
  http.defaults.adapter = async config => {
    headers.push([config.method, config.url, config.headers['X-Sha256'], config.headers['Content-Type']])
    return { data: {} }
  }
  await putChunk('test', 0, blob)
  blob.arrayBuffer = () => assert.fail('不应重复读取已计算摘要的分块')
  await putChunk('test', 1, blob, digest)
  assert.deepEqual(headers, [0, 1].map(n => ['put', `/uploads/test/chunks/${n}`, digest, 'application/octet-stream']))
})

for (const change of ['同名重登', '同名不同内容', '不同目录']) {
  test(`跨实例在途回执不混用：${change}`, async () => {
    const { calls, reply, stopped } = await interruptDuringCommit()
    if (change === '同名重登') session.generation++
    const current = useUploader(() => change === '不同目录' ? 'other' : 'dir', () => {})
    const file = change === '同名不同内容' ? new File(['不同'], '资料.txt', { lastModified: 10 }) : sample()
    await current.enqueue([file])
    reply.reject(failure(409))
    await stopped
    assert.equal(current.tasks.value[0].status, 'done')
    assert.deepEqual(calls.slice(3), change === '同名重登' ? ['/uploads/id1/complete']
      : ['/uploads', '/uploads/id2/chunks/0', '/uploads/id2/complete'])
  })
}

test('跨实例重选复用完成探测时，保留实际确认的分块进度', async () => {
  const reached = Promise.withResolvers(), reply = Promise.withResolvers()
  http.defaults.adapter = async ({ url }) => {
    if (url === '/uploads') return { data: { uploadId: 'probe' } }
    if (url.endsWith('/chunks/0')) throw failure(400, 'upload_session_invalid')
    reached.resolve()
    return reply.promise
  }
  const old = useUploader(() => 'dir', () => {})
  const first = old.enqueue([sample()])
  await reached.promise
  const stopped = old.interrupt()
  const current = useUploader(() => 'dir', () => {})
  const selected = current.enqueue([sample()])
  const [task] = current.tasks.value
  const identified = Promise.withResolvers()
  watch(() => task.fingerprint, identified.resolve, { once: true })
  await identified.promise
  const before = task.progress
  reply.resolve({ data: {} })
  await Promise.all([first, stopped, selected])
  assert.equal(before, 0)
  assert.equal(task.progress, 100)
})
