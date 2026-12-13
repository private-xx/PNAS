import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { test } from 'node:test'
import { runInNewContext } from 'node:vm'
import { createServer } from 'vite'

const html = await readFile(new URL('../index.html', import.meta.url), 'utf8')
const bootstrap = html.match(/<script>([\s\S]*?)<\/script>/)?.[1] ?? ''

function environment(value, matches) {
  const media = Object.assign(new EventTarget(), { matches })
  const root = { dataset: {}, style: {}, classList: { toggle() {} } }
  const window = {
    matchMedia: () => media,
    localStorage: {
      getItem: key => key === 'pnas.appearance' ? value : null,
      setItem() { throw new Error('只读') },
    },
  }
  const document = { documentElement: root }
  runInNewContext(bootstrap, { window, document })
  return { document, window, root, media }
}

test('首绘忽略未知偏好，手动浅色优先于系统深色', () => {
  for (const [stored, effective] of [['invalid', 'dark'], [null, 'dark'], ['light', 'light']]) {
    const { root } = environment(stored, true)
    assert.equal(root.dataset.theme, effective)
    assert.equal(root.style.colorScheme, effective)
  }
})

test('外观共享；禁写仍可手动切换，恢复跟随时采用当前系统值', async t => {
  const vite = await createServer({ server: { middlewareMode: true, hmr: false, ws: false } })
  t.after(() => vite.close())
  const { window, document, media, root } = environment('invalid', false)
  Object.assign(globalThis, { window, document })
  t.after(() => {
    delete globalThis.window
    delete globalThis.document
  })
  const { useAppearance } = await vite.ssrLoadModule('/src/ui/theme.ts')
  const { mode, dark, set } = useAppearance()
  assert.equal(mode.value, 'system')
  assert.equal(dark.value, false)
  set('light')
  media.matches = true
  media.dispatchEvent(new Event('change'))
  assert.equal(useAppearance().mode.value, 'light')
  assert.equal(dark.value, false)
  assert.equal(root.dataset.theme, 'light')
  set('system')
  assert.equal(dark.value, true)
  assert.equal(root.style.colorScheme, 'dark')
  media.matches = false
  media.dispatchEvent(new Event('change'))
  assert.equal(root.dataset.theme, 'light')
  set('dark')
  assert.equal(root.dataset.theme, 'dark')
})
