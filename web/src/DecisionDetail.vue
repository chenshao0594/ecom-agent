<script setup lang="ts">
import { can } from './access'
import { computed, onMounted, ref } from 'vue'
import { api, shopDay, time, type Shop, type Workspace } from './api'
import { actionNames, actionStates, modeNames, fieldNames, type ActionDetail } from './actions'
const p = defineProps<{
  id: string
  endpoint: string
  base: string
  shop: Shop
  org: Workspace
  login: string
}>()
const emit = defineEmits<{ changed: [] }>()
const path = p.endpoint + '/' + p.id
const record = ref<ActionDetail>(),
  error = ref(''),
  notice = ref(''),
  busy = ref(false),
  note = ref(''),
  file = ref<File>()
const source = ref(''),
  finding = ref(''),
  observed = ref(shopDay(p.shop.time_zone))
const admin = can('ecom:action:approve'),
  writable = can('ecom:action:execute')
const receipt = computed(() => record.value && ['SUBMITTED', 'UNCERTAIN'].includes(record.value.state))
const downloadable = computed(
  () =>
    record.value &&
    ['SUBMITTED', 'UNCERTAIN', 'CONFIRMED', 'REVIEWED', 'NO_EFFECT'].includes(record.value.state),
)
const steps = {
  research: '选品至交付',
  preparation: '交付至申请',
  approval: '申请至批准',
  executionWait: '批准至执行',
  verification: '执行至查回确认',
}
function duration(ms?: number) {
  if (ms == null) return '—'
  if (ms < 1000) return ms + ' 毫秒'
  const seconds = Math.floor(ms / 1000)
  return [
    Math.floor(seconds / 86400) + ' 天',
    (Math.floor(seconds / 3600) % 24) + ' 小时',
    (Math.floor(seconds / 60) % 60) + ' 分钟',
    (seconds % 60) + ' 秒',
  ]
    .filter((x) => !x.startsWith('0 '))
    .join(' ')
}
const created = computed(() => {
  const item = record.value
  if (item?.kind !== 'CREATE_DRAFT') return
  const evidence = item.events.find((e) => e.state === 'CONFIRMED')?.evidence
  return (evidence?.values ?? (evidence?.readback as { values?: unknown } | undefined)?.values) as
    { productId: string; skuId: string } | undefined
})
async function load() {
  record.value = await api<ActionDetail>(path)
}
async function act(action: string) {
  if (!record.value || busy.value) return
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    let body: unknown
    if (['approve', 'cancel', 'reject'].includes(action))
      body = { version: record.value.revision, note: note.value }
    if (action === 'review')
      body = {
        version: record.value.revision,
        observedOn: observed.value,
        source: source.value,
        finding: finding.value,
      }
    if (action === 'receipt' && file.value) {
      const f = new FormData()
      f.set('file', file.value)
      f.set('version', String(record.value.revision))
      body = f
    }
    await api(path + '/' + action, 'POST', body)
    await load()
    emit('changed')
    notice.value = actionStates[record.value.state]
    note.value = ''
  } catch (e) {
    error.value = (e as Error).message
    await load().catch(() => {})
  } finally {
    busy.value = false
  }
}
onMounted(() => load().catch((e) => (error.value = e.message)))
</script>
<template>
  <p v-if="error" class="alert" role="alert">{{ error }}</p>
  <p v-if="notice" class="success" role="status">{{ notice }}</p>
  <template v-if="record">
    <section class="panel decision">
      <div class="section-head">
        <h2>{{ actionNames[record.kind] }} · {{ record.object_id }}</h2>
        <span class="tag">{{ actionStates[record.state] }}</span>
      </div>
      <p>{{ record.reason }}</p>
      <p>
        {{ modeNames[record.source_mode] }} · 账号 {{ record.account_id }}
        <span v-if="record.sku_id">· SKU {{ record.sku_id }}</span>
      </p>
      <small>
        申请人 {{ record.requester }} · 批准人 {{ record.approver || '待定' }} · 有效至
        {{ time(record.expires_at) }}
      </small>
      <div class="comparison">
        <div class="inputs">
          <h3>批准依据 · 原值</h3>
          <p v-for="(v, k) in record.before_data.values" :key="k">
            <strong>{{ fieldNames[k] || k }}</strong>
            {{ v }}
          </p>
          <small>读取凭据 {{ record.before_data.reference }}</small>
        </div>
        <div class="inputs">
          <h3>拟执行内容</h3>
          <template v-if="record.image">
            <img
              alt="待核对的商品主图"
              style="max-width: 100%; max-height: 300px"
              :src="'data:image/' + record.proposed.imageType + ';base64,' + record.image.content"
            />
            <p v-if="record.image.remote_uri">
              平台主图 {{ record.image.remote_uri }} · 请求 {{ record.image.upload_ref }}
            </p>
          </template>
          <div v-for="image in record.galleryImages" :key="image.slot">
            <img
              :alt="'待核对的商品附图 ' + (image.slot + 1)"
              style="max-width: 100%; max-height: 250px"
              :src="'data:image/' + image.image_type + ';base64,' + image.content"
            />
            <p v-if="image.remote_uri">
              附图 {{ image.slot + 1 }} · {{ image.remote_uri }} · 请求 {{ image.upload_ref }}
            </p>
          </div>
          <p v-for="(v, k) in record.proposed" :key="k">
            <strong>{{ fieldNames[k] || k }}</strong>
            <a
              v-if="k === 'quoteBatch' && can('ecom:material:download')"
              :href="base + '/materials/' + v + '/file'"
            >
              下载原始报价
            </a>
            <span
              v-else-if="k === 'variants' || k === 'gallery' || k === 'galleryDigests'"
              style="white-space: pre-line"
            >
              {{ v }}
            </span>
            <span v-else>{{ k === 'quoteBatch' ? '无原件下载权限' : v }}</span>
          </p>
        </div>
      </div>
      <p v-if="created" class="notice">
        已保存平台草稿 · 商品 ID {{ created.productId }} · SKU ID
        {{ created.skuId }}。补全属性和资质后可单独申请商品发布。
      </p>
      <p v-if="record.submit_ref">提交回执 {{ record.submit_ref }}</p>
      <div
        class="form-stack"
        v-if="
          ['PENDING', 'APPROVED'].includes(record.state) &&
          (admin || (can('ecom:action:create') && login === record.requester))
        "
      >
        <label>
          处理说明
          <input v-model.trim="note" maxlength="600" />
        </label>
        <div class="actions">
          <template v-if="admin && record.state === 'PENDING'">
            <button class="primary" :disabled="busy || !note" @click="act('approve')">批准本次操作</button>
            <button :disabled="busy || !note" @click="act('reject')">驳回申请</button>
          </template>
          <button :disabled="busy || !note" @click="act('cancel')">撤销申请</button>
        </div>
      </div>
      <button
        v-if="record.state === 'APPROVED' && writable && shop.enabled"
        class="primary"
        :disabled="busy"
        @click="act('execute')"
      >
        {{ record.source_mode === 'DOCUMENT' ? '签发采购单' : '执行已批准操作' }}
      </button>
      <div class="actions">
        <a
          v-if="can('ecom:action:export') && downloadable && record.kind === 'PURCHASE'"
          :href="path + '/order.csv'"
        >
          下载采购单 CSV
        </a>
        <button
          v-if="receipt && writable && record.source_mode !== 'DOCUMENT'"
          :disabled="busy"
          @click="act('verify')"
        >
          重新读取接收方状态
        </button>
        <button class="link" @click="load().catch((e) => (error = e.message))">刷新状态</button>
      </div>
      <p v-if="receipt && record.kind === 'CREATE_DRAFT'">
        建稿回执缺失时请在卖家后台查到草稿。按模板填写 CONFIRMED，reference
        填平台商品编号。系统会重新读取并核对原操作号与草稿内容，请勿重复提交。
      </p>
      <form
        v-if="receipt && admin && can('ecom:action:review')"
        class="fields"
        @submit.prevent="act('receipt')"
      >
        <label>
          导入接收方回执
          <input
            type="file"
            accept=".csv"
            required
            @change="file = ($event.target as HTMLInputElement).files?.[0]"
          />
        </label>
        <a v-if="can('ecom:action:export')" :href="path + '/receipt-template.csv'">下载回执格式</a>
        <button :disabled="busy || !file">核对并登记回执</button>
      </form>
    </section>
    <section class="panel" v-if="record.state === 'CONFIRMED' && can('ecom:action:review')">
      <h2>经营效果复盘</h2>
      <form class="form-stack" @submit.prevent="act('review')">
        <div class="fields">
          <label>
            观察日期
            <input v-model="observed" type="date" required />
          </label>
          <label>
            复盘证据来源
            <input v-model.trim="source" maxlength="300" required />
          </label>
        </div>
        <label>
          实际结果
          <textarea v-model.trim="finding" maxlength="600" required />
        </label>
        <button :disabled="busy">保存经营复盘</button>
      </form>
    </section>
    <section class="panel decision">
      <template v-if="record.timing">
        <h2>选品至发布确认 · {{ duration(record.timing.total) }}</h2>
        <div class="fields">
          <div v-for="(title, key) in steps" :key="key">
            <small>{{ title }}</small>
            <p>{{ duration(record.timing[key]) }}</p>
          </div>
        </div>
        <p>
          按本次申请关联的原始选品任务和首次查回成功的时间计算，含人工等待及平台审核。缺少节点或无权查看时显示
          —。
        </p>
      </template>
      <h2>操作轨迹</h2>
      <div v-for="e in record.events" :key="e.revision" class="record">
        <div class="grow">
          <strong>{{ actionStates[e.state] }} · {{ e.actor }}</strong>
          <p>{{ e.note }}</p>
          <small>{{ time(e.created_at) }}</small>
          <details v-if="Object.keys(e.evidence).length">
            <summary>查看凭据</summary>
            <pre>{{ JSON.stringify(e.evidence, null, 2) }}</pre>
          </details>
        </div>
      </div>
    </section>
  </template>
</template>
<style scoped>
.comparison {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 16rem), 1fr));
  gap: 1rem;
  margin: 1rem 0;
}
.decision {
  overflow-wrap: anywhere;
}
.decision pre {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
.decision .form-stack,
.decision .actions {
  margin: 0.8rem 0;
}
</style>
