<script setup lang="ts">
import { ref, computed, onMounted } from 'vue'
import { api, time } from './api'
import { can } from './access'
const props = defineProps<{
  path: string
  remote: string
  enabled: boolean
  yesterday: string
  market: string
  kind: 'REVIEWS' | 'KEYWORDS'
}>()
const url = props.path + '/analytics/' + props.kind
const reviews = props.kind === 'REVIEWS'
const title = reviews ? '商品评价' : '关键词表现'
const currency = props.market === 'US' ? 'USD' : props.market === 'GB' ? 'GBP' : 'EUR'
const day = ref(props.yesterday)
const sample = computed(
  () =>
    'data:text/csv;charset=utf-8,' +
    encodeURIComponent(
      reviews
        ? 'shop_id,date,product_id,review_id,stars,topic\n' +
            props.remote +
            ',' +
            day.value +
            ',7001,R001,2,包装\n'
        : 'shop_id,date,product_id,keyword,impressions,clicks,orders,currency,spend,gmv\n' +
            props.remote +
            ',' +
            day.value +
            ',7001,travel,120,10,2,' +
            currency +
            ',4,40\n',
    ),
)
type Row = {
  record: number
  product: string
  id: string
  stars: number
  original: string
  topic: string
  keyword: string
  impressions: number
  clicks: number
  orders: number
  currency: string
  spend: number
  gmv: number
  ctr?: number
  conversion?: number
  acos?: number
  advice: string
}
type Schedule = {
  state: 'OFF' | 'RUNNING' | 'WAITING' | 'PAUSED' | 'STOPPED'
  next_at?: string
  target_day?: string
  actor?: string
  last_report?: string
  message?: string
}
type Report = {
  mode: 'DEMO' | 'LIVE'
  history: { id: string; begins: string; revision: number; actor: string; checked_at: string }[]
  id?: string
  data?: {
    zone: string
    day: string
    fingerprint: string
    dictionary: number
    rows: Row[]
    groups: { topic: string; count: number; low: number; average: number; records: number[] }[]
  }
}
const report = ref<Report>(),
  error = ref(''),
  busy = ref(false),
  search = ref(''),
  product = ref(''),
  topic = ref(''),
  low = ref(false)
const waste = ref(false)
const job = ref<Schedule>()
const notice = ref('')
const active = computed(() => job.value?.state === 'WAITING' || job.value?.state === 'RUNNING')
const canImport = computed(() => props.enabled && can('ecom:sync:run') && can('ecom:material:create'))
async function schedule(action: 'refresh' | 'start' | 'stop' | 'retry' = 'refresh') {
  if (busy.value) return
  busy.value = true
  error.value = notice.value = ''
  try {
    let target = url + '/schedule'
    if (action === 'start') {
      target += '?enabled=true&source=EXPORT'
      if (job.value?.state !== 'PAUSED') target += '&from=' + day.value
    } else if (action === 'stop') target += '?enabled=false'
    else if (action === 'retry') target += '/retry'
    job.value = await api<Schedule>(
      target,
      action === 'refresh' ? 'GET' : action === 'retry' ? 'POST' : 'PUT',
    )
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
const percent = (v?: number) => (v == null ? '—' : v + '%')
const products = computed(() => [...new Set(report.value?.data?.rows.map((r) => r.product))].sort())
const groups = computed(() => {
  if (!product.value) return report.value?.data?.groups || []
  const totals = new Map<string, { topic: string; low: number; count: number; sum: number }>()
  for (const r of report.value?.data?.rows ?? []) {
    if (r.product !== product.value) continue
    const g = totals.get(r.topic) ?? { topic: r.topic, low: 0, count: 0, sum: 0 }
    g.count++
    g.sum += r.stars
    if (r.stars <= 2) g.low++
    totals.set(r.topic, g)
  }
  return [...totals.values()]
    .map((g) => ({ ...g, average: Number((g.sum / g.count).toFixed(2)) }))
    .sort((a, b) => b.low - a.low || a.average - b.average)
})
const rows = computed(() =>
  (report.value?.data?.rows || [])
    .filter(
      (r) =>
        (!product.value || product.value === r.product) &&
        (!topic.value || r.topic === topic.value) &&
        (!low.value || r.stars <= 2) &&
        (!waste.value || (r.spend > 0 && !r.gmv)) &&
        [r.product, r.topic, r.id, r.original, r.keyword].some((v) =>
          v?.toLowerCase().includes(search.value.toLowerCase()),
        ),
    )
    .sort((a, b) => (reviews ? a.record - b.record : b.spend - a.spend)),
)
async function load(id = '', file?: File, delivery = false) {
  if (busy.value) return
  error.value = notice.value = ''
  busy.value = true
  try {
    if (delivery) {
      id = (await api<{ id: string }>(url + '/delivery?day=' + day.value, 'POST')).id
    } else if (file) {
      if (file.size > 300000) throw new Error('文件不能超过 300 KB')
      const csv = new TextDecoder('utf-8', { fatal: true }).decode(await file.arrayBuffer())
      id = (await api<{ id: string }>(url + '/import', 'POST', { day: day.value, csv })).id
    }
    report.value = await api<Report>(url + (id ? '?id=' + id : ''))
    if (delivery) notice.value = day.value + ' 的' + title + '已读取，内容相同会沿用已有版本。'
    product.value = search.value = topic.value = ''
    low.value = waste.value = false
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
function filterTopic(name: string) {
  topic.value = topic.value === name ? '' : name
  search.value = ''
  low.value = false
}
function pick(e: Event) {
  const input = e.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (file) void load('', file)
}
onMounted(async () => {
  await load()
  if (can('ecom:sync:reports') && !error.value) await schedule()
})
</script>
<template>
  <section class="panel signals" :aria-label="title">
    <h2>{{ title }} · 商家导入</h2>
    <p>
      仅使用已获授权的店铺导出数据。每日导入完整的 UTF-8 CSV，最多 1000 行。修改后重新导入会保留历史版本。
    </p>
    <p v-if="reviews">
      每条评价填一个主题和 1 至 5 星评分，不上传买家信息或评论原文。主题按本店复盘词典归并。
    </p>
    <p v-else>
      每个商品和关键词一行。曝光、点击、成交使用同一天同一批用户的去重人数。金额使用
      {{ currency }}，按花费从高到低显示。分母为零时不计算比率。
    </p>
    <p v-if="report?.mode === 'DEMO'">演示连接使用合成导出文件，真实店铺需由商家按日投递。</p>
    <p v-else-if="report?.mode === 'LIVE'">正式连接读取商家投递目录中的 {{ kind }}/{{ day }}.csv。</p>
    <div class="fields" v-if="canImport">
      <label>
        店铺日期
        <input type="date" v-model="day" :max="yesterday" :disabled="busy" />
      </label>
      <a :href="sample" :download="kind + '.csv'">下载{{ title }}模板</a>
      <label>
        导入{{ title }}
        <input type="file" accept=".csv" @change="pick" :disabled="busy || !day" />
      </label>
      <button :disabled="busy || !day" @click="load('', undefined, true)">立即读取{{ title }}</button>
    </div>
    <div v-if="can('ecom:sync:reports')" class="inset">
      <strong>定时读取商家投递</strong>
      <p>
        从所选店铺日期开始补读，可选最近 31 个已结束的自然日。此后按店铺时间每天 10:00
        读取前一天，同时复查上一份投递的修订。缺少文件时每小时重试，单日手动读取不改变进度。
      </p>
      <p v-if="job?.actor" role="status">
        {{ job.actor }} · {{ job.message }}
        <template v-if="active || job.state === 'PAUSED'">· 目标日期 {{ job.target_day }}</template>
        <template v-if="job.state === 'WAITING' && job.next_at">· 下次 {{ time(job.next_at) }}</template>
      </p>
      <button
        v-if="job && !active && canImport"
        :disabled="busy || (!day && job.state !== 'PAUSED')"
        @click="schedule('start')"
      >
        {{ job.state === 'PAUSED' ? '恢复投递读取' : '开启投递读取' }}
      </button>
      <button
        v-if="canImport && job?.state === 'WAITING' && job.target_day && job.target_day <= yesterday"
        :disabled="busy"
        @click="schedule('retry')"
      >
        立即重试待收日期
      </button>
      <button
        v-if="(active || job?.state === 'PAUSED') && can('ecom:sync:run')"
        :disabled="busy"
        @click="schedule('stop')"
      >
        停止投递读取
      </button>
      <button :disabled="busy" @click="schedule()">刷新投递状态</button>
      <button v-if="job?.last_report" :disabled="busy" @click="load(job.last_report)">
        打开最近投递报表
      </button>
    </div>
    <p v-if="notice" role="status">{{ notice }}</p>
    <p v-if="error" class="alert">{{ error }}</p>
    <template v-if="report?.data">
      <label>
        版本历史
        <select
          :value="report.id"
          :disabled="busy"
          @change="load(($event.target as HTMLSelectElement).value)"
        >
          <option v-for="item in report.history" :key="item.id" :value="item.id">
            {{ item.begins }} · v{{ item.revision }} · {{ item.actor }} · {{ time(item.checked_at) }}
          </option>
        </select>
      </label>
      <small>
        {{ report.data.zone }} · 共 {{ report.data.rows.length }} 条 · 文件摘要 {{ report.data.fingerprint }}
      </small>
      <div v-if="reviews">
        <h3>低星主题 · 词典 v{{ report.data.dictionary }}</h3>
        <p>优先复查 1 至 2 星的高频问题。点击主题查看对应商品与原始记录。</p>
        <label>
          按商品编号筛选评价
          <select v-model="product" @change="filterTopic('')">
            <option value="">全部商品</option>
            <option v-for="id in products" :key="id" :value="id">{{ id }}</option>
          </select>
        </label>
        <small v-if="can('ecom:diagnosis:query')">
          在“经营分析 → 每月库存”中按最新资料复盘，可对比两个完整月份的商品评价。
        </small>
        <button
          type="button"
          v-for="g in groups"
          :key="g.topic"
          :aria-pressed="topic === g.topic"
          @click="filterTopic(g.topic)"
        >
          {{ g.topic }} · 低星 {{ g.low }} / {{ g.count }} · 均分 {{ g.average }}
        </button>
        <label>
          <input type="checkbox" v-model="low" />
          仅低星
        </label>
        <button v-if="topic" @click="topic = ''">清除主题 {{ topic }}</button>
      </div>
      <label v-else>
        <input type="checkbox" v-model="waste" />
        仅有花费无成交额
      </label>
      <label>
        {{ reviews ? '查找商品或主题' : '查找商品或关键词' }}
        <input v-model.trim="search" type="search" />
      </label>
      <p>筛选后 {{ rows.length }} 条</p>
      <article v-for="r in rows" :key="r.record">
        <template v-if="reviews">
          <b>{{ r.stars }} 星 · {{ r.topic }}</b>
          · 原主题 {{ r.original }} · 评价 {{ r.id }}
        </template>
        <template v-else>
          <b>{{ r.keyword }} · {{ r.advice }}</b>
          <p>曝光 {{ r.impressions }} · 点击 {{ r.clicks }} · 成交 {{ r.orders }} 人</p>
          <p>点击率 {{ percent(r.ctr) }} · 点击成交转化率 {{ percent(r.conversion) }}</p>
          <p>
            花费 {{ r.spend }} {{ r.currency }} · 成交额 {{ r.gmv }} {{ r.currency }} · 广告花费占比
            {{ percent(r.acos) }}
          </p>
        </template>
        <p>商品 {{ r.product }} · CSV 第 {{ r.record }} 条（含表头）</p>
      </article>
    </template>
    <p v-else-if="!busy && !error">尚未导入{{ title }}。</p>
  </section>
</template>
<style scoped>
.signals {
  min-width: 0;
  overflow-wrap: anywhere;
}
.signals :is(select, input, button) {
  max-width: 100%;
  min-width: 0;
  white-space: normal;
}
.signals button {
  margin: 4px;
}
.signals article {
  padding: 12px 0;
  border-bottom: 1px solid #dce6e7;
}
</style>
