import { createApp, h, render } from 'vue'
import { createPinia } from 'pinia'
import ElementPlus from 'element-plus'
import 'element-plus/dist/index.css'
import 'element-plus/theme-chalk/dark/css-vars.css'
import { disposeAppearance } from './ui/theme'
import App from './App.vue'
import router from './router'
import './style.css'

const app = createApp(App).use(createPinia()).use(router).use(ElementPlus)
app.onUnmount(disposeAppearance)
const container = document.getElementById('app')!
void router.isReady().then(
  () => app.mount(container),
  () => {
    // 首次导航失败时不能依赖尚未下载的页面组件。
    render(h('main', { role: 'alert', class: 'startup-error' }, [
      h('p', '页面加载失败，请检查网络后重试。'),
      h('button', { onClick: () => window.location.reload() }, '重新加载'),
    ]), container)
  },
)
