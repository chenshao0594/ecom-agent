<script setup lang="ts">
import { loginStages as stage, duration } from './metering'
import { can } from './access'
import { computed, nextTick, onMounted, onUnmounted, ref } from 'vue'
import type RFB from '@novnc/novnc'
import { api, ApiError, time, type Shop, type Workspace } from './api'

type Job = {
  id: string
  state: string
  actor: string
  owned: number
  source_mode: string
  market: string
  login_locale?: string
  login_zone?: string
  remote_id: string
  created_at: string
  finished_at: string | null
  deadline: string
  elapsed: number
  remaining: number
  message: string
  connection_id: string | null
}
type Ticket = {
  path: string
  tenant: string
  id: string
  run: string
  ticket: string
  permission: 'VIEW' | 'CONTROL'
}
const p = defineProps<{ endpoint: string; historyId?: string; org: Workspace; shop: Shop }>()
const emit = defineEmits<{ authorized: [id: string] }>()
type Grant = { remote_id: string; expires_at: string }
const jobs = ref<Job[]>([]),
  grants = ref<Grant[]>([]),
  modes = ref<string[]>([]),
  mode = ref('DEMO'),
  error = ref(''),
  statusError = ref(''),
  liveIssue = ref(''),
  loaded = ref(false),
  busy = ref(false)
const availability = {
  READY: '桌面已就绪',
  BUSY: '桌面名额已满，请稍后重试',
  POLLING_LOST: '桌面未收到近期调度回执，请检查服务通信',
  OFFLINE: '桌面暂时不可用，请检查桌面服务',
}
type Readiness = { dedicated: boolean; state: keyof typeof availability; sandbox?: boolean | null }
const checking = ref(false),
  lastCheck = ref('')
const job = computed(() => jobs.value[0])
const active = computed(() => job.value && !job.value.finished_at)
const mayLogin = can('ecom:sync:login') && can('ecom:sync:connect')
const owner = computed(() => job.value?.owned === 1 && mayLogin)
const control = computed(() => job.value?.state === 'MANUAL' && owner.value)
const canConnect = computed(() => !statusError.value && (job.value?.state === 'WAITING' || control.value))
const selected = ref<Pick<Job, 'id' | 'created_at' | 'actor' | 'source_mode' | 'market' | 'state' | 'message'> & { elapsed_ms?: number }>()
const selectedError = ref('')
const secure = location.protocol === 'https:'
const blocked = computed(
  () =>
    !secure && (mode.value === 'LIVE' || !['localhost', '127.0.0.1', '[::1]'].includes(location.hostname)),
)
const screen = ref<HTMLElement>(),
  link = ref<'off' | 'connecting' | 'on'>('off')
let socket: WebSocket | undefined, rfb: RFB | undefined, timer: ReturnType<typeof setTimeout> | undefined
let alive = true,
  revision = 0,
  stream = 0,
  failures = 0

async function checkDesktop() {
  if (!mayLogin || checking.value) return
  checking.value = true
  lastCheck.value = ''
  const endpoint = p.endpoint
  try {
    const result = await api<Readiness>(endpoint + '/readiness')
    if (!alive || endpoint !== p.endpoint || statusError.value) return
    const sandbox =
      result.sandbox == null ? '' : result.sandbox ? ' · Chromium 沙箱已启用' : ' · Chromium 沙箱未启用'
    lastCheck.value = `上次检查 ${new Date().toLocaleTimeString()} · ${result.dedicated ? '企业专用桌面' : '共享桌面服务'} · ${availability[result.state]}${sandbox}`
  } catch (e) {
    if (alive && endpoint === p.endpoint && !statusError.value) lastCheck.value = (e as Error).message
  } finally {
    checking.value = false
  }
}

function close() {
  ++stream
  link.value = 'off'
  rfb?.disconnect()
  socket?.close()
  rfb = undefined
  socket = undefined
  screen.value?.replaceChildren()
}
async function load() {
  clearTimeout(timer)
  const version = ++revision
  try {
    const data = await api<{ modes: string[]; jobs: Job[]; grants: Grant[]; liveIssue?: string }>(p.endpoint)
    if (!alive || version !== revision) return
    failures = 0
    statusError.value = ''
    loaded.value = true
    const previous = job.value
    modes.value = data.modes
    grants.value = data.grants
    liveIssue.value = data.liveIssue || ''
    jobs.value = data.jobs
    if (p.historyId && selected.value?.elapsed_ms == null) {
      try {
        const snapshot = await api<NonNullable<typeof selected.value>>(p.endpoint + '/history/' + p.historyId)
        if (!alive || version !== revision) return
        selected.value = snapshot
        selectedError.value = ''
      } catch (e) {
        if (!alive || version !== revision) return
        selected.value = undefined
        selectedError.value = (e as Error).message
      }
    }
    if (active.value) mode.value = job.value.source_mode
    else if (!data.modes.includes(mode.value)) mode.value = data.modes[0] || ''
    if (previous && previous.state !== job.value?.state) error.value = ''
    if (!canConnect.value || previous?.id !== job.value?.id || previous?.state !== job.value?.state) close()
    if (
      previous &&
      previous.state !== 'AUTHORIZED' &&
      job.value?.state === 'AUTHORIZED' &&
      job.value.connection_id
    ) {
      emit('authorized', job.value.connection_id)
    }
  } catch (e) {
    if (!alive || version !== revision) return
    close()
    error.value = ''
    lastCheck.value = ''
    const retry = !(e instanceof ApiError) || e.status >= 500 || [408, 429].includes(e.status)
    if (!retry) {
      selected.value = undefined
      jobs.value = []
      modes.value = []
      grants.value = []
      statusError.value = (e as Error).message
      return
    }
    const seconds = Math.min(15, 2 ** Math.min(4, failures++))
    statusError.value = `登录状态读取中断，${seconds} 秒后重试。恢复后可手动重新连接桌面。`
    timer = setTimeout(load, seconds * 1000)
    return
  }
  if (alive && version === revision && active.value) timer = setTimeout(load, 1100)
}
async function connect() {
  if (!canConnect.value || !alive) return
  close()
  const current = stream
  link.value = 'connecting'
  error.value = ''
  await nextTick()
  try {
    const { default: Client } = await import('@novnc/novnc')
    if (!alive || current !== stream) return
    const { tenant, id, run, ticket, permission, path } = await api<Ticket>(
      p.endpoint + '/' + job.value.id + '/ticket',
      'POST',
    )
    if (!alive || current !== stream) return
    if ((permission === 'CONTROL') !== control.value) throw new Error('接管状态已变更，请刷新')
    const ws = new WebSocket((secure ? 'wss://' : 'ws://') + location.host + path)
    socket = ws
    const disconnected = () => {
      if (current === stream) {
        close()
        void load().then(() => {
          if (alive && canConnect.value && link.value === 'off') {
            error.value = '桌面连接已断开，请重新连接或刷新登录状态。'
          }
        })
      }
    }
    ws.addEventListener('close', disconnected)
    ws.onopen = () => {
      if (!alive || current !== stream || !screen.value) {
        ws.close()
        return
      }
      ws.send(JSON.stringify({ tenant, id, run, ticket }))
      const client = new Client(screen.value, ws, { shared: false })
      rfb = client
      client.scaleViewport = true
      client.resizeSession = false
      client.viewOnly = permission === 'VIEW'
      client.addEventListener('connect', () => {
        if (current !== stream) return
        link.value = 'on'
        if (control.value) client.focus()
      })
      client.addEventListener('disconnect', disconnected)
    }
  } catch (e) {
    if (current === stream) {
      close()
      error.value = (e as Error).message
    }
  }
}
async function act(action: string) {
  if (busy.value) return
  busy.value = true
  clearTimeout(timer)
  ++revision
  error.value = ''
  close()
  try {
    if (action === 'start')
      await api(p.endpoint, 'POST', { requestId: crypto.randomUUID(), mode: mode.value })
    else await api(p.endpoint + '/' + job.value.id + '/' + action, 'POST')
    await load()
    if (['takeover', 'resume'].includes(action) && control.value) await connect()
  } catch (e) {
    error.value = (e as Error).message
    await load()
  } finally {
    busy.value = false
  }
}
onMounted(load)
onUnmounted(() => {
  alive = false
  clearTimeout(timer)
  close()
})
</script>
<template>
  <section class="panel seller-desktop" aria-label="店铺登录">
    <div class="section-head">
      <h2>TikTok Shop 店铺登录</h2>
      <button class="link" :disabled="busy" @click="load">刷新登录状态</button>
    </div>
    <p v-if="selectedError" class="alert" role="alert">所选登录记录无法打开 · {{ selectedError }}</p>
    <section v-if="selected && !statusError" aria-label="所选登录记录" class="inset">
      <strong>所选登录记录 · {{ selected.id.slice(0, 8) }} · {{ stage[selected.state] }}</strong>
      <p>{{ time(selected.created_at) }} · {{ selected.actor }} · {{ selected.source_mode }} · {{ selected.market }}</p>
      <p>{{ selected.message }} · 0 Token · {{ selected.elapsed_ms == null ? '尚未结束' : duration(selected.elapsed_ms) }}</p>
      <small>此处只展示登录结果。下方操作针对当前登录任务。</small>
    </section>
    <p v-if="statusError" class="alert" role="alert">{{ statusError }}</p>
    <p v-else-if="!loaded" role="status">正在读取登录状态…</p>
    <template v-else>
      <p v-if="error" class="alert" role="alert">{{ error }}</p>
      <p v-if="liveIssue" class="alert" role="alert">{{ liveIssue }}</p>
      <div v-if="mayLogin" class="desk-row">
        <button class="link" :disabled="checking" @click="checkDesktop">
          {{ checking ? '正在检查…' : '检查桌面环境' }}
        </button>
        <span role="status">{{ lastCheck }}</span>
      </div>
      <div class="desk-row" v-if="job">
        <strong :class="{ ok: job.state === 'AUTHORIZED' }">{{ stage[job.state] }}</strong>
        <span>
          {{ job.source_mode === 'DEMO' ? '本地演示' : '正式授权' }} · {{ job.market }} · {{ job.remote_id }}
        </span>
        <span v-if="job.login_locale">桌面语言 {{ job.login_locale }} · {{ job.login_zone }}</span>
        <span>{{ job.actor }} 发起 · 用时 {{ Math.max(0, job.elapsed) }} 秒</span>
        <span v-if="active">{{ time(job.deadline) }} 到期 · 剩余 {{ job.remaining }} 秒</span>
      </div>
      <p v-if="active && owner && job.remaining <= 60" class="alert">
        登录即将到期。{{ job.state === 'READY' ? '请及时交还并核验。' : '到期后桌面自动关闭，需重新登录。' }}
      </p>
      <p v-if="job && (owner || job.state !== 'MANUAL')" role="status">{{ job.message }}</p>
      <p v-for="grant in grants" :key="grant.remote_id">
        正式店铺 {{ grant.remote_id }} 的授权令牌将于 {{ time(grant.expires_at) }} 到期，请及时重新登录。
      </p>
      <template v-if="!active">
        <div v-if="mayLogin && shop.enabled && modes.length" class="desk-row">
          <label>
            登录环境
            <select v-model="mode">
              <option v-for="m of modes" :key="m" :value="m">
                {{ m === 'DEMO' ? '本地模拟店铺' : '正式卖家授权' }}
              </option>
            </select>
          </label>
          <button :disabled="busy || blocked" @click="act('start')">
            {{ job ? '重新登录店铺' : '登录店铺' }}
          </button>
        </div>
        <p v-else-if="!modes.length && !liveIssue">当前店铺还未配置卖家登录。</p>
        <p v-else-if="!mayLogin">
          请由拥有同步查询、店铺登录和连接配置权限的成员发起登录。接管前可查看等待桌面。
        </p>
        <p v-if="blocked" class="alert">请通过 HTTPS 打开工作台。仅本机演示支持 HTTP。</p>
        <p v-else-if="modes.length">
          登录限时 10 分钟。核验通过后可手动同步订单和库存，首次连接默认读取近 7 天。
        </p>
      </template>
      <template v-else>
        <p v-if="job.state === 'MANUAL' && !owner">桌面已由发起人独占，画面和输入均已隔离。</p>
        <p v-if="owner && job.source_mode === 'LIVE' && ['WAITING', 'MANUAL'].includes(job.state)">
          请核对当前站点和店铺，使用 TikTok Shop 官方登录方式。桌面不支持第三方登录、弹窗和文件上传。
        </p>
        <p v-if="control">
          请在下方桌面内完成账号登录、验证码和授权。不要把密码或验证码发给 Agent。断线后可在本会话重连。
        </p>
        <div class="desk-row">
          <button
            v-if="owner && job.state === 'WAITING'"
            :disabled="busy || blocked"
            @click="act('takeover')"
          >
            接管登录
          </button>
          <button
            v-if="canConnect && link === 'off'"
            class="link"
            :disabled="busy || blocked"
            @click="connect"
          >
            {{ control ? '重新连接桌面' : '仅查看现场' }}
          </button>
          <button v-if="link !== 'off'" class="link" @click="close">断开桌面</button>
          <button v-if="control" class="link" :disabled="busy" @click="act('pause')">暂停接管</button>
          <button
            v-if="owner && job.state === 'SUSPENDED'"
            :disabled="busy || blocked"
            @click="act('resume')"
          >
            继续接管
          </button>
          <button v-if="owner && job.state === 'READY'" :disabled="busy" @click="act('return')">
            交还并核验
          </button>
          <button v-if="mayLogin" class="link stop-login" :disabled="busy" @click="act('stop')">
            停止并清理
          </button>
        </div>
        <div v-show="link !== 'off'" class="desktop-wrap">
          <div class="desktop-title">
            noVNC · {{ control ? '独占接管' : '只读现场' }} · {{ link === 'on' ? '已连接' : '正在连接' }}
          </div>
          <div ref="screen" class="desktop-screen" aria-label="noVNC 桌面"></div>
        </div>
      </template>
      <details v-if="jobs.length > 1">
        <summary>最近登录记录</summary>
        <p v-for="item of jobs.slice(1)" :key="item.id">
          {{ time(item.created_at) }} · {{ item.market }} · {{ item.actor }} · {{ item.source_mode }} ·
          {{ item.message }}
        </p>
      </details>
    </template>
  </section>
</template>
<style scoped>
.desk-row {
  display: flex;
  gap: 14px;
  align-items: center;
  flex-wrap: wrap;
  margin: 14px 0;
  overflow-wrap: anywhere;
}
.desk-row label {
  display: flex;
  gap: 10px;
  align-items: center;
}
.desk-row strong {
  color: #775117;
}
.desk-row .ok {
  color: #146454;
}
.stop-login {
  color: #a4382b;
}
.desktop-wrap {
  max-width: 1024px;
  margin: 16px auto 0;
  border-radius: 10px;
  overflow: hidden;
  background: #132d3a;
}
.desktop-title {
  padding: 9px 15px;
  color: #b4eddf;
  font-size: 13px;
}
.desktop-screen {
  width: 100%;
  aspect-ratio: 1024/720;
  max-height: 76vh;
  overflow: hidden;
}
summary {
  cursor: pointer;
}
</style>
