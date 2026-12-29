<script setup lang="ts">
import { computed, ref } from 'vue'
import { api } from './api'
type Window = { days: number; low: number; sample: number; average: number | null; rate: number | null }
type Proposal = { label: string; reasons: string[] }
type Trend = {
  suggestions: Proposal[]
  products: string[]
  product: string
  current: Window
  previous: Window
  duplicates: number
  excludedDays: number
  change: number | null
  topics: { name: string; current: number; previous: number }[]
  total: number
  pageSize: number
  sources: {
    day: string
    snapshot: string
    revision: number
    line: number
    id: string
    stars: number
    original: string
    topic: string
  }[]
}
const props = defineProps<{
  archives: { remote: string; connection: string; mode: string }[]
  path: string
  end: string
  revision: number
  dictionary: number
  canSuggest: boolean
}>()
const emit = defineEmits<{ suggest: [group: Proposal] }>()
const connection = ref(props.archives[0]?.connection || '')
const trend = ref<Trend>()
const busy = ref(false)
const error = ref('')
const page = ref(1)
const topic = ref('')
const productFilter = ref('')
const available = computed(() =>
  trend.value?.products.filter((id) => id.includes(productFilter.value)).slice(0, 100),
)
const topicFilter = ref('')
const visibleTopics = computed(() =>
  trend.value?.topics.filter((item) => item.name.includes(topicFilter.value)).slice(0, 100),
)
const suggestions = computed(() =>
  trend.value?.suggestions
    .filter(
      (g) => g.label.includes(topicFilter.value) || g.reasons.some((v) => v.includes(topicFilter.value)),
    )
    .slice(0, 100),
)
const windows = computed(() => {
  if (!trend.value) return []
  const d = new Date(props.end + 'T00:00:00Z')
  const days = d.getUTCDate()
  d.setUTCDate(0)
  return [
    { month: props.end.slice(0, 7), days, data: trend.value.current },
    { month: d.toISOString().slice(0, 7), days: d.getUTCDate(), data: trend.value.previous },
  ]
})
async function load(product = '', name = '', target = 1) {
  if (!connection.value || busy.value) return
  busy.value = true
  error.value = ''
  const params = new URLSearchParams({
    end: props.end,
    revision: String(props.revision),
    connection: connection.value,
    product,
    topic: name,
    page: String(target),
  })
  try {
    if (trend.value?.product !== product) topicFilter.value = ''
    trend.value = await api<Trend>(props.path + '?' + params)
    page.value = target
    topic.value = name
  } catch (e) {
    error.value = (e as Error).message
    trend.value = undefined
  } finally {
    busy.value = false
  }
}
function changeStore() {
  trend.value = undefined
  productFilter.value = ''
  void load()
}
</script>

<template>
  <section aria-label="TikTok Shop 商品评价复盘" class="inset ratings">
    <h3>TikTok Shop 商品评价复盘</h3>
    <p v-if="!archives.length">两个月内未导入评价。可在平台同步与对账导入，随后按最新资料复盘。</p>
    <template v-else>
      <label>
        店铺连接
        <select v-model="connection" :disabled="busy" @change="changeStore">
          <option v-for="item in archives" :key="item.connection" :value="item.connection">
            {{ item.mode === 'DEMO' ? '合成演示' : '商家导入' }} · {{ item.remote }}
          </option>
        </select>
      </label>
      <button v-if="!trend" :disabled="busy" @click="load()">查看评价复盘</button>
      <p role="status" v-if="busy">正在读取此版月报的评价…</p>
      <p class="alert" v-if="error">{{ error }}</p>
      <template v-if="trend">
        <p>
          两月内每个店铺日期取当时最新整份报表。同一连接内评价编号重复时取日期较晚的一条。 共剔除
          {{ trend.duplicates }} 条重复记录，跳过 {{ trend.excludedDays }} 天时区不一致的报表。
        </p>
        <template v-if="trend.product">
          <label v-if="trend.products.length > 100">
            输入商品编号缩小范围（只列前 100 个匹配项）
            <input v-model.trim="productFilter" type="search" />
          </label>
          <label>
            复盘商品编号
            <select
              :value="trend.product"
              :disabled="busy"
              @change="load(($event.target as HTMLSelectElement).value)"
            >
              <option v-if="!available?.includes(trend.product)" :value="trend.product">
                {{ trend.product }}
              </option>
              <option v-for="id in available" :key="id" :value="id">{{ id }}</option>
            </select>
          </label>
          <article v-for="item in windows" :key="item.month">
            <strong>{{ item.month }} · 店铺报表覆盖 {{ item.data.days }} / {{ item.days }} 天</strong>
            <p v-if="item.data.sample">
              商品 {{ trend.product }} · 低星 {{ item.data.low }} / {{ item.data.sample }} 条 · 占比
              {{ item.data.rate }}% · 均分 {{ item.data.average }}
            </p>
            <p v-else>无有效样本</p>
          </article>
          <strong>
            {{ trend.change == null ? '样本不足，无法比较' : '低星占比变化 ' + trend.change + ' 个百分点' }}
          </strong>
          <p>以实际导入并去重的商品评价为分母，未覆盖日期不补零。仅比较样本，不推断全店表现。</p>
          <h4>1 至 2 星主题 · 月报词典 v{{ dictionary }}</h4>
          <p v-if="!trend.topics.length">两期样本中没有低星评价。</p>
          <label v-if="trend.topics.length > 100">
            查找低星主题（只列前 100 个匹配项）
            <input v-model.trim="topicFilter" type="search" />
          </label>
          <button
            v-for="item in visibleTopics"
            :key="item.name"
            :disabled="busy"
            :aria-pressed="topic === item.name"
            @click="load(trend.product, topic === item.name ? '' : item.name)"
          >
            {{ item.name }} · 本期 {{ item.current }} / 上期 {{ item.previous }} 条
          </button>
          <div v-if="suggestions?.length">
            <h4>本商品低星主题归并建议</h4>
            <p>按常见短语或相同部位、相同方向的描述匹配。填入草稿后请人工核对，保存才会影响本店词典。</p>
            <div v-for="group in suggestions" :key="group.label">
              {{ group.reasons.join('、') }} → {{ group.label }}
              <button v-if="canSuggest" :disabled="busy" @click="emit('suggest', group)">
                填入本店词典草稿 · {{ group.label }}
              </button>
            </div>
          </div>
          <h4>{{ topic ? topic + ' · 低星明细' : '全部评价明细' }} · {{ trend.total }} 条</h4>
          <button v-if="topic" :disabled="busy" @click="load(trend.product)">清除主题筛选</button>
          <details v-for="r in trend.sources" :key="r.id">
            <summary>{{ r.day }} · {{ r.stars }} 星 · {{ r.topic }} · 评价 {{ r.id }}</summary>
            <p>原主题 {{ r.original }} · CSV 第 {{ r.line }} 条（含表头）</p>
            <small>原报表 v{{ r.revision }} · {{ r.snapshot }}</small>
          </details>
          <div v-if="trend.total > trend.pageSize">
            <button :disabled="busy || page === 1" @click="load(trend.product, topic, page - 1)">
              上一页
            </button>
            第 {{ page }} 页
            <button
              :disabled="busy || page * trend.pageSize >= trend.total"
              @click="load(trend.product, topic, page + 1)"
            >
              下一页
            </button>
          </div>
        </template>
        <p v-else>没有与月报时区一致的评价可供复盘。</p>
      </template>
    </template>
  </section>
</template>

<style scoped>
.ratings :is(select, button, input) {
  min-width: 0;
  max-width: 100%;
  white-space: normal;
}
.ratings button {
  margin: 4px;
}
.ratings details {
  margin: 8px 0;
}
</style>
