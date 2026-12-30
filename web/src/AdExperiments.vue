<script setup lang="ts">
import { can } from './access'
import AdContribution from './AdContribution.vue'
import BudgetFollowups from './BudgetFollowups.vue'
import { onMounted, reactive, ref } from 'vue'
import {
  api,
  money,
  shopDay,
  time,
  stages,
  type Forecast,
  type Product,
  type Shop,
  type Workspace,
} from './api'
const p = defineProps<{ base: string; item: Product; shop: Shop; org: Workspace }>()
const emit = defineEmits<{ apply: [id: string] }>()
type SpendCheck = {
  missing: string[]
  total?: number
  difference?: number
  estimated?: number
  daily: { day: string; revision: number; spend: number; id: string }[]
}
const checked = ref<Record<string, SpendCheck>>({})
async function reconcile(id: string) {
  busy.value = true
  error.value = ''
  delete checked.value[id]
  try {
    checked.value[id] = await api<SpendCheck>(endpoint + '/' + id + '/spend-check')
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
const endpoint = p.base + '/shops/' + p.shop.id + '/experiments'
const day = shopDay(p.shop.time_zone, -1),
  currency = p.item.candidate.candidate.forecast.currency
const writable = p.shop.enabled && can('ecom:diagnosis:experiment')
const show = ref(false),
  error = ref(''),
  busy = ref(false),
  useControl = ref(false),
  randomized = ref(false),
  useFunnel = ref(false)
const controlLabels = {
  audience: '投放组人数',
  orders: '投放组下单人数',
  baselineAudience: '对照组人数',
  baselineOrders: '对照组下单人数',
}
const funnelLabels = { reached: '触达', clicked: '点击', added: '加购', purchased: '购买' }
const control = reactive({ audience: '', orders: '', baselineAudience: '', baselineOrders: '' }),
  design = ref('')
const funnel = reactive({ reached: '', clicked: '', added: '', purchased: '' })
const form = reactive({
  campaign: '',
  advertiser: '',
  start: day,
  end: day,
  source: '',
  window: '',
  spend: '',
  attributed: '',
})
const key = ref(crypto.randomUUID())
type Row = {
  id: string
  actor: string
  created_at: string
  inputs: typeof form & {
    currency: string
    control?: typeof control & { design: string; randomized?: boolean }
    funnel?: typeof funnel
  }
  result: {
    forecast: Forecast
    stage: { stage?: string; revision?: number }
    stock: { batch?: string; line?: string }
    quoteBatch: string
    quoteLine: number
    attributedCost?: number
    liftInterval?: { low: number; high: number }
    incremental?: number
    incrementalCost?: number
    needed?: number
    unitContribution?: number
    incrementalContribution?: number
    cover?: number
    shortage?: number
    stockBasis?: string
    stockRef?: string
    reasons: string[]
    advice: string
    rates?: (number | null)[]
    experiment?: string
  }
}
type Comparison = {
  zone: string
  campaign: string
  advertiser?: string
  currency: string
  window: string
  source: string
  design: string
  randomized: boolean
  stage: number
  ids: string[]
  from: string
  to: string
  overlap: boolean
  spend?: number
  attributed?: number
  incremental?: number
  incrementalCost?: number
}
const comparisons = ref<Comparison[]>([])
const rows = ref<Row[]>([]),
  selected = ref('')
function sample() {
  Object.assign(form, {
    campaign: '9001',
    advertiser: '',
    source: 'TikTok Shop 演示 · 短视频',
    window: '点击后 7 天',
    spend: '60',
    attributed: '12',
    start: day,
    end: day,
  })
  Object.assign(control, { audience: '1000', orders: '12', baselineAudience: '1000', baselineOrders: '4' })
  Object.assign(funnel, { reached: '10000', clicked: '1000', added: '100', purchased: '12' })
  design.value = '随机留出，同期同价，每位下单用户一单一件'
  randomized.value = useControl.value = useFunnel.value = true
}
async function load() {
  const list = await api<Row[]>(endpoint + '?productId=' + encodeURIComponent(p.item.id))
  const groups = await api<Comparison[]>(endpoint + '/comparison?productId=' + encodeURIComponent(p.item.id))
  comparisons.value = groups.filter((group) => group.ids.length > 1)
  rows.value = list
  selected.value = list[0]?.id ?? ''
}
async function save() {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    await api(endpoint, 'POST', {
      ...form,
      requestId: key.value,
      productId: p.item.id,
      currency,
      advertiser: form.advertiser || null,
      control: useControl.value ? { ...control, design: design.value, randomized: randomized.value } : null,
      funnel: useFunnel.value ? funnel : null,
    })
    randomized.value = false
    key.value = crypto.randomUUID()
    show.value = false
    await load()
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
onMounted(() => load().catch((e) => (error.value = e.message)))
</script>
<template>
  <section class="panel">
    <div class="section-head">
      <h2>广告增量测算</h2>
      <button v-if="writable" @click="show = !show">{{ show ? '收起表单' : '登记投放实验' }}</button>
    </div>
    <details v-if="comparisons.length">
      <summary>跨实验效果对比</summary>
      <small>
        按同一商品、来源、广告主、活动、时区、归因窗口、对照设计和定价阶段分组。未登记时区的历史记录不参与对比，重叠日期不合计。估计新增订单只采用对照数据。
      </small>
      <article class="inset" v-for="r in comparisons" :key="r.ids[0]">
        <b>
          {{ r.source }} · {{ r.advertiser || '未指定广告主' }} / {{ r.campaign }} · {{ r.ids.length }} 次实验
        </b>
        <small>
          {{ r.from }} 至 {{ r.to }} · {{ r.zone }} · {{ r.window }} · 阶段 v{{ r.stage }} ·
          {{ r.design || '无对照' }}
          <span v-if="r.design">· {{ r.randomized ? '独立随机分组' : '观察性对比' }}</span>
        </small>
        <p v-if="r.overlap">观察日期重叠，未合计花费和订单。</p>
        <template v-else>
          <p>
            花费 {{ money(r.spend ?? null, r.currency) }} · 归因 {{ r.attributed }} 单 · 估计新增
            {{ r.incremental ?? '未知' }} 单
          </p>
          <p>
            每笔新增订单成本 {{ r.incrementalCost == null ? '未知' : money(r.incrementalCost, r.currency) }}
          </p>
        </template>
      </article>
    </details>
    <p>
      按同一规格、同一观察期估计，一人一单一件。对照组按投放组人数折算，归因订单单独显示。结果仅供复查，不写入销售账。
    </p>
    <p v-if="error" role="alert" class="alert">{{ error }}</p>
    <form v-if="show" class="form-stack" @submit.prevent="save">
      <button type="button" @click="sample">填入对照样例</button>
      <div class="fields">
        <label>
          广告活动 ID
          <input v-model.trim="form.campaign" pattern="[0-9]{1,40}" required />
        </label>
        <label>
          正式广告主 ID
          <input v-model.trim="form.advertiser" pattern="[0-9]{1,40}" placeholder="留空仅可关联演示审批" />
        </label>
        <label>
          开始日期
          <input type="date" v-model="form.start" required />
        </label>
        <label>
          截止日期
          <input type="date" v-model="form.end" required />
        </label>
        <label>
          数据来源
          <input v-model.trim="form.source" maxlength="200" required />
        </label>
        <label>
          归因窗口
          <input v-model.trim="form.window" maxlength="100" required />
        </label>
        <label>
          花费 ({{ currency }})
          <input type="number" min="0.000001" step="any" v-model="form.spend" required />
        </label>
        <label>
          平台归因订单数
          <input type="number" min="0" v-model="form.attributed" required />
        </label>
      </div>
      <label class="check">
        <input type="checkbox" v-model="useControl" />
        提供同期对照
      </label>
      <template v-if="useControl">
        <div class="fields">
          <label v-for="(label, k) in controlLabels" :key="k">
            {{ label }}
            <input
              v-model="control[k]"
              type="number"
              :min="k === 'audience' || k === 'baselineAudience' ? 1 : 0"
              required
            />
          </label>
        </div>
        <label class="check">
          <input v-model="randomized" type="checkbox" />
          确认同期独立随机分组，两组无重复用户且除投放外条件一致
        </label>
        <label>
          分组与口径说明
          <input v-model.trim="design" maxlength="500" required />
        </label>
      </template>
      <label class="check">
        <input type="checkbox" v-model="useFunnel" />
        提供同群用户漏斗
      </label>
      <div class="fields" v-if="useFunnel">
        <label v-for="(label, k) in funnelLabels" :key="k">
          {{ label }}人数
          <input v-model="funnel[k]" type="number" :min="k === 'reached' ? 1 : 0" required />
        </label>
      </div>
      <button class="primary" :disabled="busy">保存实验并测算</button>
    </form>
    <p v-if="!rows.length && !show" class="empty">尚未登记实验。可使用对照样例核对归因成本和增量收益。</p>
    <label v-if="rows.length > 1">
      实验记录
      <select v-model="selected">
        <option v-for="r in rows" :value="r.id" :key="r.id">
          {{ time(r.created_at) }} · {{ r.inputs.campaign }} · {{ r.inputs.source }}
        </option>
      </select>
    </label>
    <template v-for="{ id, inputs: i, result: r, actor, created_at } in rows" :key="id">
      <div v-if="selected === id">
        <AdContribution
          v-if="
            can('ecom:diagnosis:query') &&
            can('ecom:sync:ads') &&
            can('ecom:sync:query') &&
            can('ecom:material:download') &&
            i.control?.randomized
          "
          :key="id"
          :experiment="id"
          :url="endpoint + '/' + id + '/contribution'"
          :base="base"
          :writable="writable"
          :exposed="Number(i.control.orders)"
          :holdout="Number(i.control.baselineOrders)"
        />
        <BudgetFollowups
          v-if="can('ecom:action:query') && org.capabilities.split(',').includes('execution')"
          :url="endpoint + '/' + id + '/budget-follow-up'"
          :tenant="org.id"
          :currency="i.currency"
        />
        <details v-if="can('ecom:sync:ads') && can('ecom:sync:query')">
          <summary>按活动日报核对实验花费</summary>
          <p>店铺与广告主时区、币种须一致。请确认该活动在此期间只服务于本次实验。估计值不计入经营实绩。</p>
          <button :disabled="busy" @click="reconcile(id)">核对平台花费</button>
          <template v-if="checked[id]">
            <p v-if="checked[id].missing.length" class="alert">
              缺少活动日报 {{ checked[id].missing.join('、') }}，暂不计算整期花费。
            </p>
            <p v-else>
              平台合计 {{ money(checked[id].total!, i.currency) }} · 较实验记录
              {{ money(checked[id].difference!, i.currency) }}
              <span v-if="checked[id].estimated != null">
                · 以平台花费重算预计增量贡献 {{ money(checked[id].estimated!, i.currency) }}
              </span>
            </p>
            <p v-for="d in checked[id].daily" :key="d.id">
              {{ d.day }} · {{ money(d.spend, i.currency) }} · 日报 v{{ d.revision }} · {{ d.id }}
            </p>
          </template>
        </details>
        <p>
          {{ i.start }} 至 {{ i.end }} · {{ i.source }} · {{ i.window }} · 活动 {{ i.campaign }} ·
          {{ i.advertiser ? '广告主 ' + i.advertiser : '仅演示审批' }}
        </p>
        <div class="trial-stats">
          <div>
            <small>归因 {{ i.attributed }} 单 · 单笔成本</small>
            <strong>{{ money(r.attributedCost ?? null, i.currency) }}</strong>
          </div>
          <div>
            <small>估计新增 {{ r.incremental ?? '未知' }} 单 · 单笔成本</small>
            <strong>{{ money(r.incrementalCost ?? null, i.currency) }}</strong>
          </div>
          <div>
            <small>每单广告费上限</small>
            <strong>{{ money(r.forecast.maxAd, i.currency) }}</strong>
          </div>
        </div>
        <p>
          花费 {{ money(Number(i.spend), i.currency) }} · 达标需新增 {{ r.needed ?? '未知' }} 单 ·
          预计新增单笔贡献 {{ money(r.unitContribution ?? null, i.currency) }} · 预计合计贡献
          {{ money(r.incrementalContribution ?? null, i.currency) }}
        </p>
        <div v-if="r.liftInterval" class="inset">
          <strong>新增订单 95% 置信区间　{{ r.liftInterval.low }} 至 {{ r.liftInterval.high }} 单</strong>
          <p>
            按登记的同期随机分组估计，使用 Newcombe 区间。负值表示可能减少订单，区间未计入成本和分组偏差。
          </p>
        </div>
        <p v-else-if="i.control" class="alert">未确认随机分组，仅展示组间差异，无法确认投放带来的收益。</p>
        <p>
          库存覆盖 {{ r.cover ?? '未知' }} 天 · 到货前缺口 {{ r.shortage ?? '未知' }} 件 ·
          {{ r.stage.stage ? stages[r.stage.stage] + ' 第 ' + r.stage.revision + ' 版' : '未设置经营阶段' }}
        </p>
        <p v-if="r.rates">
          触达至点击 / 点击至加购 / 加购至购买　{{
            r.rates.map((n) => (n === null ? '未知' : n + '%')).join(' / ')
          }}
          · {{ r.experiment }}
        </p>
        <p>
          <strong>{{ r.advice }}</strong>
          　{{ r.reasons.join('，') }}
        </p>
        <details>
          <summary>样本和测算依据</summary>
          <p>{{ actor }} · {{ time(created_at) }}</p>
          <p v-if="i.control">
            {{ i.control.design }} · 投放组 {{ i.control.orders }} / {{ i.control.audience }} · 对照组
            {{ i.control.baselineOrders }} / {{ i.control.baselineAudience }}
          </p>
          <p v-if="i.funnel">
            触达 {{ i.funnel.reached }} → 点击 {{ i.funnel.clicked }} → 加购 {{ i.funnel.added }} → 购买
            {{ i.funnel.purchased }}
          </p>
          <a v-if="can('ecom:material:download')" :href="base + '/materials/' + r.quoteBatch + '/file'">
            报价第 {{ r.quoteLine }} 行
          </a>
          　
          <p v-if="r.stockBasis">{{ r.stockBasis }}</p>
          <p v-if="r.stockRef">{{ r.stockRef }}</p>
          <a
            v-if="r.stock.batch && can('ecom:material:download')"
            :href="base + '/materials/' + r.stock.batch + '/file'"
          >
            库存第 {{ r.stock.line }} 行
          </a>
        </details>
        <template
          v-if="
            can('ecom:action:create') && shop.enabled && org.capabilities.split(',').includes('execution')
          "
        >
          <p v-if="i.control?.randomized">
            提交预算申请时会关联该实验最新保存的台账复算版本。若申请后首次保存复算、产生新版本或已复算的订单及日报发生变化，审批或执行时将要求重新申请。
          </p>
          <button @click="emit('apply', id)">带入预算审批</button>
        </template>
      </div>
    </template>
  </section>
</template>
