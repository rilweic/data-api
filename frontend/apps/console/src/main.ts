import { installElementPlus } from '@data-api/shared/element-plus'
import 'element-plus/dist/index.css'
import '@data-api/shared/styles/ant-theme.css'
import { createPinia } from 'pinia'
import { createApp } from 'vue'

import App from './App.vue'
import router from './router'

const app = createApp(App).use(createPinia()).use(router)
installElementPlus(app)
app.mount('#app')
