<script setup lang="ts">
import { can } from './access'
import { computed, ref, watch } from 'vue'
import { ArrowUp, FileSpreadsheet, Globe2, Paperclip, Sparkles } from 'lucide-vue-next'
import { api, type Shop, type Material, type Task } from './api'
import { sampleFile, upload } from './samples'
const p = defineProps<{ base: string; shop: Shop; materials: Material[]; browser: boolean }>()
const emit = defineEmits<{ changed: []; open: [id: string] }>()
const goal = ref(''),
  quote = ref(''),
  evidence = ref(''),
  wanted = ref(3),
  capital = ref(''),
  currency = ref('USD'),
  page = ref(false),
  review = ref(false),
  expanded = ref(false),
  busy = ref(false),
  error = ref('')
const files = computed(() => p.materials.filter((m) => m.shop_id === p.shop.id))
const requestId = ref(crypto.randomUUID())
watch(
  () => p.shop.id,
  () => {
    quote.value = ''
    evidence.value = ''
    page.value = false
  },
)
watch([goal, quote, evidence, wanted, capital, currency, page, review, () => p.shop.id], () => {
  requestId.value = crypto.randomUUID()
})
async function example() {
  busy.value = true
  error.value = ''
  try {
    goal.value = '调研美国旅行收纳用品，结合报价、竞品和差评，筛选三款值得试卖的商品。'
    quote.value = (await upload(p.base, p.shop.id, 'QUOTE', sampleFile('QUOTE'))).id
    evidence.value = (await upload(p.base, p.shop.id, 'EVIDENCE', sampleFile('EVIDENCE'))).id
    expanded.value = true
    emit('changed')
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
async function submit() {
  busy.value = true
  error.value = ''
  try {
    const t = await api<Task>(p.base + '/tasks', 'POST', {
      requestId: requestId.value,
      goal: goal.value,
      shop: p.shop.id,
      wanted: wanted.value,
      capitalLimit: capital.value === '' ? null : capital.value,
      budgetCurrency: capital.value === '' ? null : currency.value,
      quoteId: quote.value || null,
      evidenceId: evidence.value || null,
      usePage: page.value,
      manualReview: page.value && review.value,
    })
    emit('changed')
    emit('open', t.id)
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
</script>
<template>
  <form class="composer" @submit.prevent="submit">
    <div class="composer-title">
      <Sparkles :size="19" />
      委派选品任务
    </div>
    <textarea
      v-model="goal"
      maxlength="1200"
      rows="2"
      required
      aria-label="调研目标"
      placeholder="描述要调研的市场、商品和经营目标…"
    ></textarea>
    <div class="actions">
      <button
        v-if="shop.market === 'US' && can('ecom:material:create') && can('ecom:task:sample')"
        type="button"
        class="soft"
        :disabled="busy || !shop.enabled"
        @click="example"
      >
        <FileSpreadsheet :size="15" />
        使用调研样例
      </button>
      <button type="button" class="ghost" @click="expanded = !expanded" :aria-expanded="expanded">
        <Paperclip :size="15" />
        关联资料 {{ [quote, evidence].filter(Boolean).length || '' }}
      </button>
      <button class="primary push" :disabled="busy || !shop.enabled">
        创建任务
        <ArrowUp :size="15" />
      </button>
    </div>
    <div v-if="expanded" class="inputs">
      <div class="fields">
        <label>
          供应商报价
          <select v-model="quote">
            <option value="">待补充</option>
            <option v-for="f in files.filter((f) => f.kind === 'QUOTE')" :key="f.id" :value="f.id">
              {{ f.filename }}
            </option>
          </select>
        </label>
        <label>
          市场证据
          <select v-model="evidence">
            <option value="">待补充</option>
            <option v-for="f in files.filter((f) => f.kind === 'EVIDENCE')" :key="f.id" :value="f.id">
              {{ f.filename }}
            </option>
          </select>
        </label>
        <label>
          候选数量
          <select v-model="wanted">
            <option v-for="n in 3" :value="n" :key="n">{{ n }} 款</option>
          </select>
        </label>
        <label>
          单款首批资金上限（可选）
          <input v-model="capital" type="number" min="0" step="any" />
        </label>
        <label v-if="capital !== ''">
          预算币种
          <input v-model="currency" required pattern="[A-Z]{3}" maxlength="3" />
        </label>
      </div>
      <label v-if="browser && shop.source_key" class="check">
        <input type="checkbox" v-model="page" />
        <Globe2 :size="15" />
        采集店铺授权的市场资料页
      </label>
      <label v-if="page" class="check">
        <input type="checkbox" v-model="review" />
        采集前由成员接管并核对页面
      </label>
    </div>
    <p class="alert" v-if="error" role="alert">{{ error }}</p>
  </form>
</template>
