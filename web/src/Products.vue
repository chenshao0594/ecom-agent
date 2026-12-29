<script setup lang="ts">
import { can } from './access'
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { Boxes, ChevronLeft } from 'lucide-vue-next'
import Candidate from './Candidate.vue'
import Investment from './Investment.vue'
import CreativeStudio from './CreativeStudio.vue'
import ListingPanel from './ListingPanel.vue'
import TrialSummary from './TrialSummary.vue'
import ListingSites from './ListingSites.vue'
import ProductStage from './ProductStage.vue'
import AdExperiments from './AdExperiments.vue'
import { stages } from './api'
import { api, money, shopDay, type Product, type Pricing, type Shop, type Workspace } from './api'
const p = defineProps<{ base: string; id: string; shop: Shop; org: Workspace }>()
const emit = defineEmits<{ go: [page: string, id?: string, shop?: string] }>()
const items = ref<Product[]>([]),
  error = ref(''),
  message = ref(''),
  busy = ref(false),
  title = ref(''),
  description = ref(''),
  checks = ref(''),
  due = ref(shopDay(p.shop.time_zone)),
  criteria = ref('')
const trial = ref(false),
  start = ref(shopDay(p.shop.time_zone)),
  budget = ref('500'),
  goalProfit = ref('3')
function trialMode() {
  if (trial.value && !start.value) return
  due.value = trial.value
    ? new Date(new Date(start.value).getTime() + 13 * 86400000).toISOString().slice(0, 10)
    : shopDay(p.shop.time_zone)
}
const item = computed(() => items.value.find((i) => i.id === p.id))
const price = ref(''),
  ad = ref(''),
  target = ref(''),
  quantity = ref(''),
  reserve = ref(''),
  capital = ref(''),
  projection = ref<Pricing>()
let alive = true
onUnmounted(() => {
  alive = false
})
async function load() {
  const rows = await api<Product[]>(p.base + '/products')
  if (!alive) return
  const selectedProduct = rows.find((i) => i.id === p.id)
  if (selectedProduct && selectedProduct.shop_id !== p.shop.id) {
    emit('go', 'products', selectedProduct.id, selectedProduct.shop_id)
    return
  }
  items.value = rows
  if (item.value) {
    const i = item.value
    title.value = i.draft?.title ?? i.candidate.candidate.name
    description.value = i.draft?.description ?? i.candidate.candidate.spec
    checks.value = i.draft?.checks ?? '确认尺寸、材质、本地化文案和图片授权后再审阅。'
    const pricing = i.pricing?.inputs.sourceTask === i.task_id ? i.pricing : null
    projection.value = pricing ?? undefined
    quantity.value = String(pricing?.inputs.quantity ?? i.candidate.candidate.quote.moq)
    reserve.value = String(pricing?.inputs.adReserve ?? '')
    capital.value = String(
      pricing?.inputs.capitalLimit ??
        (i.candidate.candidate.investment?.budgetCurrency === i.candidate.candidate.forecast.currency
          ? i.candidate.candidate.investment.capitalLimit
          : '') ??
        '',
    )
    price.value = String(pricing?.inputs.price ?? i.candidate.candidate.quote.price ?? '')
    ad.value = String(pricing?.inputs.ad ?? i.candidate.candidate.quote.ad ?? '')
    target.value = String(pricing?.inputs.target ?? i.candidate.candidate.quote.target ?? '')
  }
}
async function calculate(event: SubmitEvent) {
  if (!item.value) return
  const save = (event.submitter as HTMLButtonElement)?.value === 'save'
  busy.value = true
  error.value = ''
  message.value = ''
  try {
    projection.value = await api<Pricing>(p.base + '/products/' + p.id + '/pricing', save ? 'PUT' : 'POST', {
      sourceTask: item.value.task_id,
      price: price.value,
      ad: ad.value,
      target: target.value,
      quantity: Number(quantity.value),
      adReserve: reserve.value === '' ? null : reserve.value,
      capitalLimit: capital.value === '' ? null : capital.value,
    })
    if (save) message.value = '内部定价草案已保存'
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
async function act(type: string) {
  busy.value = true
  error.value = ''
  message.value = ''
  try {
    await api(
      p.base + '/products/' + p.id + '/' + type,
      type === 'draft' ? 'PUT' : 'POST',
      type === 'draft'
        ? {
            title: title.value,
            description: description.value,
            checks: checks.value,
            expectedVersion: item.value?.draft_version,
          }
        : {
            dueOn: due.value,
            criteria: criteria.value,
            ...(trial.value
              ? { startOn: start.value, adBudget: budget.value, targetProfit: goalProfit.value }
              : {}),
          },
    )
    await load()
    message.value =
      type === 'draft' ? '内部刊登草案已保存' : trial.value ? '试卖计划已保存' : '试卖复查已安排'
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
onMounted(() =>
  load().catch((e) => {
    error.value = e.message
  }),
)
</script>
<template>
  <p v-if="error" class="alert" role="alert">{{ error }}</p>
  <p v-if="message" class="success">{{ message }}</p>
  <template v-if="!id">
    <div class="page-heading">
      <div>
        <h1>商品中心</h1>
        <p>查看候选商品、定价依据和试卖记录。</p>
      </div>
    </div>
    <section class="panel">
      <div class="record" v-for="i in items.filter((i) => i.shop_id === shop.id)" :key="i.id">
        <span class="tile violet"><Boxes :size="18" /></span>
        <div class="grow">
          <a href="#" @click.prevent="emit('go', 'products', i.id)">{{ i.candidate.candidate.name }}</a>
          <small>{{ i.candidate.candidate.sku }} · {{ i.candidate.candidate.spec }}</small>
        </div>
        <span class="tag">{{ stages[i.stages[0]?.stage] ?? (i.draft ? '已有草案' : '选品期') }}</span>
      </div>
      <p v-if="!items.some((i) => i.shop_id === shop.id)" class="empty">
        选品报告交付后，候选商品会出现在这里。
      </p>
    </section>
  </template>
  <template v-else-if="item">
    <button
      v-if="org.capabilities.split(',').includes('execution') && can('ecom:action:create')"
      @click="emit('go', 'actions', 'new-' + item.id)"
    >
      发起经营操作
    </button>
    <button class="back" @click="emit('go', 'products')">
      <ChevronLeft :size="16" />
      商品中心
    </button>
    <div class="page-heading">
      <h1>商品档案</h1>
      <button v-if="can('ecom:task:query')" @click="emit('go', 'tasks', item.task_id)">查看来源报告</button>
    </div>
    <section class="panel"><Candidate :item="item.candidate" :base="base" /></section>
    <ProductStage
      :item="item"
      :shop="shop"
      :base="base"
      :writable="shop.enabled && can('ecom:product:stage')"
      @changed="load().catch((e) => (error = e.message))"
    />
    <AdExperiments
      v-if="org.capabilities.split(',').includes('diagnosis')"
      :key="item.id"
      :item="item"
      :shop="shop"
      :base="base"
      :org="org"
      @apply="(id) => emit('go', 'actions', 'experiment-' + id)"
    />
    <section class="panel">
      <div class="section-head">
        <h2>定价测算</h2>
        <small>{{ item.candidate.candidate.forecast.currency }} / 件</small>
      </div>
      <form class="form-stack" @submit.prevent="calculate" @input="projection = undefined">
        <div class="fields">
          <label>
            试卖售价
            <input v-model="price" inputmode="decimal" required />
          </label>
          <label>
            每件广告费
            <input v-model="ad" inputmode="decimal" required />
          </label>
          <label>
            目标贡献利润
            <input v-model="target" inputmode="decimal" required />
          </label>
        </div>
        <div class="fields">
          <label>
            首批备货数量
            <input
              v-model="quantity"
              type="number"
              :min="item.candidate.candidate.quote.moq"
              step="1"
              required
            />
          </label>
          <label>
            首轮广告预留
            <input v-model="reserve" type="number" min="0" step="any" placeholder="默认每件广告费 × 数量" />
          </label>
          <label>
            单款资金上限
            <input v-model="capital" type="number" min="0" step="any" placeholder="可选，按报价币种" />
          </label>
        </div>
        <div class="actions">
          <button :disabled="busy" value="preview">重新测算</button>
          <button v-if="can('ecom:product:price')" class="primary" :disabled="busy" value="save">
            保存定价草案
          </button>
        </div>
      </form>
      <Investment v-if="projection?.investment" :value="projection.investment" />
      <div v-if="projection" class="inset">
        <p>
          预计每件贡献利润 {{ money(projection.forecast.profitLow, projection.forecast.currency) }} ～
          {{ money(projection.forecast.profitHigh, projection.forecast.currency) }}
        </p>
        <p v-if="projection.forecast.maxAd !== null && projection.forecast.maxAd < 0">
          按此售价，零广告费仍低于目标利润。
        </p>
        <p v-else>
          达到目标时的广告费上限 {{ money(projection.forecast.maxAd, projection.forecast.currency) }}
        </p>
        <small v-if="projection.forecast.missing.length">
          待补 · {{ projection.forecast.missing.join('、') }}
        </small>
      </div>
    </section>
    <ListingSites
      v-if="can('ecom:sync:query')"
      :key="item.id"
      :base="base"
      :product="item.id"
      @open="(store, id) => emit('go', 'products', id, store)"
      @publish="(store, id) => emit('go', 'actions', 'cross-' + item!.id + '~' + id, store)"
    />
    <CreativeStudio
      v-if="item.draft && can('ecom:product:update')"
      :key="item.id + '-' + item.draft_version"
      :draft="item.draft"
      :sku="item.candidate.candidate.sku"
      :version="item.draft_version"
    />
    <ListingPanel :base="base" :item="item" :writable="can('ecom:product:update')" @adopted="load" />
    <section class="panel">
      <h2>内部刊登草案</h2>
      <p v-if="item.draft?.editTask === item.task_id">
        本次选品自草案 v{{ item.draft.trackedFrom }} 起，人工改稿
        {{ item.draft.manualChanges }} 次。首次建稿、采用自动生成稿和原样保存不计入。
      </p>
      <p v-else-if="item.draft">本次选品尚无改稿统计。历史版本未区分手工与自动保存。</p>
      <form class="form-stack" @submit.prevent="act('draft')">
        <label>
          目标市场标题
          <input v-model="title" maxlength="180" required :readonly="!can('ecom:product:update')" />
        </label>
        <label>
          商品描述
          <textarea
            v-model="description"
            maxlength="3000"
            required
            :readonly="!can('ecom:product:update')"
          ></textarea>
        </label>
        <label>
          待核实事项
          <input v-model="checks" maxlength="600" :readonly="!can('ecom:product:update')" />
        </label>
        <button v-if="can('ecom:product:update')" class="primary" :disabled="busy">保存草案</button>
      </form>
    </section>
    <section class="panel" v-if="org.capabilities.includes('diagnosis')">
      <div class="section-head">
        <h2>试卖跟踪与复查</h2>
        <button class="link" @click="load().catch((e) => (error = e.message))">刷新实绩</button>
      </div>
      <small>实绩按店铺、SKU 和币种归集。同一 SKU 有多个规格时，订单需填写规格才能归入该款试卖。</small>
      <form v-if="can('ecom:product:review')" class="fields" @submit.prevent="act('reviews')">
        <label class="check">
          <input v-model="trial" type="checkbox" @change="trialMode" />
          跟踪试卖预算与利润
        </label>
        <template v-if="trial">
          <label>
            试卖起始日
            <input type="date" v-model="start" required @change="trialMode" />
          </label>
          <label>
            广告总预算（{{ item.candidate.candidate.forecast.currency }}）
            <input v-model="budget" type="number" min="0.000001" step="any" required />
          </label>
          <label>
            目标每件利润（{{ item.candidate.candidate.forecast.currency }}）
            <input v-model="goalProfit" type="number" min="0" step="any" required />
          </label>
        </template>
        <label>
          复查日期
          <input v-model="due" type="date" :min="trial ? start : shopDay(p.shop.time_zone)" required />
        </label>
        <label class="grow">
          复查标准
          <input
            v-model="criteria"
            placeholder="例如：核对过去 14 天的试卖贡献利润"
            maxlength="600"
            required
          />
        </label>
        <button :disabled="busy">{{ trial ? '建立试卖计划' : '安排复查' }}</button>
      </form>
      <div v-for="r in item.reviews" :key="r.id" class="inputs">
        <strong>{{ r.start_on ? r.start_on + ' ～ ' : '' }}{{ r.due_on }} · {{ r.criteria }}</strong>
        <TrialSummary
          v-if="r.result?.tracking || r.tracking"
          :tracking="(r.result?.tracking || r.tracking)!"
        />
        <p>
          {{
            r.result?.note ||
            (r.scheduled
              ? '等待试卖开始'
              : r.start_on
                ? '跟踪中，观察期结束后生成复盘。预算提醒需由负责人到平台处理投放。'
                : '等待到期复查')
          }}
        </p>
        <p v-if="r.result">
          立项时预计每件贡献利润
          {{
            money(
              r.result.prediction.candidate.forecast.profitLow,
              r.result.prediction.candidate.forecast.currency,
            )
          }}
          ～
          {{
            money(
              r.result.prediction.candidate.forecast.profitHigh,
              r.result.prediction.candidate.forecast.currency,
            )
          }}
        </p>
        <p v-for="m in r.result?.actual" :key="m.currency">
          {{ m.orders }} 单 · 总贡献利润 {{ money(m.profit, m.currency) }} · 每件实际贡献利润
          {{ money(m.perUnitProfit ?? null, m.currency) }}
        </p>
      </div>
    </section>
  </template>
  <p v-else-if="!error" class="empty">当前企业未找到这款商品。</p>
</template>
