<script setup lang="ts">
import { can } from './access'
import { computed, ref, watch } from 'vue'
import { api, time, type Material } from './api'
type Index = { id: string; run_id: string; business_date: string; created_at: string }
type Report = Index & {
  order_book: string | null
  stock_book: string | null
  summary: Record<string, number>
}
type Detail = {
  line_no: number
  kind: string
  identity_label: string
  result: string
  revision: number | null
  state: string | null
  note: string | null
  actor: string | null
  detail: {
    changes: string[]
    delta: Record<string, number>
    platform: Record<string, unknown> | null
    book: { line: number; data: Record<string, string> } | null
  }
}
type History = { revision: number; actor: string; note: string; state: string; created_at: string }
const p = defineProps<{
  base: string
  url: string
  run: string
  reports: Index[]
  materials: Material[]
  writable: boolean
  yesterday: string
}>()
const emit = defineEmits<{ refresh: []; materials: [] }>()
const follow = ref(false)
const day = ref(p.yesterday),
  orders = ref(''),
  stock = ref(''),
  selected = ref(''),
  filter = ref('ALL'),
  offset = ref(0)
const result = ref<{ total: number; report: Report; rows: Detail[] }>(),
  error = ref(''),
  busy = ref(false),
  loading = ref(false),
  notice = ref('')
const notes = ref<Record<number, string>>({}),
  histories = ref<Record<number, History[]>>({})
const matches = ref<Index[]>([]),
  reportOffset = ref(0),
  reportTotal = ref(0)
const newest = computed(() => p.reports.find((r) => r.run_id === p.run)?.id)
const labels: Record<string, string> = {
  MATCH: '一致',
  DIFFERENT: '数值或状态差异',
  BOOK_ONLY: '仅台账有',
  PLATFORM_ONLY: '仅平台有',
  INCOMPLETE: '资料待补',
}
let seq = 0
async function load() {
  const n = ++seq
  loading.value = !!selected.value
  if (!selected.value) {
    result.value = undefined
    return
  }
  try {
    const value = await api<NonNullable<typeof result.value>>(
      p.url + '/reports/' + selected.value + '?filter=' + filter.value + '&offset=' + offset.value,
    )
    if (n === seq) {
      result.value = value
      notes.value = Object.fromEntries(value.rows.map((r) => [r.line_no, r.note || '']))
      histories.value = {}
    }
  } catch (e) {
    if (n === seq) {
      result.value = undefined
      error.value = (e as Error).message
    }
  } finally {
    if (n === seq) loading.value = false
  }
}
let indexRequest = 0
async function index() {
  const stamp = ++indexRequest
  if (!p.run) return
  try {
    const data = await api<{ rows: Index[]; total: number }>(
      p.url + '/runs/' + p.run + '/reports?offset=' + reportOffset.value,
    )
    if (stamp !== indexRequest) return
    matches.value = data.rows
    reportTotal.value = data.total
    if (!data.rows.some((r) => r.id === selected.value)) {
      selected.value = data.rows[0]?.id ?? ''
      offset.value = 0
      await load()
    }
  } catch (e) {
    if (stamp === indexRequest) error.value = (e as Error).message
  }
}
watch([newest, reportOffset], index, { immediate: true })
async function create() {
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    const r = await api<{ id: string }>(p.url + '/reports', 'POST', {
      run: p.run,
      day: day.value,
      orderBook: orders.value || null,
      stockBook: stock.value || null,
      follow: follow.value,
    })
    selected.value = r.id
    reportOffset.value = 0
    offset.value = 0
    filter.value = 'ALL'
    await load()
    await index()
    emit('refresh')
    notice.value = '对账报告已保存'
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
async function save(r: Detail, state: string) {
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    await api(p.url + '/reports/' + selected.value + '/lines/' + r.line_no, 'PUT', {
      version: r.revision ?? 0,
      state,
      note: notes.value[r.line_no],
    })
    await load()
    notice.value = '复查记录已保存'
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
async function history(r: Detail) {
  const report = selected.value
  try {
    const entries = await api<History[]>(p.url + '/reports/' + report + '/lines/' + r.line_no)
    if (selected.value === report) histories.value[r.line_no] = entries
  } catch (e) {
    error.value = (e as Error).message
  }
}
function change() {
  offset.value = 0
  load()
}
function move(n: number) {
  offset.value += n
  load()
}
</script>
<template>
  <section class="panel">
    <div class="section-head">
      <h2>订单与库存对账</h2>
      <button
        v-if="can('ecom:material:query') && can('ecom:material:create')"
        class="link"
        @click="emit('materials')"
      >
        导入独立台账
      </button>
    </div>
    <form v-if="writable" class="form-stack" @submit.prevent="create">
      <div class="fields">
        <label>
          订单经营日
          <input type="date" v-model="day" :required="!!orders" />
        </label>
        <label>
          订单核对表
          <select v-model="orders">
            <option value="">跳过订单</option>
            <option v-for="m in materials.filter((x) => x.kind === 'ORDER_BOOK')" :value="m.id" :key="m.id">
              {{ m.filename }}
            </option>
          </select>
        </label>
        <label>
          库存核对表
          <select v-model="stock">
            <option value="">跳过库存</option>
            <option v-for="m in materials.filter((x) => x.kind === 'STOCK_BOOK')" :value="m.id" :key="m.id">
              {{ m.filename }}
            </option>
          </select>
        </label>
      </div>
      <small>订单比较同币种的买家支付总额。库存比较所选批次的可售量，复查时请核对仓库台账的快照时间。</small>
      <label class="check">
        <input type="checkbox" v-model="follow" />
        每次同步完成后自动复核这组台账
      </label>
      <button class="primary" :disabled="busy || (!orders && !stock)">生成对账报告</button>
    </form>
    <p v-if="error" class="alert" role="alert">{{ error }}</p>
    <p v-if="notice" class="success" role="status">{{ notice }}</p>
    <div v-if="matches.length" class="fields">
      <label>
        历史报告
        <select v-model="selected" @change="change">
          <option v-for="r in matches" :key="r.id" :value="r.id">
            {{ r.business_date }} · {{ time(r.created_at) }}
          </option>
        </select>
      </label>
      <button v-if="reportOffset > 0" @click="reportOffset -= 25">较新报告</button>
      <button v-if="reportOffset + 25 < reportTotal" @click="reportOffset += 25">较早报告</button>
      <label>
        对账结果
        <select v-model="filter" @change="change">
          <option value="ALL">全部结果</option>
          <option value="OPEN">待复查差异</option>
          <option v-for="(label, key) in labels" :key="key" :value="key">{{ label }}</option>
        </select>
      </label>
    </div>
    <p v-if="loading" role="status">正在读取报告明细…</p>
    <template v-else-if="result">
      <div class="actions">
        <strong v-for="(v, k) in result.report.summary" :key="k" class="tag">{{ labels[k] }} {{ v }}</strong>
      </div>
      <p v-if="!result.total" class="empty">当前筛选无明细</p>
      <article v-for="r in result.rows" :key="r.line_no" class="inputs">
        <div class="section-head">
          <h3>{{ r.kind === 'ORDER' ? '订单' : 'SKU / 仓库' }} · {{ r.identity_label }}</h3>
          <span class="tag">{{ labels[r.result] }}</span>
        </div>
        <div v-if="r.kind === 'ORDER'">
          <p>
            平台 {{ r.detail.platform?.total_amount ?? '—' }} {{ r.detail.platform?.currency }} ·
            {{ r.detail.platform?.state }}
          </p>
          <p>
            台账 {{ r.detail.book?.data.total_amount ?? '—' }} {{ r.detail.book?.data.currency }} ·
            {{ r.detail.book?.data.status }}
          </p>
        </div>
        <div v-else>
          <p>
            平台可售 {{ r.detail.platform?.available_qty ?? '—' }} · 预留
            {{ r.detail.platform?.committed_qty ?? '—' }}
          </p>
          <p>
            台账可售 {{ r.detail.book?.data.available_quantity ?? '—' }} · 预留
            {{ r.detail.book?.data.committed_quantity ?? '—' }}
          </p>
          <small v-if="r.detail.platform">平台读取 {{ time(String(r.detail.platform.observed_at)) }}</small>
          <small v-if="r.detail.book">台账时点 {{ time(r.detail.book.data.observed_at) }}</small>
        </div>
        <p v-if="r.detail.changes.length">
          {{ r.detail.changes.join('、') }}
          <span v-for="(d, k) in r.detail.delta" :key="k">· {{ k }}差额 {{ d > 0 ? '+' : '' }}{{ d }}</span>
        </p>
        <small v-if="r.detail.platform">平台请求 {{ r.detail.platform.request_id }}</small>
        <a
          v-if="r.detail.book && can('ecom:material:download')"
          :href="
            base +
            '/materials/' +
            (r.kind === 'ORDER' ? result.report.order_book : result.report.stock_book) +
            '/file'
          "
        >
          核对表原件 · 第 {{ r.detail.book.line }} 行
        </a>
        <template v-if="r.result !== 'MATCH'">
          <p>
            {{ r.state === 'REVIEWED' ? '已复查' : '待复查' }}
            <span v-if="r.actor">· {{ r.actor }} · {{ r.note }}</span>
          </p>
          <form
            v-if="writable"
            class="fields"
            @submit.prevent="save(r, r.state === 'REVIEWED' ? 'OPEN' : 'REVIEWED')"
          >
            <label class="grow">
              复查说明
              <input v-model.trim="notes[r.line_no]" maxlength="600" required />
            </label>
            <button :disabled="busy">{{ r.state === 'REVIEWED' ? '重新打开' : '记录复查' }}</button>
          </form>
          <button v-if="r.revision" class="link" @click="history(r)">处理历史</button>
          <p v-for="h in histories[r.line_no]" :key="h.revision">
            {{ time(h.created_at) }} · {{ h.actor }} · {{ h.state === 'REVIEWED' ? '已复查' : '重新打开' }} ·
            {{ h.note }}
          </p>
        </template>
      </article>
      <div class="actions">
        <small>共 {{ result.total }} 条</small>
        <button v-if="offset > 0" @click="move(-25)">上一页</button>
        <button v-if="offset + 25 < result.total" @click="move(25)">下一页</button>
      </div>
    </template>
  </section>
</template>
