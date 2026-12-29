<script setup lang="ts">
import { ref, computed } from 'vue'
import { api, time } from './api'
const p = defineProps<{ path: string; month: string; demo: boolean }>()
type Entry = { reference: string; input?: number; output?: number; usd: number; state?: string }
type Review = {
  ref_key: string
  revision: number
  actor: string
  reviewed: boolean
  note: string
  created_at: string
}
type Snapshot = {
  reviews?: Review[]
  id?: string
  ledger: Entry[]
  history: { id: string; actor: string; checked_at: string }[]
  rows?: { reference: string; status: string; local?: Entry; provider?: Entry }[]
}
const month = ref(p.month),
  engine = ref(p.demo ? 'REPLAY' : 'LIVE'),
  sheet = ref(''),
  error = ref(''),
  busy = ref(false),
  state = ref<Snapshot>(),
  only = ref(true)
const rows = computed(() => state.value?.rows?.filter((x) => !only.value || x.status !== '一致') ?? [])
const notes = ref(new Map<string, string>())
const history = computed(() => {
  const map = new Map<string, Review[]>()
  for (const r of state.value?.reviews || []) {
    if (!map.has(r.ref_key)) map.set(r.ref_key, [])
    map.get(r.ref_key)!.push(r)
  }
  return map
})
const last = (key: string) => history.value.get(key)?.[0]
async function review(reference: string) {
  const id = state.value?.id
  const old = last(reference)
  if (!id || busy.value) return
  busy.value = true
  try {
    await api(p.path + '/bills/' + id + '/review', 'PUT', {
      reference,
      revision: old?.revision || 0,
      reviewed: !old?.reviewed,
      note: notes.value.get(reference),
    })
    await read(id)
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
function clear() {
  notes.value.clear()
  state.value = undefined
  sheet.value = ''
  error.value = ''
}
async function read(id = '', save = false) {
  const url = p.path + '/bills?engine=' + engine.value + '&month=' + month.value
  busy.value = true
  error.value = ''
  try {
    if (save) {
      const lines = sheet.value.trim().split(/\r?\n/)
      if (lines.shift()?.trim() !== 'reference,input,output,usd' || !lines.length)
        throw Error('请按列名粘贴供应商账单明细')
      const entries = lines.map((row, i) => {
        const cols = row.split(',').map((x) => x.trim())
        if (
          cols.length !== 4 ||
          !cols[0] ||
          !cols.slice(1, 3).every((x) => /^\d{1,9}$/.test(x)) ||
          !/^\d{1,10}(\.\d{1,8})?$/.test(cols[3])
        )
          throw Error('第 ' + (i + 2) + ' 行格式错误')
        return { reference: cols[0], input: Number(cols[1]), output: Number(cols[2]), usd: cols[3] }
      })
      id = (await api<{ id: string }>(url, 'POST', { entries })).id
    }
    notes.value.clear()
    state.value = await api<Snapshot>(url + (id ? '&id=' + id : ''))
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
const summary = (e?: Entry) =>
  e ? '输入 ' + (e.input ?? '—') + ' · 输出 ' + (e.output ?? '—') + ' · ' + e.usd + ' USD' : '无记录'
</script>
<template>
  <details class="bills">
    <summary>核对模型供应商账单</summary>
    <p>
      按企业、UTC 月和计量方式分开核对。每行一个请求，计费单位为
      USD。仅保存差异报告，待回执的费用继续占用额度。
    </p>
    <div class="fields">
      <label>
        核对月份
        <input type="month" v-model="month" :disabled="busy" @change="clear" />
      </label>
      <label>
        计量来源
        <select v-model="engine" :disabled="busy" @change="clear">
          <option v-if="demo" value="REPLAY">模拟计量</option>
          <option value="LIVE">部署模型</option>
        </select>
      </label>
      <button :disabled="busy || !month" @click="read()">读取用量明细</button>
    </div>
    <p class="alert" v-if="error">{{ error }}</p>
    <template v-if="state">
      <details>
        <summary>系统用量 {{ state.ledger.length }} 笔</summary>
        <p v-for="r in state.ledger" :key="r.reference">
          {{ r.reference }} · {{ r.state }} · {{ summary(r) }}
        </p>
      </details>
      <label>
        供应商 CSV 明细
        <textarea rows="5" placeholder="reference,input,output,usd" v-model="sheet" />
      </label>
      <div class="actions">
        <button
          v-if="demo && engine === 'REPLAY'"
          @click="sheet = 'reference,input,output,usd\ndemo-extra,100,30,0.0002'"
        >
          填入单边差异样例
        </button>
        <button :disabled="busy || !sheet.trim()" @click="read('', true)">核对并留档</button>
      </div>
      <template v-if="state.rows">
        <select
          aria-label="账单核对历史"
          :value="state.id"
          @change="read(($event.target as HTMLSelectElement).value)"
          :disabled="busy"
        >
          <option v-for="h in state.history" :key="h.id" :value="h.id">
            {{ time(h.checked_at) }} · {{ h.actor }}
          </option>
        </select>
        <p>
          {{ state.rows.length }} 笔中
          {{ state.rows.filter((r) => r.status !== '一致' && !last(r.reference)?.reviewed).length }} 笔待核查
        </p>
        <label>
          <input v-model="only" type="checkbox" />
          仅列差异
        </label>
        <article v-for="r in rows" :key="r.reference">
          <strong>{{ r.reference }} · {{ r.status }}</strong>
          <p>系统 {{ summary(r.local) }} · 供应商 {{ summary(r.provider) }}</p>
          <template v-if="r.status !== '一致'">
            <p v-for="v in history.get(r.reference)" :key="v.revision">
              {{ time(v.created_at) }} · {{ v.actor }} · {{ v.reviewed ? '已复核' : '已重开' }} · {{ v.note }}
            </p>
            <input
              aria-label="模型费用复核依据"
              :value="notes.get(r.reference)"
              maxlength="500"
              @input="notes.set(r.reference, ($event.target as HTMLInputElement).value)"
            />
            <button :disabled="busy || !notes.get(r.reference)?.trim()" @click="review(r.reference)">
              {{ last(r.reference)?.reviewed ? '重新打开差异' : '复核费用差异' }}
            </button>
          </template>
        </article>
      </template>
    </template>
  </details>
</template>
<style scoped>
.bills {
  margin: 14px 0;
  overflow-wrap: anywhere;
}
summary {
  cursor: pointer;
}
.actions {
  flex-wrap: wrap;
  margin: 10px 0;
}
select {
  max-width: 100%;
}
</style>
