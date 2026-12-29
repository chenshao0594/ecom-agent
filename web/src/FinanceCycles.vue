<script setup lang="ts">
import { ref, onMounted, onUnmounted } from 'vue'
import { api, time, type Material } from './api'
import { can } from './access'
const p = defineProps<{ path: string; enabled: boolean; books: Material[] }>()
const emit = defineEmits<{ matched: [id: string] }>()
const include = ref(true),
  bank = ref('')
type Payment = {
  id: string
  day: string
  status: string
  paid?: number
  currency?: string
  originalCurrency?: string
  original?: number
}
async function match() {
  if (!report.value?.id || !bank.value) return
  busy.value = true
  error.value = ''
  try {
    const result = await api<{ id: string }>(p.path + '/payouts/from-cycle', 'POST', {
      cycle: report.value.id,
      bankBook: bank.value,
    })
    emit('matched', result.id)
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
type Statement = { id: string; day: string; status: string; payment?: string; currency: string; net: number }
type Snapshot = {
  id?: string
  requests?: string[]
  history: { id: string; begins: string; ends: string; actor: string; revision: number; checked_at: string }[]
  cycle?: { start: string; end: string; statements: Statement[]; payments?: Payment[] }
}
const daysAgo = (n: number) => new Date(Date.now() - n * 86400000).toISOString().slice(0, 10)
const start = ref(daysAgo(7)),
  end = ref(daysAgo(1)),
  error = ref(''),
  busy = ref(false),
  report = ref<Snapshot>()
const states: Record<string, string> = {
  PAID: '已打款',
  PROCESSING: '处理中',
  FAILED: '打款失败',
  SETTLED: '已结算',
}
async function load(id = '', pull = false) {
  busy.value = true
  error.value = ''
  try {
    if (pull)
      id = (
        await api<{ id: string }>(
          p.path + '/cycles?start=' + start.value + '&end=' + end.value + '&includePayments=' + include.value,
          'POST',
        )
      ).id
    report.value = await api<Snapshot>(p.path + '/cycles' + (id ? '?id=' + id : ''))
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
type Job = {
  id: string
  kind: string
  actor: string
  state: string
  finished: number
  last_cycle?: string
  next_at?: string
  message?: string
  begins?: string
  ends?: string
  cursor_day?: string
}
const jobs = ref<Job[]>([])
const statesJob: Record<string, string> = {
  QUEUED: '等待运行',
  RUNNING: '读取中',
  STOPPED: '已停止',
  PAUSED: '已暂停',
  DONE: '已完成',
}
let timer: number | undefined,
  stopped = false,
  request = 0
async function listJobs() {
  const seq = ++request
  try {
    const list = await api<Job[]>(p.path + '/cycles/jobs')
    if (seq !== request || stopped) return
    jobs.value = list
    window.clearTimeout(timer)
    if (
      list.some(
        (j) => j.state === 'RUNNING' || (j.state === 'QUEUED' && (!j.finished || j.kind === 'HISTORY')),
      )
    )
      timer = window.setTimeout(listJobs, 4000)
  } catch (e) {
    error.value = (e as Error).message
  }
}
async function job(id = '', resume = false, query = '') {
  busy.value = true
  error.value = ''
  try {
    await api(p.path + '/cycles/jobs' + (id ? '/' + id + '?resume=' + resume : query), id ? 'PUT' : 'POST')
    await listJobs()
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
onMounted(() => {
  load()
  listJobs()
})
onUnmounted(() => {
  stopped = true
  window.clearTimeout(timer)
})
</script>
<template>
  <section class="panel cycles" aria-label="平台财务账期">
    <h2>平台财务账期</h2>
    <p>按 UTC 自然日读取已结束的 1 至 31 天。结算按出账时间，打款按创建时间，跨期记录需扩大范围核查。</p>
    <form v-if="enabled && can('ecom:sync:run')" class="fields" @submit.prevent="load('', true)">
      <label>
        账期开始
        <input v-model="start" type="date" required :max="end" />
      </label>
      <label>
        账期结束
        <input v-model="end" type="date" required :min="start" :max="daysAgo(1)" />
      </label>
      <label>
        <input type="checkbox" v-model="include" />
        同时读取打款记录
      </label>
      <button :disabled="busy">读取平台账期</button>
    </form>
    <details>
      <summary>定时同步和任务记录</summary>
      <p>
        每 6 小时读取最近 7 个已结束的 UTC
        自然日，包含结算与打款。首次运行立即排队。失去授权或读取异常后暂停。
      </p>
      <p>历史补拉最长 366 天，按 31 天分段。可分别查看每段的账期快照，失败后从未完成段继续。</p>
      <div class="actions">
        <button
          v-if="enabled && can('ecom:sync:run')"
          :disabled="
            busy ||
            !start ||
            !end ||
            jobs.some((j) => j.kind === 'HISTORY' && !['STOPPED', 'DONE'].includes(j.state))
          "
          @click="job('', false, '?start=' + start + '&end=' + end)"
        >
          按上方日期补拉结算和打款
        </button>
        <button :disabled="busy" @click="listJobs">刷新任务</button>
        <button
          v-if="enabled && can('ecom:sync:run')"
          :disabled="busy || jobs.some((j) => j.kind === 'ROLLING' && j.state !== 'STOPPED')"
          @click="job()"
        >
          开启财务定时同步
        </button>
      </div>
      <article v-for="j in jobs" :key="j.id">
        <p>
          {{ j.kind === 'ROLLING' ? '近七日滚动' : '历史补拉' }} · {{ statesJob[j.state] }} · {{ j.actor }} ·
          完成 {{ j.finished }} 次 {{ j.message }}
        </p>
        <p v-if="j.begins">
          {{ j.begins }} 至 {{ j.ends }}
          <span v-if="j.cursor_day && j.state !== 'STOPPED'">· 下一段从 {{ j.cursor_day }} 开始</span>
        </p>
        <p v-if="j.next_at && j.state === 'QUEUED'">下次运行 {{ time(j.next_at) }}</p>
        <div class="actions">
          <button v-if="j.last_cycle" :disabled="busy" @click="load(j.last_cycle)">查看最近账期</button>
          <template v-if="can('ecom:sync:run')">
            <button v-if="j.state === 'PAUSED' && enabled" :disabled="busy" @click="job(j.id, true)">
              继续任务
            </button>
            <button v-if="!['STOPPED', 'DONE'].includes(j.state)" :disabled="busy" @click="job(j.id)">
              停止任务
            </button>
          </template>
        </div>
      </article>
    </details>
    <p v-if="error" class="alert">{{ error }}</p>
    <template v-if="report?.cycle">
      <select
        aria-label="平台账期历史"
        :value="report.id"
        :disabled="busy"
        @change="load(($event.target as HTMLSelectElement).value)"
      >
        <option v-for="h in report.history" :key="h.id" :value="h.id">
          {{ h.begins }} 至 {{ h.ends }} · v{{ h.revision }} · {{ time(h.checked_at) }} · {{ h.actor }}
        </option>
      </select>
      <details open>
        <summary>结算单 {{ report.cycle.statements.length }} 份</summary>
        <p v-for="s in report.cycle.statements" :key="s.id">
          {{ s.day }} · {{ s.id }} · 净额 {{ s.net }} {{ s.currency }} · {{ states[s.status] || s.status }} ·
          打款 {{ s.payment || '未提供' }}
        </p>
      </details>
      <template v-if="report.cycle.payments">
        <details open>
          <summary>平台打款 {{ report.cycle.payments.length }} 笔</summary>
          <p v-for="x in report.cycle.payments" :key="x.id">
            {{ x.day }} · {{ x.id }} · {{ states[x.status] || x.status }} · 结算 {{ x.original ?? '—' }}
            {{ x.originalCurrency }} · {{ x.status === 'PAID' ? '已打款' : '平台列示金额' }}
            {{ x.paid ?? '—' }} {{ x.currency }}
          </p>
        </details>
        <template v-if="enabled && can('ecom:material:create') && can('ecom:material:query')">
          <p>只用已打款记录的最终金额与到账原件核对。未支付或失败项不计入。生成的核对表保留账期快照编号。</p>
          <div class="fields">
            <label>
              同账期银行流水
              <select v-model="bank">
                <option value="">请选择</option>
                <option v-for="m in books" :key="m.id" :value="m.id">{{ m.filename }}</option>
              </select>
            </label>
            <button :disabled="busy || !bank" @click="match">使用平台打款核对到账</button>
          </div>
        </template>
      </template>
      <details>
        <summary>平台请求记录</summary>
        <p v-for="r in report.requests" :key="r">{{ r }}</p>
      </details>
    </template>
  </section>
</template>
<style scoped>
.cycles {
  overflow-wrap: anywhere;
}
details,
select {
  margin-top: 14px;
  max-width: 100%;
}
summary {
  cursor: pointer;
}
</style>
