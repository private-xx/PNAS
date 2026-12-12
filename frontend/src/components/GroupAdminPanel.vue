<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { errorMessage } from '@/api/http'
import { deleteGroup, listGroups, saveGroup, setMembership, type GroupDto, type UserAdminDto } from '@/api/security'
import { deleteGroupWarning, type ConfirmAction } from './adminWorkflows'

const props = defineProps<{ users: UserAdminDto[]; canManage: () => boolean; confirm: ConfirmAction }>()
const groups = ref<GroupDto[]>([])
const busy = ref(false)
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

async function run(action: () => Promise<void>) {
  if (!props.canManage() || busy.value) return
  busy.value = true
  error.value = ''
  try {
    await action()
  } catch (e) {
    if (props.canManage()) error.value = errorMessage(e, '组操作失败')
  } finally {
    busy.value = false
  }
}

function load() {
  return run(async () => {
    groups.value = await listGroups()
    select(group.value?.id ?? groups.value[0]?.id ?? '')
  })
}

function save(current?: GroupDto) {
  const value = (current ? rename : name).value.trim()
  if (!value || value === current?.name) return
  return run(async () => {
    const updated = await saveGroup(value, current?.id)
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
    Object.assign(current, await setMembership(current.id, id, add))
    userId.value = ''
  })
}

function remove(current: GroupDto) {
  return run(async () => {
    if (!await props.confirm(deleteGroupWarning(current.name), '删除组', '确认删组') || !props.canManage()) return
    await deleteGroup(current.id)
    groups.value = groups.value.filter(g => g.id !== current.id)
    select(groups.value[0]?.id ?? '')
  })
}

onMounted(load)
</script>

<template>
  <el-card shadow="never">
    <template #header>
      <div class="line"><strong>用户组</strong><el-button :loading="busy" @click="load">刷新组</el-button></div>
    </template>
    <form class="line" @submit.prevent="save()">
      <el-input v-model="name" aria-label="新组名" placeholder="新组名" :disabled="busy" />
      <el-button type="primary" native-type="submit" :disabled="busy || !name.trim()">新建组</el-button>
    </form>
    <template v-if="group">
      <label class="line">当前组
        <select :value="selected" :disabled="busy" @change="select(($event.target as HTMLSelectElement).value)">
          <option v-for="g in groups" :key="g.id" :value="g.id">{{ g.name }}（{{ g.members.length }}）</option>
        </select>
      </label>
      <form class="line" @submit.prevent="save(group)">
        <el-input v-model="rename" aria-label="组名" :disabled="busy" />
        <el-button native-type="submit" :disabled="busy || !rename.trim() || rename.trim() === group.name">改组名</el-button>
        <el-button type="danger" plain :disabled="busy" @click="remove(group)">删除组</el-button>
      </form>
      <div class="line">
        <select v-model="userId" aria-label="待添加账号" :disabled="busy">
          <option value="">{{ choices.length ? '选择启用的账号' : '没有可添加的账号' }}</option>
          <option v-for="u in choices" :key="u.id" :value="u.id">{{ u.displayName }} · {{ u.username }}</option>
        </select>
        <el-button :disabled="busy || !userId" @click="change(group, userId, true)">添加成员</el-button>
      </div>
      <div v-for="m in group.members" :key="m.id" class="line member">
        {{ m.username }}
        <el-button plain type="danger" :disabled="busy" @click="change(group, m.id, false)">移除成员</el-button>
      </div>
    </template>
    <p v-else-if="!busy && !error">暂无用户组</p>
    <el-alert v-if="error" role="alert" :title="error" type="error" :closable="false" />
  </el-card>
</template>

<style scoped>
.line {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 0.5rem;
  overflow-wrap: anywhere;
}
.line + .line, .el-alert { margin-top: 0.75rem; }
.line .el-button { margin: 0; }
.member { border-top: 1px solid var(--el-border-color-lighter); padding-top: 0.5rem; }
.el-input, select { flex: 1 1 8rem; min-width: 0; }
select {
  height: 36px;
  border: 1px solid var(--el-border-color);
  border-radius: 4px;
  background: white;
  color: var(--el-text-color-regular);
  padding: 0 0.5rem;
}
</style>
