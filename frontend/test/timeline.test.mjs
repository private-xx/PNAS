import assert from 'node:assert/strict'
import { after, beforeEach, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { createPinia, setActivePinia } from 'pinia'
import { effectScope } from 'vue'
import { createServer } from 'vite'

const vite = await createServer({
  root: fileURLToPath(new URL('..', import.meta.url)),
  server: { middlewareMode: true, hmr: false, ws: false },
})
after(() => vite.close())
const { http } = await vite.ssrLoadModule('/src/api/http.ts')
const { useSessionStore } = await vite.ssrLoadModule('/src/stores/session.ts')
const { groupDays, useTimeline } = await vite.ssrLoadModule('/src/components/media/timeline.ts')
let timeline, scope
beforeEach(t => {
  setActivePinia(createPinia())
  useSessionStore().csrf = 'test'
  scope = effectScope()
  timeline = scope.run(useTimeline)
  t.after(() => scope.stop())
})
const item = (id, name = '图.jpg', takenAt = '2026-05-17T09:16:01.123456Z') => ({ assetId: `a${id}`, name, takenAt })
const first = Array.from({ length: 60 }, (_, i) => item(i))

test('以本地午夜分隔；只匹配文件名，保持返回顺序和原对象', () => {
  const midnight = new Date(2026, 0, 1).getTime()
  const a = item(3, '夏.JPG', new Date(midnight + 1).toISOString())
  const b = item(1, '图.png', new Date(midnight).toISOString())
  const c = item(2, '冬.jpg', new Date(midnight - 1).toISOString())
  const list = Object.freeze([a, b, c])
  assert.deepEqual(groupDays(list, ''), [{ day: '2026-01-01', items: [a, b] }, { day: '2025-12-31', items: [c] }])
  const groups = groupDays(list, ' .jPg ')
  assert.deepEqual(groups.map(g => g.items), [[a], [c]])
  assert.equal(groups[0].items[0], a)
  assert.deepEqual(groupDays(list, 'a3'), [])
})

test('零命中可手动翻页，失败复用原始微秒游标，同日跨页合并且灯箱只取匹配项', async () => {
  const requests = []
  const last = item(60, '溪流.jpg')
  http.defaults.adapter = async config => {
    requests.push(config.params)
    if (requests.length === 2) throw new Error('网络异常')
    return { data: requests.length === 1 ? first : [last, item(61)] }
  }
  const { loadMore, query, visible, finished, error, groups } = timeline
  await loadMore()
  query.value = '溪流'
  assert.deepEqual(visible.value, [])
  assert(!finished.value)
  await loadMore()
  assert.match(error.value, /网络异常/)
  await loadMore()
  assert(!error.value && finished.value)
  await loadMore()
  const next = { limit: 60, cursor: `${first.at(-1).takenAt}|a59` }
  assert.deepEqual(requests, [{ limit: 60 }, next, next])
  assert.deepEqual(visible.value, [last])
  query.value = ''
  assert.equal(groups.value.length, 1)
  assert.equal(groups.value[0].items.length, 62)
})

test('切种类清搜索与灯箱；旧成功、失败及 finally 不覆盖新请求或解除加载锁', async () => {
  const calls = []
  http.defaults.adapter = config => {
    const gate = Promise.withResolvers()
    calls.push({ ...gate, params: config.params })
    return gate.promise
  }
  const { loadMore, switchKind, query, viewerIndex, loading, error, visible } = timeline
  const old = loadMore()
  query.value = '旧'
  viewerIndex.value = 1
  const image = switchKind('IMAGE')
  const video = switchKind('VIDEO')
  assert.equal(viewerIndex.value, -1)
  assert.equal(query.value, '')
  calls[0].reject(new Error('过期'))
  await old
  assert(loading.value && !error.value)
  await loadMore()
  assert.deepEqual(calls.map(c => c.params), [{ limit: 60 }, { limit: 60, kind: 'IMAGE' }, { limit: 60, kind: 'VIDEO' }])
  calls[2].resolve({ data: [item(5)] })
  await video
  calls[1].resolve({ data: first })
  await image
  assert.deepEqual(visible.value, [item(5)])
})

test('分页失权清除旧内容及灯箱，重试从头开始', async () => {
  const requests = []
  http.defaults.adapter = async config => {
    requests.push(config.params)
    if (config.params.cursor) throw { response: { status: 403 } }
    return { data: first }
  }
  const { loadMore, visible, viewerIndex, error } = timeline
  await loadMore()
  viewerIndex.value = 2
  await loadMore()
  assert.deepEqual(visible.value, [])
  assert.equal(viewerIndex.value, -1)
  assert.match(error.value, /无权/)
  await loadMore()
  assert.deepEqual(requests[2], { limit: 60 })
})

for (const reason of ['卸载', '换号']) test(`${reason}后不发布在途结果、不再翻页`, async () => {
  const gate = Promise.withResolvers()
  let count = 0
  http.defaults.adapter = () => { count++; return gate.promise }
  const pending = timeline.loadMore()
  if (reason === '卸载') scope.stop()
  else useSessionStore().clear()
  gate.resolve({ data: first })
  await pending
  await timeline.loadMore()
  assert.equal(count, 1)
  assert.deepEqual(timeline.visible.value, [])
  assert(!timeline.error.value)
})

test('灯箱失权从头重读当前类型，保留查询但隔离未完成的续页', async () => {
  const pending = Promise.withResolvers()
  const requests = []
  http.defaults.adapter = async config => {
    requests.push(config.params)
    if (config.params.cursor) return pending.promise
    return { data: requests.length === 1 ? first : [item(88, '新图.jpg')] }
  }
  const { switchKind, loadMore, reload, viewerIndex, query, visible, loaded } = timeline
  await switchKind('IMAGE')
  const old = loadMore()
  query.value = '图'
  viewerIndex.value = 1
  const fresh = reload()
  assert.equal(loaded.value, 0)
  assert.equal(viewerIndex.value, -1)
  await fresh
  pending.resolve({ data: [item(60)] })
  await old
  assert.deepEqual(requests[2], { limit: 60, kind: 'IMAGE' })
  assert.equal(query.value, '图')
  assert.deepEqual(visible.value, [item(88, '新图.jpg')])
})
