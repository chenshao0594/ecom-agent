<script setup lang="ts">
import { ref, computed } from 'vue'
import ProjectUsage from './ProjectUsage.vue'
import { api, time } from './api'
const p = defineProps<{ tenant: string; tenantId: number; path: string; month: string; demo: boolean }>()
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
  recoveries?: {
    local_ref: string
    provider_ref: string
    actor: string
    note: string
    previous_cost: number
    actual_cost: number
  }[]
  reviews?: Review[]
  id?: string
  ledger: Entry[]
  history: { id: string; actor: string; checked_at: string; source_digest?: string }[]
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
const emit = defineEmits<{ recovered: [] }>()
const linked = ref(new Map<string, string>())
const recovery = (key: string) =>
  state.value?.recoveries?.find((r) => r.local_ref === key || r.provider_ref === key)
async function recover(local: string) {
  const id = state.value?.id,
    provider = linked.value.get(local)
  if (
    !id ||
    !provider ||
    busy.value ||
    !window.confirm('确认供应商请求与此批次一致？核对通过将按原版本费率结算并调整当月可用额度。')
  )
    return
  busy.value = true
  try {
    await api(p.path + '/bills/' + id + '/recover', 'POST', { local, provider, note: notes.value.get(local) })
    await read(id)
    emit('recovered')
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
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
type ProjectReport = {
  id?: string
  history: Snapshot['history']
  statement?: {
    project: string
    days: Record<string, number>
    amount: number
    settled: number
    pending: number
    reserved: number
    difference: number
  }
}
const project = ref<ProjectReport>()
async function compareCosts(pull = false, id = '') {
  busy.value = true
  error.value = ''
  try {
    const path = p.path + '/bills/project?engine=' + engine.value + '&month=' + month.value
    if (pull) id = (await api<{ id: string }>(path, 'POST')).id
    project.value = await api<ProjectReport>(path + (id ? '&id=' + id : ''))
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
function clear() {
  project.value = undefined
  notes.value.clear()
  linked.value.clear()
  state.value = undefined
  sheet.value = ''
  error.value = ''
}
async function read(id = '', save = false, feed = false) {
  const url = p.path + '/bills?engine=' + engine.value + '&month=' + month.value
  busy.value = true
  error.value = ''
  try {
    if (feed)
      id = (
        await api<{ id: string }>(
          p.path + '/bills/requests?engine=' + engine.value + '&month=' + month.value,
          'POST',
        )
      ).id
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
    linked.value.clear()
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
      <button :disabled="busy || !month" @click="read('', false, true)">
        {{ engine === 'REPLAY' ? '读取模拟请求文件' : '读取项目请求文件' }}
      </button>
    </div>
    <ProjectUsage
      :key="path + engine + month"
      :tenant="tenant"
      :tenant-id="tenantId"
      :month="month"
      :engine="engine"
    />
    <details>
      <summary>供应商项目月费</summary>
      <p>
        正式来源仅支持独占项目和已结束的 UTC 月，模拟样例合计 0.005
        USD。差额为项目费用减系统已结算额。期间汇总不能替代请求级回执。
      </p>
      <div class="actions">
        <button :disabled="busy || !month" @click="compareCosts(true)">读取并核对项目月费</button>
        <button :disabled="busy || !month" @click="compareCosts()">查看月费历史</button>
      </div>
      <template v-if="project?.statement">
        <select
          :value="project.id"
          aria-label="项目月费历史"
          :disabled="busy"
          @change="compareCosts(false, ($event.target as HTMLSelectElement).value)"
        >
          <option v-for="h in project.history" :key="h.id" :value="h.id">
            {{ time(h.checked_at) }} · {{ h.actor }}
          </option>
        </select>
        <p>
          {{ project.statement.project }} · 供应商 {{ project.statement.amount }} USD · 系统
          {{ project.statement.settled }} USD · 差额 {{ project.statement.difference }} USD
        </p>
        <p>待回执 {{ project.statement.pending }} 笔 · 占用 {{ project.statement.reserved }} USD</p>
        <p v-for="(sum, day) in project.statement.days" :key="day">{{ day }} · {{ sum }} USD</p>
      </template>
      <p v-else-if="project">该月暂无核对记录</p>
    </details>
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
            {{ time(h.checked_at) }} · {{ h.actor }} ·
            {{ h.source_digest ? '请求文件 ' + h.source_digest.slice(0, 10) : '粘贴导入' }}
          </option>
        </select>
        <p>
          {{ state.rows.length }} 笔中
          {{
            state.rows.filter(
              (r) => r.status !== '一致' && !last(r.reference)?.reviewed && !recovery(r.reference),
            ).length
          }}
          笔待核查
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
            <p v-if="recovery(r.reference)">
              已补记 · {{ recovery(r.reference)?.provider_ref }} · 预留
              {{ recovery(r.reference)?.previous_cost }} → 实际 {{ recovery(r.reference)?.actual_cost }} USD ·
              {{ recovery(r.reference)?.actor }} · {{ recovery(r.reference)?.note }}
            </p>
            <template v-else>
              <input
                aria-label="模型费用复核依据"
                :value="notes.get(r.reference)"
                maxlength="500"
                @input="notes.set(r.reference, ($event.target as HTMLInputElement).value)"
              />
              <template v-if="r.local?.state === 'UNKNOWN'">
                <label>
                  选择同一请求的回执
                  <select
                    :value="linked.get(r.reference) || ''"
                    @change="linked.set(r.reference, ($event.target as HTMLSelectElement).value)"
                  >
                    <option value="">请选择供应商明细</option>
                    <option
                      v-for="x in state.rows.filter(
                        (x) =>
                          x.provider && (!x.local || x.reference === r.reference) && !recovery(x.reference),
                      )"
                      :key="x.reference"
                      :value="x.reference"
                    >
                      {{ x.reference }} · {{ x.provider?.usd }} USD
                    </option>
                  </select>
                </label>
                <button
                  :disabled="busy || !linked.get(r.reference) || !notes.get(r.reference)?.trim()"
                  @click="recover(r.reference)"
                >
                  核验并补记费用
                </button>
              </template>
              <button v-else :disabled="busy || !notes.get(r.reference)?.trim()" @click="review(r.reference)">
                {{ last(r.reference)?.reviewed ? '重新打开差异' : '复核费用差异' }}
              </button>
            </template>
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
