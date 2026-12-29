<script setup lang="ts">
import { computed, defineAsyncComponent, onMounted, onUnmounted, ref } from 'vue'
import { ArrowRight, Building2, LockKeyhole } from 'lucide-vue-next'
import type { Session } from './api'
import { routes, setAccess } from './access'
import {
  hasSession,
  loginApi,
  logoutApi,
  lookup,
  monitorSession,
  normalizeTenantLoginName,
  platformEntry,
  system,
  type TenantInfo,
} from './auth'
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
const revision = ref(0)
const pages = computed(() => routes(state.value?.menus || []))
const org = computed(() => state.value?.workspace)
const loginName = ref(''),
  domainTenant = ref<TenantInfo | null>(null),
  resolved = ref<TenantInfo | null>(null)
const initializing = ref(true)
const LoginCaptcha = defineAsyncComponent(() => import('./LoginCaptcha.vue'))
const challenge = ref('')
let captchaEnable = false
let platformId = 0
const stop = monitorSession()

function current() {
  route.value = location.hash.slice(1).split('/').filter(Boolean)
}
async function resolveTenantContext(forceInput = false) {
  const entry = await lookup<{ platformId: number; demoTenant: string; captchaEnable: boolean }>('entry')
  platformId = entry.platformId
  captchaEnable = entry.captchaEnable
  if (platformEntry) return
  resolved.value = null
  domainTenant.value = null
  loginName.value = ''
  const website = await lookup<TenantInfo | null>(
    'get-by-website?website=' + encodeURIComponent(location.hostname),
  )
  if (website) {
    resolved.value = domainTenant.value = website
    loginName.value = website.loginName
    return
  }
  if (forceInput) return
  const target = new URLSearchParams(location.search).get('targetTenant')
  if (target && /^[0-9]+$/.test(target) && route.value[1] === 'tasks' && route.value[2]) {
    resolved.value = await lookup<TenantInfo | null>('get-simple-info?id=' + target)
    if (!resolved.value) throw new Error('目标企业不可用，请核对企业状态')
    loginName.value = resolved.value.loginName
    return
  }
  const last = localStorage.getItem('lastTenantId')
  if (last && /^[0-9]+$/.test(last)) {
    resolved.value = await lookup<TenantInfo | null>('get-simple-info?id=' + last)
    if (!resolved.value) localStorage.removeItem('lastTenantId')
  }
  loginName.value = resolved.value?.loginName || entry.demoTenant
}
async function load() {
  const data = await system<Session>('/auth/get-permission-info')
  if (
    platformEntry !== !data.workspace ||
    (domainTenant.value && data.user.tenantId !== domainTenant.value.id)
  )
    throw new Error('当前登录与企业入口不一致，请重新登录')
  if (!platformEntry && new URLSearchParams(location.search).has('targetTenant')) {
    if (data.workspace?.id !== route.value[0]) throw new Error('请使用任务所属企业的账号登录')
    history.replaceState(null, '', location.pathname + location.hash)
  }
  if (JSON.stringify(data) === JSON.stringify(state.value)) return
  setAccess(data)
  state.value = data
  revision.value++
  if (
    data.workspace &&
    (route.value[0] !== data.workspace.id || !pages.value.some((p) => p.path === route.value[1]))
  ) {
    const start =
      pages.value.find((p) => p.visible && p.path === 'home') || pages.value.find((p) => p.visible)
    location.hash = '/' + data.workspace.id + '/' + (start?.path || 'no-access')
  }
}
async function initialize() {
  try {
    await resolveTenantContext()
    if (hasSession()) await load()
  } catch (e) {
    if (hasSession()) await logoutApi().catch(() => {})
    error.value = (e as Error).message
  } finally {
    initializing.value = false
  }
}
async function signIn() {
  busy.value = true
  error.value = ''
  try {
    let id = platformId
    if (!platformEntry) {
      const shortName = normalizeTenantLoginName(loginName.value)
      const tenant =
        domainTenant.value ||
        (await lookup<TenantInfo>('get-by-login-name?loginName=' + encodeURIComponent(shortName)))
      id = tenant.id
      resolved.value = tenant
    }
    if (captchaEnable) {
      challenge.value = String(id)
      return
    }
    await authenticate(String(id))
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
async function authenticate(id: string, verification?: string) {
  busy.value = true
  challenge.value = ''
  try {
    await loginApi(id, login.value, password.value, verification)
    password.value = ''
    await load()
  } catch (e) {
    if (hasSession()) await logoutApi().catch(() => {})
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
async function signOut(switching = false) {
  setAccess()
  state.value = undefined
  login.value = password.value = error.value = ''
  location.hash = ''
  initializing.value = true
  try {
    await logoutApi()
    if (switching) localStorage.removeItem('lastTenantId')
    await resolveTenantContext(switching)
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    initializing.value = false
  }
}
function expired(event: Event) {
  setAccess()
  state.value = undefined
  password.value = ''
  error.value = (event as CustomEvent<string>).detail
}
let updating = false
async function syncPermissions() {
  if (!state.value || !hasSession() || updating || document.hidden) return
  updating = true
  try {
    await load()
  } catch {
    /* next refresh retries transient errors */
  } finally {
    updating = false
  }
}
const pollAccess = setInterval(syncPermissions, 30000)
onMounted(() => {
  window.addEventListener('focus', syncPermissions)
  window.addEventListener('access-changed', syncPermissions)
  window.addEventListener('hashchange', current)
  window.addEventListener('session-expired', expired)
  void initialize()
})
onUnmounted(() => {
  clearInterval(pollAccess)
  window.removeEventListener('focus', syncPermissions)
  window.removeEventListener('access-changed', syncPermissions)
  stop()
  window.removeEventListener('hashchange', current)
  window.removeEventListener('session-expired', expired)
})
</script>
<template>
  <main v-if="initializing" class="center">正在确认企业和登录状态…</main>
  <main v-else-if="!state" class="login-page">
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
      <label v-if="!platformEntry">
        企业简称
        <input
          v-model.trim="loginName"
          :readonly="!!domainTenant"
          autocomplete="organization"
          placeholder="请输入企业登录简称"
          required
          @input="resolved = null"
        />
      </label>
      <small v-if="resolved">{{ resolved.name }}{{ domainTenant ? ' · 已按域名识别' : '' }}</small>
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
    <LoginCaptcha
      v-if="challenge"
      :tenant-id="challenge"
      @success="authenticate(challenge, $event)"
      @cancel="challenge = ''"
    />
  </main>
  <Platform
    v-else-if="platformEntry"
    :key="revision"
    :pages="pages"
    :identity="state.user"
    @logout="signOut()"
  />
  <WorkspaceView
    v-else-if="org"
    :key="revision"
    :org="org"
    :menus="pages"
    :identity="state.user"
    :roles="state.roles"
    :login="state.user.username"
    :route="route[0] === org.id ? route[1] || 'home' : 'home'"
    :item-id="route[2] || ''"
    :linked-shop="route[3]"
    :can-switch="!domainTenant"
    @logout="signOut()"
    @switch-tenant="signOut(true)"
  />
</template>
