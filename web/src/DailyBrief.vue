<script setup lang="ts">
import { can } from './access'
import { computed, onMounted, ref } from 'vue'
import { api, money, time, type Shop, type Metric } from './api'
type Source = { batch: string; line: number; rows: number; label: string }
type Action = {
  kind: string
  subject: string
  title: string
  finding: string
  proposal: string
  criteria: string
  owner: string
  reviewOn: string
  sources: Source[]
}
type Edit = Pick<Action, 'proposal' | 'criteria' | 'owner' | 'reviewOn'> & { reason: string; status: string }
type History = { action_no: number; version: number; actor: string; decided_at: string; decision: Edit }
type Values = Metric & { refundRate?: number }
type Version = {
  id: string
  revision: number
  business_date: string
  known_at: string
  history: History[]
  payload: {
    actions: Action[]
    current: Values[]
    previous: Values[]
    changes: Record<string, Record<string, number>>
    sources: Record<string, Source[]>
    stockRefs?: Record<string, string>
  }
}
const p = defineProps<{ base: string; shop: Shop; writable: boolean; compact?: boolean }>()
const emit = defineEmits<{ open: [] }>()
const date = ref(''),
  versions = ref<Version[]>([]),
  selected = ref(0),
  edits = ref<Edit[]>([])
const busy = ref(false),
  error = ref(''),
  notice = ref(''),
  version = computed(() => versions.value[selected.value])
const currencies = computed(() => [
  ...new Set(
    [...(version.value?.payload.current ?? []), ...(version.value?.payload.previous ?? [])].map(
      (c) => c.currency,
    ),
  ),
])
const labels = {
  sales: '销售额',
  profit: '贡献利润',
  ads: '广告费用',
  refundRate: '退款率',
  fixedExpenses: '固定经营费用',
  operatingProfit: '经营利润',
}
const states: Record<string, string> = {
  EDITED: '已调整',
  APPROVED: '已批准',
  DEFERRED: '已暂缓',
  DONE: '已完成',
}
function latest(i: number) {
  return version.value?.history.find((h) => h.action_no === i)
}
function choose(i: number) {
  selected.value = i
  edits.value = (version.value?.payload.actions ?? []).map((a, n) => ({
    ...a,
    reason: '',
    status: 'EDITED',
    ...latest(n)?.decision,
  }))
}
let requestNumber = 0
async function load(generate = false) {
  const sequence = ++requestNumber
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    const res = await api<{ date: string; versions: Version[] }>(
      p.base + '/shops/' + p.shop.id + '/briefs' + (date.value ? '?day=' + date.value : ''),
      generate ? 'POST' : 'GET',
    )
    if (sequence !== requestNumber) return
    date.value = res.date
    versions.value = res.versions
    choose(0)
    if (generate) notice.value = '已按最新经营资料核对清单'
  } catch (e) {
    if (sequence === requestNumber) {
      versions.value = []
      error.value = (e as Error).message
    }
  } finally {
    if (sequence === requestNumber) busy.value = false
  }
}
async function decide(i: number, event: SubmitEvent) {
  if (!version.value) return
  const status = (event.submitter as HTMLButtonElement).value
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    const { proposal, criteria, owner, reviewOn, reason } = edits.value[i]
    await api(p.base + '/shops/' + p.shop.id + '/briefs/' + version.value.id + '/actions/' + i, 'PUT', {
      proposal,
      criteria,
      owner,
      reviewOn,
      reason,
      status,
      version: latest(i)?.version ?? 0,
    })
    await load()
    notice.value = '行动已记录 · ' + states[status]
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
function metric(row: Values | undefined, k: keyof typeof labels, currency: string) {
  const v = row?.[k]
  return v == null ? '待补' : k === 'refundRate' ? v + '%' : money(v, currency)
}
function delta(k: keyof typeof labels, currency: string) {
  const changes = version.value?.payload.changes?.[currency],
    d = changes?.[k]
  if (d == null) return '—'
  const sign = d > 0 ? '+' : ''
  if (k === 'refundRate') return sign + d + ' 个百分点'
  const pct = changes?.[k + 'Pct']
  return sign + money(d, currency) + (pct == null ? '' : ' (' + (pct > 0 ? '+' : '') + pct + '%)')
}
onMounted(() => load())
</script>
<template>
  <section class="panel" aria-label="每日经营行动清单">
    <div class="section-head">
      <h2>每日经营行动清单</h2>
      <button v-if="compact" class="link" @click="emit('open')">处理行动</button>
      <small v-else>{{ shop.time_zone }}</small>
    </div>
    <form v-if="!compact" class="fields" @submit.prevent="load(true)">
      <label>
        经营日期
        <input v-model="date" type="date" required @change="load()" />
      </label>
      <button v-if="can('ecom:diagnosis:generate')" :disabled="busy || !shop.enabled">按最新资料生成</button>
      <label v-if="versions.length > 1">
        清单版本
        <select :value="selected" @change="choose(Number(($event.target as HTMLSelectElement).value))">
          <option v-for="(v, i) in versions" :key="v.id" :value="i">
            第 {{ v.revision }} 版 · {{ time(v.known_at) }}
          </option>
        </select>
      </label>
    </form>
    <p v-if="error" class="alert" role="alert">{{ error }}</p>
    <p v-if="notice" class="success" role="status">{{ notice }}</p>
    <p v-if="!version && !busy" class="empty">
      {{ date }} 暂无清单。导入经营资料后可按日生成，也可在企业设置启用每日诊断。
    </p>
    <template v-if="version">
      <small>
        {{ version.business_date }} · 第 {{ version.revision }} 版 · 资料截至 {{ time(version.known_at) }}
      </small>
      <div v-for="c in currencies" :key="c" v-show="!compact" class="inputs">
        <strong>{{ c }} · 经营日与前一日</strong>
        <table class="brief-metrics">
          <thead>
            <tr>
              <th>指标</th>
              <th>经营日</th>
              <th>前一日</th>
              <th>变化</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(label, k) in labels" :key="k">
              <th>{{ label }}</th>
              <td>
                {{
                  metric(
                    version.payload.current.find((r) => r.currency === c),
                    k,
                    c,
                  )
                }}
              </td>
              <td>
                {{
                  metric(
                    version.payload.previous.find((r) => r.currency === c),
                    k,
                    c,
                  )
                }}
              </td>
              <td>{{ delta(k, c) }}</td>
            </tr>
          </tbody>
        </table>
        <details v-if="can('ecom:material:download')">
          <summary>核对订单和费用来源</summary>
          <a
            v-for="r in version.payload.sources[c]"
            :key="r.batch + '-' + r.line"
            :href="base + '/materials/' + r.batch + '/file'"
          >
            {{ r.label }} · {{ r.rows }} 行 · 首行 {{ r.line }}
          </a>
        </details>
      </div>
      <p v-if="!compact && !currencies.length" class="empty">两日均无订单实绩。</p>
      <p v-if="!version.payload.actions.length" class="empty">现有资料未触发优先行动。</p>
      <article v-for="(a, i) in version.payload.actions" :key="version.id + i" class="inputs">
        <div class="section-head">
          <h3>{{ i + 1 }}. {{ a.title }}</h3>
          <span class="tag">{{ states[latest(i)?.decision.status ?? ''] ?? '待核对' }}</span>
        </div>
        <p>{{ a.finding }}</p>
        <template v-if="!compact">
          <p v-if="a.kind === 'STOCK' && version.payload.stockRefs?.[a.subject]">
            {{ version.payload.stockRefs[a.subject] }}
          </p>
          <p v-for="r in can('ecom:material:download') ? a.sources : []" :key="r.batch + '-' + r.line">
            <a :href="base + '/materials/' + r.batch + '/file'">
              {{ r.label }} · 第 {{ r.line }} 行起（{{ r.rows }} 行）
            </a>
          </p>
          <form v-if="edits[i]" class="form-stack" @submit.prevent="decide(i, $event)">
            <label>
              行动方案
              <textarea
                v-model.trim="edits[i].proposal"
                maxlength="800"
                required
                :readonly="!writable || selected !== 0"
              />
            </label>
            <div class="fields">
              <label>
                负责人账号
                <input
                  v-model.trim="edits[i].owner"
                  maxlength="64"
                  required
                  :readonly="!writable || selected !== 0"
                />
              </label>
              <label>
                复查日期
                <input
                  v-model="edits[i].reviewOn"
                  type="date"
                  :min="version.business_date"
                  required
                  :readonly="!writable || selected !== 0"
                />
              </label>
            </div>
            <label>
              成功标准
              <input
                v-model.trim="edits[i].criteria"
                maxlength="600"
                required
                :readonly="!writable || selected !== 0"
              />
            </label>
            <label>
              处理备注（暂缓时必填）
              <input v-model.trim="edits[i].reason" maxlength="600" :readonly="!writable || selected !== 0" />
            </label>
            <div v-if="writable && selected === 0 && shop.enabled" class="actions">
              <button value="EDITED" :disabled="busy">保存调整</button>
              <button value="APPROVED" class="primary" :disabled="busy">批准方案</button>
              <button value="DEFERRED" :disabled="busy || !edits[i].reason">暂缓</button>
              <button value="DONE" :disabled="busy">记录完成</button>
            </div>
          </form>
          <details v-if="latest(i)">
            <summary>处理记录</summary>
            <p v-for="h in version.history.filter((h) => h.action_no === i)" :key="h.version">
              {{ time(h.decided_at) }} · {{ h.actor }} · {{ states[h.decision.status] }} ·
              {{ h.decision.proposal }} · {{ h.decision.reason || h.decision.criteria }}
            </p>
          </details>
        </template>
      </article>
    </template>
  </section>
</template>
