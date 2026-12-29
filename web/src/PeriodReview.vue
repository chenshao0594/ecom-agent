<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { api, money, time, type Metric, type Shop } from './api'
import { can } from './access'
import ReviewTrend from './ReviewTrend.vue'
const p = defineProps<{ base: string; shop: Shop }>()
type Source = { material_id: string; first_line: number; line_count: number; currency: string }
type Period = {
  sales: Metric[]
  sources: Source[]
  performance: {
    currency: string
    days: number
    stockDays: number
    turnover?: number
    turnoverDays?: number
    averageInventory?: number
    trafficDays: number
    conversion?: number
    impact?: {
      timeDays: number
      qualityDays: number
      estimatedDays: number
      verifiedDays: number
      manualMinutes: number
      assistedMinutes: number
      savedMinutes: number
      rework: number
      reviewed: number
      effective: number
      missed: number
      estimated?: number
      verified?: number
      effectiveRate?: number
    }
    sources: {
      material_id: string
      line: number
      business_date: string
      values?: { gain_evidence?: string }
    }[]
  }[]
}
type Returns = {
  sku: string
  currency: string
  prior: boolean
  orders: number
  returned: number
  missing: number
  rate?: number
  reasons: Record<string, number>
  evidence: Record<string, number>
}
type Snapshot = {
  source_mode: string
  remote_id: string
  id: string
  finished_at: string
  balances: {
    seller_sku: string
    sku_id: string
    warehouse_id: string
    available_qty: number
    committed_qty?: number
    observed_at: string
    request_id: string
  }[]
}
type Dictionary = { revision: number; terms: Record<string, string> }
type SampleWindow = { issues: number; sample: number; rate: number | null }
type Cluster = {
  sku: string
  label: string
  reasons: string[]
  previous: SampleWindow
  current: SampleWindow
  change: number | null
}
type Report = {
  ratingArchives?: { connection: string; remote: string; mode: string }[]
  clusters?: Cluster[]
  dictionary?: Dictionary
  zone: string
  current: Period
  previous: Period
  cohortEnd?: string
  returns?: Returns[]
  feedback?: {
    sku: string
    reason: string
    issues: number
    sample: number
    days: number
    rate: number
    sources: { day: string; reason?: string; material: string; line: number }[]
  }[]
  stock?: {
    manual: {
      sku: string
      available: string
      cover: number | null
      gap: number
      material_id: string
      line: number
    }[]
    batches?: Snapshot[]
  }
}
type Review = {
  dictionary?: Dictionary
  dates: { from: string; to: string; priorFrom: string; priorTo: string }
  history: { revision: number; known_at: string; actor: string }[]
  revision?: number
  report?: Report
}
const period = ref('WEEK'),
  latestEnd = ref(''),
  end = ref(''),
  result = ref<Review>(),
  error = ref(''),
  busy = ref(false)
const report = computed(() => result.value?.report)
const sections = computed(() => {
  const d = result.value?.dates,
    r = report.value
  return d && r
    ? [
        { title: '本期', days: d.from + ' 至 ' + d.to, summary: r.current },
        { title: '上期', days: d.priorFrom + ' 至 ' + d.priorTo, summary: r.previous },
      ]
    : []
})
const canGenerate = can('ecom:diagnosis:period')
function dateBefore(day: string, n: number) {
  return new Date(Date.parse(day + 'T00:00:00Z') - n * 86400000).toISOString().slice(0, 10)
}
function file(id: string) {
  return p.base + '/materials/' + id + '/file'
}
function firstRefs(summary: Period) {
  const refs = new Map<string, number>()
  for (const r of summary.sources) refs.set(r.material_id, r.first_line)
  for (const row of summary.performance)
    for (const source of row.sources)
      if (!refs.has(source.material_id)) refs.set(source.material_id, source.line)
  return Array.from(refs)
}
const aliases = ref('')
const rulesError = ref('')
const rulesEditor = ref<HTMLDetailsElement>()
const canSuggest = computed(() =>
  Boolean(
    canGenerate &&
    p.shop.enabled &&
    result.value?.dictionary &&
    report.value?.dictionary?.revision === result.value.dictionary.revision &&
    result.value.revision === result.value.history[0]?.revision,
  ),
)
function show(response: Review) {
  rulesError.value = ''
  result.value = response
  aliases.value = Object.entries(response.dictionary?.terms ?? {})
    .map(([a, b]) => a + '=' + b)
    .join('\n')
}
function suggest(group: Pick<Cluster, 'label' | 'reasons'>) {
  if (!canSuggest.value || busy.value) return
  const existing = aliases.value
    .split('\n')
    .filter((line) => line.trim())
    .map((line) => line.split('=').map((word) => word.trim().replace(/\s+/g, ' ')))
  if (existing.some(([word]) => word === group.label)) {
    rulesError.value = '统一名称已有其他映射，请先检查当前规则'
    return
  }
  const terms = group.reasons.filter((term) => term !== group.label)
  if (terms.some((term) => existing.some(([a, b]) => b === term || (a === term && b !== group.label)))) {
    rulesError.value = '建议和正在编辑的规则冲突，未写入。请先核对同义词。'
    return
  }
  const lines = terms.filter((term) => !existing.some(([key]) => key === term))
  if (existing.length + lines.length > 100) {
    rulesError.value = '加入此建议将超出每店 100 条规则的上限，请先整理规则。'
    return
  }
  aliases.value = [aliases.value.trim(), ...lines.map((term) => term + '=' + group.label)]
    .filter(Boolean)
    .join('\n')
  rulesError.value = lines.length ? '' : '建议词已在编辑区，请检查规则'
  if (rulesEditor.value && !rulesEditor.value.open) {
    rulesEditor.value.open = true
    rulesEditor.value.scrollIntoView({ block: 'center' })
  }
}
function describeWindow(w: SampleWindow) {
  return w.rate == null ? '无样本' : w.issues + ' / ' + w.sample + ' 条（' + w.rate + '%）'
}
async function updateTopics() {
  if (!result.value?.dictionary || busy.value) return
  busy.value = true
  rulesError.value = ''
  try {
    const terms: Record<string, string> = Object.create(null)
    for (const line of aliases.value.split('\n').filter((x) => x.trim())) {
      const [a, b, ...extra] = line.split('=').map((x) => x.trim())
      if (!a || !b || extra.length || Object.hasOwn(terms, a))
        throw Error('每行填写一次 原词=统一名称，原词不可重复')
      terms[a] = b
    }
    show(
      await api<Review>(p.base + '/shops/' + p.shop.id + '/period-reviews/topics?end=' + end.value, 'PUT', {
        revision: result.value.dictionary.revision,
        terms,
      }),
    )
  } catch (e) {
    rulesError.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
async function load(refresh = false, revision?: number) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  const query = new URLSearchParams({ cadence: period.value })
  if (end.value) query.set('end', end.value)
  if (revision) query.set('revision', String(revision))
  try {
    const response = await api<Review>(
      p.base + '/shops/' + p.shop.id + '/period-reviews?' + query,
      refresh ? 'POST' : 'GET',
    )
    if (!end.value) latestEnd.value = response.dates.to
    show(response)
    end.value = response.dates.to
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
function choose(value: string) {
  period.value = value
  end.value = ''
  result.value = undefined
  void load()
}
function move(n: number) {
  if (!result.value) return
  const d = new Date(result.value.dates.to + 'T00:00:00Z')
  if (period.value === 'WEEK') d.setUTCDate(d.getUTCDate() + n * 7)
  else d.setUTCMonth(d.getUTCMonth() + n + 1, 0)
  end.value = d.toISOString().slice(0, 10)
  result.value = undefined
  void load()
}
onMounted(() => load())
</script>
<template>
  <section class="panel period" aria-label="周月经营复盘">
    <div class="section-head">
      <h2>经营复盘</h2>
      <div class="actions">
        <button
          v-for="(title, kind) in { WEEK: '每周利润', MONTH: '每月库存' }"
          :key="kind"
          :aria-pressed="period === kind"
          :class="{ primary: period === kind }"
          :disabled="busy"
          @click="choose(kind)"
        >
          {{ title }}
        </button>
      </div>
    </div>
    <div class="actions">
      <button @click="move(-1)" :disabled="busy || !result">上一期</button>
      <button @click="choose(period)" :disabled="busy">最近完整周期</button>
      <button v-if="result && result.dates.to < latestEnd" @click="move(1)" :disabled="busy">下一期</button>
      <select
        v-if="result?.history.length"
        :value="result.revision"
        :disabled="busy"
        aria-label="复盘版本"
        @change="load(false, Number(($event.target as HTMLSelectElement).value))"
      >
        <option v-for="v in result.history" :value="v.revision" :key="v.revision">
          v{{ v.revision }} · {{ time(v.known_at) }} · {{ v.actor }}
        </option>
      </select>
      <button v-if="canGenerate" :disabled="busy || !shop.enabled" @click="load(true)">按最新资料复盘</button>
    </div>
    <p v-if="error" class="alert">{{ error }}</p>
    <p v-else-if="busy">正在读取复盘…</p>
    <p v-else-if="!report && result" class="empty">
      {{ result.dates.from }} 至 {{ result.dates.to }} 暂无复盘。启用每日诊断后，将自动生成上周和上月的复盘。
    </p>
    <template v-else-if="report">
      <small>店铺时区 {{ report.zone }} · 各币种分别比较，费用缺日时只展示已有订单口径。</small>
      <div class="periods">
        <article v-for="item in sections" class="inset" :key="item.title">
          <strong>{{ item.title }} · {{ item.days }}</strong>
          <template v-if="period === 'WEEK'">
            <p v-if="!item.summary.sales.length">没有已导入的订单</p>
            <div v-for="row in item.summary.sales" :key="row.currency">
              <p>{{ row.currency }} · {{ row.orders }} 单 · 净销售 {{ money(row.sales, row.currency) }}</p>
              <strong>贡献利润 {{ money(row.profit, row.currency) }}</strong>
              <p>
                广告费 {{ money(row.ads, row.currency) }} · 经营利润
                {{ money(row.operatingProfit ?? null, row.currency) }}
              </p>
              <small v-if="row.operatingProfit == null">
                未覆盖全部店铺费用，缺 {{ row.expenseMissingDays ?? 7 }} 天。
              </small>
            </div>
          </template>
          <p v-if="period === 'MONTH' && !item.summary.performance.length">没有库存成本日报</p>
          <div v-for="r in item.summary.performance" :key="r.currency + '-performance'">
            <p v-if="period === 'WEEK'">
              {{ r.currency }} · 转化率 {{ r.conversion == null ? '待补' : r.conversion + '%' }} · 覆盖
              {{ r.trafficDays }} / {{ r.days }} 天
            </p>
            <template v-else>
              <p>{{ r.currency }} · 库存成本覆盖 {{ r.stockDays }} / {{ r.days }} 天</p>
              <strong>平均库存 {{ money(r.averageInventory ?? null, r.currency) }}</strong>
              <p>周转次数 {{ r.turnover ?? '待补' }} · 周转天数 {{ r.turnoverDays ?? '待补' }}</p>
            </template>
            <template v-if="r.impact">
              <h3>运营效果 · {{ r.currency }}</h3>
              <p v-if="r.impact.timeDays">
                节省 {{ r.impact.savedMinutes }} 分钟 · 返工 {{ r.impact.rework }} 次
              </p>
              <small v-if="r.impact.timeDays">
                纯人工 {{ r.impact.manualMinutes }} 分钟 · 辅助后 {{ r.impact.assistedMinutes }} 分钟 · 覆盖
                {{ r.impact.timeDays }} / {{ r.days }} 天
              </small>
              <p v-if="r.impact.qualityDays">
                有效建议 {{ r.impact.effective }} / {{ r.impact.reviewed }} 项 ·
                {{ r.impact.effectiveRate == null ? '比例待定' : r.impact.effectiveRate + '%' }} · 重大漏报
                {{ r.impact.missed }} 项
              </p>
              <small v-if="r.impact.qualityDays">
                人工复查覆盖 {{ r.impact.qualityDays }} / {{ r.days }} 天
              </small>
              <template v-if="r.impact.estimatedDays || r.impact.verifiedDays">
                <p>
                  预计收益 {{ money(r.impact.estimated ?? null, r.currency) }} ·
                  {{ r.impact.estimatedDays }} 天
                </p>
                <strong>
                  商家核实收益 {{ money(r.impact.verified ?? null, r.currency) }} ·
                  {{ r.impact.verifiedDays }} 天
                </strong>
                <small>仅累计有记录的日期，未计入经营利润。凭据由商家登记。</small>
                <details v-if="r.impact.verifiedDays">
                  <summary>核实依据</summary>
                  <template v-for="v in r.sources" :key="v.material_id + '-' + v.line">
                    <p v-if="v.values?.gain_evidence">
                      {{ v.business_date }} · {{ v.values.gain_evidence }}
                      <a v-if="can('ecom:material:download')" :href="file(v.material_id)">
                        原件第 {{ v.line }} 行
                      </a>
                    </p>
                  </template>
                </details>
              </template>
            </template>
          </div>
          <details v-if="can('ecom:material:download') && firstRefs(item.summary).length">
            <summary>查看来源批次</summary>
            <p v-for="[id, line] in firstRefs(item.summary)" :key="id">
              <a :href="file(id)">原件 {{ id.slice(0, 8) }} · 第 {{ line }} 行起</a>
            </p>
          </details>
        </article>
      </div>
      <template v-if="report.returns && report.cohortEnd">
        <h3>相同观察期的退货率</h3>
        <small>
          取截至 {{ report.cohortEnd }} 的两个完整下单周。下单当日算第 1 天，每个 SKU 按订单去重，仅使用前 7
          天内的退货标记。退款不等同于退货。
        </small>
        <p v-if="!report.returns.length">没有达到观察期的订单。</p>
        <div class="record" v-for="r in report.returns" :key="r.sku + r.currency + r.prior">
          <div class="grow">
            <strong>
              {{ r.sku }} · {{ r.currency }} · {{ dateBefore(report.cohortEnd, r.prior ? 13 : 6) }} 至
              {{ dateBefore(report.cohortEnd, r.prior ? 7 : 0) }}
            </strong>
            <small>
              已知退货 {{ r.returned }} 单 / 下单 {{ r.orders }} 单
              <span v-if="r.missing">· {{ r.missing }} 行缺窗口内记录</span>
            </small>
            <span v-for="(count, why) in r.reasons" :key="why">{{ why }} {{ count }} 单　</span>
            <template v-if="can('ecom:material:download')">
              <a v-for="(line, id) in r.evidence" :key="id" :href="file(id)">原件第 {{ line }} 行起　</a>
            </template>
          </div>
          <b>{{ r.rate == null ? '待补' : r.rate + '%' }}</b>
        </div>
      </template>
      <ReviewTrend
        v-if="report.ratingArchives && result?.revision && can('ecom:sync:query') && can('ecom:sync:reviews')"
        :key="shop.id + '-' + result.dates.to + '-' + result.revision"
        :path="base + '/shops/' + shop.id + '/period-reviews/ratings'"
        :archives="report.ratingArchives"
        :end="result.dates.to"
        :revision="result.revision"
        :dictionary="report.dictionary?.revision ?? 0"
        :can-suggest="canSuggest"
        @suggest="suggest"
      />
      <template v-if="report.feedback">
        <h3>月末回看 90 天买家反馈</h3>
        <p>此报告使用店铺归并规则 v{{ report.dictionary?.revision ?? 0 }}</p>
        <template v-if="report.clusters?.length">
          <h4>相近反馈归并建议</h4>
          <small>
            按同款商品的常见短语或相同部位、相同方向的描述匹配。问题占比以各期上报样本计算，变化不代表经营收益。
          </small>
          <div v-for="group in report.clusters" :key="JSON.stringify([group.sku, group.label])" class="inset">
            <strong>{{ group.sku }} · {{ group.reasons.join('、') }} → {{ group.label }}</strong>
            <p>
              前 45 天 {{ describeWindow(group.previous) }} · 近 45 天 {{ describeWindow(group.current) }}
            </p>
            <small>
              {{ group.change == null ? '样本不足，无法比较' : '占比变化 ' + group.change + ' 个百分点' }}
            </small>
          </div>
        </template>
        <details
          v-if="canGenerate && result?.dictionary && shop.enabled"
          ref="rulesEditor"
          :open="Boolean(rulesError)"
        >
          <summary>维护本店同义词 · 当前 v{{ result.dictionary.revision }}</summary>
          <p>
            仅归并完全匹配的表述。每行填写 原词=统一名称，清空可取消。保存后重算当前月报，历史版本保持原样。
          </p>
          <p>规则对本店复盘成员可见，同时用于后续商品评价导入。只填写可共享的分类词，每店最多 100 条。</p>
          <template v-if="canSuggest">
            <button
              v-for="group in report.clusters"
              :key="JSON.stringify([group.sku, group.label])"
              :disabled="busy"
              @click="suggest(group)"
            >
              填入归并建议 · {{ group.sku }} · {{ group.label }}
            </button>
          </template>
          <label>
            归并规则
            <textarea v-model="aliases" rows="4" placeholder="尺码偏小=尺寸偏小" />
          </label>
          <p v-if="rulesError" class="alert">{{ rulesError }}</p>
          <button :disabled="busy" @click="updateTopics">保存规则并重算</button>
        </details>
        <small>同日同款取最后一份经营观察，按相同原因汇总样本。未上报的日期不参与计算。</small>
        <p v-if="!report.feedback.length">暂无反馈样本。</p>
        <details v-for="g in report.feedback" :key="g.sku + '-' + g.reason">
          <summary>
            {{ g.sku }} · {{ g.reason }} · {{ g.issues }} / {{ g.sample }} 条 · {{ g.rate }}% ·
            {{ g.days }} 天
          </summary>
          <p v-for="r in g.sources" :key="r.day">
            {{ r.day }} {{ r.reason }}
            <a v-if="can('ecom:material:download')" :href="file(r.material)">原件第 {{ r.line }} 行</a>
          </p>
        </details>
      </template>
      <template v-if="report.stock">
        <template v-if="report.stock.batches">
          <h3>TikTok Shop 月末分仓库存</h3>
          <p v-if="!report.stock.batches.length">月末当日没有已发布的完整同步批次，历史可售量未知。</p>
          <details v-for="b in report.stock.batches" :key="b.id">
            <summary>
              {{ b.source_mode === 'DEMO' ? '合成演示' : '卖家授权' }} · {{ b.remote_id }} ·
              {{ b.balances.length }} 条 · {{ b.id }}
            </summary>
            <p v-for="item in b.balances" :key="item.sku_id + '-' + item.warehouse_id">
              {{ item.seller_sku }} · {{ item.warehouse_id }} · 可售 {{ item.available_qty }} · 已占用
              {{ item.committed_qty ?? '未知' }} · {{ time(item.observed_at) }} · 请求 {{ item.request_id }}
            </p>
          </details>
        </template>
        <h3>月末人工盘点</h3>
        <small>按月末观察表独立展示，不与平台快照相加。</small>
        <p v-if="!report.stock.manual.length">未导入月末盘点。</p>
        <p v-for="r in report.stock.manual" :key="r.sku">
          {{ r.sku }} · 可售 {{ r.available }} 件 · 支撑天数 {{ r.cover ?? '未知' }} · 到货前预计缺口
          {{ r.gap }} 件
          <a v-if="can('ecom:material:download')" :href="file(r.material_id)">原件第 {{ r.line }} 行</a>
        </p>
      </template>
    </template>
  </section>
</template>
<style scoped>
.period {
  overflow-wrap: anywhere;
}
.periods {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 300px), 1fr));
  gap: 14px;
}
.period .actions {
  flex-wrap: wrap;
  margin: 10px 0;
}
.period select {
  max-width: 100%;
}
.period h3 {
  margin: 20px 0 6px;
}
.period small {
  display: block;
  margin: 8px 0;
}
.period .inset {
  min-width: 0;
}
</style>
