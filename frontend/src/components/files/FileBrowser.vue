<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import type { NodeDto } from '@/api/nodes'
import type { TimelineItem } from '@/api/media'
import Icon from '@/ui/Icon.vue'
import { sizeText } from '@/utils/format'
import FileArt from './FileArt.vue'
import {
  dateText, fileType, recentFiles, visibleNodes, type CommandItem, type FileCommand, type SortKey,
} from './presentation'

const props = defineProps<{
  rows: NodeDto[]; query: string; home: boolean; sharedEntry: boolean; trash: boolean; ready: boolean
  thumbs: Map<string, TimelineItem>; commands: (node: NodeDto) => CommandItem[]; selectable: (node: NodeDto) => boolean
}>()
const emit = defineEmits<{ open: [node: NodeDto]; command: [action: FileCommand, node: NodeDto] }>()
const selected = defineModel<Set<string>>('selected', { required: true })
const list = ref(false)
const sort = ref<SortKey>('updatedAt')
const descending = ref(true)
const options = { name: '名称', updatedAt: '修改时间', sizeBytes: '大小' }
const recent = computed(() => props.home && !props.query.trim() ? recentFiles(props.rows) : [])
const visible = computed(() => visibleNodes(props.rows, props.query, sort.value, descending.value))
const available = computed(() => visible.value.filter(props.selectable))
const empty = computed(() => props.query.trim() ? '没有匹配的文件'
  : props.sharedEntry ? '暂无共享目录' : props.trash ? '回收站为空' : '这里什么都没有')

function toggle(row: NodeDto) {
  const ids = new Set(selected.value)
  if (ids.has(row.id)) ids.delete(row.id)
  else ids.add(row.id)
  selected.value = ids
}
function access(row: NodeDto) {
  const rights: string[] = []
  if (row.capabilities.includes('CREATE')) rights.push('可新建')
  if (row.capabilities.includes('UPLOAD')) rights.push('可上传')
  if (row.capabilities.includes('READ')) rights.unshift(rights.length ? '可读取' : '只读')
  if (row.capabilities.includes('COPY')) rights.push('可复制')
  return rights.join(' · ') || '不可读取'
}
function canOpen(row: NodeDto) {
  return row.kind === 'FILE' || (!props.trash && row.capabilities.includes('READ'))
}
function hasMenu(row: NodeDto) {
  return props.selectable(row) || canOpen(row) || props.commands(row).length > 0
}

// 共用一个原生模态菜单，避免大目录里为每一项创建浮层。关闭后焦点回到入口。
const menu = ref<HTMLDialogElement>()
const target = ref<NodeDto>()
type Action = FileCommand | 'open' | 'select'
const icons: Record<Action, string> = {
  open: 'FolderOpen', select: 'CircleCheck', download: 'Download', share: 'Users', history: 'History',
  rename: 'Pencil', move: 'FolderInput', copy: 'Copy', trash: 'Trash2', restore: 'RotateCcw', permanent: 'Trash2',
}
const menuItems = computed(() => {
  const row = target.value
  const items: { action: Action; label: string }[] = []
  if (!row) return items
  if (canOpen(row)) items.push({ action: 'open', label: row.kind === 'DIR' ? '打开' : '快速查看' })
  if (props.selectable(row)) items.push({ action: 'select', label: selected.value.has(row.id) ? '取消选择' : '选择' })
  return items.concat(props.commands(row))
})
watch([() => props.rows, () => props.query], () => {
  menu.value?.close()
  target.value = undefined
})
async function showMenu(row: NodeDto, event: MouseEvent | KeyboardEvent) {
  if (!hasMenu(row)) return
  const anchor = (event.currentTarget as HTMLElement).closest('.entry')?.querySelector<HTMLButtonElement>('button.more')
  if (!anchor) return
  if (!(event instanceof KeyboardEvent)) anchor.focus({ preventScroll: true })
  const box = anchor.getBoundingClientRect()
  target.value = row
  await nextTick()
  const panel = menu.value
  if (!panel || target.value?.id !== row.id) return
  panel.showModal()
  const pointer = event instanceof MouseEvent && event.type === 'contextmenu'
  const x = pointer ? event.clientX : box.right
  const y = pointer ? event.clientY : box.bottom
  panel.style.left = `${Math.max(10, Math.min(innerWidth - 10, x) - panel.offsetWidth)}px`
  panel.style.top = `${Math.max(10, Math.min(innerHeight - panel.offsetHeight - 10, y))}px`
}
function moveFocus(step: number) {
  const buttons = menu.value?.querySelectorAll('button')
  if (!buttons?.length) return
  const current = Array.from(buttons).findIndex(button => button === document.activeElement)
  buttons[(current + step + buttons.length) % buttons.length].focus()
}
function choose(action: Action) {
  const row = target.value
  menu.value?.close()
  if (!row) return
  if (action === 'select') toggle(row)
  else if (action === 'open') emit('open', row)
  else emit('command', action, row)
}
</script>

<template>
  <section v-if="recent.length" class="recent" aria-label="最近修改">
    <h2>最近修改</h2>
    <div class="recents">
      <button v-for="row in recent" :key="row.id" class="recent-card" :title="row.name" @click="emit('open', row)">
        <FileArt :node="row" :thumb="thumbs.get(row.id)" cover />
        <span class="caption">
          <span class="type" :style="{ color: fileType(row).color }"><Icon :name="fileType(row).icon" /></span>
          <span class="details"><b>{{ row.name }}</b><small>{{ dateText(row.updatedAt) }}</small></span>
        </span>
      </button>
    </div>
  </section>
  <section v-if="ready" class="all" aria-label="文件浏览">
    <div class="bar">
      <h2>{{ query.trim() ? '搜索结果' : sharedEntry ? '共享目录' : trash ? '已删除' : '所有文件' }}<span>{{ visible.length }} 项</span></h2>
      <el-dropdown trigger="click" placement="bottom-end">
        <button class="sort" aria-label="排序"><Icon name="ArrowUpDown" />排序<Icon name="ChevronDown" /></button>
        <template #dropdown>
          <el-dropdown-menu class="sort-options">
            <el-dropdown-item v-for="(label, key) in options" :key="key" @click="sort = key">
              {{ label }}<Icon v-if="sort === key" name="Check" class="tick" />
            </el-dropdown-item>
            <el-dropdown-item divided @click="descending = false">升序<Icon v-if="!descending" name="Check" class="tick" /></el-dropdown-item>
            <el-dropdown-item @click="descending = true">降序<Icon v-if="descending" name="Check" class="tick" /></el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>
      <div class="layout">
        <button aria-label="网格视图" :aria-pressed="!list" @click="list = false"><Icon name="LayoutGrid" /></button>
        <button aria-label="列表视图" :aria-pressed="list" @click="list = true"><Icon name="List" /></button>
      </div>
    </div>
    <div v-if="selected.size" class="selection">
      <span>已选 {{ selected.size }} 项</span>
      <button @click="selected = new Set(available.map(row => row.id))">全选</button>
      <button @click="selected = new Set()">取消选择</button>
      <slot name="actions" />
    </div>
    <div v-if="!visible.length" class="empty" role="status">
      <Icon :name="query.trim() ? 'Search' : trash ? 'Trash2' : 'FolderOpen'" />{{ empty }}
    </div>
    <div v-else :class="list ? 'file-list' : 'file-grid'">
      <div v-if="list" class="columns" aria-hidden="true">
        <span>名称</span><span>种类</span><span>修改日期</span><span>{{ sharedEntry ? '目录权限' : '大小' }}</span>
      </div>
      <div v-for="row in visible" :key="row.id" class="entry" :class="{ chosen: selected.has(row.id) }"
        @contextmenu.prevent="showMenu(row, $event)" @keydown.shift.f10.prevent="showMenu(row, $event)"
        @keydown.context-menu.prevent="showMenu(row, $event)">
        <button class="item" :aria-label="row.name" :title="row.name" :disabled="!canOpen(row)" @click="emit('open', row)">
          <FileArt class="object" :node="row" :compact="list" :thumb="thumbs.get(row.id)" />
          <span class="details">
            <b>{{ row.name }}</b>
            <small v-if="sharedEntry" :title="row.ownerDisplayName">来自{{ row.ownerDisplayName }}</small>
            <small v-else class="summary">
              <template v-if="row.kind === 'FILE'">{{ sizeText(row.sizeBytes) }}<span v-if="list"> · </span></template>
              <template v-if="list || row.kind === 'DIR'">{{ dateText(row.updatedAt) }}</template>
            </small>
          </span>
          <small v-if="list" class="kind">{{ fileType(row).label }}</small>
          <small v-if="list" class="when">{{ dateText(row.updatedAt) }}</small>
          <small v-if="sharedEntry" class="access">{{ access(row) }}</small>
          <small v-else-if="list" class="bytes">{{ row.kind === 'DIR' ? '—' : sizeText(row.sizeBytes) }}</small>
        </button>
        <label v-if="selectable(row)" class="pick" :class="{ picking: selected.size }">
          <input type="checkbox" :aria-label="`选择：${row.name}`" :checked="selected.has(row.id)" @change="toggle(row)" />
        </label>
        <button v-if="hasMenu(row)" class="more" :aria-label="`更多：${row.name}`" aria-haspopup="dialog" @click="showMenu(row, $event)">
          <Icon name="Ellipsis" />
        </button>
      </div>
    </div>
  </section>
  <dialog ref="menu" class="file-menu" aria-label="文件操作" @click.self="menu?.close()" @close="!menu?.open && (target = undefined)"
    @keydown.down.prevent="moveFocus(1)" @keydown.up.prevent="moveFocus(-1)">
    <div v-if="target">
      <button v-for="{ action, label } in menuItems" :key="action" :class="{ danger: action === 'trash' || action === 'permanent' }"
        @click="choose(action)"><Icon :name="action === 'open' && target.kind === 'FILE' ? 'Eye' : icons[action]" />{{ label }}</button>
    </div>
  </dialog>
</template>

<style scoped>
button { font: inherit; color: inherit; cursor: pointer; border: 0; padding: 0; background: none; }
button:disabled { cursor: default; }
h2 { font-size: 20px; line-height: 32px; margin: 0; font-weight: 640; letter-spacing: -.02em; }
.recent { margin-top: 32px; }
.recents { margin-top: 16px; display: grid; gap: clamp(14px, 1.45vw, 26px); grid-template-columns: repeat(4, minmax(0, 1fr)); }
.recent-card {
  background: var(--card); box-shadow: var(--shadow); border: 1px solid var(--line); border-radius: 16px;
  overflow: hidden; text-align: left; transition: transform var(--duration), box-shadow var(--duration);
}
.caption { display: flex; align-items: center; gap: 10px; padding: 13px 14px 14px; }
.type { display: grid; flex: none; place-items: center; width: 31px; height: 31px; background: color-mix(in srgb, currentColor 10%, transparent); border-radius: 8px; }
.type svg { width: 18px; height: 18px; }
.details { min-width: 0; display: block; }
b, small { display: block; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
b { font-size: 14px; font-weight: 540; line-height: 1.45; }
small { font-size: 12px; line-height: 1.5; margin-top: 3px; color: var(--sub); font-variant-numeric: tabular-nums; }
.all { margin-top: 36px; }
.bar, .sort, .layout, .layout button, .selection { display: flex; align-items: center; }
.bar { gap: 10px; margin-bottom: 16px; }
.bar h2 { margin-right: auto; }
h2 span { font-size: 13px; font-weight: 450; color: var(--sub); margin-left: 9px; vertical-align: 1px; }
.sort { color: var(--sub); gap: 5px; padding: 6px 8px; border-radius: 8px; font-size: 13px; }
.sort svg, .tick { width: 15px; height: 15px; }
.tick { margin-left: 8px; color: var(--active-text); }
.layout { --pressed: var(--card); padding: 3px; border-radius: 10px; background: var(--chip); gap: 2px; }
.layout button { justify-content: center; height: 26px; width: 34px; border-radius: 7px; color: var(--sub); }
.layout svg { width: 16px; height: 16px; stroke-width: 2; }
.layout [aria-pressed=true] { color: var(--ink); background: var(--pressed); box-shadow: 0 1px 4px #07132720; }
:global(html[data-theme=dark] .files .layout) { --pressed: #51545a; }
.selection { flex-wrap: wrap; gap: 8px; margin-bottom: 16px; padding: 6px 12px; border-radius: 12px; background: var(--soft); }
.selection button { color: var(--active-text); padding: 0 5px; min-height: 34px; }
.empty { display: grid; place-items: center; gap: 16px; padding: 12vh 0; color: var(--sub); }
.empty svg { width: 52px; height: 52px; color: var(--faint); stroke-width: 1.2; }
.file-grid { display: grid; grid-template-columns: repeat(6, minmax(0, 1fr)); margin: 0 -9px; gap: 14px 9px; }
.entry { position: relative; min-width: 0; border-radius: 15px; transition: background var(--duration); }
.item { width: 100%; height: 100%; border-radius: inherit; display: block; padding: 12px 8px; }
.object { height: clamp(84px, 7.4vw, 124px); transition: transform var(--duration); }
.file-grid .details { margin-top: 12px; }
.more, .pick {
  position: absolute; top: 1px; width: 32px; height: 32px; display: grid; place-items: center;
  cursor: pointer; color: var(--sub); transition: opacity var(--duration);
}
.more { right: 1px; border-radius: 10px; }
.more svg, .pick input { width: 22px; height: 22px; border-radius: 50%; background: var(--card); box-shadow: 0 1px 4px var(--line), 0 0 0 1px var(--line); }
.more svg { padding: 3px; }
.pick { left: 1px; }
.pick input { cursor: pointer; margin: 0; appearance: none; }
.pick input:checked { background: #0671e4; border: 1px solid white; }
.pick input:checked::before { content: ''; display: block; width: 5px; height: 10px; border: solid white; border-width: 0 2px 2px 0; transform: translate(7px, 3px) rotate(45deg); }
.file-list { --columns: minmax(0, 2.1fr) 19% 21% 15%; }
.columns, .file-list .item { display: grid; align-items: center; grid-template-columns: var(--columns); padding: 0 40px 0 10px; text-align: left; }
.columns { min-height: 33px; border-radius: 8px; background: var(--soft); color: var(--sub); font-size: 12px; }
.columns span:first-child { padding-left: 8px; }
.file-list .entry { border-bottom: 1px solid var(--line); border-radius: 0; }
.file-list .item { min-height: 61px; grid-template-columns: 55px minmax(0, 1fr) 19% 21% 15%; }
.file-list .details { padding-right: 12px; }
.file-list .object { height: 34px; width: 40px; }
.file-list small { font-size: 13px; margin: 0; }
.file-list .summary { display: none; }
.file-list .more, .file-list .pick { top: 50%; transform: translateY(-50%); }
.file-list .pick { left: 14px; }
.file-list .more svg { background: none; box-shadow: none; padding: 2px; }
.access { overflow-wrap: anywhere; white-space: normal; }
@media (hover: hover) and (min-width: 741px) {
  .recent-card:hover { transform: translateY(-3px); box-shadow: 0 7px 22px #16487519; }
  .entry:hover, .sort:hover, .more:hover { background: var(--hover); border-radius: 12px; }
  .file-grid .entry:hover .object { transform: translateY(-2px); }
  .file-grid .entry:not(:hover, :focus-within) .more, .entry:not(:hover, :focus-within) .pick:not(.picking) { opacity: 0; pointer-events: none; }
}
.entry.chosen { background: var(--active); border-radius: 12px; }
.file-menu {
  position: fixed; inset: auto; margin: 0; padding: 5px; width: 178px; max-height: calc(100dvh - 20px); color: var(--ink);
  background: var(--card); border: 1px solid var(--line); border-radius: 14px; box-shadow: 0 8px 32px #12214326;
}
.file-menu::backdrop { background: transparent; }
.file-menu button { display: flex; align-items: center; gap: 11px; min-height: 36px; padding: 0 12px; width: 100%; border-radius: 9px; }
.file-menu svg { width: 17px; height: 17px; }
.file-menu button:hover { background: var(--hover); }
.danger { color: #bd302b; margin-top: 5px; position: relative; }
:global(html[data-theme=dark] .file-menu .danger) { color: #ff948f; }
.danger::before { content: ''; position: absolute; top: -3px; inset-inline: 7px; border-top: 1px solid var(--line); }
@media (max-width: 1230px) {
  .file-grid { grid-template-columns: repeat(5, minmax(0, 1fr)); gap: 10px 5px; }
  .object { height: 86px; }
  .caption { padding: 11px 10px; gap: 7px; }
  .type { width: 24px; height: 24px; border-radius: 7px; }
  .type svg { width: 15px; height: 15px; }
  b { font-size: 13px; }
}
@media (max-width: 740px), (hover: none) {
  .pick:not(.picking, :focus-within) { opacity: 0; pointer-events: none; }
  .more, .pick { width: 44px; height: 44px; }
  .file-grid .more { top: -8px; right: -7px; }
  .file-grid .pick { top: -8px; left: -7px; }
  .file-menu button, .selection button, .layout button, .sort { min-height: 44px; min-width: 44px; }
  .layout { padding: 0; position: relative; background: none; }
  .layout button { position: relative; }
  .layout::before { content: ''; position: absolute; inset: 6px 0; border-radius: 10px; background: var(--chip); }
  .layout button[aria-pressed] { box-shadow: none; background: none; }
  .layout [aria-pressed=true]::after {
    content: ''; position: absolute; border-radius: 7px; inset: 9px 3px; box-shadow: 0 1px 4px #07132720; background: var(--pressed);
  }
  .layout svg { z-index: 1; }
  .sort-options :deep(.el-dropdown-menu__item) { min-height: 44px; }
}
@media (max-width: 740px) {
  h2 { font-size: 17px; }
  h2 span, .columns, .file-list .kind, .file-list .when, .file-list .bytes { display: none; }
  .recent { margin-top: 21px; }
  .recents { display: flex; overflow-x: auto; gap: 13px; margin: 12px calc(-1 * var(--pad)) 0; padding: 2px var(--pad) 10px;
    scrollbar-width: none; scroll-snap-type: x mandatory; scroll-padding-left: var(--pad); }
  .recent-card { flex: none; width: clamp(170px, 44vw, 226px); border-radius: 14px; scroll-snap-align: start; }
  .caption { padding: 10px; }
  .all { margin-top: 17px; }
  .bar { gap: 5px; margin-bottom: 12px; min-height: 32px; }
  .layout, .bar :deep(.el-dropdown) { margin-block: -6px; }
  .sort { gap: 3px; padding: 0 4px; }
  .file-grid { grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 8px 3px; }
  .file-grid .item { padding: 10px 4px; }
  .file-grid .details { margin-top: 9px; }
  .object { height: clamp(66px, 18.5vw, 90px); }
  .file-list .item { grid-template-columns: 52px minmax(0, 1fr); padding: 8px 44px 8px 4px; }
  .file-list .summary, .file-list .access { display: block; }
  .file-list .access { grid-column: 2; }
  .file-list small { font-size: 12px; }
  .file-list .pick { left: 1px; }
  b { font-size: 12px; font-weight: 520; }
}
@media (max-width: 380px) {
  .type { display: none; }
  /* 页面边距缩到 15px，给两侧按钮的外扩触控区留出 7px。 */
  .file-grid { margin-inline: -8px; }
}
</style>
