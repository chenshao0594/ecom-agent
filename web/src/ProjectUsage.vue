<script setup lang="ts">
import { ref, computed } from 'vue'
import { api, time } from './api'
import { consumption, duration, taskResult } from './metering'

type Counts = { requests: number; input: number; output: number }
type Run = { task?: string; run: string; state: string; input?: number; output?: number; elapsed?: number }
type Day = Counts & { date: string; pending: number; provider: Counts & { cached: number }; runs: Run[] }
type Snapshot = {
  id?: string
  history: { id: string; checked_at: string; actor: string }[]
  report?: { project: string; days: Day[] }
}
type Trial = { result?: { passed: number; rows: { label: string; passed: boolean }[] } }
const p = defineProps<{ tenant: string; tenantId: number; month: string; engine: string }>()
const base = '/api/platform/usage/' + p.tenant
const busy = ref(false),
  error = ref(''),
  snapshot = ref<Snapshot>(),
  only = ref(true)
const trials = ref<Record<string, Trial>>({})
function different(d: Day) {
  return (
    d.pending > 0 ||
    d.requests !== d.provider.requests ||
    d.input !== d.provider.input ||
    d.output !== d.provider.output
  )
}
const days = computed(() => snapshot.value?.report?.days || [])
const gaps = computed(() => days.value.filter(different))
const total = computed(() =>
  days.value.reduce(
    (t, d) => ({
      input: t.input + d.provider.input,
      output: t.output + d.provider.output,
      cached: t.cached + d.provider.cached,
      settled: t.settled + d.input + d.output,
      pending: t.pending + d.pending,
    }),
    { input: 0, output: 0, cached: 0, settled: 0, pending: 0 },
  ),
)
async function read(pull = false, id = '') {
  if (busy.value) return
  busy.value = true
  error.value = ''
  snapshot.value = undefined
  trials.value = {}
  try {
    const path = base + '/research/bills/tokens?engine=' + p.engine + '&month=' + p.month
    if (pull) id = (await api<{ id: string }>(path, 'POST')).id
    snapshot.value = await api<Snapshot>(path + (id ? '&id=' + id : ''))
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
async function trial(run: string) {
  if (busy.value) return
  if (trials.value[run]) {
    delete trials.value[run]
    return
  }
  busy.value = true
  error.value = ''
  try {
    trials.value[run] = await api<Trial>(base + '/operations/trials/' + run)
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
</script>
<template>
  <details>
    <summary>每日 Token 核对</summary>
    <p>
      按操作开始的 UTC
      日期对照供应商项目。差额按供应商减已结算计算，缓存已计入输入。跨日调用可能产生差额，待回执的操作请按原请求核查。
    </p>
    <div class="actions">
      <button :disabled="busy || !month" @click="read(true)">
        {{ engine === 'REPLAY' ? '核对模拟用量' : '读取已结束月份用量' }}
      </button>
      <button :disabled="busy || !month" @click="read()">查看用量核对历史</button>
    </div>
    <p v-if="error" class="alert">{{ error }}</p>
    <template v-if="snapshot?.report">
      <select
        :value="snapshot.id"
        aria-label="每日用量历史"
        :disabled="busy"
        @change="read(false, ($event.target as HTMLSelectElement).value)"
      >
        <option v-for="h in snapshot.history" :key="h.id" :value="h.id">
          {{ time(h.checked_at) }} · {{ h.actor }}
        </option>
      </select>
      <p>
        {{ snapshot.report.project }} · 供应商输入 {{ total.input }}（含缓存 {{ total.cached }}） · 输出
        {{ total.output }} · 系统已结算 {{ total.settled }} Token
      </p>
      <p>{{ days.length }} 天 · {{ gaps.length }} 天需核对 · 待回执 {{ total.pending }} 笔</p>
      <label>
        <input type="checkbox" v-model="only" />
        仅看需核对的日期
      </label>
      <details v-for="d in only ? gaps : days" :key="d.date" class="inset">
        <summary>
          {{ d.date }} · {{ different(d) ? '需核对' : '一致' }} · 请求差
          {{ d.provider.requests - d.requests }} · 输入差 {{ d.provider.input - d.input }} · 输出差
          {{ d.provider.output - d.output }}
        </summary>
        <p>
          供应商 {{ d.provider.requests }} 笔 · 输入 {{ d.provider.input }}（含缓存 {{ d.provider.cached }}）
          · 输出 {{ d.provider.output }}
        </p>
        <p>
          已结算 {{ d.requests }} 笔 · 输入 {{ d.input }} · 输出 {{ d.output }} · 待回执 {{ d.pending }} 笔
        </p>
        <div v-for="r in d.runs" :key="r.run">
          <a v-if="r.task" :href="taskResult(tenant, tenantId, r.task)" target="_blank" rel="noopener">
            查看任务结果 {{ r.task.slice(0, 8) }}
          </a>
          <button v-else :disabled="busy" @click="trial(r.run)">
            {{ trials[r.run] ? '收起' : '查看' }}评测 {{ r.run.slice(0, 8) }}
          </button>
          <p>
            {{
              consumption({ engine, meter_state: r.state, input_units: r.input, output_units: r.output })
            }}
            · {{ duration(r.elapsed) }}
          </p>
          <template v-if="trials[r.run]">
            <p v-if="trials[r.run].result">
              本次评测通过 {{ trials[r.run].result?.passed }} / {{ trials[r.run].result?.rows.length }}
            </p>
            <p v-else>本次暂无评测结果</p>
            <p v-for="a in trials[r.run].result?.rows" :key="a.label">
              {{ a.label }} · {{ a.passed ? '通过' : '未通过' }}
            </p>
          </template>
        </div>
      </details>
    </template>
    <p v-else-if="snapshot">该月暂无用量核对记录</p>
  </details>
</template>
