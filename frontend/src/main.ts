import { createApp } from 'vue'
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
void router.isReady().then(() => app.mount('#app'))
