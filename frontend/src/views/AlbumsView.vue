<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { errorMessage } from '@/api/http'
import { listAlbumDates, type YearMonths } from '@/api/media'
import { isAccessLost } from '@/components/useFileLocation'
import { useSessionStore } from '@/stores/session'
import Icon from '@/ui/Icon.vue'

const session = useSessionStore()
const generation = session.generation
let disposed = false
const active = () => !disposed && session.generation === generation
const years = ref<YearMonths[]>([])
const error = ref('')
const loading = ref(false)

async function loadAlbums() {
  if (loading.value || !active()) return
  loading.value = true
  error.value = ''
  try {
    const result = await listAlbumDates()
    if (active()) years.value = result.filter(year => year.months.length)
  } catch (reason) {
    if (!active()) return
    error.value = isAccessLost(reason) ? '无权查看日期相册或内容已移除' : errorMessage(reason, '') || '加载相册失败'
  } finally {
    if (active()) loading.value = false
  }
}

onMounted(loadAlbums)
onBeforeUnmount(() => { disposed = true })
</script>

<template>
  <header>
    <h1>日期相册</h1>
    <RouterLink to="/media"><Icon name="ChevronLeft" />查看时间线</RouterLink>
  </header>
  <div v-if="loading" class="status" role="status">正在加载…</div>
  <div v-else-if="error" class="status" role="alert">
    <span>{{ error }}</span><button @click="loadAlbums">重试</button>
  </div>
  <div v-else-if="!years.length" class="status" role="status"><Icon name="CalendarDays" />暂无相册</div>
  <section v-for="year in years" :key="year.year">
    <h2>{{ year.year }} 年</h2>
    <ul>
      <li v-for="month in year.months" :key="month.period">
        <time :datetime="month.period">{{ Number(month.period.slice(5)) }} 月</time>
        <span>{{ month.count }} 项</span>
      </li>
    </ul>
  </section>
</template>

<style scoped>
header, a, .status { display: flex; align-items: center; }
header { justify-content: space-between; }
h1, h2 { margin: 0; letter-spacing: -.035em; }
h1 { font-size: 30px; line-height: 1.28; font-weight: 680; }
a, button {
  border: 0; border-radius: 11px; padding: 0 14px; height: 36px; gap: 5px; text-decoration: none;
  color: var(--active-text); background: var(--soft); font: inherit; font-weight: 500; cursor: pointer;
  transition: background var(--duration);
}
a:hover, button:hover { background: var(--hover); }
a svg { width: 16px; }
.status { flex-direction: column; justify-content: center; gap: 12px; min-height: 35vh; color: var(--sub); overflow-wrap: anywhere; }
.status svg { width: 42px; height: 42px; color: var(--faint); stroke-width: 1.4; }
section { margin-top: 36px; }
h2 { font-size: 20px; font-weight: 650; }
ul { margin: 14px 0 0; padding: 0; list-style: none; display: grid; grid-template-columns: repeat(auto-fill, minmax(156px, 1fr)); gap: 14px; }
li { display: grid; gap: 8px; padding: 18px; background: var(--soft); border-radius: 16px; font-variant-numeric: tabular-nums; }
time { font-size: 17px; font-weight: 600; }
li span { color: var(--sub); font-size: 13px; }
@media (max-width: 740px) {
  h1 { font-size: 26px; }
  a, button { height: 44px; font-size: 13px; }
  section { margin-top: 24px; }
  h2 { font-size: 17px; }
  ul { gap: 8px; margin-top: 10px; grid-template-columns: repeat(3, minmax(0, 1fr)); }
  li { padding: 14px 10px; border-radius: 12px; overflow-wrap: anywhere; }
  time { font-size: 15px; }
}
</style>
