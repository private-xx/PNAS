import { inject, provide, ref, watch, type InjectionKey, type Ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type { FileArea } from '@/components/useFileLocation'

interface Navigation {
  area: Ref<FileArea>
  entryId: Ref<number>
  enter(area: FileArea): Promise<void>
  takeEntry(): FileArea
  immersive: Ref<boolean>
  beforeLogout?: () => boolean | Promise<boolean>
}

const navigationKey: InjectionKey<Navigation> = Symbol('navigation')

export function provideNavigation(): Navigation {
  const route = useRoute()
  const router = useRouter()
  const area = ref<FileArea>('home')
  const entryId = ref(0)
  const immersive = ref(false)
  let pending: FileArea | undefined

  watch(() => route.name, name => {
    immersive.value = false
    if (name !== 'files') {
      pending = undefined
      area.value = 'home'
    }
  })

  async function enter(next: FileArea) {
    // 先发布目标，让跨页时首次挂载和页内重复进入读取同一个命令。
    pending = next
    area.value = next
    const id = ++entryId.value
    if (route.name !== 'files') {
      try {
        await router.push({ name: 'files' })
      } finally {
        if (id === entryId.value && route.name !== 'files') {
          pending = undefined
          area.value = 'home'
        }
      }
    }
  }

  // area 同时用于侧栏高亮，历史回放更新高亮不应生成下一次进入命令。
  function takeEntry(): FileArea {
    const target = pending ?? 'home'
    pending = undefined
    return target
  }

  const navigation = { area, entryId, enter, takeEntry, immersive }
  provide(navigationKey, navigation)
  return navigation
}

export function useNavigation(): Navigation {
  const navigation = inject(navigationKey)
  if (!navigation) throw new Error('useNavigation 需要在 AppShell 中使用')
  return navigation
}
