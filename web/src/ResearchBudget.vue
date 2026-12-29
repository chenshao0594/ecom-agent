<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { api, time } from './api'
import { consumption, duration, type Meter } from './metering'
import ModelBills from './ModelBills.vue'
import { can } from './access'
const p = defineProps<{ tenant: string; tenantId: number; name: string }>()
const path = '/api/platform/usage/' + p.tenant + '/research'
type Card = {
  project?: string
  revision: number
  engine: string
  model: string
  inputRate: number
  outputRate: number
  monthLimit: number
  callLimit: number
}
type Score = {
  revision: number
  runs: number
  running: number
  delivered: number
  retries: number
  manual_tasks: number
  unknown_count: number
  avg_ms: number
  spent: number
  held: number
  wanted: number
  graded?: number
  accepted?: number
  picked: number
}
type Dashboard = {
  cards: Card[]
  stats: Score[]
  month: string
  used: number
  reserve: number
  demo: boolean
  model: string
  maxInput: number
  maxOutput: number
}
const data = ref<Dashboard>(),
  busy = ref(false),
  error = ref(''),
  notice = ref('')
const form = ref({ engine: 'RULES', inputRate: 0, outputRate: 0, monthLimit: 0, callLimit: 0 })
const current = computed(() => data.value?.cards[0])
const rows = computed(() =>
  data.value?.cards.map((c) => ({ c, score: data.value?.stats.find((r) => r.revision === c.revision) })),
)
const labels: Record<string, string> = { RULES: '离线规则', REPLAY: '模拟计量', LIVE: '部署模型' }
const reserve = computed(() =>
  data.value
    ? (form.value.inputRate * data.value.maxInput + form.value.outputRate * data.value.maxOutput) / 1000000
    : 0,
)
function mode() {
  const c = current.value
  if (c && form.value.engine === c.engine) form.value = { ...c }
  else if (form.value.engine === 'REPLAY')
    form.value = { engine: 'REPLAY', inputRate: 1, outputRate: 2, monthLimit: 1, callLimit: 0.1 }
  else form.value = { engine: form.value.engine, inputRate: 0, outputRate: 0, monthLimit: 0, callLimit: 0 }
}
async function load() {
  busy.value = true
  error.value = ''
  try {
    data.value = await api<Dashboard>(path)
    form.value = { ...data.value.cards[0] }
    if (can('system:usage:configure')) trials.value = await api<Trial[]>(path + '/trials')
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
async function publish(restore?: number) {
  if (!current.value) return
  const expectedRevision = current.value.revision
  const target =
    restore == null ? form.value.engine : data.value?.cards.find((c) => c.revision === restore)?.engine
  if (
    target === 'LIVE' &&
    !window.confirm('启用后，新的选品分析会发送候选摘要到已配置的模型，并可能产生真实费用。确认启用？')
  )
    return
  busy.value = true
  error.value = notice.value = ''
  try {
    const { engine, inputRate, outputRate, monthLimit, callLimit } = form.value
    const next = await api<Card>(
      path,
      'POST',
      restore == null
        ? { expectedRevision, engine, inputRate, outputRate, monthLimit, callLimit }
        : { expectedRevision, restore },
    )
    notice.value = '当前版本 v' + next.revision + '，已发出的调用仍按原版本结算。'
    await load()
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
function pct(n: number, d: number) {
  return d ? ((100 * n) / d).toFixed(1) + '%' : '—'
}
function usd(n: number) {
  return Number(n).toFixed(8).replace(/0+$/, '').replace(/\.$/, '') || '0'
}
type Result = {
  suite: string
  passed: number
  groups?: Record<string, { passed: number; total: number }>
  rows: {
    industry?: string
    products?: string[]
    label: string
    expected: number[]
    actual: number[]
    passed: boolean
  }[]
}
type Trial = Meter & {
  sample_id?: string
  digest?: string
  run_id: string
  revision: number
  engine: string
  actor: string
  cost: number
  meter_state: string
  result?: string
}
const samples = ref<{
  id?: string
  history: { id: string; digest: string; actor: string; checked_at: string }[]
  report?: Result
}>()
const sample =
  'industry,case_id,sku,price,profit_low,budget,rank\n旅行收纳,case-1,cube,30,5,预算内,1\n旅行收纳,case-1,bag,18,4,超出预算,\n宠物用品,case-2,collar,15,3,预算内,1\n宠物用品,case-2,leash,20,5,预算内,'
async function industry(id = '', body?: { csv: string } | { previous: string }, event?: Event) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    if (event) {
      const el = event.target as HTMLInputElement
      const file = el.files?.[0]
      el.value = ''
      if (!file) return
      if (file.size > 200000) throw Error('文件超过 200 KB')
      body = { csv: new TextDecoder('utf-8', { fatal: true }).decode(await file.arrayBuffer()) }
    }
    const url = path + '/industry'
    if (body) id = (await api<{ id: string }>(url, 'POST', body)).id
    samples.value = await api<NonNullable<typeof samples.value>>(url + (id ? '?id=' + id : ''))
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
const trials = ref<Trial[]>([])
const result = ref<Result>()
function score(row: Trial): Result | undefined {
  return row.result ? JSON.parse(row.result) : undefined
}
const receipt = ref('')
async function evaluate(simulateMissing = false, sampleId?: string) {
  const c = current.value
  if (!c || busy.value) return
  if (
    c.engine === 'LIVE' &&
    !window.confirm(
      `${sampleId ? '将发送所选企业样本的价格、利润、预算状态和所需名次个数，不发送 SKU 和人工答案。' : '将使用固定样本。'}本次会调用真实模型并占用本企业预算，确认评测？`,
    )
  )
    return
  busy.value = true
  error.value = ''
  receipt.value = ''
  try {
    const response = await api<{ csv?: string }>(path + '/trials', 'POST', {
      simulateMissing,
      sampleId,
      revision: c.revision,
      engine: c.engine,
      requestId: crypto.randomUUID(),
    })
    receipt.value = response.csv || ''
    await load()
  } catch (e) {
    await load()
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
async function benchmark() {
  busy.value = true
  error.value = ''
  result.value = undefined
  try {
    result.value = await api<Result>(path + '/benchmark')
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
onMounted(load)
</script>
<template>
  <section class="inset budget" aria-label="选品模型预算">
    <div class="section-head">
      <h3>{{ name }} · 选品分析</h3>
      <button :disabled="busy" @click="load">刷新用量</button>
    </div>
    <p v-if="error" class="alert" role="alert">{{ error }}</p>
    <p v-if="notice" role="status">{{ notice }}</p>
    <template v-if="data && current">
      <details v-if="can('system:usage:configure')">
        <summary>企业行业标注集</summary>
        <p>
          仅导入本企业授权并去标识的 UTF-8 CSV，资料按企业留档。每组 2 至 20 款，人工名次从 1
          起连续填写，最多选 3 款，其余留空。仅运行离线规则。
        </p>
        <a :href="'data:text/csv;charset=utf-8,' + encodeURIComponent(sample)" download="industry.csv">
          下载样例模板
        </a>
        <label>
          导入行业标注集
          <input type="file" accept=".csv" :disabled="busy" @change="industry('', undefined, $event)" />
        </label>
        <button :disabled="busy" @click="industry('', { csv: sample })">运行合成行业样例</button>
        <button :disabled="busy" @click="industry()">查看回归历史</button>
        <p v-if="samples && !samples.history.length">暂无回归记录</p>
        <template v-if="samples?.report && samples.id">
          <select
            aria-label="行业回归历史"
            :value="samples.id"
            :disabled="busy"
            @change="industry(($event.target as HTMLSelectElement).value)"
          >
            <option v-for="h in samples.history" :key="h.id" :value="h.id">
              {{ time(h.checked_at) }} · {{ h.actor }} · {{ h.digest.slice(0, 10) }}
            </option>
          </select>
          <button :disabled="busy" @click="industry('', { previous: samples.id })">复跑原样本</button>
          <button v-if="current.engine !== 'RULES'" :disabled="busy" @click="evaluate(false, samples.id)">
            用本样本运行{{ labels[current.engine] }}评测 · 预留 {{ usd(data.reserve) }} USD
          </button>
          <p v-else>使用模拟计量或部署模型版本后可对所选样本进行版本评测。</p>
          <p v-for="t in trials.filter((t) => t.sample_id === samples?.id)" :key="t.run_id">
            企业样本 · v{{ t.revision }} · {{ labels[t.engine] }} ·
            {{
              score(t)
                ? '通过 ' + score(t)?.passed + ' / ' + score(t)?.rows.length
                : t.meter_state === 'RELEASED'
                  ? '未调用'
                  : '暂无结果'
            }}
          </p>
          <p>行业样本通过 {{ samples.report.passed }} / {{ samples.report.rows.length }}</p>
          <p v-for="r in samples.report.rows" :key="r.label" :class="{ alert: !r.passed }">
            {{ r.industry }} · {{ r.label }} · 人工
            {{ r.expected.map((i) => r.products?.[i - 1]).join(' → ') }} · 规则
            {{ r.actual.map((i) => r.products?.[i - 1]).join(' → ') }}
          </p>
        </template>
      </details>
      <ModelBills
        v-if="can('system:usage:configure')"
        :path="path"
        :tenant="tenant"
        :tenant-id="tenantId"
        :month="data.month"
        :demo="data.demo"
        @recovered="load"
      />
      <details v-if="can('system:usage:configure')">
        <summary>版本评测与费用</summary>
        <p>
          这里运行固定选品样本。企业样本在上方单独发起，每次评测占用一次模型预算。模拟计量仅回放离线规则。回执未知时保留预留金额，请先核查再运行。
        </p>
        <button v-if="current.engine !== 'RULES'" :disabled="busy" @click="evaluate()">
          运行{{ labels[current.engine] }}评测 · 预留 {{ usd(data.reserve) }} USD
        </button>
        <p v-else>启用模拟计量或部署模型后可评测版本。</p>
        <button v-if="current.engine === 'REPLAY'" :disabled="busy" @click="evaluate(true)">
          模拟评测回执中断
        </button>
        <template v-if="receipt">
          <p>将以下模拟明细复制到上方「核对模型供应商账单」中核对并留档，再按请求号补记。</p>
          <textarea aria-label="模拟回执明细" readonly :value="receipt" />
        </template>
        <details v-for="t in trials" :key="t.run_id">
          <summary>
            {{ t.digest ? '企业样本 ' + t.digest.slice(0, 10) : '固定集' }} · v{{ t.revision }} ·
            {{ labels[t.engine] }} · {{ t.actor }} · {{ usd(t.cost) }} USD ·
            {{
              score(t)
                ? '通过 ' + score(t)?.passed + ' / ' + score(t)?.rows.length
                : t.meter_state === 'RELEASED'
                  ? '未调用'
                  : t.meter_state === 'SETTLED'
                    ? '费用已补记，未取得评测结果'
                    : '待回执'
            }}
            · {{ consumption(t) }} · {{ duration(t.elapsed_ms) }}
          </summary>
          <small>请求 {{ t.run_id }}</small>
          <p>{{ score(t)?.suite }}</p>
          <span v-for="(g, k) in score(t)?.groups" :key="k" class="tag">
            {{ k }} {{ g.passed }} / {{ g.total }}
          </span>
          <p v-for="r in score(t)?.rows" :key="r.label" :class="{ alert: !r.passed }">
            {{ r.label }} {{ r.products?.join(' / ') }} · 预期 {{ r.expected.join(' → ') }} · 实际
            {{ r.actual.join(' → ') || '无有效答案' }}
          </p>
        </details>
      </details>
      <details>
        <summary>固定标注集回归</summary>
        <p>用固定样例检查当前离线排序规则，按顺序逐项比较报价行。不会调用付费模型或使用企业数据。</p>
        <button :disabled="busy" @click="benchmark">运行离线回归</button>
        <template v-if="result">
          <p>{{ result.suite }} · 通过 {{ result.passed }} / {{ result.rows.length }}</p>
          <span v-for="(g, k) in result.groups" :key="k" class="tag">
            {{ k }} {{ g.passed }} / {{ g.total }}
          </span>
          <p v-for="r in result.rows" :key="r.label" :class="{ alert: !r.passed }">
            {{ r.label }} {{ r.products?.join(' / ') }} · 预期 {{ r.expected.join(' → ') }} · 实际
            {{ r.actual.join(' → ') }}
          </p>
        </template>
      </details>
      <p>
        当前 v{{ current.revision }} · {{ labels[current.engine] }} · {{ current.model }}
        {{ current.engine === 'LIVE' ? ' · ' + (current.project || '需重新绑定项目') : '' }}
      </p>
      <p v-if="current.engine !== 'RULES'">
        {{ data.month }} UTC · 本月已结算及占用 {{ usd(data.used) }} / {{ current.monthLimit }} USD · 单次预留
        {{ usd(data.reserve) }} USD
      </p>
      <form v-if="can('system:usage:configure')" class="fields" @submit.prevent="publish()">
        <label>
          分析方式
          <select v-model="form.engine" @change="mode">
            <option value="RULES">离线规则</option>
            <option v-if="data.demo" value="REPLAY">本地模拟计量</option>
            <option v-if="data.model" value="LIVE">部署模型 · {{ data.model }}</option>
          </select>
        </label>
        <template v-if="form.engine !== 'RULES'">
          <label>
            输入单价
            <input type="number" step="0.000001" min="0.000001" required v-model.number="form.inputRate" />
          </label>
          <label>
            输出单价
            <input type="number" step="0.000001" min="0.000001" required v-model.number="form.outputRate" />
          </label>
          <label>
            单次上限 USD
            <input type="number" step="0.000001" min="0.000001" required v-model.number="form.callLimit" />
          </label>
          <label>
            每月上限 USD
            <input type="number" step="0.000001" min="0.000001" required v-model.number="form.monthLimit" />
          </label>
        </template>
        <button class="primary" :disabled="busy">发布新版本</button>
      </form>
      <small v-if="form.engine !== 'RULES'">
        {{
          form.engine === 'REPLAY'
            ? '示例单价仅供模拟，不产生真实账单。'
            : '请按供应商合同填写单价，金额为内部估算。'
        }}每百万单位计价，输入上限 {{ data.maxInput }}，输出上限 {{ data.maxOutput }}。按当前表单预留
        {{ usd(reserve) }} USD。单次或本月剩余额度不足时任务暂停。
      </small>
      <h3>历史版本与评测</h3>
      <small>
        按全部分析批次统计，交付率排除进行中批次。候选完成度为交付款数占需求款数的比例。模拟和真实用量独立核算。
      </small>
      <div class="record" v-for="{ c, score } in rows" :key="c.revision">
        <div class="grow">
          <strong>v{{ c.revision }} · {{ labels[c.engine] }} · {{ c.model }} {{ c.project }}</strong>
          <small v-if="c.engine !== 'RULES'">
            输入 {{ c.inputRate }}，输出 {{ c.outputRate }} · 单次 {{ c.callLimit }} / 每月
            {{ c.monthLimit }} USD
          </small>
          <template v-if="score">
            <small>
              交付 {{ score.delivered }} / {{ score.runs - score.running }} · 交付率
              {{ pct(score.delivered, score.runs - score.running) }} · 候选完成度
              {{ pct(score.picked, score.wanted) }} · 平均 {{ ((score.avg_ms || 0) / 1000).toFixed(2) }} 秒
            </small>
            <small>
              人工认可 {{ score.accepted ?? 0 }} / {{ score.graded ?? 0 }} 款 · 认可率
              {{ pct(score.accepted ?? 0, score.graded ?? 0) }} · 仅计每款最后一次评价
            </small>
            <small>
              重试或过期 {{ score.retries }} 批 · 人工接管 {{ score.manual_tasks }} 项 · 已结算
              {{ usd(score.spent) }} USD · 每次交付
              {{ score.delivered ? usd(score.spent / score.delivered) : '—' }} USD · 预留
              {{ usd(score.held) }} USD · 费用待核 {{ score.unknown_count }} 批
            </small>
          </template>
          <small v-else>尚无分析批次</small>
        </div>
        <button
          v-if="c.revision !== current.revision && can('system:usage:configure')"
          :disabled="busy"
          @click="publish(c.revision)"
        >
          回退至 v{{ c.revision }}
        </button>
      </div>
    </template>
  </section>
</template>
<style scoped>
.budget {
  margin: 12px 0 22px;
  overflow-wrap: anywhere;
}
.budget h3 {
  margin: 12px 0;
}
.budget .record {
  flex-wrap: wrap;
}
.budget .fields {
  align-items: end;
}
.budget small {
  display: block;
  line-height: 1.75;
}
</style>
