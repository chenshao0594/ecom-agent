<script setup lang="ts">
import { can } from './access'
import IssueFollowups from './IssueFollowups.vue'
import { provide, computed, onMounted, onUnmounted, ref } from 'vue'
import { api, shopDay, time, type Material, type Shop, type Workspace } from './api'
import Reconciliation from './Reconciliation.vue'
import ShopSignals from './ShopSignals.vue'
import { analyticsLink } from './analyticsLink'
import ProductScores from './ProductScores.vue'
import ShopAnalytics from './ShopAnalytics.vue'
import FinanceCycles from './FinanceCycles.vue'
import CampaignPanel from './CampaignPanel.vue'
import PayoutPanel from './PayoutPanel.vue'
import SettlementPanel from './SettlementPanel.vue'
import SellerDesktop from './SellerDesktop.vue'
type Connection = {
  id: string
  source_mode: string
  remote_id: string
  owner_login: string
  enabled: boolean
  scheduled: boolean
  start_date: string
  watermark: number | null
  follow_report: string | null
  check_error: string | null
}
type Run = {
  id: string
  seq: number
  actor: string
  state: string
  phase: string
  pages: number
  message: string
  created_at: string
  finished_at: string | null
  since_sec: number
  until_sec: number
}
type Tracked = { id: string; run_id: string; business_date: string; expires_at: string }
const tracking = ref<Tracked[]>([])
const focus = ref<Tracked>()
type Report = { id: string; run_id: string; business_date: string; created_at: string }
type Fact = {
  order_id?: string
  state?: string
  currency?: string
  total_amount?: number | null
  business_date?: string
  items?: Record<string, string>[]
  product_id?: string
  sku_id?: string
  warehouse_id?: string
  seller_sku?: string
  available_qty?: number
  committed_qty?: number | null
  observed_at?: string
  request_id: string
}
const p = defineProps<{
  base: string
  shop: Shop
  org: Workspace
  materials: Material[]
  initialConnection: string
}>()
const emit = defineEmits<{ materials: []; source: [target: string] }>()
const issueBoard = ref<InstanceType<typeof IssueFollowups>>()
provide('issueCreated', () => issueBoard.value?.showOpen())
const url = p.base + '/shops/' + p.shop.id + '/tiktok'
const regionDay = (days: number) => shopDay(p.shop.time_zone, -days)
const states: Record<string, string> = {
  QUEUED: '排队中',
  RUNNING: '同步中',
  SUCCEEDED: '已完成',
  FAILED: '失败',
  STOPPED: '已停止',
}
const payoutMatch = ref({ connection: '', id: '', sequence: 0 })
const loginId = /^login~([0-9a-f-]{36})$/.exec(p.initialConnection)?.[1]
const [connectionId, linkedRun, linkedBatch, followVersion] = (loginId ? '' : p.initialConnection).split('~')
const linked = ref(
  !!linkedRun && /^[0-9a-f-]{36}$/.test(linkedRun) && (!linkedBatch || /^[0-9a-f-]{36}$/.test(linkedBatch)),
)
const selectedRun = ref<Run>()
const modes = ref<string[]>([]),
  connections = ref<Connection[]>([]),
  selected = ref(connectionId),
  mode = ref('DEMO'),
  start = ref(regionDay(7)),
  automatic = ref(false)
const connection = computed(() => connections.value.find((c) => c.id === selected.value))
const runs = ref<Run[]>([]),
  moreRuns = ref(false),
  reports = ref<Report[]>([]),
  published = ref(''),
  chosen = ref(''),
  kind = ref('orders'),
  rows = ref<Fact[]>([]),
  total = ref(0),
  offset = ref(0)
const busy = ref(false),
  error = ref(''),
  notice = ref(''),
  from = ref(''),
  showConfig = ref(false)
const writable = can('ecom:sync:review') && p.shop.enabled
const running = computed(() => runs.value.some((r) => ['QUEUED', 'RUNNING'].includes(r.state)))
let timer: ReturnType<typeof setTimeout> | undefined,
  sequence = 0,
  factRequest = 0,
  alive = true
async function sources() {
  const data = await api<{ modes: string[]; connections: Connection[] }>(url)
  modes.value = data.modes
  connections.value = data.connections
  if (!data.modes.includes(mode.value)) mode.value = data.modes[0] ?? ''
  if (!data.connections.some((c) => c.id === selected.value)) selected.value = data.connections[0]?.id ?? ''
  showConfig.value = !data.connections.length
}
async function authorized(id: string) {
  await act(async () => {
    await sources()
    selected.value = id
    await refresh(true)
  })
}
async function facts() {
  const req = ++factRequest,
    run = chosen.value
  if (!run) {
    rows.value = []
    total.value = 0
    return
  }
  const f = await api<{ total: number; rows: Fact[] }>(
    url + '/' + selected.value + '/runs/' + run + '/' + kind.value + '?offset=' + offset.value,
  )
  if (req === factRequest && alive) {
    rows.value = f.rows
    total.value = f.total
  }
}
async function refresh(reset = false) {
  const stamp = ++sequence
  clearTimeout(timer)
  if (reset) {
    selectedRun.value = undefined
    chosen.value = ''
    offset.value = 0
    runs.value = []
    moreRuns.value = false
    reports.value = []
    tracking.value = []
    focus.value = undefined
    rows.value = []
    total.value = 0
    published.value = ''
    ++factRequest
  }
  if (!selected.value) return
  const data = await api<{
    watches: Tracked[]
    runs: Run[]
    reports: Report[]
    published: string
    follow: string
    checked: string
    checkError: string
  }>(url + '/' + selected.value)
  if (stamp !== sequence || !alive) return
  const oldest = data.runs.at(-1)?.seq ?? 0
  const retained = runs.value.filter((r) => r.seq < oldest && r.state === 'SUCCEEDED')
  if (reset || !runs.value.length) moreRuns.value = data.runs.length === 100
  runs.value = [...data.runs, ...retained]
  tracking.value = data.watches
  reports.value = data.reports
  if (connection.value) {
    connection.value.follow_report = data.follow || null
    connection.value.check_error = data.checkError || null
  }
  const follow = !chosen.value || chosen.value === published.value
  published.value = data.published
  if (follow) chosen.value = data.published
  if ((linked.value || selectedRun.value) && selected.value === connectionId) {
    const target =
      runs.value.find((r) => r.id === linkedRun) ||
      (await api<Run>(url + '/' + connectionId + '/runs/' + linkedRun))
    if (stamp !== sequence || !alive) return
    selectedRun.value = target
    chosen.value = target.state === 'SUCCEEDED' ? linkedRun : ''
    linked.value = false
  }
  await facts()
  const checking =
    connection.value?.enabled && data.follow && data.published && data.checked !== data.published
  if (stamp === sequence && alive && (running.value || checking))
    timer = setTimeout(() => refresh().catch(fail), running.value ? 1100 : 3000)
}
function fail(e: unknown) {
  error.value = (e as Error).message
}
async function act(fn: () => Promise<void>) {
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    await fn()
  } catch (e) {
    fail(e)
  } finally {
    busy.value = false
  }
}
async function bind() {
  await act(async () => {
    const result = await api<{ id: string }>(url, 'PUT', {
      mode: mode.value,
      startDate: start.value,
      scheduled: automatic.value,
    })
    selected.value = result.id
    await sources()
    await refresh(true)
    notice.value = '只读连接已保存'
  })
}
function configure() {
  showConfig.value = !showConfig.value
  mode.value = connection.value?.source_mode ?? modes.value[0] ?? ''
  start.value = connection.value?.start_date ?? regionDay(7)
  automatic.value = connection.value?.scheduled ?? false
}
async function reportRefresh() {
  await sources()
  await refresh()
}
async function unfollow() {
  await act(async () => {
    await api(url + '/' + selected.value + '/follow', 'DELETE')
    await sources()
  })
}
async function disable() {
  await act(async () => {
    await api(url + '/' + selected.value, 'DELETE')
    await sources()
    await refresh(true)
    notice.value = '只读连接已停用'
  })
}
const requestId = ref(crypto.randomUUID())
async function sync() {
  await act(async () => {
    await api(url + '/' + selected.value + '/runs', 'POST', {
      requestId: requestId.value,
      from: from.value || null,
    })
    requestId.value = crypto.randomUUID()
    selectedRun.value = undefined
    chosen.value = ''
    from.value = ''
    await refresh()
    notice.value = '已提交同步'
  })
}
function viewTracked(w: Tracked) {
  focus.value = w
  selectedRun.value = undefined
  chosen.value = w.run_id
  selectFacts()
}
function selectFacts() {
  selectedRun.value = undefined
  offset.value = 0
  rows.value = []
  total.value = 0
  facts().catch(fail)
}
async function loadOlder() {
  await act(async () => {
    const id = selected.value,
      before = runs.value.at(-1)?.seq
    const older = await api<Run[]>(url + '/' + id + '/runs?before=' + before)
    if (id !== selected.value) return
    const visible = new Set(runs.value.map((r) => r.id))
    runs.value.push(...older.filter((r) => !visible.has(r.id)))
    moreRuns.value = older.length === 50
  })
}
function move(n: number) {
  offset.value += n
  facts().catch(fail)
}
onMounted(() =>
  act(async () => {
    await sources()
    await refresh(true)
  }),
)
onUnmounted(() => {
  alive = false
  ++sequence
  ++factRequest
  clearTimeout(timer)
})
</script>
<template>
  <div class="page-heading">
    <div>
      <h1>平台同步与对账</h1>
      <p>TikTok Shop · {{ shop.name }} · {{ shop.time_zone }}</p>
    </div>
  </div>
  <p v-if="error" role="alert" class="alert">{{ error }}</p>
  <p v-if="notice" role="status" class="success">{{ notice }}</p>
  <SellerDesktop
    v-if="org.capabilities.split(',').includes('browser')"
    :endpoint="url + '/login'"
    :history-id="loginId"
    :shop="shop"
    :org="org"
    @authorized="authorized"
  />
  <section class="panel">
    <div class="section-head">
      <h2>店铺连接</h2>
      <button v-if="can('ecom:sync:connect') && shop.enabled" class="link" @click="configure">
        配置连接
      </button>
    </div>
    <label v-if="connections.length">
      数据来源
      <select v-model="selected" @change="refresh(true).catch(fail)">
        <option v-for="c in connections" :value="c.id" :key="c.id">
          {{ c.source_mode === 'DEMO' ? '本地合成演示' : '正式卖家授权' }} · {{ c.remote_id }}
        </option>
      </select>
    </label>
    <div v-if="connection" class="record">
      <div class="grow">
        <strong>
          {{ connection.enabled ? '已启用' : '已停用' }} ·
          {{ connection.scheduled ? '每 30 分钟同步' : '手动同步' }}
        </strong>
        <small>负责人 {{ connection.owner_login }} · 历史起点 {{ connection.start_date }}</small>
      </div>
      <button
        v-if="connection.enabled && can('ecom:sync:connect') && shop.enabled"
        @click="disable"
        :disabled="busy"
      >
        停用连接
      </button>
    </div>
    <div class="record" v-if="connection?.follow_report">
      <div class="grow">
        <strong>自动复核已启用</strong>
        <small>{{ connection.check_error || '后续成功批次将对照已选台账生成新报告。' }}</small>
      </div>
      <button v-if="writable" @click="unfollow">停止自动复核</button>
    </div>
    <p v-else-if="connection?.check_error" class="alert">{{ connection.check_error }}</p>
    <form
      v-if="showConfig && can('ecom:sync:connect') && shop.enabled && modes.length"
      class="fields"
      @submit.prevent="bind"
    >
      <label>
        接入方式
        <select v-model="mode">
          <option v-for="m in modes" :key="m" :value="m">
            {{ m === 'DEMO' ? '本地合成演示' : '正式卖家授权' }}
          </option>
        </select>
      </label>
      <label>
        首次同步起始日
        <input type="date" v-model="start" required />
      </label>
      <label class="check">
        <input v-model="automatic" type="checkbox" />
        每 30 分钟同步
      </label>
      <button :disabled="busy">保存只读连接</button>
    </form>
    <p v-if="!connections.length" class="empty">
      {{ modes.length ? '请由企业管理员绑定当前店铺的数据来源。' : '当前店铺尚未配置卖家授权文件。' }}
    </p>
  </section>
  <template v-if="connection">
    <section class="panel">
      <div class="section-head">
        <h2>同步批次</h2>
        <button class="link" @click="refresh().catch(fail)">刷新批次</button>
      </div>
      <form
        v-if="can('ecom:sync:run') && shop.enabled && connection.enabled"
        class="fields"
        @submit.prevent="sync"
      >
        <label>
          历史补拉起始日（可选）
          <input type="date" v-model="from" />
        </label>
        <button class="primary" :disabled="busy || running">立即同步</button>
      </form>
      <small>订单按更新时间增量读取，库存每次按 SKU 与仓库重新读取。两者全部完成后发布本批结果。</small>
      <p v-if="selectedRun" class="inset">
        所选同步批次 #{{ selectedRun.seq }} · {{ states[selectedRun.state] }} · {{ selectedRun.message }}
      </p>
      <div v-for="r in runs.slice(0, 5)" :key="r.id" class="record">
        <div class="grow">
          <strong>{{ time(r.created_at) }} · {{ states[r.state] }}</strong>
          <small>
            {{ r.actor }} · 已读取 {{ r.pages }} 页 ·
            {{ r.message || (r.phase === 'ORDERS' ? '正在读取订单' : '正在读取分仓库存') }}
          </small>
        </div>
      </div>
      <p v-if="!runs.length" class="empty">暂无同步批次</p>
    </section>
    <section v-if="tracking.length" class="panel">
      <h2>正在跟踪的结算</h2>
      <div v-for="w of tracking" :key="w.id" class="record">
        <div class="grow">
          <strong>下单日 {{ w.business_date }}</strong>
          <small>跟踪至 {{ time(w.expires_at) }}</small>
        </div>
        <button @click="viewTracked(w)">查看最新结算</button>
      </div>
    </section>
    <section v-if="published && chosen" class="panel">
      <div class="section-head">
        <h2>平台明细</h2>
        <span class="tag">{{ connection.source_mode === 'DEMO' ? '合成数据' : '卖家授权数据' }}</span>
      </div>
      <div class="fields">
        <label>
          已发布批次
          <select v-model="chosen" @change="selectFacts">
            <option v-for="r in runs.filter((r) => r.state === 'SUCCEEDED')" :key="r.id" :value="r.id">
              {{ time(r.finished_at!) }} · #{{ r.seq }}
            </option>
            <option v-if="!runs.some((r) => r.id === published)" :value="published">最近完成批次</option>
            <option
              v-if="chosen && chosen !== published && !runs.some((r) => r.id === chosen)"
              :value="chosen"
            >
              结算关联批次
            </option>
          </select>
        </label>
        <button v-if="moreRuns" :disabled="busy" @click="loadOlder">载入更早批次</button>
        <label>
          明细类型
          <select v-model="kind" @change="selectFacts">
            <option value="orders">订单</option>
            <option value="stock">分仓库存</option>
          </select>
        </label>
      </div>
      <div class="record" v-for="f in rows" :key="f.order_id ?? f.sku_id + '/' + f.warehouse_id">
        <div class="grow">
          <template v-if="kind === 'orders'">
            <strong>{{ f.order_id }} · {{ f.state }}</strong>
            <p>买家支付总额 {{ f.total_amount ?? '待补' }} {{ f.currency }} · 经营日 {{ f.business_date }}</p>
            <details v-if="f.items?.length">
              <summary>订单明细（{{ f.items.length }}）</summary>
              <p v-for="i in f.items" :key="i.id">
                {{ i.seller_sku || i.sku_id }} · 明细 {{ i.id }} · 售价 {{ i.sale_price ?? '待补' }}
              </p>
            </details>
          </template>
          <template v-else>
            <strong>{{ f.seller_sku || f.sku_id }} · 仓库 {{ f.warehouse_id }}</strong>
            <p>
              可售 {{ f.available_qty }} 件 · 预留 {{ f.committed_qty ?? '待补' }} · 平台 SKU {{ f.sku_id }}
            </p>
            <small>读取于 {{ time(f.observed_at!) }}</small>
          </template>
          <small>平台请求 {{ f.request_id }}</small>
        </div>
      </div>
      <p v-if="!total" class="empty">该批次没有对应明细</p>
      <div class="actions">
        <small>共 {{ total }} 条</small>
        <button v-if="offset > 0" @click="move(-25)">上一页</button>
        <button v-if="offset + 25 < total" @click="move(25)">下一页</button>
      </div>
    </section>
    <Reconciliation
      v-if="published"
      :key="connection.id + '/' + chosen"
      :base="base"
      :url="url + '/' + connection.id"
      :run="chosen"
      :reports="reports"
      :materials="materials.filter((m) => m.shop_id === shop.id)"
      :writable="writable"
      :yesterday="regionDay(1)"
      @refresh="reportRefresh().catch(fail)"
      @materials="emit('materials')"
    />
    <CampaignPanel
      :focus="connection.id === connectionId && linkedRun === 'ads'"
      v-if="can('ecom:sync:ads')"
      :key="'ads-' + connection.id"
      :path="url + '/' + connection.id + '/ads'"
      :enabled="shop.enabled && connection.enabled"
    />
    <IssueFollowups
      v-if="can('ecom:sync:performance') && can('ecom:sync:reviews')"
      ref="issueBoard"
      :key="'follow-' + connection.id"
      :focus="connectionId === connection.id && linkedRun === 'issues'"
      :case-id="linkedBatch"
      :revision="followVersion"
      :path="url + '/' + connection.id + '/analytics/issues'"
      :connection="connection.id"
      :writable="shop.enabled && can('ecom:sync:followup')"
      @source="(target) => emit('source', target)"
    />
    <ProductScores
      :focus="analyticsLink(initialConnection, connection.id, 'SCORES')"
      v-if="can('ecom:sync:performance') && can('ecom:sync:reviews')"
      :key="'scores-' + connection.id"
      :path="url + '/' + connection.id"
      :enabled="shop.enabled && connection.enabled"
    />
    <ShopAnalytics
      v-if="can('ecom:sync:performance')"
      :key="'skus-' + connection.id"
      :focus="analyticsLink(initialConnection, connection.id, 'SKUS')"
      kind="SKUS"
      :path="url + '/' + connection.id"
      :enabled="shop.enabled && connection.enabled"
      :yesterday="regionDay(1)"
    />
    <ShopAnalytics
      v-if="can('ecom:sync:performance')"
      :key="'products-' + connection.id"
      :focus="analyticsLink(initialConnection, connection.id, 'PRODUCTS')"
      kind="PRODUCTS"
      :path="url + '/' + connection.id"
      :enabled="shop.enabled && connection.enabled"
      :yesterday="regionDay(1)"
    />
    <ShopAnalytics
      v-if="can('ecom:sync:creators')"
      :key="'videos-' + connection.id"
      :focus="analyticsLink(initialConnection, connection.id, 'VIDEOS')"
      kind="VIDEOS"
      :market="shop.market"
      :path="url + '/' + connection.id"
      :enabled="shop.enabled && connection.enabled"
      :yesterday="regionDay(1)"
    />
    <ShopAnalytics
      v-if="can('ecom:sync:live')"
      :key="'lives-' + connection.id"
      :focus="analyticsLink(initialConnection, connection.id, 'LIVES')"
      kind="LIVES"
      :path="url + '/' + connection.id"
      :enabled="shop.enabled && connection.enabled"
      :yesterday="regionDay(1)"
    />
    <ShopSignals
      v-if="can('ecom:sync:reviews')"
      :key="'reviews-' + connection.id"
      kind="REVIEWS"
      :market="shop.market"
      :path="url + '/' + connection.id"
      :remote="connection.remote_id"
      :enabled="shop.enabled && connection.enabled"
      :yesterday="regionDay(1)"
    />
    <ShopSignals
      v-if="can('ecom:sync:keywords')"
      :key="'keywords-' + connection.id"
      kind="KEYWORDS"
      :market="shop.market"
      :path="url + '/' + connection.id"
      :remote="connection.remote_id"
      :enabled="shop.enabled && connection.enabled"
      :yesterday="regionDay(1)"
    />
    <FinanceCycles
      v-if="can('ecom:sync:payout')"
      :path="url + '/' + connection.id"
      :books="materials.filter((m) => m.shop_id === shop.id && m.kind === 'BANK_BOOK')"
      @matched="(id) => (payoutMatch = { connection: selected, id, sequence: payoutMatch.sequence + 1 })"
      :enabled="shop.enabled && connection.enabled"
      :key="'cycles-' + connection.id"
    />
    <PayoutPanel
      :initial="
        connection.id === payoutMatch.connection
          ? payoutMatch.id
          : connection.id === connectionId && linkedRun === 'payout'
            ? linkedBatch
            : ''
      "
      v-if="can('ecom:sync:payout') && can('ecom:material:query')"
      :key="'payout-' + connection.id + '-' + payoutMatch.sequence"
      :path="url + '/' + connection.id + '/payouts'"
      :enabled="shop.enabled"
      :base="base"
      :materials="materials.filter((m) => m.shop_id === shop.id)"
    />
    <SettlementPanel
      v-if="chosen"
      :key="'finance/' + connection.id + '/' + chosen + '/' + focus?.id"
      :base="base"
      :endpoint="url + '/' + connection.id + '/runs/' + chosen + '/settlements'"
      @changed="refresh().catch(fail)"
      :initial="
        chosen === focus?.run_id
          ? focus.id
          : chosen === linkedRun && connection.id === connectionId
            ? linkedBatch
            : ''
      "
      :books="materials.filter((m) => m.shop_id === shop.id && m.kind === 'SETTLEMENT_BOOK')"
      :writable="writable"
      :enabled="connection.enabled && can('ecom:sync:run') && shop.enabled"
      :yesterday="regionDay(1)"
    />
  </template>
</template>
