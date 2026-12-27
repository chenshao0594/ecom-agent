<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { ArrowRight, Building2, LockKeyhole } from 'lucide-vue-next'
import { api, session, type Session } from './api'
import WorkspaceView from './Workspace.vue'
import Platform from './Platform.vue'
import logo from './assets/logo.svg'
import plane from './assets/plane.svg'

const state = ref<Session>(),
  login = ref(''),
  password = ref(''),
  error = ref(''),
  busy = ref(false)
const route = ref(location.hash.slice(1).split('/').filter(Boolean))
const org = computed(
  () => state.value?.workspaces?.find((w) => w.id === route.value[0]) ?? state.value?.workspaces?.[0],
)
const platformEntry = location.pathname.startsWith('/platform')
function current() {
  route.value = location.hash.slice(1).split('/').filter(Boolean)
}
async function load() {
  try {
    state.value = await session()
  } catch (e) {
    error.value = (e as Error).message
  }
}
async function signIn() {
  busy.value = true
  error.value = ''
  try {
    await session()
    await api(
      '/api/login',
      'POST',
      new URLSearchParams({
        username: login.value,
        password: password.value,
        entry: platformEntry ? 'platform' : 'workspace',
      }),
    )
    password.value = ''
    await load()
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
async function signOut() {
  try {
    await api('/api/logout', 'POST')
    location.hash = ''
    await load()
  } catch (e) {
    error.value = (e as Error).message
  }
}
function expired() {
  state.value = undefined
  void load()
}
onMounted(() => {
  void load()
  window.addEventListener('hashchange', current)
  window.addEventListener('session-expired', expired)
})
onUnmounted(() => {
  window.removeEventListener('hashchange', current)
  window.removeEventListener('session-expired', expired)
})
</script>
<template>
  <main v-if="!state?.login" class="login-page">
    <section class="login-art">
      <div class="brand">
        <img :src="logo" alt="" />
        Ecom Agent
      </div>
      <div>
        <img class="login-plane" :src="plane" alt="" />
        <h1>跨境电商运营工作台</h1>
        <p>调研市场机会，核算商品利润，跟踪试卖结果。</p>
      </div>
    </section>
    <form class="login-form" @submit.prevent="signIn">
      <div class="big-icon"><Building2 :size="28" /></div>
      <h2>{{ platformEntry ? '登录平台管理端' : '登录企业工作台' }}</h2>
      <label>
        账号
        <input v-model.trim="login" autocomplete="username" required autofocus />
      </label>
      <label>
        密码
        <input v-model="password" type="password" autocomplete="current-password" required />
      </label>
      <p v-if="error" class="alert" role="alert">{{ error }}</p>
      <button class="primary" :disabled="busy">
        {{ busy ? '正在登录' : '登录' }}
        <ArrowRight :size="16" />
      </button>
      <a class="quiet" :href="platformEntry ? '/' : '/platform'">
        <LockKeyhole :size="14" />
        {{ platformEntry ? '企业工作台入口' : '平台管理入口' }}
      </a>
    </form>
  </main>
  <Platform v-else-if="state.platform" @logout="signOut" />
  <WorkspaceView
    v-else-if="org && !platformEntry"
    :key="org.id"
    :org="org"
    :orgs="state.workspaces!"
    :login="state.login"
    :page="route[0] === org.id ? route[1] || 'home' : 'home'"
    :item-id="route[2] || ''"
    @logout="signOut"
  />
  <main v-else class="center">
    <h1>{{ platformEntry ? '当前账号没有平台管理权限' : '当前账号没有可用企业' }}</h1>
    <a v-if="platformEntry" href="/">进入企业工作台</a>
    <button @click="signOut">退出登录</button>
  </main>
</template>
