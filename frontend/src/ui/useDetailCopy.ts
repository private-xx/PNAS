import { ref, watch, type Ref } from 'vue'

/** 折叠、切换行或轮询更新错误后，旧的剪贴板回执不再属于当前详情。 */
export function useDetailCopy(active: () => boolean, expanded: Ref<string>, content?: () => string | null | undefined) {
  const copying = ref(false)
  const copyMessage = ref('')
  let revision = 0
  watch([expanded, () => content?.()], () => {
    revision++
    copyMessage.value = ''
  }, { flush: 'sync' })

  async function copy(text: string) {
    if (!active() || copying.value) return
    const id = revision
    copying.value = true
    copyMessage.value = ''
    try {
      await navigator.clipboard.writeText(text)
      if (active() && revision === id) copyMessage.value = '已复制'
    } catch {
      if (active() && revision === id) copyMessage.value = '复制失败，请选择文字手动复制。'
    } finally { copying.value = false }
  }
  return { copy, copying, copyMessage }
}
