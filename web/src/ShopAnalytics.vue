<script setup lang="ts">
import { ref, computed, onMounted } from 'vue'
import { api, time } from './api'
import { can } from './access'
import ShopInsight from './ShopInsight.vue'
const p = defineProps<{
  path: string
  market?: string
  enabled: boolean
  yesterday: string
  kind: 'PRODUCTS' | 'VIDEOS' | 'LIVES'
}>()
const video = p.kind === 'VIDEOS'
const live = p.kind === 'LIVES'
const accounts = { LIVES: '官方账号', LIVE_MARKETING: '营销账号', LIVE_AFFILIATE: '联盟达人' }
const account = ref<keyof typeof accounts>('LIVES')
const url = computed(() => p.path + '/analytics/' + (live ? account.value : p.kind))
const title = computed(() =>
  live ? accounts[account.value] + '直播表现' : video ? '视频与达人表现' : '商品表现',
)
const stamp = (v: number | string, zone: string) =>
  typeof v === 'string'
    ? v + '（平台原始时间）'
    : new Date(v * 1000).toLocaleString('zh-CN', { timeZone: zone, hour12: false })
type Creator = {
  id: string
  views: number
  gmv: number
  currency: string
  videos: number
  orders: number
  clicks: number
}
type Metric = {
  start?: number | string
  end?: number | string
  likes?: number
  comments?: number
  title?: string
  creator?: string
  authorType?: string
  products?: string[]
  views?: number
  id: string
  gmv: number
  currency: string
  impressions?: number
  clicks?: number
  ctr?: number
  cart?: number
  orders: number
  items: number
}
type Receipt = { id: string; reused: boolean; requests: string[] }
type Response = {
  accountType?: string
  mode: 'DEMO' | 'LIVE'
  history: { id: string; begins: string; ends: string; actor: string; checked_at: string; revision: number }[]
  id?: string
  requests?: string[]
  data?: { creators: Creator[]; zone: string; start: string; end: string; rows: Metric[] }
}
const start = ref(p.yesterday),
  end = ref(p.yesterday),
  error = ref(''),
  busy = ref(false),
  search = ref(''),
  report = ref<Response>()
const creator = ref('')
const receipt = ref<Receipt>()
const backfill = ref('')
const earliest = (days: number) => {
  const date = new Date(p.yesterday + 'T00:00:00Z')
  date.setUTCDate(date.getUTCDate() - (days - 1))
  return date.toISOString().slice(0, 10)
}
type Schedule = {
  state: 'OFF' | 'RUNNING' | 'WAITING' | 'PAUSED' | 'STOPPED'
  next_at?: string
  target_day?: string
  actor?: string
  last_report?: string
  message?: string
}
const job = ref<Schedule>()
const active = computed(() => job.value?.state === 'RUNNING' || job.value?.state === 'WAITING')
async function schedule(enable?: boolean) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    const from = enable && live && backfill.value ? '&from=' + encodeURIComponent(backfill.value) : ''
    job.value = await api<Schedule>(
      url.value + '/schedule' + (enable == null ? '' : '?enabled=' + enable + from),
      enable == null ? 'GET' : 'PUT',
    )
    if (enable) backfill.value = ''
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
const rows = computed(() =>
  (report.value?.data?.rows || [])
    .filter(
      (r) =>
        (!creator.value || r.creator === creator.value) &&
        (r.id.includes(search.value) ||
          r.title?.includes(search.value) ||
          r.products?.some((id) => id.includes(search.value))),
    )
    .sort((a, b) => b.gmv - a.gmv),
)
async function load(id = '', pull = false) {
  if (busy.value) return
  error.value = ''
  busy.value = true
  try {
    receipt.value = undefined
    const result = pull
      ? await api<Receipt>(url.value + '?start=' + start.value + '&end=' + end.value, 'POST')
      : undefined
    if (result) id = result.id
    report.value = await api<Response>(url.value + (id ? '?id=' + encodeURIComponent(id) : ''))
    receipt.value = result
    search.value = ''
    creator.value = ''
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
async function refresh() {
  report.value = undefined
  job.value = undefined
  backfill.value = ''
  search.value = ''
  creator.value = ''
  await load()
  if (can('ecom:sync:reports') && !error.value) await schedule()
}
onMounted(refresh)
</script>
<template>
  <section class="panel analytics" :aria-label="title">
    <h2>{{ title }}</h2>
    <template v-if="live">
      <label>
        直播账号类型
        <select v-model="account" :disabled="busy" @change="refresh">
          <option v-for="(name, key) in accounts" :key="key" :value="key">{{ name }}</option>
        </select>
      </label>
      <p>起始日最多回溯 180 天。各账号类型的历史和定时读取互相独立。</p>
      <p v-if="account !== 'LIVES'">仅显示本地场次编号，平台未提供的指标显示为「未提供」。</p>
    </template>
    <p>
      使用店铺时区已经结束的 1 至 31 天。GMV
      为平台交易额，含义与卖家净结算额不同。不同维度存在重叠，请分开分析。
    </p>
    <form v-if="enabled && can('ecom:sync:run')" class="fields" @submit.prevent="load('', true)">
      <label>
        开始日
        <input type="date" required v-model="start" :min="live ? earliest(180) : undefined" :max="end" />
      </label>
      <label>
        结束日
        <input type="date" required v-model="end" :min="start" :max="yesterday" />
      </label>
      <button :disabled="busy">读取{{ title }}</button>
    </form>
    <div class="inset" v-if="can('ecom:sync:reports')">
      <strong>自动读取日报</strong>
      <p>默认首次读取店铺昨天的数据，之后每天按店铺时间 10:00 读取前一日。平台数据未齐时每小时重试。</p>
      <template v-if="live && job && !active && enabled && can('ecom:sync:run')">
        <label>
          直播补读起始日
          <input type="date" :disabled="busy" v-model="backfill" :min="earliest(31)" :max="yesterday" />
        </label>
        <p>可选最近 31 天，逐日补读至昨天。留空时，暂停的任务从原目标日期继续。</p>
      </template>
      <p v-if="job?.actor">
        {{ job.actor }} · {{ job.message }}
        <template v-if="active || job.state === 'PAUSED'">· 目标日期 {{ job.target_day }}</template>
        <template v-if="job.state === 'WAITING' && job.next_at">· 下次 {{ time(job.next_at) }}</template>
      </p>
      <button
        v-if="job && can('ecom:sync:run') && (enabled || active)"
        :disabled="busy"
        @click="schedule(!active)"
      >
        {{ active ? '停止定时读取' : job.state === 'PAUSED' ? '恢复定时读取' : '开启定时读取' }}
      </button>
      <button :disabled="busy" @click="schedule()">刷新状态</button>
      <button v-if="job?.last_report" :disabled="busy" @click="load(job.last_report)">打开最近日报</button>
    </div>
    <p class="alert" v-if="error">{{ error }}</p>
    <template v-if="report?.data">
      <label>
        版本历史
        <select
          :value="report.id"
          :disabled="busy"
          @change="load(($event.target as HTMLSelectElement).value)"
        >
          <option v-for="h in report.history" :key="h.id" :value="h.id">
            {{ h.begins }} 至 {{ h.ends }} · v{{ h.revision }} · {{ h.actor }} · {{ time(h.checked_at) }}
          </option>
        </select>
      </label>
      <div class="fields">
        <label v-if="video">
          按达人筛选
          <select v-model="creator">
            <option value="">全部账号</option>
            <option v-for="c in report.data.creators" :key="c.id" :value="c.id">{{ c.id }}</option>
          </select>
        </label>
        <label>
          {{ live ? '搜索直播场次或标题' : video ? '搜索视频、标题或关联商品' : '筛选商品编号' }}
          <input v-model.trim="search" type="search" />
        </label>
      </div>
      <details v-if="video">
        <summary>按达人汇总 · {{ report.data.creators.length }} 个账号</summary>
        <p>汇总全期有账号编号的视频。每条视频的金额计一次，关联多款商品也不拆分。此处不计算净利润。</p>
        <p v-for="c in report.data.creators" :key="c.id">
          {{ c.id }} · {{ c.videos }} 条视频 · 播放 {{ c.views }} · 点击 {{ c.clicks }} · SKU 订单
          {{ c.orders }} · GMV {{ c.gmv }} {{ c.currency }}
        </p>
      </details>
      <p>{{ report.data.zone }} · {{ rows.length }} / {{ report.data.rows.length }} 条 · 按 GMV 降序</p>
      <div class="reports">
        <article v-for="r in rows" :key="r.id">
          <strong>
            {{ live ? (account === 'LIVES' ? '直播' : '本地场次') : video ? '视频' : '商品' }} {{ r.id }}
            {{ r.title }}
          </strong>
          <template v-if="video">
            <p>达人 {{ r.creator || '未提供' }} · {{ r.authorType }} · 播放 {{ r.views }}</p>
            <p>关联商品 {{ r.products?.join('、') || '未提供' }}</p>
          </template>
          <template v-if="live && r.start && r.end">
            <p>{{ stamp(r.start, report.data.zone) }} 至 {{ stamp(r.end, report.data.zone) }}</p>
            <p>
              观看 {{ r.views ?? '未提供' }} · 点赞 {{ r.likes ?? '未提供' }} · 评论
              {{ r.comments ?? '未提供' }}
            </p>
          </template>
          <p>
            {{ live ? '直播归因 ' : '' }}GMV {{ r.gmv }} {{ r.currency }} · SKU 订单 {{ r.orders }} · 售出
            {{ r.items }} 件
          </p>
          <p>
            商品曝光 {{ r.impressions ?? '未提供' }} · 点击 {{ r.clicks ?? '未提供' }} · 点击率
            {{ r.ctr == null ? '—' : r.ctr + '%' }}
          </p>
          <p v-if="r.cart != null">加购 {{ r.cart }} 次</p>
          <ShopInsight
            v-if="
              report.id &&
              ((p.kind === 'PRODUCTS' && can('ecom:sync:reviews')) ||
                (video && p.market === 'US' && can('ecom:sync:keywords')))
            "
            :video="video"
            :key="report.id + '-' + r.id"
            :path="url + '/' + encodeURIComponent(r.id) + '/insights'"
            :report="report.id"
            :enabled="enabled && can('ecom:sync:run')"
          />
        </article>
      </div>
      <details v-if="receipt?.reused">
        <summary>数据未变，沿用原版本 · 本次读取 {{ receipt.requests.length }} 页</summary>
        <p v-for="(id, i) in receipt.requests" :key="i">第 {{ i + 1 }} 页 · {{ id }}</p>
      </details>
      <details>
        <summary>查看平台请求记录 · {{ report.requests?.length }} 页</summary>
        <p>{{ report.mode === 'DEMO' ? '演示' : 'TikTok Shop' }} · {{ report.accountType || title }}</p>
        <p>版本编号 {{ report.id }} · {{ report.data.start }} 至 {{ report.data.end }}</p>
        <p v-for="(id, i) in report.requests" :key="i">第 {{ i + 1 }} 页 · {{ id }}</p>
      </details>
    </template>
    <p v-else-if="!busy && !error">尚未读取报表。</p>
  </section>
</template>
<style scoped>
.analytics {
  min-width: 0;
  overflow-wrap: anywhere;
}
.analytics select,
.analytics input {
  min-width: 0;
  max-width: 100%;
}
.reports {
  display: grid;
  gap: 10px;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 268px), 1fr));
}
article {
  border: 1px solid #dce6e7;
  padding: 14px;
  border-radius: 10px;
}
article p {
  margin: 6px 0;
}
</style>
