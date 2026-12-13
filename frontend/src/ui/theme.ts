import { computed, ref, watchEffect } from 'vue'

export type Appearance = 'system' | 'light' | 'dark'

// 登录、应用框架与 body 上的浮层共用一份外观状态。
const root = document.documentElement
const initial = root.dataset.appearance
const mode = ref<Appearance>(initial === 'light' || initial === 'dark' ? initial : 'system')
const media = window.matchMedia('(prefers-color-scheme: dark)')
const systemDark = ref(media.matches)
const dark = computed(() => mode.value === 'system' ? systemDark.value : mode.value === 'dark')

function syncSystem() {
  systemDark.value = media.matches
}
media.addEventListener('change', syncSystem)
const stop = watchEffect(() => {
  root.dataset.appearance = mode.value
  root.dataset.theme = root.style.colorScheme = dark.value ? 'dark' : 'light'
  root.classList.toggle('dark', dark.value)
}, { flush: 'sync' })

export function disposeAppearance() {
  stop()
  media.removeEventListener('change', syncSystem)
}
if (import.meta.hot) import.meta.hot.dispose(disposeAppearance)

function set(value: Appearance) {
  mode.value = value
  try {
    window.localStorage.setItem('pnas.appearance', value)
  } catch {
    // 存储被禁用时本页仍可切换。
  }
}

export function useAppearance() {
  return { mode, dark, set }
}
