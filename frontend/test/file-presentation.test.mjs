import assert from 'node:assert/strict'
import { after, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'

const vite = await createServer({
  root: fileURLToPath(new URL('..', import.meta.url)),
  server: { middlewareMode: true, hmr: false, ws: false },
})
after(() => vite.close())
const presentation = () => vite.ssrLoadModule('/src/components/files/presentation.ts')
const file = (id, name, day, extra) => ({
  id, name, updatedAt: `2026-10-0${day}T00:00:00Z`, kind: 'FILE', capabilities: ['READ'], sizeBytes: day, ...extra,
})
const a = file('a', '照片.JPG', 1)
const b = file('b', '照片.JPG', 4)
const hidden = file('hidden', a.name, 9, { capabilities: ['COPY'] })
const dir = file('dir', 'B.jpg', 8, { kind: 'DIR', sizeBytes: 0 })

test('名称只筛当前列表；升降序目录始终在前，目录大小未知按名称，不动源数组', async () => {
  const { visibleNodes } = await presentation()
  const small = file('small', 'A', 3, { kind: 'DIR', sizeBytes: 100 })
  const rows = Object.freeze([b, dir, a, small])
  assert.deepEqual(visibleNodes(rows, ' .jPg ', 'updatedAt', true), [dir, b, a])
  assert.deepEqual(visibleNodes(rows, '', 'sizeBytes', true), [small, dir, b, a])
  assert.deepEqual(visibleNodes(rows, '', 'sizeBytes', false), [small, dir, a, b])
  assert.deepEqual(visibleNodes(rows, '', 'name', true).slice(0, 2), [dir, small])
  assert.deepEqual(visibleNodes(rows, '没有', 'name', false), [])
})

test('最近修改仅保留四个可读文件，按实际时间而非时区字符串排序', async () => {
  const { recentFiles } = await presentation()
  const c = file('c', '摘要.pdf', 2), d = file('d', '表格.xlsx', 3)
  const e = file('e', '计划', 5, { updatedAt: '2026-10-04T01:00:00+08:00' })
  assert.deepEqual(recentFiles(Object.freeze([a, c, hidden, d, dir, e, b])), [b, e, d, c])
  assert.deepEqual(recentFiles([hidden, dir]), [])
})

test('同名不同 ID 不串封面，排除目录、未就绪、无权限及目录外资产', async () => {
  const { matchThumbs, mediaCandidate } = await presentation()
  const ready = { nodeId: 'a', name: a.name, thumbStatus: 'READY', assetId: 'asset' }
  assert.deepEqual([...matchThumbs([a, b, hidden, dir], [
    ready, { ...ready, nodeId: 'b', thumbStatus: 'PENDING' }, { ...ready, nodeId: 'hidden' },
    { ...ready, nodeId: 'dir' }, { ...ready, nodeId: 'other' },
  ])], [['a', ready]])
  assert.deepEqual([a, hidden, dir, file('x', 'a.pdf', 1), file('y', 'a.MOV (restored 2)', 2)].map(mediaCandidate),
    [true, false, false, false, true])
})
