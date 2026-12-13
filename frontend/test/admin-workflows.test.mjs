import assert from 'node:assert/strict'
import { after, before, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { createPinia, setActivePinia } from 'pinia'
import { createServer } from 'vite'

let vite, http, security
before(async () => {
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)),
    server: { middlewareMode: true, hmr: false, ws: false },
  })
  setActivePinia(createPinia())
  ;({ http } = await vite.ssrLoadModule('/src/api/http.ts'))
  const { useSessionStore } = await vite.ssrLoadModule('/src/stores/session.ts')
  useSessionStore().csrf = 'csrf'
  security = await vite.ssrLoadModule('/src/api/security.ts')
})
after(() => vite.close())
const workflows = () => vite.ssrLoadModule('/src/components/adminWorkflows.ts')
const initial = { retentionDays: 30, trashEnabled: false, gcEnabled: false }
const trial = {
  id: 'trial', type: 'trash.expire', state: 'SUCCESS', payload: { dryRun: true, retentionDays: 7 },
  result: { dryRun: true, scanned: 8, protected: 3, candidates: 5, failed: 0, deleted: 0, candidateBytes: 0, deletedBytes: 0, skipReasons: { OPEN_UPLOAD: 3 } },
}
const gc = { ...trial, id: 'gc', type: 'storage.gc', payload: { dryRun: true }, result: { ...trial.result, candidateBytes: 1234 } }
function mock(respond) {
  const calls = []
  http.defaults.adapter = async ({ method, url, data, headers }) => {
    if (method !== 'get') assert.equal(headers.get('X-CSRF'), 'csrf')
    const call = { method, url, body: data && JSON.parse(data) }
    calls.push(call)
    return { status: 200, headers: { etag: '"v1"' }, data: await respond(call) }
  }
  return calls
}

test('adminOnlyAndPreviewFirst', async () => {
  const { useStorageAdmin } = await workflows()
  let admin = false, jobs = []
  const adminRequests = mock(({ method, url, body }) => {
    if (url === '/admin/storage/policy') return method === 'get' ? initial : body
    if (url === '/jobs') return jobs
    if (url === '/admin/storage/maintenance') return { jobId: 'trial' }
    assert.fail(url)
  })
  const ui = useStorageAdmin(() => admin, async () => true)
  await ui.load()
  await ui.start('TRASH')
  await ui.refresh()
  assert.equal(adminRequests.length, 0)
  admin = true
  await ui.load()
  const draft = ui.draft
  for (const days of [0, 3651, 1.5, NaN, 7]) {
    draft.retentionDays = days
    await ui.save()
  }
  await ui.start('TRASH')
  const { body } = adminRequests.find(c => c.method === 'post')
  assert.equal(body.dryRun, true)
  assert.deepEqual(body, { type: 'TRASH', dryRun: true, retentionDays: 7 })
  for (const patch of [
    { id: 'other' }, { type: 'storage.gc' }, { state: 'RUNNING' }, { state: 'FAILED' }, { state: 'DEAD' },
    { payload: { dryRun: true, retentionDays: 6 } }, { payload: { dryRun: false, retentionDays: 7 } },
    { result: null }, { result: { ...trial.result, dryRun: false } }, { result: { ...trial.result, failed: 1 } },
    { result: { ...trial.result, candidates: -1 } }, { result: { ...trial.result, candidates: undefined } },
  ]) {
    jobs = [{ ...trial, ...patch }]
    await ui.refresh()
    await ui.save()
    assert.equal(adminRequests.some(c => c.method === 'put'), false, JSON.stringify(patch))
  }
  jobs = [gc, trial]
  await ui.refresh()
  assert.match(ui.tracks.TRASH.message, /候选 5/)
  assert.equal(adminRequests.some(c => c.method === 'put'), false)
  draft.retentionDays = 8
  await ui.save()
  draft.retentionDays = 7
  await ui.save()
  assert.equal(adminRequests.some(c => c.method === 'put'), false)
  await ui.start('TRASH')
  await ui.refresh()
  draft.trashEnabled = true
  await ui.save()
  assert.deepEqual(adminRequests.filter(c => c.method === 'put').map(c => c.body), [{ ...initial, retentionDays: 7, trashEnabled: true }])
})

test('两个开关独立，预览失败、取消确认和会话失效均不能触发实删', async () => {
  const { useStorageAdmin } = await workflows()
  let admin = true, accept = true, job = { ...gc, state: 'DEAD', error: '物理回收检查失败' }
  let policy = initial
  const calls = mock(({ url, body }) => {
    if (url === '/jobs') return [job]
    if (url.endsWith('policy')) {
      if (body) policy = body
      return policy
    }
    return { jobId: 'gc' }
  })
  const ui = useStorageAdmin(() => admin, async () => accept)
  await ui.load()
  ui.draft.gcEnabled = true
  await ui.start('GC', false)
  await ui.start('GC')
  await ui.refresh()
  assert.match(ui.tracks.GC.message, /物理回收检查失败/)
  await ui.save()
  job = { ...gc, result: { ...gc.result, skipReasons: { BUSY: 1 } } }
  await ui.refresh()
  await ui.save()
  job = gc
  await ui.refresh()
  assert.match(ui.tracks.GC.message, /1234/)
  accept = false
  await ui.save()
  assert.equal(calls.some(c => c.method === 'put'), false)
  accept = true
  await ui.save()
  assert.deepEqual(calls.find(c => c.method === 'put').body, { ...initial, gcEnabled: true })
  await ui.start('TRASH', false)
  accept = false
  await ui.start('GC', false)
  admin = false
  accept = true
  await ui.start('GC', false)
  admin = true
  await ui.start('GC', false)
  assert.deepEqual(calls.filter(c => c.method === 'post').map(c => c.body), [{ type: 'GC', dryRun: true }, { type: 'GC', dryRun: false }])
})

test('成员仅提交差异，不接受自降级和空白显示名', async () => {
  const { memberPatch } = await workflows()
  const user = { id: 'u', username: 'admin', role: 'ADMIN', displayName: '原名' }
  const calls = mock(({ body }) => ({ ...user, ...body }))
  await security.updateUser(user.id, memberPatch(user, ' 新名 ', 'ADMIN', 'admin'))
  assert.deepEqual(calls, [{ method: 'patch', url: '/users/u', body: { displayName: '新名' } }])
  assert.deepEqual(memberPatch(user, '原名', 'MEMBER', 'someone'), { role: 'MEMBER' })
  assert.equal(memberPatch(user, '原名', 'ADMIN', 'admin'), null)
  assert.equal(memberPatch(user, ' ', 'ADMIN', 'admin'), null)
  assert.equal(memberPatch(user, '原名', 'MEMBER', 'admin'), null)
})

test('组接口保留个人授权提示，成员增删和删组的间接扩权 409 不得吞掉', async () => {
  const { deleteGroupWarning } = await workflows()
  assert.match(deleteGroupWarning('家庭'), /家庭.*组 ACL.*个人授权.*保留/)
  const conflict = { response: { status: 409, data: { message: '此变更会扩大历史子树权限' } } }
  const calls = mock(({ url, method }) => {
    if (url.includes('/members') || (method === 'delete' && url === '/groups/g')) throw conflict
    return []
  })
  await security.listGroups()
  await security.saveGroup('家庭')
  await security.saveGroup('家人', 'g')
  await assert.rejects(security.setMembership('g', 'u', true), e => e === conflict)
  await assert.rejects(security.setMembership('g', 'u', false), e => e === conflict)
  await assert.rejects(security.deleteGroup('g'), e => e === conflict)
  assert.deepEqual(calls.map(c => [c.method, c.url, c.body]), [
    ['get', '/groups', undefined], ['post', '/groups', { name: '家庭' }], ['patch', '/groups/g', { name: '家人' }],
    ['post', '/groups/g/members', { userId: 'u' }], ['delete', '/groups/g/members/u', undefined], ['delete', '/groups/g', undefined],
  ])
})

test('任务汇总不把部分失败、保护和重试累计误报成当次释放', async () => {
  const { maintenanceSummary } = await workflows()
  assert.match(maintenanceSummary(trial), /7 天.*候选 5.*不.*释放/)
  assert.match(maintenanceSummary({ ...trial, result: { ...trial.result, failed: 1 } }), /失败 1/)
  const message = maintenanceSummary({ ...gc, state: 'FAILED', error: '检查失败', payload: { dryRun: false },
    result: { ...gc.result, dryRun: false, failed: 1, deleted: 4, deletedBytes: 700, cancelledUploads: 3,
      attemptDelta: { deleted: 1, deletedBytes: 80, cancelledUploads: 0 }, skipReasons: { GRACE: 2 } } })
  assert.match(message, /检查失败/)
  assert.match(message, /累计.*4.*700.*3.*最近记录.*1.*80.*0/)
  assert.match(message, /保护期.*2/)
  assert.doesNotMatch(message, /成功/)
  const pending = maintenanceSummary({ ...gc, state: 'QUEUED', payload: { dryRun: false },
    result: { ...gc.result, dryRun: false, deleted: 2, deletedBytes: 80, cancelledUploads: 1,
      attemptDelta: { deleted: 1, deletedBytes: 40, cancelledUploads: 0 } } })
  assert.match(pending, /上次.*40/)
  assert.doesNotMatch(pending, /本次实际删除/)
  assert.match(maintenanceSummary({ ...trial, result: { ...trial.result, failed: 1 } }), /部分失败/)
})

test('GC 重试排队后取消或中断，旧增量只标为最近记录', async () => {
  const { maintenanceSummary } = await workflows()
  const saved = { ...gc, payload: { dryRun: false }, result: { ...gc.result, dryRun: false,
    deleted: 5, deletedBytes: 700, cancelledUploads: 1,
    attemptDelta: { deleted: 2, deletedBytes: 90, cancelledUploads: 0 } } }
  for (const [state, error] of [['DEAD', 'cancelled by admin'], ['FAILED', '维护任务执行中断'], ['RUNNING', null]]) {
    const summary = maintenanceSummary({ ...saved, state, error })
    assert.match(summary, /累计.*700.*最近记录.*90/)
    assert.doesNotMatch(summary, /本次实际删除/)
  }
  assert.match(maintenanceSummary({ ...saved, state: 'SUCCESS' }), /累计.*700.*本次实际删除.*90/)
})

test('保存及实删确认后复核服务端策略，拒绝从旧页面意外缩短或覆盖开关', async () => {
  const { useStorageAdmin } = await workflows()
  let policy = { ...initial, gcEnabled: true }
  const calls = mock(({ method, url, body }) => {
    if (url.endsWith('policy')) return method === 'get' ? policy : body
    if (url === '/jobs') return []
    return { jobId: 'obsolete' }
  })
  const ui = useStorageAdmin(() => true, async () => true)
  await ui.load()
  policy = { ...policy, retentionDays: 90, trashEnabled: true }
  ui.draft.gcEnabled = false
  await ui.save()
  assert.equal(calls.some(c => c.method === 'put'), false)
  assert.match(ui.error.value, /策略已变化/)
  await ui.load()
  policy = { ...policy, retentionDays: 1 }
  await ui.start('TRASH', false)
  assert.equal(calls.some(c => c.method === 'post'), false)
  assert.match(ui.error.value, /策略已变化/)
})

test('预览计数完整且一致，零候选可保存；任务查询失败立即失效', async () => {
  const { useStorageAdmin } = await workflows()
  const row = { ...trial, result: { ...trial.result, protected: 8 } }
  let failure = false
  mock(({ url, body }) => {
    if (url.endsWith('policy')) return body ?? initial
    if (url === '/jobs') {
      if (failure) throw new Error('任务列表不可用')
      return [row]
    }
    return { jobId: 'trial' }
  })
  const ui = useStorageAdmin(() => true, async () => true)
  await ui.load()
  ui.draft.retentionDays = 7
  await ui.start('TRASH')
  assert.ok(ui.blocked.value)
  row.result.candidates = 0
  await ui.refresh()
  assert.equal(ui.blocked.value, '')
  assert.match(ui.tracks.TRASH.message, /候选 0/)
  failure = true
  await ui.refresh()
  assert.ok(ui.blocked.value)
  assert.match(ui.tracks.TRASH.message, /任务列表不可用/)
})


test('策略条件写冲突后必须手动重载，旧预览和旧开关不得再提交', async () => {
  const { useStorageAdmin } = await workflows()
  const sent = []
  let tag = '"v1"'
  http.defaults.adapter = async ({ method, headers, data }) => {
    if (method === 'get') return { headers: { etag: tag }, data: initial }
    sent.push(headers.get('If-Match'))
    if (sent.length === 1) throw Object.assign(new Error('过期'), { response: { status: 412 } })
    return { headers: { etag: '"v3"' }, data: JSON.parse(data) }
  }
  const ui = useStorageAdmin(() => true, async () => true)
  await ui.load()
  ui.draft.retentionDays = 60
  ui.tracks.GC = { ready: true }
  await ui.save()
  assert.deepEqual(sent, ['"v1"'])
  assert.match(ui.error.value, /重载/)
  assert.equal(ui.tracks.GC, undefined)
  await ui.save()
  assert.equal(sent.length, 1)
  tag = '"v2"'
  await ui.load()
  assert.equal(ui.draft.retentionDays, 30)
  ui.draft.retentionDays = 60
  await ui.save()
  assert.deepEqual(sent, ['"v1"', '"v2"'])
  assert.equal(ui.saved.value.retentionDays, 60)
})

test('策略缺少强 ETag 时禁止无条件覆盖', async () => {
  const { getPolicy, putPolicy } = await vite.ssrLoadModule('/src/api/storage.ts')
  let writes = 0
  http.defaults.adapter = async ({ method }) => {
    if (method === 'put') writes++
    return { headers: {}, data: initial }
  }
  await assert.rejects(getPolicy(), /ETag/)
  for (const tag of ['', '*', 'W/"v1"']) await assert.rejects(putPolicy(initial, tag), /ETag/)
  assert.equal(writes, 0)
})

test('重载和保留天数回填不丢失未结束的试算或实删，同类请求在工作流内防重', async () => {
  const { useStorageAdmin } = await workflows()
  for (const dryRun of [true, false]) {
    let state = 'QUEUED'
    const calls = mock(({ url }) => {
      if (url.endsWith('policy')) return { ...initial, trashEnabled: true }
      if (url === '/jobs') return state ? [{ ...trial, state, payload: dryRun ? trial.payload : { dryRun } }] : []
      return { jobId: trial.id }
    })
    const ui = useStorageAdmin(() => true, async () => true)
    await ui.load()
    if (dryRun) ui.draft.retentionDays = 7
    await ui.start('TRASH', dryRun)
    for (state of ['QUEUED', 'RUNNING', 'FAILED', undefined]) {
      await ui.refresh()
      await ui.load()
      assert.equal(ui.tracks.TRASH?.id, trial.id, `重载丢失任务：${state}`)
      await ui.start('TRASH')
      await ui.start('TRASH', false)
      assert.equal(calls.filter(c => c.method === 'post').length, 1)
    }
    state = 'DEAD'
    await ui.refresh()
    await ui.start('TRASH')
    assert.equal(calls.filter(c => c.method === 'post').length, 2)
  }
})

for (const change of ['412 后重载', '保存成功', '重载策略变更']) {
  test(`${change}保留运行中的任务，但旧预览迟到或再次刷新都不能启用实删`, async () => {
    const { useStorageAdmin } = await workflows()
    let policy = initial, state = 'RUNNING', posts = 0, puts = 0
    mock(({ method, url, body }) => {
      if (url === '/jobs') return [{ ...gc, id: `gc-${posts}`, state }]
      if (method === 'post') return { jobId: `gc-${++posts}` }
      if (method === 'put') {
        puts++
        if (change === '412 后重载' && puts === 1) throw { response: { status: 412 } }
        policy = body
      }
      return policy
    })
    const ui = useStorageAdmin(() => true, async () => true)
    await ui.load()
    await ui.start('GC')
    if (change === '重载策略变更') {
      policy = { ...initial, retentionDays: 60 }
      await ui.load()
    } else {
      ui.draft.retentionDays = 60
      await ui.save()
      if (change === '412 后重载') {
        assert.equal(ui.saved.value, undefined)
        await ui.load()
      }
    }
    assert.equal(ui.tracks.GC?.id, 'gc-1')
    state = 'SUCCESS'
    await ui.refresh()
    ui.draft.gcEnabled = true
    await ui.refresh()
    assert.match(ui.blocked.value, /物理回收预览/)
    const before = puts
    await ui.save()
    assert.equal(puts, before)
    await ui.start('GC')
    assert.equal(ui.blocked.value, '')
    await ui.save()
    assert.equal(puts, before + 1)
  })
}

test('已成功的预览在保存策略后失效，不能用来再次开启实删', async () => {
  const { useStorageAdmin } = await workflows()
  let policy = initial
  const calls = mock(({ url, body }) => {
    if (url === '/jobs') return [gc]
    if (url.endsWith('policy')) {
      if (body) policy = body
      return policy
    }
    return { jobId: gc.id }
  })
  const ui = useStorageAdmin(() => true, async () => true)
  await ui.load()
  await ui.start('GC')
  ui.draft.retentionDays = 45
  await ui.save()
  await ui.refresh()
  ui.draft.gcEnabled = true
  await ui.save()
  assert.equal(calls.filter(c => c.method === 'put').length, 1)
})
