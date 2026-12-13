<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { isAxiosError } from 'axios'
import { errorMessage } from '@/api/http'
import { deleteGroup, listGroups, saveGroup, setMembership, type GroupDto, type UserAdminDto } from '@/api/security'
import { deleteGroupWarning, type ConfirmAction } from './adminWorkflows'

const props = defineProps<{ users: UserAdminDto[]; canManage: () => boolean; confirm: ConfirmAction }>()
const emit = defineEmits<{ denied: [] }>()
const stale = ref(false)
const groups = ref<GroupDto[]>([])
const busy = ref(false)
const disabled = computed(() => busy.value || stale.value)
const error = ref('')
const name = ref('')
const selected = ref('')
const rename = ref('')
const userId = ref('')
const group = computed(() => groups.value.find(g => g.id === selected.value))
const choices = computed(() => props.users.filter(u => u.status === 'ACTIVE' && !group.value?.members.some(m => m.id === u.id)))

function select(id: string) {
  selected.value = id
  rename.value = group.value?.name ?? ''
  userId.value = ''
  error.value = ''
}

async function run(action: () => Promise<void>, loading = false) {
  if (!props.canManage() || busy.value || (stale.value && !loading)) return
  busy.value = true
  error.value = ''
  try {
    await action()
  } catch (e) {
    if (!props.canManage()) return
    if (isAxiosError(e) && e.response?.status === 403) return emit('denied')
    stale.value = true
    const message = errorMessage(e, '组操作失败')
    error.value = `${message} · ${groups.value.length ? '数据可能已过期，请刷新组。' : '请刷新组后重试。'}`
  } finally {
    if (props.canManage()) busy.value = false
  }
}

function load() {
  return run(async () => {
    const result = await listGroups()
    if (!props.canManage()) return
    stale.value = false
    groups.value = result
    select(group.value?.id ?? groups.value[0]?.id ?? '')
  }, true)
}

function save(current?: GroupDto) {
  const value = (current ? rename : name).value.trim()
  if (!value || value === current?.name) return
  return run(async () => {
    const updated = await saveGroup(value, current?.id)
    if (!props.canManage()) return
    if (current) Object.assign(current, updated)
    else {
      groups.value.push(updated)
      name.value = ''
    }
    select(updated.id)
  })
}

function change(current: GroupDto, id: string, add: boolean) {
  const user = add ? choices.value.find(u => u.id === id) : current.members.find(m => m.id === id)
  if (!user) return
  return run(async () => {
    const action = add ? '添加成员' : '移除成员'
    if (!await props.confirm(`将「${user.username}」${add ? '加入' : '移出'}「${current.name}」，其组授权将随之改变。`, action, action)) return
    if (!props.canManage()) return
    const updated = await setMembership(current.id, id, add)
    if (!props.canManage()) return
    Object.assign(current, updated)
    userId.value = ''
  })
}

function remove(current: GroupDto) {
  return run(async () => {
    if (!await props.confirm(deleteGroupWarning(current.name), '删除组', '确认删组') || !props.canManage()) return
    await deleteGroup(current.id)
    if (!props.canManage()) return
    groups.value = groups.value.filter(g => g.id !== current.id)
    select(groups.value[0]?.id ?? '')
  })
}

onMounted(load)
</script>

<template>
  <section aria-label="用户组">
    <div class="bar"><h2>用户组</h2><button :disabled="busy" @click="load">刷新组</button></div>
    <div class="card stack">
      <form class="line" @submit.prevent="save()">
        <input v-model="name" class="grow" aria-label="新组名" placeholder="新组名" :disabled="disabled" />
        <button class="primary" :disabled="disabled || !name.trim()">新建组</button>
      </form>
      <div v-if="error" role="alert" class="issue">{{ error }}</div>
      <template v-if="group">
        <label class="line">当前组
          <select class="grow" :value="selected" :disabled="disabled" @change="select(($event.target as HTMLSelectElement).value)">
            <option v-for="g in groups" :key="g.id" :value="g.id">{{ g.name }}（{{ g.members.length }}）</option>
          </select>
        </label>
        <form class="line" @submit.prevent="save(group)">
          <input v-model="rename" class="grow" aria-label="组名" :disabled="disabled" />
          <button :disabled="disabled || !rename.trim() || rename.trim() === group.name">改组名</button>
          <button type="button" class="danger" :disabled="disabled" @click="remove(group)">删除组</button>
        </form>
        <h3>组成员</h3>
        <div class="line">
          <select v-model="userId" class="grow" aria-label="待添加账号" :disabled="disabled">
            <option value="">{{ choices.length ? '选择启用的账号' : '没有可添加的账号' }}</option>
            <option v-for="u in choices" :key="u.id" :value="u.id">{{ u.displayName }} · {{ u.username }}</option>
          </select>
          <button :disabled="disabled || !choices.some(u => u.id === userId)" @click="change(group, userId, true)">添加成员</button>
        </div>
        <div v-if="!group.members.length" class="meta">暂无组成员</div>
        <div v-for="m in group.members" :key="m.id" class="bar">
          <span>{{ m.username }}</span>
          <button class="danger" :disabled="disabled" @click="change(group, m.id, false)">移除成员</button>
        </div>
      </template>
      <div v-else-if="!error" class="meta">{{ busy ? '正在加载用户组…' : '暂无用户组' }}</div>
    </div>
  </section>
</template>
