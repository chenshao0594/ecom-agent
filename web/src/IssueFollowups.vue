<script setup lang="ts">
import { ref, nextTick, onMounted } from 'vue'
import { api, time } from './api'
import { duration } from './metering'

type Row = {
  id: string
  order_id: string
  product: string
  sku: string
  issue_value?: string
  metric: string
  source_kind: string
  source_revision: number
  report_id: string
  actor: string
  note: string
  revision: number
  resolved: boolean
  created_at: string
  due_on?: string
  overdue: number
  elapsed_ms?: number
  action_kind?: string
}
const p = defineProps<{
  path: string
  connection: string
  writable: boolean
  focus: boolean
  caseId?: string
  revision?: string
}>()
const actions: Record<string, string> = { OPEN: '建立', UPDATE: '跟进', RESOLVE: '完成', REOPEN: '重开' }
const pinned = ref('')
const emit = defineEmits<{ source: [target: string] }>()
const filter = ref('OPEN')
const history = ref('')
const data = ref<{ rows: Row[]; more: boolean; today: string }>()
const offset = ref(0)
const busy = ref(false)
const error = ref('')
const note = ref('')
const due = ref('')
const editing = ref('')
const message = ref('')
let sequence = 0
async function load(start = 0, id = '', version = '') {
  const tick = ++sequence
  pinned.value = version
  history.value = id
  offset.value = start
  error.value = editing.value = ''
  busy.value = true
  const query = new URLSearchParams({ filter: filter.value, offset: String(start) })
  if (id) query.set('history', id)
  if (version) query.set('revision', version)
  try {
    const result = await api<NonNullable<typeof data.value>>(p.path + '?' + query)
    if (tick === sequence) data.value = result
  } catch (e) {
    if (tick !== sequence) return
    data.value = undefined
    error.value = (e as Error).message
  } finally {
    if (tick === sequence) busy.value = false
  }
}
function edit(row: Row) {
  editing.value = row.id
  due.value = row.due_on && row.due_on >= data.value!.today ? row.due_on : data.value!.today
  note.value = message.value = ''
}
async function save(row: Row, action: string) {
  if (busy.value || !note.value.trim()) return
  const tick = ++sequence
  busy.value = true
  error.value = ''
  try {
    await api(p.path + '/' + row.id, 'POST', {
      revision: row.revision, action, note: note.value.trim(), due: action === 'RESOLVE' ? null : due.value,
    })
    if (tick !== sequence) return
    message.value = '复查已保存 · v' + (row.revision + 1)
    filter.value = action === 'RESOLVE' ? 'RESOLVED' : 'OPEN'
    await load()
  } catch (e) {
    if (tick === sequence) error.value = (e as Error).message
  } finally {
    if (tick === sequence) busy.value = false
  }
}
function source(row: Row) {
  emit('source', [p.connection, row.source_kind.split('_')[0], row.report_id, row.product, row.source_revision, row.metric].join('~'))
}
function showOpen() {
  filter.value = 'OPEN'
  message.value = ''
  void load()
}
defineExpose({ showOpen })
const board = ref<HTMLElement>()
onMounted(async () => {
  if (p.focus && p.caseId && p.revision) await load(0, p.caseId, p.revision)
  else await load()
  if (p.focus) {
    await nextTick()
    board.value?.scrollIntoView({ block: 'start' })
  }
})
</script>
<template>
  <section ref="board" class="panel" aria-label="商品问题复查">
    <div class="section-head">
      <h2>商品问题复查</h2>
      <div class="actions">
        <button v-if="history" :disabled="busy" @click="load()">返回复查清单</button>
        <select v-else v-model="filter" aria-label="复查范围" :disabled="busy" @change="load()">
          <option value="OPEN">待复查</option>
          <option value="OVERDUE">已逾期</option>
          <option value="RESOLVED">已完成</option>
        </select>
        <button :disabled="busy" @click="load(offset, history, pinned)">刷新复查</button>
      </div>
    </div>
    <p>在商品差评或退货退款诊断中建立复查。日期按店铺时区计算，记录只在企业内保存。</p>
    <p v-if="error" class="alert" role="alert">{{ error }}</p>
    <p v-if="message" role="status">{{ message }}</p>
    <template v-if="data">
      <p v-if="!data.rows.length" class="muted">当前范围暂无复查记录</p>
      <article class="inset" v-for="r in data.rows" :key="r.id + '-' + r.revision">
        <strong>{{ r.metric === 'ONRR' ? '差评星级' : '退货退款原因' }} · {{ r.issue_value || '未提供' }} · 商品 {{ r.product }}</strong>
        <p>订单 {{ r.order_id }} · SKU {{ r.sku }}</p>
        <p>{{ r.actor }} · {{ time(r.created_at) }} · v{{ r.revision }} · {{ r.note }}</p>
        <small v-if="r.action_kind">{{ actions[r.action_kind] }} · 0 Token · {{ duration(r.elapsed_ms) }}</small>
        <p :class="{ alert: !history && r.overdue }">
          {{ r.resolved ? '已完成' : '复查日期 ' + r.due_on }} {{ !history && r.overdue ? ' · 已逾期' : '' }}
        </p>
        <div class="actions">
          <button @click="source(r)">查看原诊断 v{{ r.source_revision }}</button>
          <button v-if="!history || pinned" :disabled="busy" @click="load(0, r.id)">处理历史</button>
          <button v-if="!history && writable" :disabled="busy" @click="edit(r)">{{ r.resolved ? '重新打开' : '登记处理' }}</button>
        </div>
        <div v-if="editing === r.id && !history" class="actions">
          <label>复查说明<input v-model="note" maxlength="300" placeholder="请勿填写买家个人信息" /></label>
          <label>下次复查日<input type="date" v-model="due" :min="data.today" /></label>
          <button :disabled="busy || !note.trim() || !due" @click="save(r, r.resolved ? 'REOPEN' : 'UPDATE')">
            {{ r.resolved ? '确认重开' : '保存跟进' }}
          </button>
          <button v-if="!r.resolved" :disabled="busy || !note.trim()" @click="save(r, 'RESOLVE')">完成复查</button>
        </div>
      </article>
      <div class="actions" v-if="offset || data.more">
        <button :disabled="busy || !offset" @click="load(offset - 20, history)">上一页</button>
        <button :disabled="busy || !data.more" @click="load(offset + 20, history)">下一页</button>
      </div>
    </template>
  </section>
</template>
<style scoped>
article { overflow-wrap: anywhere; }
</style>
