import { inject, provide, ref, watch, type InjectionKey, type Ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type { FileArea } from '@/components/useFileLocation'

interface Navigation {
  area: Ref<FileArea>
  entryId: Ref<number>
  enter(area: FileArea): Promise<void>
  immersive: Ref<boolean>
}

const navigationKey: InjectionKey<Navigation> = Symbol('navigation')

export function provideNavigation(): Navigation {
  const route = useRoute()
  const router = useRouter()
  const area = ref<FileArea>('home')
  const entryId = ref(0)
  const immersive = ref(false)

  watch(() => route.name, name => {
    immersive.value = false
    if (name !== 'files') area.value = 'home'
  })

  async function enter(next: FileArea) {
    // 先发布目标，让跨页时首次挂载和页内重复进入读取同一个命令。
    area.value = next
    entryId.value++
    if (route.name !== 'files') await router.push({ name: 'files' })
  }

  const navigation = { area, entryId, enter, immersive }
  provide(navigationKey, navigation)
  return navigation
}

export function useNavigation(): Navigation {
  const navigation = inject(navigationKey)
  if (!navigation) throw new Error('useNavigation 需要在 AppShell 中使用')
  return navigation
}
