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
  draftCurrency: string
  modes: Partial<Record<ActionKind, ActionMode[]>>
  products: { id: string; sku: string; spec: string; draft_version: number }[]
}
const data = ref<Index>(),
  offset = ref(0),
  error = ref(''),
  busy = ref(false)
const cross = p.id.match(/^cross-([0-9a-f-]{36})~([0-9a-f-]{36})$/)
const newProduct = cross ? cross[2] : p.id.startsWith('new-') ? p.id.slice(4) : ''
const experimentId = p.id.startsWith('experiment-') ? p.id.slice(11) : ''
const detailId = newProduct || experimentId ? '' : p.id
const evidence = ref('')
const form = ref(!!newProduct),
  kind = ref<ActionKind>('PRICE'),
  mode = ref<ActionMode>('DEMO'),
  product = ref(newProduct),
  object = ref(''),
  sku = ref('')
const attribute = ref(''),
  axes = ref<string[]>([]),
  variants = ref<{ options: string[]; sku: string; value: string; price: string }[]>([])
function addAxis() {
  axes.value.push('')
  variants.value.forEach((r) => r.options.push(''))
}
function removeAxis(index: number) {
  axes.value.splice(index, 1)
  variants.value.forEach((r) => r.options.splice(index, 1))
}
function addVariants() {
  const base = data.value?.products.find((v) => v.id === product.value)?.sku || ''
  const demo = mode.value === 'DEMO'
  axes.value = []
  attribute.value = demo ? '9' : ''
  variants.value = [
    { options: [], sku: base, value: demo ? 'Blue' : '', price: amount.value },
    { options: [], sku: demo ? base + '-R' : '', value: demo ? 'Red' : '', price: amount.value },
  ]
}
watch(product, () => {
  variants.value = []
})
const file = ref<File>()
function pickImage(e: Event) {
  const input = e.target as HTMLInputElement
  file.value = input.files?.[0]
  if (file.value && file.value.size > 524288) {
    error.value = '主图不能超过 512 KiB'
    input.value = ''
    file.value = undefined
  }
}
async function imageData(f: File) {
  const bytes = new Uint8Array(await f.arrayBuffer())
  let raw = ''
  for (let i = 0; i < bytes.length; i += 8192) raw += String.fromCharCode(...bytes.subarray(i, i + 8192))
  return btoa(raw)
}
const galleryFiles = ref<File[]>([])
function pickGallery(event: Event) {
  const el = event.target as HTMLInputElement
  const files = Array.from(el.files || [])
  el.value = ''
  if (files.length + galleryFiles.value.length > 8 || files.some((f) => f.size > 524288)) {
    error.value = '附图最多 8 张，每张不能超过 512 KiB'
    return
  }
  galleryFiles.value.push(...files)
  error.value = ''
}
function moveImage(index: number) {
  const files = galleryFiles.value
  files.splice(index - 1, 0, ...files.splice(index, 1))
}
const gallery = ref('')
const extraWarehouses = ref('')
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
  variants.value = []
  file.value = undefined
  object.value = ''
  sku.value = ''
  amount.value = ''
  checks.value = ''
  supplier.value = ''
  if (kind.value === 'PURCHASE') object.value = 'PO-' + crypto.randomUUID().slice(0, 8).toUpperCase()
  gallery.value = ''
  galleryFiles.value = []
  extraWarehouses.value = ''
  draftSpec.value = { category: '', warehouse: '', kilograms: '', imageUri: '' }
  currency.value = kind.value === 'CREATE_DRAFT' ? data.value?.draftCurrency || '' : 'USD'
  if (mode.value !== 'DEMO') return
  if (kind.value === 'CREATE_DRAFT') {
    amount.value = p.shop.market === 'GB' ? '24' : '30'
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
type Preview = {
  verification: string
  category: string
  version: string
  checks: string
  passed: boolean
  request: string
}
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
      crossSource: cross?.[1],
      kind: kind.value,
      mode: mode.value,
      objectId: kind.value === 'CREATE_DRAFT' ? product.value : object.value.trim(),
      draftSpec:
        kind.value === 'CREATE_DRAFT'
          ? {
              ...draftSpec.value,
              galleryData: await Promise.all(galleryFiles.value.map(imageData)),
              gallery: gallery.value
                .split('\n')
                .map((v) => v.trim())
                .filter(Boolean),
              extraWarehouses: extraWarehouses.value.split(/[,，\s]+/).filter(Boolean),
              ...(file.value ? { imageUri: 'local-upload', imageData: await imageData(file.value) } : {}),
              variants: variants.value.length
                ? { attribute: attribute.value, additionalAttributes: axes.value, rows: variants.value }
                : undefined,
            }
          : undefined,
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
    if (cross) {
      const target = data.value?.products.find((x) => x.id === newProduct)
      if (!target?.draft_version || !data.value?.modes.PUBLISH) {
        form.value = false
        throw Error('请打开已获授权的目标店铺并先保存本站刊登草稿')
      }
      kind.value = 'PUBLISH'
      choose()
    } else if (experimentId) {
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
      <p v-if="cross">
        跨站刊登 · 只使用 {{ shop.name }}（{{
          shop.market
        }}）的商品、币种及平台账号。请核对本站草稿，建稿和发布分别审批。
      </p>
      <p v-if="evidence">关联实验 · {{ evidence }}</p>
      <form class="form-stack" @submit.prevent="propose">
        <div class="fields">
          <label>
            操作类型
            <select v-model="kind" :disabled="!!experimentId" @change="choose">
              <option
                v-for="(_, k) in data.modes"
                :value="k"
                :key="k"
                :disabled="!!cross && k !== 'PUBLISH' && k !== 'CREATE_DRAFT'"
              >
                {{ actionNames[k] }}
              </option>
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
            <select v-model="product" :disabled="!!cross" required>
              <option value="">请选择</option>
              <option v-for="v in data.products" :key="v.id" :value="v.id">{{ v.sku }} · {{ v.spec }}</option>
            </select>
          </label>
          <div class="fields">
            <template v-if="kind === 'CREATE_DRAFT'">
              <p>
                {{ shop.market }} 站 · {{ data.draftCurrency }} · 只保存草稿，库存固定为
                0。请先在商品档案保存标题与描述。可填授权主图
                URI，或选择本机图片随审批提交，批准并执行后才上传平台。
              </p>
              <label>
                末级类目 ID
                <input required pattern="[0-9]{1,40}" v-model.trim="draftSpec.category" />
              </label>
              <label>
                平台主图 URI
                <input
                  :disabled="!!file"
                  :required="!file"
                  maxlength="250"
                  v-model.trim="draftSpec.imageUri"
                />
              </label>
              <label :key="mode">
                本机授权主图 · PNG/JPEG ≤ 512 KiB
                <input type="file" accept="image/png,image/jpeg" @change="pickImage" />
                <small>宽高 300 至 4000 像素，总计最多 800 万像素。上传会去除图片元数据。</small>
              </label>
              <label>
                平台附图 URI
                <textarea
                  v-model="gallery"
                  rows="3"
                  placeholder="按展示顺序每行一张，最多 8 张，限已获授权的图片"
                />
              </label>
              <label>
                本机授权附图
                <input type="file" multiple accept="image/png,image/jpeg" @change="pickGallery" />
                <small>排在平台附图之后，共最多 8 张。每张最多 512 KiB，批准后才上传。</small>
              </label>
              <div v-for="(f, index) in galleryFiles" :key="index" class="fields">
                <span>本机附图 {{ index + 1 }} · {{ f.name }}</span>
                <button type="button" v-if="index" @click="moveImage(index)">前移</button>
                <button type="button" @click="galleryFiles.splice(index, 1)">移除附图</button>
              </div>
              <label>
                仓库 ID
                <input required pattern="[0-9]{1,40}" v-model.trim="draftSpec.warehouse" />
              </label>
              <label>
                其他仓库 ID
                <input v-model.trim="extraWarehouses" placeholder="选填，最多 9 个，逗号分隔" />
              </label>
              <label>
                包裹重量 kg
                <input type="number" min="0.001" step="0.001" v-model="draftSpec.kilograms" required />
              </label>
              <button type="button" v-if="!variants.length" @click="addVariants">增加商品规格</button>
              <div v-else class="form-stack">
                <label>
                  销售属性 ID
                  <input required v-model.trim="attribute" pattern="[0-9]{1,40}" />
                </label>
                <div class="fields" v-for="(_, index) in axes" :key="index">
                  <label>
                    销售属性 {{ index + 2 }} ID
                    <input required pattern="[0-9]{1,40}" v-model.trim="axes[index]" />
                  </label>
                  <button type="button" @click="removeAxis(index)">移除此属性</button>
                </div>
                <button type="button" v-if="axes.length < 2" @click="addAxis">增加销售属性</button>
                <p>填写 2 至 20 个规格，需包含档案 SKU 及其原草稿售价。每个规格单独定价、初始库存均为零。</p>
                <div v-for="(row, i) in variants" :key="i" class="fields">
                  <label>
                    商家 SKU
                    <input required maxlength="50" v-model.trim="row.sku" />
                  </label>
                  <label>
                    规格值
                    <input required maxlength="50" v-model.trim="row.value" />
                  </label>
                  <label v-for="(id, index) in axes" :key="index">
                    属性 {{ id || index + 2 }} 规格值
                    <input required maxlength="50" v-model.trim="row.options[index]" />
                  </label>
                  <label>
                    规格售价
                    <input required type="number" step="0.01" min="0.01" v-model="row.price" />
                  </label>
                  <button type="button" v-if="variants.length > 2" @click="variants.splice(i, 1)">
                    删除此规格
                  </button>
                </div>
                <button
                  type="button"
                  v-if="variants.length < 20"
                  @click="variants.push({ options: axes.map(() => ''), sku: '', value: '', price: amount })"
                >
                  追加规格
                </button>
                <button type="button" @click="variants = []">使用单规格</button>
              </div>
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
                  :readonly="!!experimentId || kind === 'CREATE_DRAFT'"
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
              <p>资质核验 · {{ preview.verification }}</p>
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
