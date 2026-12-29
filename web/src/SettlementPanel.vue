<script setup lang="ts">
import { can } from './access'
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { api, time, type Material } from './api'
type Batch = {
  id: string
  business_date: string
  previous_id?: string
  book_id: string | null
  state: string
  actor: string
  created_at: string
  total: number
  processed: number
  message: string
}
type Review = { revision: number; state: string; note: string; created_at: string; actor: string }
type Line = {
  order_id: string
  change_kind?: string
  previous_net: number | null
  previous_currency: string
  previous_request?: string
  adjustment: number | null
  order_state: string
  book_line: number
  payment: number | null
  payment_currency: string
  currency: string
  net: number | null
  book_currency: string
  book_amount: number | null
  difference: number | null
  contribution: number | null
  revenue: number | null
  fee_tax: number | null
  shipping: number | null
  costs?: Record<string, string>
  result: string
  statements?: string[]
  request_id: string
  checked_at: string
  reviews: Review[]
}
type Detail = {
  batch: Batch
  watch?: { enabled: boolean; expires_at: string; next_at: string; message: string }
  changes?: { change_kind: string; n: number }[]
  rows: Line[]
  total: number
  counts: { result: string; n: number }[]
  totals: { currency: string; settled: number; net: number; costed: number; contribution: number | null }[]
}
const emit = defineEmits<{ changed: [] }>()
const p = defineProps<{
  base: string
  endpoint: string
  initial?: string
  books: Material[]
  writable: boolean
  enabled: boolean
  yesterday: string
}>()
const labels: Record<string, string> = {
  QUEUED: '等待读取',
  RUNNING: '读取中',
  STOPPED: '已停止',
  FAILED: '读取失败',
  SUCCEEDED: '读取完成',
  MATCH: '结算一致',
  DIFFERENCE: '净额不符',
  UNSETTLED: '暂无结算',
  UNCOMPARED: '未附台账',
  PLATFORM_ONLY: '仅平台',
  BOOK_ONLY: '仅台账',
  CURRENCY: '币种不符',
  ADJUSTED: '净额调整',
  POSTED: '新增结算',
  REVALUED: '结算币种变化',
  MISSING: '原结算待核实',
  DETAIL_CHANGED: '结算明细变化',
  UNCHANGED: '结算未变',
}
const day = ref(p.yesterday),
  book = ref(''),
  history = ref<Batch[]>([]),
  selected = ref(''),
  info = ref<Detail>(),
  offset = ref(0)
const error = ref(''),
  busy = ref(false),
  notes = ref<Record<string, string>>({}),
  key = ref(crypto.randomUUID())
const running = computed(() => ['QUEUED', 'RUNNING'].includes(info.value?.batch.state ?? ''))
const value = (n: number | null, c: string) => (n == null ? '—' : n + ' ' + c)
let timer: number | undefined,
  sequence = 0
async function load(id = selected.value, page = 0) {
  const ticket = ++sequence
  clearTimeout(timer)
  error.value = ''
  try {
    const list = await api<Batch[]>(p.endpoint)
    if (ticket !== sequence) return
    history.value = list
    const target = list.some((b) => b.id === id) ? id : list[0]?.id
    if (!target) return
    if (target !== info.value?.batch.id) {
      info.value = undefined
      notes.value = {}
    }
    selected.value = target
    const response = await api<Detail>(p.endpoint + '/' + target + '?offset=' + page)
    if (ticket !== sequence) return
    info.value = response
    offset.value = page
    if (running.value) timer = window.setTimeout(() => load(target), 1500)
  } catch (e) {
    if (ticket === sequence) error.value = (e as Error).message
  }
}
async function start() {
  busy.value = true
  error.value = ''
  try {
    const r = await api<{ id: string }>(p.endpoint, 'POST', {
      requestId: key.value,
      day: day.value,
      bookId: book.value || null,
    })
    key.value = crypto.randomUUID()
    await load(r.id)
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
async function track(enabled: boolean) {
  busy.value = true
  error.value = ''
  try {
    const r = await api<{ id: string }>(p.endpoint + '/' + selected.value + '/watch', 'PUT', { enabled })
    await load(r.id)
    emit('changed')
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
async function review(row: Line) {
  busy.value = true
  error.value = ''
  try {
    const id = selected.value
    await api(p.endpoint + '/' + id + '/review?order=' + encodeURIComponent(row.order_id), 'PUT', {
      version: row.reviews[0]?.revision ?? 0,
      state: row.reviews[0]?.state === 'REVIEWED' ? 'OPEN' : 'REVIEWED',
      note: notes.value[row.order_id],
    })
    notes.value[row.order_id] = ''
    await load(id, offset.value)
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
onMounted(async () => {
  await load(p.initial || '')
  if (p.initial && selected.value === p.initial) panel.value?.scrollIntoView({ block: 'start' })
})
const panel = ref<HTMLElement>()
onUnmounted(() => {
  sequence++
  clearTimeout(timer)
})
</script>
<template>
  <section class="panel" ref="panel">
    <div class="section-head">
      <h2>卖家结算核对</h2>
      <button @click="load('', 0)" :disabled="busy">刷新结算</button>
    </div>
    <p>
      按当前批次的下单经营日逐单读取最新结算。正式账号需开通财务读取权限。商家台账请在企业资料导入，成本只填平台净额外的支出。
    </p>
    <form v-if="enabled" class="form-stack" @submit.prevent="start">
      <div class="fields">
        <label>
          下单经营日
          <input type="date" v-model="day" required />
        </label>
        <label>
          卖家结算台账
          <select v-model="book">
            <option value="">只读平台结算</option>
            <option v-for="m of books" :key="m.id" :value="m.id">{{ m.filename }}</option>
          </select>
        </label>
        <button class="primary" :disabled="busy || running">读取卖家结算</button>
      </div>
    </form>
    <p v-if="error" class="alert" role="alert">{{ error }}</p>
    <label v-if="history.length">
      结算批次
      <select v-model="selected" :disabled="busy" @change="load()">
        <option v-for="b of history" :key="b.id" :value="b.id">
          {{ b.business_date }} · {{ time(b.created_at) }} · {{ labels[b.state] }} · {{ b.actor }}
        </option>
      </select>
    </label>
    <template v-if="info">
      <p>
        {{ labels[info.batch.state] }} · 平台订单 {{ info.batch.processed }} / {{ info.batch.total }}　{{
          info.batch.message
        }}
        <a
          v-if="info.batch.book_id && can('ecom:material:download')"
          :href="base + '/materials/' + info.batch.book_id + '/file'"
        >
          下载本批结算台账
        </a>
      </p>
      <div v-if="info.watch?.enabled" class="inset">
        <strong>跟踪中 · 截至 {{ time(info.watch.expires_at) }}</strong>
        <p>下一次检查 {{ time(info.watch.next_at) }} · 本批由 {{ info.batch.actor }} 开启</p>
        <button v-if="can('ecom:sync:track')" :disabled="busy" @click="track(false)">停止跟踪</button>
      </div>
      <p v-else-if="info.watch?.message">{{ info.watch.message }}</p>
      <div class="actions" v-if="info.batch.previous_id">
        <button :disabled="busy" @click="load(info.batch.previous_id)">查看上次结算</button>
        <span v-for="c in info.changes" :key="c.change_kind" class="tag">
          {{ labels[c.change_kind] }} {{ c.n }} 单
        </span>
      </div>
      <template v-if="info.batch.state === 'SUCCEEDED'">
        <div
          v-if="!info.watch?.enabled && enabled && can('ecom:sync:track') && info.batch.total"
          class="inset"
        >
          <p>按原订单清单和台账立即复查一次，此后每 24 小时只读检查。每次保留独立批次，可随时停止。</p>
          <button :disabled="busy" @click="track(true)">跟踪结算 30 天</button>
        </div>
        <div class="actions">
          <span class="tag" v-for="c of info.counts" :key="c.result">{{ labels[c.result] }} {{ c.n }}</span>
        </div>
        <div v-for="t of info.totals" :key="t.currency" class="trial-stats">
          <div>
            <small>已结算 {{ t.settled }} 单 · 卖家净额</small>
            <strong>{{ value(t.net, t.currency) }}</strong>
          </div>
          <div>
            <small>成本齐全 {{ t.costed }} 单 · 贡献小计</small>
            <strong>{{ value(t.contribution, t.currency) }}</strong>
          </div>
        </div>
        <p>差额为平台净额减同币种台账金额。贡献小计仅含已填齐外部成本的订单，未写入经营报表。</p>
        <details v-for="r of info.rows" :key="selected + '/' + r.order_id" class="settlement-line">
          <summary>
            {{ r.order_id }} ·
            <strong v-if="r.change_kind">{{ labels[r.change_kind] }} ·</strong>
            {{ labels[r.result] }} · 平台 {{ value(r.net, r.currency) }} · 台账
            {{ value(r.book_amount, r.book_currency) }} · 差额 {{ value(r.difference, r.currency) }}
            {{ r.reviews[0]?.state === 'REVIEWED' ? ' · 已复查' : '' }}
          </summary>
          <p v-if="r.change_kind">
            上次净额 {{ value(r.previous_net, r.previous_currency) }}
            <template v-if="r.adjustment != null">· 本次变动 {{ value(r.adjustment, r.currency) }}</template>
            <small v-if="r.previous_request">· 上次请求 {{ r.previous_request }}</small>
          </p>
          <p v-if="r.order_state">
            {{ r.order_state }} · 买家支付 {{ value(r.payment, r.payment_currency) }} · 收入
            {{ value(r.revenue, r.currency) }} · 税费 {{ value(r.fee_tax, r.currency) }} · 物流
            {{ value(r.shipping, r.currency) }}
          </p>
          <p v-if="r.book_line">台账第 {{ r.book_line }} 行 · 贡献 {{ value(r.contribution, r.currency) }}</p>
          <p v-if="r.costs">
            外部成本 ({{ r.book_currency }}) · 货品 {{ r.costs.goods_cost }} · 物流
            {{ r.costs.external_logistics }} · 广告 {{ r.costs.external_ads }} · 售后
            {{ r.costs.external_after_sale }}
          </p>
          <p v-if="r.request_id">
            读取于 {{ time(r.checked_at) }} · 平台请求 {{ r.request_id }} · 结算单
            {{ r.statements?.join('、') || '暂无' }}
          </p>
          <p v-for="h in r.reviews" :key="h.revision">
            {{ time(h.created_at) }} · {{ h.actor }} · {{ h.state === 'REVIEWED' ? '已复查' : '重新打开' }} ·
            {{ h.note }}
          </p>
          <form v-if="writable" class="fields" @submit.prevent="review(r)">
            <label>
              结算复查意见
              <input v-model.trim="notes[r.order_id]" required maxlength="600" />
            </label>
            <button :disabled="busy">
              {{ r.reviews[0]?.state === 'REVIEWED' ? '重新打开结算差异' : '记录结算复查' }}
            </button>
          </form>
        </details>
        <div class="actions">
          <button v-if="offset" @click="load(selected, offset - 25)">上一页结算</button>
          <button v-if="offset + 25 < info.total" @click="load(selected, offset + 25)">下一页结算</button>
        </div>
      </template>
    </template>
  </section>
</template>
<style scoped>
.settlement-line {
  padding: 12px 0;
  border-bottom: 1px solid #e3e8ed;
  overflow-wrap: anywhere;
}
.settlement-line summary {
  cursor: pointer;
  line-height: 1.65;
}
</style>
