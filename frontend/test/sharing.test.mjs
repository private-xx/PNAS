import assert from 'node:assert/strict'
import { after, before, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { createPinia, setActivePinia } from 'pinia'
import { createServer } from 'vite'

let vite, http
before(async () => {
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)),
    server: { middlewareMode: true, hmr: false, ws: false },
  })
  ;({ http } = await vite.ssrLoadModule('/src/api/http.ts'))
  setActivePinia(createPinia())
  const { useSessionStore } = await vite.ssrLoadModule('/src/stores/session.ts')
  useSessionStore().csrf = 'csrf'
})
after(() => vite.close())

test('aclConflictNeedsReload', async () => {
  const { getAcl, putAcl, findTargets } = await vite.ssrLoadModule('/src/api/sharing.ts')
  const entry = { principalType: 'GROUP', principalId: 'group', perms: 'rd', inherit: false }
  const member = { principalType: 'USER', principalId: 'user', displayName: '小李' }
  const calls = []
  http.defaults.adapter = async ({ url, method, params, headers, data }) => {
    calls.push([method, url, params])
    if (url.endsWith('/share-targets')) return { data: [member] }
    if (method === 'get') return { data: [{ ...entry }], headers: { etag: '"hash-1"' } }
    assert.equal(headers.get('If-Match'), '"hash-1"')
    assert.equal(headers.get('X-CSRF'), 'csrf')
    assert.deepEqual(JSON.parse(data), [entry, { principalType: 'USER', principalId: 'user', perms: 'r', inherit: true }])
    throw Object.assign(new Error('冲突'), { response: { status: 412 } })
  }
  const { entries, etag } = await getAcl('photo')
  assert.equal(etag, '"hash-1"')
  const [target] = await findTargets('photo', '小 李')
  assert.deepEqual(target, member)
  entries.push({ ...target, perms: 'r', inherit: true })
  await assert.rejects(putAcl('photo', entries, etag), error => error.response?.status === 412)
  assert.equal(entries.length, 2)
  assert.deepEqual(calls, [
    ['get', '/nodes/photo/acl', undefined],
    ['get', '/nodes/photo/share-targets', { q: '小 李' }],
    ['put', '/nodes/photo/acl', undefined],
  ])
})

test('缺少 ETag 不允许退化为无条件覆盖', async () => {
  const { getAcl, putAcl } = await vite.ssrLoadModule('/src/api/sharing.ts')
  const calls = []
  http.defaults.adapter = async ({ method }) => {
    calls.push(method)
    return { data: [], headers: {} }
  }
  await assert.rejects(getAcl('dir'), /ETag/)
  await assert.rejects(putAcl('dir', [], ''), /ETag/)
  assert.deepEqual(calls, ['get'])
})
