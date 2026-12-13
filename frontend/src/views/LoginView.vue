<script setup lang="ts">
import { ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { errorMessage } from '@/api/http'
import { useSessionStore } from '@/stores/session'
import BrandMark from '@/ui/BrandMark.vue'
import Icon from '@/ui/Icon.vue'
import LoginWaves from '@/ui/LoginWaves.vue'
import { useAppearance } from '@/ui/theme'

const session = useSessionStore()
const router = useRouter()
const route = useRoute()
const { mode, set } = useAppearance()
const appearances = [
  ['light', '浅色', 'Sun'],
  ['dark', '深色', 'Moon'],
  ['system', '跟随系统', 'Monitor'],
] as const
const visible = ref(false)
const loading = ref(false)
const error = ref('')

function returnPath() {
  const target = route.query.redirect
  if (typeof target !== 'string' || !target.startsWith('/') || target.startsWith('//') || target.includes('\\')) return '/'
  // 未命名的兜底路由不算有效目标。管理员权限仍由原守卫判断。
  const { name, fullPath } = router.resolve(target)
  return name && name !== 'login' ? fullPath : '/'
}

async function submit(event: SubmitEvent) {
  if (loading.value) return
  // 使用表单当前值，兼容未触发 input 事件的密码管理器。
  const data = new FormData(event.currentTarget as HTMLFormElement)
  const username = data.get('username')
  const password = data.get('password')
  if (!username || !password) {
    error.value = '请输入用户名与密码'
    return
  }
  error.value = ''
  loading.value = true
  try {
    await session.login(String(username), String(password))
    await router.replace(returnPath())
  } catch (reason) {
    error.value = errorMessage(reason, '登录失败，请重试')
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="login">
    <LoginWaves class="waves" />
    <span class="wordmark" aria-hidden="true">PNAS</span>
    <form class="login-card" aria-labelledby="login-title" :aria-busy="loading" @submit.prevent="submit">
      <BrandMark class="logo" />
      <h1 id="login-title">登录 PNAS</h1>
      <p>访问你的个人云空间</p>
      <div class="fields">
        <div class="field">
          <Icon name="UserRound" />
          <input
            name="username" autocomplete="username" aria-label="用户名" placeholder="用户名"
            autocapitalize="none" spellcheck="false" :readonly="loading" enterkeyhint="next"
          />
        </div>
        <div class="field">
          <Icon name="LockKeyhole" />
          <input
            name="password" autocomplete="current-password" aria-label="密码" placeholder="密码"
            :type="visible ? 'text' : 'password'" :readonly="loading" enterkeyhint="go"
          />
          <button type="button" class="reveal" :aria-label="visible ? '隐藏密码' : '显示密码'" @click="visible = !visible">
            <Icon :name="visible ? 'Eye' : 'EyeOff'" />
          </button>
        </div>
      </div>
      <button type="submit" class="submit" :disabled="loading">
        {{ loading ? '正在登录…' : '登录' }} <Icon v-if="!loading" name="ArrowRight" />
      </button>
      <div v-if="error" class="note error" role="alert">{{ error }}</div>
      <div v-else class="note"><Icon name="ShieldCheck" />在公共设备上使用后请退出登录</div>
    </form>
    <div class="appearance" role="group" aria-label="外观">
      <button
        v-for="[value, label, icon] in appearances" :key="value" type="button"
        :aria-pressed="mode === value" @click="set(value)"
      >
        <Icon :name="icon" />{{ label }}
      </button>
    </div>
  </div>
</template>

<style scoped>
.login {
  --frost: rgb(255 255 255 / 65%);
  --hint: var(--deep);
  --pressed: var(--card);
  --error: #912113;
  position: relative;
  isolation: isolate;
  min-height: 100vh;
  min-height: 100dvh;
  display: grid;
  place-items: center;
  padding: calc(86px + env(safe-area-inset-top)) max(24px, env(safe-area-inset-right))
    calc(108px + env(safe-area-inset-bottom)) max(24px, env(safe-area-inset-left));
}
html[data-theme='dark'] .login {
  --frost: #192440aa;
  --hint: #d2daf6;
  --pressed: #51545a;
  --error: #ffbdb7;
}
.waves {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  z-index: -1;
  pointer-events: none;
}
.wordmark {
  position: absolute;
  top: calc(31px + env(safe-area-inset-top));
  left: max(34px, env(safe-area-inset-left));
  font-size: 20px;
  font-weight: 700;
  letter-spacing: -.045em;
}
.login-card, .appearance {
  background: var(--card);
  border: 1px solid var(--border);
}
@supports (backdrop-filter: blur(1px)) or (-webkit-backdrop-filter: blur(1px)) {
  .login-card, .appearance {
    background: var(--frost);
    -webkit-backdrop-filter: var(--blur);
    backdrop-filter: var(--blur);
  }
}
.login-card {
  --blur: blur(42px) saturate(1.35);
  width: min(386px, 100%);
  min-width: 0;
  padding: 39px 38px 33px;
  text-align: center;
  border-radius: 34px;
  box-shadow: 0 24px 82px #183b7023, inset 0 1px 1px #fff5, 0 4px 14px #243f7508;
}
html[data-theme='dark'] .login-card {
  box-shadow: 0 24px 72px #070c2754, inset 0 1px 0 #ffffff1a;
}
.logo {
  display: block;
  width: 75px;
  height: 75px;
  margin: 0 auto 20px;
  filter: drop-shadow(0 6px 10px #0d6bcb30);
}
h1 {
  margin: 0;
  font-size: 26px;
  font-weight: 680;
  line-height: 1.28;
  letter-spacing: -.03em;
}
p {
  color: var(--hint);
  margin: 9px 0 27px;
}
.fields {
  border: 1px solid var(--line);
  border-radius: 15px;
  background: var(--glass);
  margin-bottom: 16px;
}
.field {
  display: flex;
  align-items: center;
  gap: 11px;
  height: 50px;
  margin: 0 15px;
  color: var(--sub);
}
.field + .field { border-top: 1px solid var(--line); }
.field .icon { width: 18px; height: 18px; }
input, button {
  font: inherit;
  color: inherit;
  border: 0;
  background: none;
  padding: 0;
}
input {
  flex: 1;
  min-width: 0;
  height: 44px;
  font-size: 15px;
  color: var(--ink);
  border-radius: 6px;
}
input::placeholder { color: var(--sub); }
button {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  transition: background var(--duration), color var(--duration);
}
.reveal {
  width: 44px;
  height: 44px;
  margin-right: -13px;
  border-radius: 11px;
}
.reveal:hover { color: var(--active-text); }
.submit {
  width: 100%;
  height: 46px;
  border-radius: 14px;
  gap: 7px;
  font-size: 16px;
  font-weight: 500;
  background: #006de0;
  color: white;
  box-shadow: 0 2px 4px #007aff1a, inset 0 1px 0 #ffffff26;
}
.submit .icon { width: 17px; height: 17px; stroke-width: 1.95; }
.submit:hover { background: #005ec9; }
.submit:disabled { cursor: wait; opacity: .75; }
.note {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  color: var(--hint);
  font-size: 12px;
  margin-top: 21px;
}
.note .icon { width: 14px; height: 14px; }
.error { color: var(--error); font-size: 14px; overflow-wrap: anywhere; }
.appearance {
  --blur: blur(28px);
  display: flex;
  gap: 2px;
  position: absolute;
  bottom: calc(30px + env(safe-area-inset-bottom));
  padding: 4px;
  border-radius: 28px;
}
.appearance button {
  height: 29px;
  padding: 0 12px;
  border-radius: 22px;
  color: var(--hint);
  font-size: 12px;
  gap: 5px;
}
.appearance .icon { width: 14px; height: 14px; stroke-width: 2; }
.appearance button:hover { color: var(--ink); }
.appearance [aria-pressed='true'] {
  color: var(--ink);
  background: var(--pressed);
  box-shadow: 0 1px 4px #07132720, 0 0 0 .5px #1d243708;
}
@media (max-width: 740px) {
  .login-card { padding: 34px 26px; }
  .wordmark { top: calc(28px + env(safe-area-inset-top)); left: 20px; font-size: 19px; }
  p { margin-bottom: 24px; }
  input { font-size: 16px; }
  .appearance { bottom: calc(28px + env(safe-area-inset-bottom)); }
  .appearance button { height: 44px; padding: 0 8px; }
}
@media (max-width: 380px) {
  .login-card { padding: 25px 22px; }
}
@media (max-height: 620px) {
  .login { padding-top: calc(20px + env(safe-area-inset-top)); }
  .wordmark, .logo { display: none; }
  .login-card { padding-block: 20px; }
  p { margin: 5px 0 14px; }
  .note { margin-top: 12px; }
}
</style>
