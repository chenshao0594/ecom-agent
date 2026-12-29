<script setup lang="ts">
import OperationLog from './OperationLog.vue'
import { can } from './access'
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { ChevronLeft, CircleCheck, Monitor, Pause, Play, Square, ScrollText } from 'lucide-vue-next'
import { api, ApiError, states, time, type Detail, type Material } from './api'
import { authenticated } from './auth'
import Candidate from './Candidate.vue'
const p = defineProps<{ base: string; id: string; canWrite: boolean; login: string; materials: Material[] }>()
const emit = defineEmits<{ changed: []; go: [page: string, id?: string, shop?: string] }>()
const task = ref<Detail>(),
  busy = ref(false),
  error = ref(''),
  quote = ref(''),
  evidence = ref(''),
  frame = ref(''),
  mode = ref(''),
  liveMessage = ref('')
const path = p.base + '/tasks/' + p.id
const reasons = ref<Record<number, string>>({})
const grades = (line: number) => task.value?.grades?.filter((g) => g.quote_line === line) ?? []
async function grade(line: number, approved: boolean) {
  busy.value = true
  error.value = ''
  try {
    await api(path + '/grades/' + line, 'PUT', {
      revision: grades(line)[0]?.revision ?? 0,
      approved,
      reason: reasons.value[line],
    })
    reasons.value[line] = ''
    await load()
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
const usePage = ref(false)
const terminal = computed(() => ['DELIVERED', 'FAILED', 'CANCELLED'].includes(task.value?.status || ''))
const stream = new AbortController()
let socket: WebSocket | undefined,
  alive = true,
  version = 0,
  connection = 0
function closeLive() {
  connection++
  if (socket) {
    socket.onclose = null
    socket.onmessage = null
    socket.close()
    socket = undefined
  }
  frame.value = ''
  mode.value = ''
}
function lostAccess(message: string) {
  version++
  stream.abort()
  closeLive()
  task.value = undefined
  error.value = message
}
const permanent = (status: number) => [401, 403, 404].includes(status)
async function load() {
  const v = ++version
  try {
    const t = await api<Detail>(path)
    if (!alive || v !== version) return
    error.value = ''
    if (!task.value) {
      emit('go', 'tasks', p.id, t.shop_id)
      quote.value = t.quote_id || ''
      evidence.value = t.evidence_id || ''
      usePage.value = t.use_page
    }
    if (task.value?.status !== t.status) closeLive()
    task.value = t
    if (terminal.value) stream.abort()
  } catch (e) {
    if (!alive || v !== version) return
    if (e instanceof ApiError && permanent(e.status)) lostAccess(e.message)
    else error.value = (e as Error).message
  }
}
onMounted(async () => {
  while (alive && !terminal.value && !stream.signal.aborted) {
    await load()
    if (stream.signal.aborted || !alive || terminal.value) break
    if (!task.value) {
      await new Promise((done) => setTimeout(done, 1200))
      continue
    }
    try {
      const response = await authenticated(path + '/events?after=' + (task.value.events.at(-1)?.seq || 0), {
        signal: stream.signal,
      })
      if (permanent(response.status)) {
        lostAccess('任务不可见或当前权限已变化')
        break
      }
      if (!response.ok || !response.body) throw new Error('事件流暂时不可用')
      const reader = response.body.pipeThrough(new TextDecoderStream()).getReader()
      let buffer = ''
      while (alive) {
        const part = await reader.read()
        if (part.done) break
        buffer += part.value
        const lines = buffer.split('\n')
        buffer = lines.pop() || ''
        if (lines.some((line) => line.startsWith('data:'))) {
          await load()
          emit('changed')
        }
      }
    } catch {
      if (stream.signal.aborted || !alive) break
    }
    if (alive && !stream.signal.aborted) await new Promise((done) => setTimeout(done, 1200))
  }
})
onUnmounted(() => {
  alive = false
  stream.abort()
  closeLive()
})
async function action(name: string) {
  busy.value = true
  error.value = ''
  liveMessage.value = ''
  try {
    await api(
      path + '/' + name,
      'POST',
      name === 'inputs'
        ? { quoteId: quote.value || null, evidenceId: evidence.value || null, usePage: usePage.value }
        : undefined,
    )
    await load()
    emit('changed')
    if (name === 'takeover') await live(true)
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
async function live(control: boolean) {
  closeLive()
  const pending = connection
  liveMessage.value = '正在连接现场…'
  try {
    const ticket = await api(path + '/browser-ticket?control=' + control, 'POST')
    if (!alive || pending !== connection) return
    const channel = new WebSocket(
      (location.protocol === 'https:' ? 'wss://' : 'ws://') + location.host + '/live',
    )
    socket = channel
    channel.onopen = () => channel.send(JSON.stringify(ticket))
    channel.onmessage = (e) => {
      const data = JSON.parse(e.data)
      frame.value = 'data:image/jpeg;base64,' + data.image
      mode.value = data.mode
      liveMessage.value = ''
    }
    channel.onclose = () => {
      frame.value = ''
      mode.value = ''
      liveMessage.value = '现场连接已关闭，可重新连接'
    }
  } catch (e) {
    if (alive && pending === connection) liveMessage.value = (e as Error).message
  }
}
function scroll(direction: string) {
  if (socket?.readyState === WebSocket.OPEN) socket.send(JSON.stringify({ scroll: direction }))
}
</script>
<template>
  <button class="back" @click="$emit('go', 'tasks')">
    <ChevronLeft :size="16" />
    任务中心
  </button>
  <p v-if="error" class="alert" role="alert">{{ error }}</p>
  <template v-if="task">
    <div class="page-heading">
      <div>
        <h1>调研任务</h1>
        <p>{{ task.goal }}</p>
      </div>
      <span class="tag" :data-status="task.status">{{ states[task.status] }}</span>
    </div>
    <OperationLog :base="base" :shop="task.shop_id" :task="task.id" :status="task.status" />
    <section class="panel">
      <div class="section-head">
        <h2>执行现场</h2>
        <small>{{ task.market }} · {{ task.owner_login }} · {{ time(task.created_at) }}</small>
      </div>
      <p class="inset">{{ task.message }}</p>
      <details class="inputs">
        <summary>查看任务范围与执行计划</summary>
        <ol>
          <li v-for="step in task.plan" :key="step">{{ step }}</li>
        </ol>
      </details>
      <div v-if="canWrite && !terminal" class="actions">
        <button v-if="task.status === 'PAUSED'" @click="action('resume')" :disabled="busy">
          <Play :size="14" />
          恢复
        </button>
        <button
          v-else-if="!['WAITING_INPUT', 'MANUAL'].includes(task.status)"
          @click="action('pause')"
          :disabled="busy"
        >
          <Pause :size="14" />
          暂停
        </button>
        <button
          v-if="task.status === 'WAITING_REVIEW'"
          class="primary"
          @click="action('takeover')"
          :disabled="busy"
        >
          <Monitor :size="15" />
          接管核对
        </button>
        <button
          v-if="task.status === 'MANUAL' && task.controller === login"
          class="primary"
          @click="action('return')"
          :disabled="busy"
        >
          交还并复核
        </button>
        <button class="ghost" @click="action('cancel')" :disabled="busy">
          <Square :size="13" />
          停止任务
        </button>
      </div>
      <div v-if="['WAITING_INPUT', 'PAUSED'].includes(task.status) && canWrite" class="inputs">
        <div class="fields">
          <label>
            供应商报价
            <select v-model="quote">
              <option value="">待补充</option>
              <option
                v-for="f in materials.filter((f) => f.kind === 'QUOTE' && f.shop_id === task!.shop_id)"
                :value="f.id"
                :key="f.id"
              >
                {{ f.filename }}
              </option>
            </select>
          </label>
          <label>
            市场证据
            <select v-model="evidence">
              <option value="">待补充</option>
              <option
                v-for="f in materials.filter((f) => f.kind === 'EVIDENCE' && f.shop_id === task!.shop_id)"
                :value="f.id"
                :key="f.id"
              >
                {{ f.filename }}
              </option>
            </select>
          </label>
        </div>
        <label v-if="task.use_page" class="check">
          <input v-model="usePage" type="checkbox" />
          继续使用授权资料页
        </label>
        <button :disabled="busy" @click="action('inputs')">保存资料并继续</button>
      </div>
      <div
        v-if="task.status === 'WAITING_REVIEW' || (task.status === 'MANUAL' && task.controller === login)"
        class="live"
      >
        <button @click="live(task.status === 'MANUAL')">
          <Monitor :size="16" />
          连接资料页
        </button>
        <small v-if="liveMessage">{{ liveMessage }}</small>
        <img v-if="frame" :src="frame" alt="当前授权资料页的实时画面" />
        <div v-if="mode === 'control'" class="actions">
          <button @click="scroll('up')">向上滚动</button>
          <button @click="scroll('down')">向下滚动</button>
        </div>
      </div>
      <ol class="timeline">
        <li v-for="e in task.events" :key="e.seq">
          <CircleCheck :size="15" />
          <span>{{ e.message }}</span>
          <small>{{ time(e.created_at) }}</small>
        </li>
      </ol>
    </section>
    <section class="panel" v-if="task.report">
      <div class="section-head">
        <h2>
          <ScrollText :size="19" />
          选品报告
        </h2>
        <small>{{ task.report.items.length }} 款候选 · {{ task.report.version }}</small>
      </div>
      <small>
        分析方法 · {{ task.report.method }}
        <span v-if="task.report.analysisRevision != null">
          · 分析版本 v{{ task.report.analysisRevision }}
        </span>
      </small>
      <div v-if="task.strategy_snapshot" class="inputs">
        <strong>店铺选品策略 · 第 {{ task.strategy_snapshot.revision }} 版</strong>
        <p>{{ task.strategy_snapshot.positioning }}</p>
        <small>
          排除词 {{ task.strategy_snapshot.exclusions || '无' }} · 起订上限
          {{ task.strategy_snapshot.maxMoq ?? '不限' }} · 保守利润率下限
          {{ task.strategy_snapshot.marginFloor == null ? '不限' : task.strategy_snapshot.marginFloor + '%' }}
          · 首批限额 {{ task.strategy_snapshot.capital ?? '不限' }} {{ task.strategy_snapshot.currency }}
        </small>
      </div>
      <div v-for="item in task.report.items" :key="item.candidate.line" class="report-item">
        <Candidate :item="item" :base="base" />
        <details v-if="can('ecom:task:grade') || grades(item.candidate.line).length">
          <summary>
            选品评价 ·
            {{
              grades(item.candidate.line).length
                ? grades(item.candidate.line)[0].approved
                  ? '认可'
                  : '不认可'
                : '未评'
            }}
          </summary>
          <div class="fields" v-if="can('ecom:task:grade')">
            <label>
              评价依据
              <input
                v-model.trim="reasons[item.candidate.line]"
                maxlength="500"
                placeholder="说明证据与适用条件"
              />
            </label>
            <button
              v-for="ok in [true, false]"
              :key="String(ok)"
              :disabled="busy || !reasons[item.candidate.line]"
              @click="grade(item.candidate.line, ok)"
            >
              {{ ok ? '认可' : '不认可' }}
            </button>
          </div>
          <p v-for="g in grades(item.candidate.line)" :key="g.revision">
            {{ time(g.created_at) }} · {{ g.actor }} · {{ g.approved ? '认可' : '不认可' }} · {{ g.reason }}
          </p>
        </details>
        <button
          v-if="item.productId && can('ecom:product:query')"
          class="link"
          @click="emit('go', 'products', item.productId)"
        >
          打开商品档案 →
        </button>
        <small v-else-if="!item.productId">仅保留在本次报告中，未更新商品档案。</small>
      </div>
      <div v-if="task.report.gaps.length" class="inputs">
        <h3>证据缺口</h3>
        <ul>
          <li v-for="g in task.report.gaps" :key="g">{{ g }}</li>
        </ul>
      </div>
    </section>
  </template>
</template>
