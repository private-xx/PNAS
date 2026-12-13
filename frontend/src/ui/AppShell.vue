<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import NotificationCenter from '@/components/NotificationCenter.vue'
import type { FileArea } from '@/components/useFileLocation'
import { useSessionStore } from '@/stores/session'
import BrandMark from './BrandMark.vue'
import Icon from './Icon.vue'
import { provideNavigation } from './navigation'
import { useAppearance } from './theme'

const session = useSessionStore()
const route = useRoute()
const router = useRouter()
const navigation = provideNavigation()
const { area, enter, immersive } = navigation
const generation = session.generation
const { mode, dark, set } = useAppearance()
const name = computed(() => session.displayName?.trim() || session.username)
const initial = computed(() => Array.from(name.value)[0]?.toUpperCase())
const appearances = [
  ['light', '浅色', 'Sun'], ['dark', '深色', 'Moon'], ['system', '跟随系统', 'Monitor'],
] as const

interface Entry { label: string; icon: string; route: string; area?: FileArea }
const groups: { label: string; entries: Entry[] }[] = [
  { label: '资料库', entries: [
    { label: '我的文件', icon: 'Folder', route: 'files', area: 'home' },
    { label: '照片', icon: 'Image', route: 'media' },
    { label: '日期相册', icon: 'CalendarDays', route: 'media-albums' },
    { label: '影音', icon: 'Film', route: 'cinema' },
  ] },
  { label: '位置', entries: [
    { label: '共享给我', icon: 'Users', route: 'files', area: 'shared' },
    { label: '回收站', icon: 'Trash2', route: 'files', area: 'trash' },
  ] },
  { label: '系统', entries: [
    { label: '备份', icon: 'CloudUpload', route: 'backup' },
    { label: '安全', icon: 'ShieldCheck', route: 'security' },
  ] },
  { label: '管理', entries: [
    { label: '任务', icon: 'List', route: 'jobs' },
    { label: '审计', icon: 'FileText', route: 'audit' },
  ] },
]
const sections = computed(() => session.isAdmin ? groups : groups.slice(0, 3))
const current = computed(() => sections.value.flatMap(group => group.entries)
  .find(item => item.route === route.name && (!item.area || item.area === area.value)))
const tabs = [
  { label: '文件', icon: 'Folder', route: 'files' }, { label: '照片', icon: 'Image', route: 'media' },
  { label: '影音', icon: 'Film', route: 'cinema' }, { label: '我的', icon: 'CircleUserRound', route: 'mine' },
]
const selectedTab = computed(() => {
  if (route.name === 'media-albums') return 'media'
  return tabs.find(tab => tab.route === route.name)?.route ?? 'mine'
})

const breakpoint = window.matchMedia('(min-width: 990px)')
const desktop = ref(breakpoint.matches)
const collapsed = ref(false)
const side = ref<HTMLElement>()
const toggle = ref<HTMLButtonElement>()
const collapse = ref<HTMLButtonElement>()
const search = ref<HTMLElement>()
const account = ref<HTMLButtonElement>()
const options = ref(false)
const exiting = ref(false)
const keyboard = ref(false)

function closeSide() {
  options.value = false
  if (side.value instanceof HTMLDialogElement) side.value.close()
}
function resize() {
  closeSide()
  desktop.value = breakpoint.matches
}
function checkKeyboard() {
  keyboard.value = (window.visualViewport?.height ?? innerHeight) < innerHeight * .78
}
async function showSide() {
  if (side.value instanceof HTMLDialogElement) {
    side.value.showModal()
  } else {
    collapsed.value = false
    await nextTick()
    collapse.value?.focus()
  }
}
async function hideSide() {
  closeSide()
  if (desktop.value) {
    collapsed.value = true
    await nextTick()
    toggle.value?.focus()
  }
}
function dismiss(event: MouseEvent) {
  if (event.target === side.value && event.clientX >= side.value.getBoundingClientRect().right) closeSide()
}
function leaveAccount(event: FocusEvent) {
  if (event.currentTarget instanceof HTMLElement && !event.currentTarget.contains(event.relatedTarget as Node | null)) {
    options.value = false
  }
}
async function toggleOptions() {
  options.value = !options.value
  await nextTick()
  account.value?.focus()
  account.value?.scrollIntoView({ block: 'nearest' })
}
// 同时覆盖侧栏、RouterLink 和浏览器历史；旧页面的分块错误不打扰新会话。
const removeErrorHandler = router.onError((_, __, from) => {
  if (session.generation === generation && router.currentRoute.value === from) {
    ElMessage.error('页面加载失败，请检查网络后刷新重试')
  }
})
async function navigate(item: Entry) {
  closeSide()
  try {
    if (item.route === 'files') await enter(item.area ?? 'home')
    else await router.push({ name: item.route })
  } catch { /* router.onError 统一提示 */ }
}
async function logout() {
  if (exiting.value) return
  exiting.value = true
  closeSide()
  if (navigation.beforeLogout && !await navigation.beforeLogout()) {
    exiting.value = false
    return
  }
  if (generation !== session.generation) return
  let failed = false
  try {
    await session.logout()
  } catch {
    failed = true
  }
  if (session.generation !== generation + 1 || session.isLoggedIn) return
  try {
    await router.replace({ name: 'login' })
  } catch { return } // 会话已清空，App 提供不依赖分块的登录入口。
  // logout 和 App 进入登录页各清一次会话，不将旧请求的警告带入下一次登录。
  if (failed && !session.isLoggedIn && session.generation === generation + 2) {
    ElMessage.warning('未能确认服务器已退出，请检查网络后重试')
  }
}
function shortcut(event: KeyboardEvent) {
  if (event.defaultPrevented || event.isComposing || immersive.value) return
  if (event.key === 'Escape' && options.value && side.value?.contains(document.activeElement)) {
    event.preventDefault()
    options.value = false
    account.value?.focus()
    return
  }
  if (!(event.metaKey || event.ctrlKey) || event.altKey || event.key.toLowerCase() !== 'k') return
  const layers = document.querySelectorAll<HTMLElement>('dialog[open], [role="dialog"], [role="alertdialog"], [role="menu"], .el-overlay, .el-popper')
  if (options.value || Array.from(layers).some(el => el.getClientRects().length)) return
  const input = search.value?.querySelector<HTMLInputElement>('input:not(:disabled)')
  if (!input?.getClientRects().length) return
  event.preventDefault()
  input.focus()
  input.select()
}
watch(() => route.fullPath, closeSide)
onMounted(() => {
  breakpoint.addEventListener('change', resize)
  window.visualViewport?.addEventListener('resize', checkKeyboard)
  window.addEventListener('keydown', shortcut)
})
onBeforeUnmount(() => {
  removeErrorHandler()
  closeSide()
  breakpoint.removeEventListener('change', resize)
  window.visualViewport?.removeEventListener('resize', checkKeyboard)
  window.removeEventListener('keydown', shortcut)
})
</script>

<template>
  <div class="shell" :class="{ collapsed }">
    <component :is="desktop ? 'aside' : 'dialog'" v-show="!desktop || !collapsed" ref="side" class="side"
      aria-label="侧栏" @click="dismiss" @close="options = false">
      <div class="side-head">
        <button class="brand" @click="navigate(tabs[0])"><BrandMark />PNAS</button>
        <button ref="collapse" class="tool" :aria-label="desktop ? '收起侧栏' : '关闭侧栏'" @click="hideSide">
          <Icon :name="desktop ? 'PanelLeft' : 'X'" />
        </button>
      </div>
      <nav aria-label="主导航">
        <section v-for="group in sections" :key="group.label">
          <h2>{{ group.label }}</h2>
          <button v-for="item in group.entries" :key="item.label" class="entry"
            :aria-current="current === item ? 'page' : undefined" @click="navigate(item)">
            <Icon :name="item.icon" :class="{ folder: item.area === 'home' }" />{{ item.label }}
          </button>
        </section>
      </nav>
      <div class="person" @focusout="leaveAccount">
        <button ref="account" class="account" aria-label="账户与外观" :aria-expanded="options" @click="toggleOptions">
          <span class="avatar">{{ initial }}</span>
          <span class="identity"><strong>{{ name }}</strong><small>{{ session.isAdmin ? '管理员' : '成员' }}</small></span>
        </button>
        <div v-if="options" class="options">
          <button v-for="[value, label, icon] in appearances" :key="value" class="entry"
            :aria-pressed="mode === value" @click="set(value); options = false; account?.focus()">
            <Icon :name="icon" />{{ label }}<Icon v-if="mode === value" class="end" name="Check" />
          </button>
        </div>
        <button class="tool exit" :disabled="exiting" title="退出登录" aria-label="退出登录" @click="logout">
          <Icon name="LogOut" />
        </button>
      </div>
    </component>

    <div class="workspace">
      <header class="top">
        <button v-if="!desktop || collapsed" ref="toggle" class="tool toggle" aria-label="显示侧栏" @click="showSide">
          <Icon name="PanelLeft" />
        </button>
        <div id="page-path" />
        <div class="fallback"><span>{{ sections.find(g => current && g.entries.includes(current))?.label }}</span>
          <Icon name="ChevronRight" />{{ current?.label }}
        </div>
        <div id="page-search" ref="search" />
        <span class="divider" />
        <NotificationCenter />
        <button class="tool theme" :aria-label="dark ? '切换浅色' : '切换深色'" @click="set(dark ? 'light' : 'dark')">
          <Icon :name="dark ? 'Sun' : 'Moon'" />
        </button>
      </header>
      <main><slot /></main>
    </div>

    <nav v-if="!immersive && !keyboard" class="dock" aria-label="底部导航">
      <button v-for="tab in tabs" :key="tab.route" :aria-current="selectedTab === tab.route ? 'page' : undefined"
        @click="tab.route === 'mine' ? showSide() : navigate(tab)">
        <Icon :name="tab.icon" />{{ tab.label }}
      </button>
    </nav>
  </div>
</template>

<style scoped>
.shell { --top-height: 78px; --search-width: clamp(178px, 18vw, 280px); }
button {
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 0;
  border: 0;
  color: inherit;
  background: transparent;
  font: inherit;
  cursor: pointer;
  transition: background var(--duration), color var(--duration);
}
.tool { flex: none; width: 35px; height: 35px; border-radius: 10px; color: var(--sub); }
.tool svg { width: 18px; height: 18px; }
.tool:hover, .entry:hover { background: var(--hover); }
.side {
  position: fixed;
  inset: 0 auto 0 0;
  z-index: 17;
  width: var(--sidewidth);
  height: 100dvh;
  max-height: none;
  margin: 0;
  padding: env(safe-area-inset-top) 16px calc(18px + env(safe-area-inset-bottom));
  border: none;
  border-right: 1px solid var(--line);
  color: var(--ink);
  background: radial-gradient(ellipse 130% 60% at -10% 110%, #97c4ff4a, transparent 90%),
    radial-gradient(ellipse 150% 52% at 110% 10%, #d0dffc48, transparent 90%), var(--side);
  overflow: auto;
  overscroll-behavior: contain;
  scrollbar-width: none;
  flex-direction: column;
}
html.dark .side { background: radial-gradient(ellipse 140% 55% at 0 100%, #1b427956, transparent), var(--side); }
aside.side, dialog.side[open] { display: flex; }
dialog.side[open] { box-shadow: 0 0 48px #11223823; animation: slide var(--duration) ease-out; }
@keyframes slide { from { transform: translateX(-100%); } }
dialog::backdrop { background: #0e1e3340; backdrop-filter: blur(4px); }
:global(html:has(.shell dialog[open])) { overflow: hidden; }
.side-head { display: flex; align-items: center; flex: none; height: 92px; padding: 0 8px 0 11px; }
.side-head .tool, .end { margin-left: auto; }
.brand { gap: 10px; font-size: 22px; font-weight: 700; letter-spacing: -.045em; }
.brand svg { width: 36px; height: 36px; filter: drop-shadow(0 2px 4px #0077ff20); }
section { display: grid; gap: 3px; margin: 3px 0 23px; }
h2 { margin: 0; padding: 0 13px 7px; font-size: 12px; font-weight: 500; color: var(--sub); }
.entry {
  height: 42px;
  justify-content: flex-start;
  padding: 0 13px;
  gap: 13px;
  border-radius: 11px;
  font-size: 15px;
  font-weight: 460;
  color: var(--deep);
}
.entry svg { stroke-width: 1.8; }
.entry[aria-current] { background: var(--active); color: var(--active-text); font-weight: 600; }
.entry[aria-current] svg { stroke-width: 2; }
.entry[aria-current] .folder { fill: currentColor; }
.person {
  position: relative;
  display: flex;
  align-items: center;
  margin: auto 5px 0;
  border-top: 1px solid var(--line);
  padding: 17px 5px 2px;
}
.account { min-width: 0; flex: 1; justify-content: flex-start; text-align: left; gap: 10px; }
.account:hover, [aria-pressed=true] { color: var(--active-text); }
.avatar {
  display: grid;
  place-items: center;
  width: 36px;
  height: 36px;
  flex: none;
  color: white;
  background: linear-gradient(145deg, #479be9, #3159bc);
  font-size: 16px;
  font-weight: 600;
  border-radius: 50%;
}
.identity { min-width: 0; }
.identity strong { display: block; overflow: hidden; white-space: nowrap; text-overflow: ellipsis; font-weight: 600; }
.identity small { display: block; margin-top: 2px; font-size: 12px; color: var(--sub); }
.options {
  position: absolute;
  inset: auto -5px 100%;
  display: grid;
  max-height: calc(100dvh - 100px);
  overflow: auto;
  padding: 5px;
  border-radius: 16px;
  background: var(--card);
  box-shadow: 0 6px 32px #13244026, 0 0 0 1px var(--line);
}
.options .entry { font-size: 14px; gap: 9px; }
.options svg { width: 17px; }
.exit:hover { color: var(--el-color-danger); }
.exit svg { width: 20px; height: 20px; }
.workspace { min-height: 100dvh; margin-left: var(--sidewidth); transition: margin var(--duration); }
.collapsed .workspace { margin-left: 0; }
.top {
  position: sticky;
  top: 0;
  z-index: 10;
  display: flex;
  align-items: center;
  gap: 12px;
  height: calc(var(--top-height) + env(safe-area-inset-top));
  padding: env(safe-area-inset-top) var(--pad) 0;
  background: var(--bg);
  color: var(--deep);
}
.toggle { margin-left: -6px; color: var(--deep); }
.toggle svg { width: 21px; height: 21px; }
#page-path, .fallback, #page-search { display: flex; min-width: 0; align-items: center; }
#page-path, .fallback { flex: 1; gap: 12px; }
.fallback { gap: 9px; font-size: 13px; font-weight: 500; white-space: nowrap; }
.fallback span { color: var(--sub); }
.fallback svg { width: 14px; color: var(--faint); }
#page-search { width: var(--search-width); flex: none; }
#page-search > :deep(*) { min-width: 0; max-width: 100%; }
#page-path:empty, #page-path:not(:empty) + .fallback, #page-search:empty, #page-search:empty + .divider { display: none; }
.divider { height: 19px; width: 1px; background: var(--line); }
.theme { color: var(--deep); border-radius: 50%; background: var(--soft); }
main { padding: 15px var(--pad) 48px; max-width: 1760px; margin: auto; }
.dock { display: none; }
@media (min-width: 1650px) {
  .side-head { height: 100px; }
  section { margin-bottom: 30px; }
}
@media (max-width: 1180px) {
  .side { padding-inline: 12px; }
  .entry { height: 40px; font-size: 14px; }
  section { margin-bottom: 19px; }
  .top { gap: 8px; }
}
@media (width < 990px) {
  .shell { --pad: 28px; --top-height: 67px; --search-width: 195px; }
  .workspace { margin: 0; transition: none; }
  .side { width: 240px; }
  .divider { display: none; }
}
@media (max-width: 740px) {
  .shell { --pad: 20px; --top-height: 62px; --search-width: 148px; }
  .side-head { height: 72px; }
  .side button { min-height: 44px; }
  .side .tool, .top .tool { width: 44px; height: 44px; }
  .top { gap: 0; padding-inline: calc(var(--pad) - 12px) calc(var(--pad) - 6px); }
  .toggle { margin-left: 0; }
  .theme, .theme:hover { background: radial-gradient(circle closest-side, var(--soft) 73%, transparent 76%); }
  .fallback span, .fallback svg { display: none; }
  #page-search { margin-inline: 4px; }
  main { padding-block: 9px calc(112px + env(safe-area-inset-bottom)); }
  .dock {
    position: fixed;
    z-index: 12;
    bottom: calc(12px + env(safe-area-inset-bottom));
    left: 50%;
    transform: translateX(-50%);
    display: flex;
    width: min(390px, 100% - 32px);
    height: 66px;
    padding: 5px;
    background: var(--bg);
    border-radius: 29px;
    box-shadow: 0 6px 32px #233b5d23, inset 0 1px 1px var(--border), 0 0 0 .5px var(--line);
  }
  .dock button { flex: 1; flex-direction: column; gap: 3px; border-radius: 25px; font-size: 11px; font-weight: 500; color: var(--sub); }
  .dock svg { width: 21px; height: 21px; stroke-width: 1.85; }
  .dock [aria-current] { background: var(--hover); color: var(--active-text); }
}
@media (max-width: 560px) { .shell { --search-width: 132px; } }
@media (max-width: 380px) { .shell { --pad: 15px; --search-width: 107px; } }
@supports (backdrop-filter: blur(1px)) or (-webkit-backdrop-filter: blur(1px)) {
  .dock, .top {
    background: var(--glass);
    -webkit-backdrop-filter: blur(25px) saturate(170%);
    backdrop-filter: blur(25px) saturate(170%);
  }
}
</style>
