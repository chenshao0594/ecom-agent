<script setup lang="ts">
import { can } from './access'
import { onMounted, ref } from 'vue'
import { api, money, shopDay, time, type Shop } from './api'

interface Source {
  business_date: string
  material_id: string
  line: number
  revision_at: string
  values: Record<string, string>
}
interface Performance {
  currency: string
  days: number
  trafficDays: number
  stockDays: number
  sessions?: number
  converted?: number
  conversion?: number
  cost?: number
  averageInventory?: number
  turnover?: number
  turnoverDays?: number
  sources: Source[]
  gaps: string[]
}
const props = defineProps<{ base: string; shop: Shop }>()
const yesterday = shopDay(props.shop.time_zone, -1)
const from = ref(yesterday),
  to = ref(yesterday),
  asOf = ref('')
const reports = ref<Performance[]>([]),
  error = ref(''),
  busy = ref(false)
async function load() {
  busy.value = true
  error.value = ''
  reports.value = []
  try {
    const query = new URLSearchParams({ from: from.value, to: to.value })
    if (asOf.value) query.set('asOf', new Date(asOf.value).toISOString())
    reports.value = await api<Performance[]>(props.base + '/shops/' + props.shop.id + '/performance?' + query)
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
onMounted(load)
</script>

<template>
  <section class="panel">
    <h2>转化与库存周转</h2>
    <form class="fields" @submit.prevent="load">
      <label>
        效率统计起始日
        <input v-model="from" type="date" :max="to" required />
      </label>
      <label>
        效率统计截止日
        <input v-model="to" type="date" :min="from" required />
      </label>
      <label>
        回看当时数据（本机时间）
        <input v-model="asOf" type="datetime-local" />
      </label>
      <button :disabled="busy">查询经营效率</button>
    </form>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-else-if="!busy && !reports.length" class="empty">
      所选期间暂无经营效率报表，可在企业资料导入「转化与库存周转报表」。
    </p>
    <div v-for="r in reports" :key="r.currency" class="inputs">
      <h3>{{ r.currency }} · {{ r.days }} 个经营日</h3>
      <div class="figures">
        <div>
          <small>下单会话转化率</small>
          <b>{{ r.conversion == null ? '待补' : r.conversion + '%' }}</b>
        </div>
        <div>
          <small>期间库存周转</small>
          <b>{{ r.turnover == null ? '待补' : r.turnover + ' 次' }}</b>
        </div>
        <div>
          <small>库存周转天数</small>
          <b>{{ r.turnoverDays == null ? '待补' : r.turnoverDays + ' 天' }}</b>
        </div>
      </div>
      <p v-if="r.sessions != null">{{ r.converted }} 个下单会话 / {{ r.sessions }} 个访问会话</p>
      <p v-if="r.cost != null">
        销货成本 {{ money(r.cost, r.currency) }} · 日均库存成本
        {{ money(r.averageInventory ?? null, r.currency) }}
      </p>
      <p v-for="gap in r.gaps" :key="gap">{{ gap }}</p>
      <details>
        <summary>核对 {{ r.sources.length }} 条日报来源</summary>
        <div v-for="s in r.sources" :key="s.business_date" class="record">
          <div class="grow">
            <strong>{{ s.business_date }}</strong>
            <small>
              下单 / 访问 {{ s.values.converting_sessions || '—' }} / {{ s.values.sessions || '—' }} ·
              销货成本 {{ s.values.cost_of_sales || '—' }} · 期初 / 期末库存成本
              {{ s.values.opening_inventory_cost || '—' }} / {{ s.values.closing_inventory_cost || '—' }}
            </small>
            <small v-if="s.values.fixed_expenses">
              未分摊广告费 {{ s.values.unallocated_ads }} · 固定经营费用 {{ s.values.fixed_expenses }}
            </small>
            <small>报表修订于 {{ time(s.revision_at) }}</small>
          </div>
          <a v-if="can('ecom:material:download')" :href="base + '/materials/' + s.material_id + '/file'">
            原件第 {{ s.line }} 行
          </a>
        </div>
      </details>
    </div>
  </section>
</template>
