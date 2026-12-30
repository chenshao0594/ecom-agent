<script setup lang="ts">
import OrderReturns, { type ReturnData } from './OrderReturns.vue'
import { can } from './access'
import { inject, computed, ref, onMounted, nextTick } from 'vue'
import { api, time } from './api'

const p = defineProps<{
  path: string
  report: string
  enabled: boolean
  video: boolean
  initialMetric?: string
  initialRevision?: number
}>()
type Trace = { revision: number; actor: string; checked_at: string }
type Rate = {
  score?: number
  weight?: number
  top?: number
  bottom?: number
  value?: number | null
  target?: number | null
}
type Issue = { order?: string; sku?: string; value?: string }
type Diagnosis = { noData: boolean; issues: Issue[] }
type Result = {
  evidence?: Record<string, { day: string; state: string; run: string }>
  mode: 'LIVE' | 'DEMO'
  history: Trace[]
  detail?: Trace & { request_id: string; report_id: string; requests?: string[] }
  data?: Record<string, Rate> | string[] | Diagnosis | ReturnData
}
type Receipt = { revision: number; reused: boolean; request: string; requests: string[] }
const metrics = [
  ['ONRR', '订单差评率'],
  ['PRR', '好评率'],
  ['NBFR', '非买家原因退货退款率'],
] as const
const result = ref<Result>()
const metric = ref(p.initialMetric || '')
const search = ref('')
const unmatched = ref(false)
const page = ref(0)
const afterSales = computed(() => metric.value === 'RETURNS' ? result.value?.data as ReturnData : undefined)
const diagnosis = computed(() => (metric.value && !afterSales.value ? (result.value?.data as Diagnosis | undefined) : undefined))
const issues = computed(() =>
  (diagnosis.value?.issues || [])
    .map((i, index) => ({ ...i, index, link: result.value?.evidence?.[i.order + '/' + i.sku] }))
    .filter(
      (i) =>
        (!unmatched.value || !i.link) &&
        [i.order, i.sku, i.value].some((v) => !search.value || v?.includes(search.value)),
    ),
)
const rates = computed<Record<string, Rate>>(() => {
  const data = result.value?.data
  return !metric.value && data && !Array.isArray(data) ? (data as Record<string, Rate>) : {}
})
const busy = ref(false)
const error = ref('')
const receipt = ref<Receipt>()
const percent = (n?: number | null) => (n == null ? '未提供' : n + '%')

async function selectMetric(code: string, revision: number) {
  if (busy.value) return
  metric.value = code
  if (code === 'RETURNS') await load(true, undefined, revision)
  else await load(false, revision)
}
async function load(pull = false, revision?: number, origin?: number) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  receipt.value = undefined
  result.value = undefined
  search.value = ''
  unmatched.value = false
  page.value = 0
  creating.value = -1
  created.value = ''
  const url =
    p.path + '?report=' + encodeURIComponent(p.report) + (metric.value ? '&metric=' + metric.value : '')
  try {
    if (pull) {
      const target = origin ? p.path + '/returns?report=' + encodeURIComponent(p.report) + '&sourceRevision=' + origin : url
      receipt.value = await api<Receipt>(target, 'POST')
      revision = receipt.value.revision
    }
    result.value = await api<Result>(url + (revision ? '&revision=' + revision : ''))
  } catch (e) {
    result.value = undefined
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
const creating = ref(-1)
const issueNote = ref('')
const due = ref('')
const created = ref('')
const refreshIssues = inject<() => void>('issueCreated')
async function follow(index: number) {
  if (busy.value || !result.value?.detail) return
  busy.value = true
  error.value = ''
  try {
    await api(p.path + '/follow', 'POST', {
      metric: metric.value, revision: result.value.detail.revision, index,
      note: issueNote.value.trim(), due: due.value,
    })
    creating.value = -1
    created.value = '已加入商品问题复查'
    refreshIssues?.()
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
const details = ref<HTMLDetailsElement>()
let initial = p.initialRevision
onMounted(() => {
  if (initial && details.value) details.value.open = true
})
async function toggled() {
  if (!details.value?.open) return
  const revision = initial
  initial = undefined
  await load(false, revision)
  if (revision) {
    await nextTick()
    details.value?.scrollIntoView({ block: 'center' })
  }
}
</script>

<template>
  <details ref="details" class="insight" @toggle="toggled">
    <summary>{{ video ? '视频看后搜关键词' : '商品评分与评价指标' }}</summary>
    <p v-if="video">
      仅限美国站，需商品优化授权。视频须在平台最新可用数据日及之前共 90 天的数据中。
      此处显示当前配置，不代表报表日期内的热搜词、搜索量或成交效果。
    </p>
    <p v-else>
      按平台最新评分观察，独立于上方报表日期和商家导入的评价样本。样本不足或市场暂未开放时可能缺少指标。
    </p>
    <label v-if="!video">
      商品诊断类型
      <select :disabled="busy" v-model="metric" @change="load()">
        <option value="">单品指标</option>
        <option value="ONRR">订单差评</option>
        <option value="NBFR">非买家原因退货退款</option>
        <option v-if="can('ecom:sync:returns')" value="RETURNS">订单售后单</option>
      </select>
    </label>
    <p v-if="metric === 'RETURNS'">要读取新版本，请切回非买家原因退货退款，选择最新诊断并查询已匹配订单。</p>
    <button v-if="enabled && metric !== 'RETURNS'" :disabled="busy" @click="load(true)">
      {{
        video
          ? '读取视频关键词'
          : metric === 'ONRR'
            ? '读取差评诊断'
            : metric === 'NBFR'
              ? '读取退货退款诊断'
              : '读取商品评分'
      }}
    </button>
    <button :disabled="busy" @click="load()">刷新历史</button>
    <p v-if="error" role="alert" class="alert">{{ error }}</p>
    <template v-if="result">
      <p>{{ result.mode === 'DEMO' ? '合成演示' : 'TikTok Shop 只读' }}</p>
      <p v-if="!result.detail">尚未读取</p>
      <template v-else-if="result.data">
        <label>
          {{ video ? '关键词版本' : metric === 'RETURNS' ? '售后单版本' : metric ? '诊断版本' : '评分版本' }}
          <select
            :disabled="busy"
            :value="result.detail.revision"
            @change="load(false, Number(($event.target as HTMLSelectElement).value))"
          >
            <option v-for="h in result.history" :key="h.revision" :value="h.revision">
              v{{ h.revision }} · {{ time(h.checked_at) }} · {{ h.actor }}
            </option>
          </select>
        </label>
        <OrderReturns v-if="afterSales" :snapshot="afterSales" @origin="(rev) => selectMetric('NBFR', rev)" />
        <template v-else-if="diagnosis">
          <p v-if="diagnosis.noData">平台暂无评分数据</p>
          <p v-else-if="!diagnosis.issues.length">该指标暂无问题明细</p>
          <template v-else>
            <p>
              按本连接最近成功同步的订单、商品及 SKU
              核对。未匹配可能是同步区间或字段不全。诊断仅展示星级或原因。
            </p>
            <template v-if="metric === 'NBFR' && enabled && can('ecom:sync:returns')">
              <button
                :disabled="busy || result.detail.revision !== result.history[0]?.revision || !Object.keys(result.evidence || {}).length"
                @click="selectMetric('RETURNS', result.detail.revision)"
              >查询已匹配订单的售后单</button>
              <small>按最新诊断中的全部已匹配订单查询，不受下方筛选影响。</small>
            </template>
            <label>
              筛选订单、SKU 或原因
              <input type="search" v-model.trim="search" @input="page = 0" />
            </label>
            <label>
              <input type="checkbox" v-model="unmatched" @change="page = 0" />
              只看未匹配
            </label>
            <p>显示 {{ issues.length }} / {{ diagnosis.issues.length }} 条</p>
            <p v-if="created" role="status">{{ created }}</p>
            <div class="inset" v-for="i in issues.slice(page * 20, page * 20 + 20)" :key="i.index">
              <strong>
                {{
                  metric === 'ONRR'
                    ? '星级 ' + (i.value ?? '未提供')
                    : '退货退款原因 ' + (i.value ?? '未提供')
                }}
              </strong>
              <p>订单 {{ i.order || '未提供' }} · SKU {{ i.sku || '未提供' }}</p>
              <p v-if="i.link">已匹配 · {{ i.link.day }} · {{ i.link.state }} · 批次 {{ i.link.run }}</p>
              <p v-else>未匹配同步订单</p>
              <template v-if="i.order && i.sku && can('ecom:sync:followup')">
                <button :disabled="busy" @click="creating = i.index; issueNote = due = created = ''">建立复查</button>
                <div v-if="creating === i.index" class="actions">
                  <label>改进计划<input v-model="issueNote" maxlength="300" placeholder="请勿填写买家个人信息" /></label>
                  <label>计划复查日<input type="date" v-model="due" /></label>
                  <button :disabled="busy || !due || !issueNote.trim()" @click="follow(i.index)">保存复查计划</button>
                </div>
              </template>
            </div>
            <template v-if="issues.length > 20">
              <button @click="page--" :disabled="!page">上一页</button>
              {{ page + 1 }} / {{ Math.ceil(issues.length / 20) }}
              <button @click="page++" :disabled="(page + 1) * 20 >= issues.length">下一页</button>
            </template>
          </template>
        </template>
        <template v-else-if="Array.isArray(result.data)">
          <p v-if="!result.data.length">尚未配置看后搜关键词</p>
          <ul v-else>
            <li v-for="word in result.data" :key="word">{{ word }}</li>
          </ul>
        </template>
        <p v-else-if="!Object.keys(rates).length">平台暂无适用的商品评分指标</p>
        <template v-else>
          <p v-for="[code, label] in metrics" :key="code">
            {{ label }} {{ percent(rates[code]?.value) }}
            <span v-if="rates[code]?.target != null">· 目标 {{ percent(rates[code].target) }}</span>
            <span v-if="rates[code]?.score != null">· 单项得分 {{ rates[code].score }} / 5</span>
            <span v-if="rates[code]?.weight != null">
              · 权重 {{ Number((rates[code].weight! * 100).toFixed(4)) }}%
            </span>
            <small v-if="rates[code]?.top != null || rates[code]?.bottom != null">
              · 前四分位参考 {{ percent(rates[code].top) }} · 后四分位参考 {{ percent(rates[code].bottom) }}
            </small>
          </p>
        </template>
        <p v-if="receipt?.reused">
          数据未变，复用历史版本 · 本次请求 {{ receipt.requests?.join(' / ') || receipt.request }}
        </p>
        <small>
          首次请求 {{ result.detail.requests?.join(' / ') || result.detail.request_id }} · 来源报表
          {{ result.detail.report_id }}
        </small>
      </template>
    </template>
  </details>
</template>

<style scoped>
.insight {
  margin-top: 0.75rem;
  overflow-wrap: anywhere;
}
select {
  min-width: 0;
  max-width: 100%;
}
</style>
