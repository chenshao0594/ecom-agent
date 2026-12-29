<script setup lang="ts">
import { can } from './access'
import { computed, onMounted, ref, watch } from 'vue'
import { ClipboardCheck, Plus } from 'lucide-vue-next'
import { api, time, type Shop, type Workspace } from './api'
import {
  actionNames,
  actionStates,
  modeNames,
  type ActionKind,
  type ActionMode,
  type ActionRow,
} from './actions'
import DecisionDetail from './DecisionDetail.vue'
const p = defineProps<{ base: string; shop: Shop; org: Workspace; id: string; login: string }>()
const emit = defineEmits<{ go: [page: string, id?: string]; changed: [] }>()
const endpoint = p.base + '/shops/' + p.shop.id + '/actions'
type Index = {
  rows: ActionRow[]
  more: boolean
  modes: Partial<Record<ActionKind, ActionMode[]>>
  products: { id: string; sku: string; spec: string; draft_version: number }[]
}
const data = ref<Index>(),
  offset = ref(0),
  error = ref(''),
  busy = ref(false)
const newProduct = p.id.startsWith('new-') ? p.id.slice(4) : ''
const experimentId = p.id.startsWith('experiment-') ? p.id.slice(11) : ''
const detailId = newProduct || experimentId ? '' : p.id
const evidence = ref('')
const form = ref(!!newProduct),
  kind = ref<ActionKind>('PRICE'),
  mode = ref<ActionMode>('DEMO'),
  product = ref(newProduct),
  object = ref(''),
  sku = ref('')
const draftSpec = ref({ category: '', warehouse: '', kilograms: '', imageUri: '' })
const amount = ref(''),
  currency = ref('USD'),
  quantity = ref(100),
  supplier = ref(''),
  checks = ref(''),
  reason = ref(''),
  minutes = ref(1440)
const key = ref(crypto.randomUUID())
const write = computed(() => can('ecom:action:create') && p.shop.enabled)
const modes = computed(() => data.value?.modes[kind.value] ?? [])
const seller = computed(() => kind.value === 'PRICE' || kind.value === 'PUBLISH')
async function load() {
  data.value = await api<Index>(endpoint + '?offset=' + offset.value)
  if (!(kind.value in data.value.modes)) kind.value = 'AD_BUDGET'
  if (!product.value)
    product.value = (data.value.products.find((v) => v.sku === 'TR-080') ?? data.value.products[0])?.id ?? ''
  if (!data.value.rows.length && !detailId) form.value = true
}
function defaults() {
  object.value = ''
  sku.value = ''
  amount.value = ''
  checks.value = ''
  supplier.value = ''
  if (kind.value === 'PURCHASE') object.value = 'PO-' + crypto.randomUUID().slice(0, 8).toUpperCase()
  draftSpec.value = { category: '', warehouse: '', kilograms: '', imageUri: '' }
  if (mode.value !== 'DEMO') return
  if (kind.value === 'CREATE_DRAFT') {
    amount.value = '30'
    currency.value = 'USD'
    draftSpec.value = { category: '5001', warehouse: '701', kilograms: '0.5', imageUri: 'demo/packing-cubes' }
  }
  if (kind.value === 'PRICE') {
    object.value = '7001'
    sku.value = '8101'
    amount.value = '32'
  }
  if (kind.value === 'PUBLISH') {
    object.value = '7902'
    sku.value = '8902'
  }
  if (kind.value === 'AD_BUDGET') {
    object.value = '9001'
    amount.value = '150'
  }
  if (kind.value === 'PURCHASE') supplier.value = '旅行用品演示供应商'
}
function choose() {
  if (!modes.value.includes(mode.value)) mode.value = modes.value[0]
  defaults()
}
async function changePage(n: number) {
  offset.value += n
  try {
    await load()
  } catch (e) {
    error.value = (e as Error).message
  }
}
type Preview = { category: string; version: string; checks: string; passed: boolean; request: string }
const preview = ref<Preview>()
const target = computed(() =>
  JSON.stringify([mode.value, kind.value, object.value, sku.value, product.value]),
)
watch(target, () => {
  preview.value = undefined
})
async function inspectDraft() {
  const active = target.value
  preview.value = undefined
  busy.value = true
  error.value = ''
  try {
    const result = await api<Preview>(endpoint + '/listing-preview', 'POST', {
      mode: mode.value,
      objectId: object.value,
      skuId: sku.value,
      productId: product.value,
    })
    if (active === target.value) preview.value = result
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
async function propose() {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    const money = kind.value === 'CREATE_DRAFT' || kind.value === 'PRICE' || kind.value === 'AD_BUDGET',
      buy = kind.value === 'PURCHASE'
    const r = await api<{ id: string }>(endpoint, 'POST', {
      requestId: key.value,
      kind: kind.value,
      mode: mode.value,
      objectId: kind.value === 'CREATE_DRAFT' ? product.value : object.value.trim(),
      draftSpec: kind.value === 'CREATE_DRAFT' ? draftSpec.value : undefined,
      skuId: seller.value ? sku.value.trim() : null,
      productId: kind.value === 'AD_BUDGET' ? null : product.value,
      amount: money ? amount.value : null,
      currency: money ? currency.value : null,
      quantity: buy ? quantity.value : null,
      supplier: buy ? supplier.value : null,
      listingChecks: kind.value === 'PUBLISH' || kind.value === 'CREATE_DRAFT' ? checks.value : null,
      validMinutes: minutes.value,
      reason: reason.value,
      experimentId: experimentId || undefined,
    })
    key.value = crypto.randomUUID()
    emit('changed')
    emit('go', 'actions', r.id)
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
onMounted(async () => {
  try {
    await load()
    if (experimentId) {
      const { inputs, result } = await api<{
        inputs: { campaign: string; advertiser?: string; currency: string; source: string }
        result: { advice: string; reasons: string[] }
      }>(p.base + '/shops/' + p.shop.id + '/experiments/' + experimentId)
      kind.value = 'AD_BUDGET'
      mode.value = inputs.advertiser ? 'LIVE' : 'DEMO'
      object.value = inputs.campaign
      currency.value = inputs.currency
      form.value = true
      evidence.value = inputs.source + ' · ' + result.advice + '　' + result.reasons.join('，')
    } else choose()
  } catch (e) {
    error.value = (e as Error).message
  }
})
</script>
<template>
  <div class="page-heading">
    <div>
      <h1>操作审批</h1>
      <p>{{ shop.name }} · {{ shop.market }}</p>
    </div>
    <button v-if="!detailId && !experimentId && write" @click="form = !form">
      <Plus :size="16" />
      新建申请
    </button>
    <button v-if="detailId || experimentId" @click="emit('go', 'actions')">返回操作列表</button>
  </div>
  <p v-if="error" class="alert" role="alert">{{ error }}</p>
  <DecisionDetail
    v-if="detailId"
    :id="detailId"
    :endpoint="endpoint"
    :base="base"
    :shop="shop"
    :org="org"
    :login="login"
    @changed="emit('changed')"
  />
  <template v-else-if="data">
    <section class="panel" v-if="form && write && (!experimentId || evidence)">
      <h2>发起经营操作</h2>
      <p v-if="evidence">关联实验 · {{ evidence }}</p>
      <form class="form-stack" @submit.prevent="propose">
        <div class="fields">
          <label>
            操作类型
            <select v-model="kind" :disabled="!!experimentId" @change="choose">
              <option v-for="(_, k) in data.modes" :value="k" :key="k">{{ actionNames[k] }}</option>
            </select>
          </label>
          <label>
            执行方式
            <select v-model="mode" :disabled="!!experimentId" @change="defaults">
              <option v-for="m in modes" :value="m" :key="m">{{ modeNames[m] }}</option>
            </select>
          </label>
        </div>
        <p v-if="!modes.includes(mode)" class="empty">此店铺尚未配置该动作的账号授权。</p>
        <template v-else>
          <label v-if="kind !== 'AD_BUDGET'">
            商品档案
            <select v-model="product" required>
              <option value="">请选择</option>
              <option v-for="v in data.products" :key="v.id" :value="v.id">{{ v.sku }} · {{ v.spec }}</option>
            </select>
          </label>
          <div class="fields">
            <template v-if="kind === 'CREATE_DRAFT'">
              <p>
                美国站单规格 · 只保存草稿，库存固定为
                0。请先在商品档案保存标题与描述。正式建稿需提供已获授权的平台图片 URI。
              </p>
              <label>
                末级类目 ID
                <input required pattern="[0-9]{1,40}" v-model.trim="draftSpec.category" />
              </label>
              <label>
                平台主图 URI
                <input required maxlength="250" v-model.trim="draftSpec.imageUri" />
              </label>
              <label>
                仓库 ID
                <input required pattern="[0-9]{1,40}" v-model.trim="draftSpec.warehouse" />
              </label>
              <label>
                包裹重量 kg
                <input type="number" min="0.001" step="0.001" v-model="draftSpec.kilograms" required />
              </label>
            </template>
            <label v-else>
              {{ kind === 'PURCHASE' ? '采购单编号' : kind === 'AD_BUDGET' ? '广告活动 ID' : '平台商品 ID' }}
              <input v-model.trim="object" :readonly="!!experimentId" maxlength="80" required />
            </label>
            <label v-if="seller">
              平台 SKU ID
              <input v-model.trim="sku" inputmode="numeric" required />
            </label>
            <template v-if="kind === 'PRICE' || kind === 'AD_BUDGET' || kind === 'CREATE_DRAFT'">
              <label>
                {{ kind === 'CREATE_DRAFT' ? '草稿售价' : kind === 'PRICE' ? '拟调整售价' : '拟调整日预算' }}
                <input type="number" v-model="amount" min="0.000001" step="any" required />
              </label>
              <label>
                币种
                <input
                  v-model.trim="currency"
                  :readonly="!!experimentId"
                  pattern="[A-Z]{3}"
                  maxlength="3"
                  required
                />
              </label>
            </template>
            <template v-if="kind === 'PURCHASE'">
              <label>
                供应商
                <input v-model.trim="supplier" maxlength="100" required />
              </label>
              <label>
                采购件数
                <input type="number" min="1" max="1000000" v-model.number="quantity" required />
              </label>
            </template>
          </div>
          <div class="inset" v-if="kind === 'PUBLISH'">
            <button type="button" :disabled="busy || !object || !sku || !product" @click="inspectDraft">
              只读预检平台草稿
            </button>
            <p v-if="mode === 'DEMO'">
              示例草稿 7902 / 8902，缺资料示例 7997 / 8997，证件到期示例 7996 / 8996。
            </p>
            <template v-if="preview">
              <p :class="{ alert: !preview.passed }">
                草案 v{{ preview.version }} · 类目 {{ preview.category }} · {{ preview.checks }}
              </p>
              <small style="overflow-wrap: anywhere">平台请求 {{ preview.request }}</small>
            </template>
            <small>
              检查属性、资质附件和尺码等必填项。按平台提供的时间检查证件有效期，真实性和适用地区仍需人工核实。提交和执行时会再次检查。
            </small>
          </div>
          <label v-if="kind === 'PUBLISH' || kind === 'CREATE_DRAFT'">
            类目、主图和资质核查依据
            <textarea
              v-model.trim="checks"
              maxlength="500"
              required
              placeholder="填写已核对的平台草稿及资质材料"
            />
          </label>
          <label>
            申请原因
            <textarea v-model.trim="reason" maxlength="600" required />
          </label>
          <div class="fields">
            <label>
              有效分钟数
              <input type="number" v-model.number="minutes" min="1" max="10080" required />
            </label>
            <button class="primary" :disabled="busy">
              <ClipboardCheck :size="16" />
              读取原值并提交审批
            </button>
          </div>
        </template>
      </form>
    </section>
    <section class="panel">
      <div class="section-head">
        <h2>操作记录</h2>
        <button class="link" @click="changePage(0)">刷新记录</button>
      </div>
      <div v-for="r in data.rows" :key="r.id" class="record">
        <div class="grow">
          <a :href="'#/' + org.id + '/actions/' + r.id">{{ actionNames[r.kind] }} · {{ r.object_id }}</a>
          <small>{{ modeNames[r.source_mode] }} · {{ r.requester }} · {{ time(r.created_at) }}</small>
          <p>{{ r.reason }}</p>
        </div>
        <span class="tag">{{ actionStates[r.state] }}</span>
      </div>
      <p v-if="!data.rows.length" class="empty">店铺暂无经营操作申请</p>
      <div class="actions">
        <button v-if="offset" @click="changePage(-25)">上一页</button>
        <button v-if="data.more" @click="changePage(25)">下一页</button>
      </div>
    </section>
  </template>
</template>
