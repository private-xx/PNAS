<script setup lang="ts">
import { computed, ref } from 'vue'
import type { UploadTask } from '@/components/ChunkUploader'
import Icon from '@/ui/Icon.vue'

const props = defineProps<{ tasks: UploadTask[] }>()
const emit = defineEmits<{ retry: [id: string]; cancel: [id: string]; clear: [] }>()
const expanded = ref(true)
const finished = (task: UploadTask) => task.status === 'done' || task.status === 'cancelled'
const canClear = computed(() => props.tasks.some(finished))
const summary = computed(() => {
  const pending = props.tasks.filter(t => t.status === 'uploading' || t.status === 'pending').length
  const errors = props.tasks.filter(t => t.status === 'error').length
  return [pending && `${pending} 项进行中`, errors && `${errors} 项失败`].filter(Boolean).join(' · ') || '已结束'
})
function status(task: UploadTask) {
  switch (task.status) {
    case 'pending': return '等待中'
    case 'uploading': return task.progress === 100 ? '正在提交…' : `上传中 ${task.progress}%`
    case 'done': return '已完成'
    case 'cancelled': return '已取消'
    case 'interrupted': return '已中断'
    case 'error': return task.message || '上传失败'
  }
}
</script>

<template>
  <section class="queue" aria-label="上传队列">
    <header>
      <button class="toggle" :aria-expanded="expanded" :aria-label="expanded ? '收起上传队列' : '展开上传队列'"
        aria-controls="upload-list" @click="expanded = !expanded">
        <Icon name="CloudUpload" />上传队列<Icon name="ChevronDown" class="arrow" />
      </button>
      <small role="status">{{ summary }}</small>
      <button v-if="canClear" @click="emit('clear')">清理已完成</button>
    </header>
    <ul v-show="expanded" id="upload-list">
      <li v-for="task in tasks" :key="task.id">
        <div class="detail">
          <div :title="task.file.name" class="filename">{{ task.file.name }}</div>
          <progress v-if="task.status === 'uploading'" :aria-label="task.file.name" :value="task.progress" max="100" />
          <small :class="{ error: task.status === 'error' }">{{ status(task) }}</small>
        </div>
        <button v-if="task.status === 'error'" @click="emit('retry', task.id)">重试</button>
        <button v-if="!finished(task) && task.status !== 'interrupted'" class="cancel" @click="emit('cancel', task.id)">取消</button>
      </li>
    </ul>
  </section>
</template>

<style scoped>
.queue {
  position: sticky; bottom: 22px; z-index: 6; width: min(410px, 100%); margin: 22px 0 0 auto;
  border: 1px solid var(--line); border-radius: 16px; background: var(--panel); backdrop-filter: blur(24px);
  box-shadow: 0 10px 36px #091b391a, 0 2px 8px #0b21370a;
}
header, li, button { display: flex; align-items: center; }
header { padding: 6px 8px; flex-wrap: wrap; }
button {
  min-width: 44px; min-height: 36px; border: 0; border-radius: 10px; padding: 0 8px; justify-content: center;
  color: var(--active-text); background: none; font: inherit; font-size: 13px; cursor: pointer;
  transition: background var(--duration);
}
button:hover { background: var(--hover); }
.toggle { gap: 7px; font-weight: 600; font-size: 14px; color: inherit; }
.toggle svg:first-child { color: var(--active-text); }
.arrow { width: 15px; color: var(--sub); transition: transform var(--duration); }
[aria-expanded=false] .arrow { transform: rotate(180deg); }
small, .cancel { font-size: 12px; color: var(--sub); }
header small { margin-right: auto; }
ul { padding: 0 8px; margin: 0; list-style: none; max-height: min(34dvh, 312px); overflow-y: auto; overscroll-behavior: contain; }
li { border-top: 1px solid var(--line); padding: 10px 0 10px 8px; }
.detail { flex: 1; min-width: 0; margin-right: 10px; overflow-wrap: anywhere; }
.filename { white-space: nowrap; overflow: hidden; text-overflow: ellipsis; margin-bottom: 3px; }
progress { display: block; width: 100%; height: 5px; margin: 7px 0 4px; accent-color: var(--accent); border: 0; border-radius: 5px; overflow: hidden; appearance: none; background: var(--divider); }
progress::-webkit-progress-bar { background: var(--divider); }
progress::-webkit-progress-value { background: var(--accent); border-radius: 5px; }
.error { color: #bb3232; }
:global(html[data-theme='dark'] .queue .error) { color: #ff9999; }
@media (max-width: 740px) {
  .queue { bottom: calc(90px + env(safe-area-inset-bottom)); }
  button { min-height: 44px; }
}
</style>
