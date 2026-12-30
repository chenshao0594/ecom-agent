<script setup lang="ts">
import { taskResult, loginStages } from './metering'
import { ref, watch } from 'vue'
import { actionStates, actionNames } from './actions'
import { can } from './access'
import { api, states, time } from './api'
import { consumption, duration, type Meter } from './metering'
type Row = Meter & {
  step: string
  entity_id?: string
  metric?: string
  target?: string
  task_id?: string
  run_id: string
  started_at?: string
  goal?: string
  owner_login?: string
  browser_seconds?: number
  revision?: number
  outcome?: string
}
const p = defineProps<{
  base: string
  shop?: string
  task?: string
  tenant?: string
  tenantId?: number
  status?: string
  browser?: boolean
  syncEnabled?: boolean
  actionsEnabled?: boolean
}>()
const emit = defineEmits<{ open: [id: string, page: string] }>()
const source = ref('tasks')
const list = ref<Row[]>([]),
  error = ref(''),
  busy = ref(false),
  more = ref(false),
  offset = ref(0)
const steps: Record<string, string> = {
  TRIAL: '模型评测',
  ...actionNames,
  PRODUCTS: '商品表现',
  SKUS: 'SKU 表现',
  SCORES: '全店商品评分',
  VIDEOS: '视频与达人表现',
  LIVES: '官方账号直播表现',
  LIVE_MARKETING: '营销账号直播表现',
  LIVE_AFFILIATE: '联盟达人直播表现',
  LOGIN: '店铺登录',
  FOLLOWUP_OPEN: '建立商品复查',
  FOLLOWUP_UPDATE: '跟进商品复查',
  FOLLOWUP_RESOLVE: '完成商品复查',
  FOLLOWUP_REOPEN: '重开商品复查',
  SYNC: '订单与库存同步',
  SETTLEMENT: '卖家结算',
  RESEARCH: '选品分析',
  BROWSER: '浏览器采集',
  LEGACY: '历史步骤',
}
const outcomes: Record<string, string> = {
  SETTLED: '已计量',
  UNKNOWN: '待回执',
  RELEASED: '已释放',
  ...states,
  ...actionStates,
  SUCCEEDED: '已完成',
  REUSED: '已复用结果',
  STOPPED: '已停止',
  CAPTURED: '已采集',
  EXPIRED: '已过期',
  RETRY: '已重试',
}
const missing = ref(false)
type Report = {
  cost: number
  meter_state: string
  result?: {
    passed: number
    rows: { label: string; products?: string[]; expected: number[]; actual: number[]; passed: boolean }[]
  }
}
const detail = ref<Report>()
const selected = ref('')
let version = 0
async function load(start: number) {
  const v = ++version
  busy.value = true
  error.value = ''
  selected.value = ''
  detail.value = undefined
  const q = new URLSearchParams({ offset: String(start) })
  if (source.value === 'trials' && missing.value) q.set('missing', 'true')
  if (p.shop) q.set('shop', p.shop)
  if (p.task) q.set('task', p.task)
  try {
    const data = await api<{ rows: Row[]; more: boolean }>(
      p.base + '/operations' + (source.value === 'tasks' ? '' : '/' + source.value) + '?' + q,
    )
    if (v !== version) return
    list.value = data.rows
    more.value = data.more
    offset.value = start
  } catch (e) {
    if (v !== version) return
    list.value = []
    more.value = false
    error.value = (e as Error).message
  } finally {
    if (v === version) busy.value = false
  }
}
watch(
  () => [p.base, p.shop, p.task, p.status, source.value, missing.value],
  () => {
    list.value = []
    void load(0)
  },
  { immediate: true },
)
async function open(row: Row) {
  if (row.step === 'TRIAL') {
    const v = ++version
    selected.value = selected.value === row.run_id ? '' : row.run_id
    detail.value = undefined
    error.value = ''
    busy.value = false
    if (!selected.value) return
    try {
      const result = await api<Report>(p.base + '/operations/trials/' + row.run_id)
      if (v === version) detail.value = result
    } catch (e) {
      if (v === version) error.value = (e as Error).message
    }
    return
  }
  if (row.target) return emit('open', row.target, ['analytics', 'logins', 'followups'].includes(source.value) ? 'sync' : source.value)
  if (!row.task_id) return
  if (p.tenant && p.tenantId != null)
    window.open(taskResult(p.tenant, p.tenantId, row.task_id), '_blank', 'noopener')
  else emit('open', row.task_id, 'tasks')
}
</script>
<template>
  <section class="panel operations" aria-label="操作用量">
    <div class="section-head">
      <h2>操作记录与用量</h2>
      <select
        v-if="!task && (!tenant || can('system:usage:configure'))"
        v-model="source"
        aria-label="操作类型"
      >
        <option value="tasks">选品与采集</option>
        <option value="trials" v-if="tenant && can('system:usage:configure')">模型评测</option>
        <option value="logins" v-if="browser && syncEnabled && can('ecom:sync:query')">店铺登录</option>
        <option value="sync" v-if="syncEnabled && can('ecom:sync:query')">订单、库存与结算</option>
        <option
          value="analytics"
          v-if="
            syncEnabled &&
            can('ecom:sync:query') &&
            ['performance', 'creators', 'live'].some((k) => can('ecom:sync:' + k))
          "
        >
          店铺经营报表
        </option>
        <option
          v-if="syncEnabled && can('ecom:sync:query') && can('ecom:sync:performance') && can('ecom:sync:reviews')"
          value="followups"
        >商品问题复查</option>
        <option value="actions" v-if="actionsEnabled && can('ecom:action:query')">审批与执行</option>
      </select>
      <label v-if="source === 'trials'" class="check">
        <input v-model="missing" type="checkbox" />
        仅看待回执
      </label>
      <button :disabled="busy" @click="load(0)">刷新记录</button>
    </div>
    <small>
      每行对应一次实际执行，含重试和人工等待时间。模拟 Token 不计入正式用量。{{
        tenant ? '查看结果需登录对应企业。' : ''
      }}
    </small>
    <p v-if="error" class="alert">{{ error }}</p>
    <p v-else-if="!busy && !list.length" class="empty">暂无执行记录</p>
    <template v-for="r in list" :key="r.run_id">
      <component :is="task ? 'div' : 'button'" class="entry" @click="!task && open(r)">
        <span class="grow">
          <strong>
            {{
              r.entity_id
                ? (r.metric === 'ONRR'
                    ? '差评诊断 '
                    : r.metric === 'RETURNS'
                      ? '售后单查询 '
                      : r.metric === 'NBFR'
                        ? '退货退款诊断 '
                        : r.step === 'VIDEOS'
                          ? '视频看后搜 '
                          : '单品评分 ') + r.entity_id
                : steps[r.step]
            }}
            {{ r.revision != null ? 'v' + r.revision : '' }} ·
            {{ r.goal || '任务 ' + (r.task_id || r.run_id).slice(0, 8) }}
          </strong>
          <small>
            {{ r.started_at ? time(r.started_at) : '时间未记录' }} ·
            {{ r.owner_login ? r.owner_login + ' · ' : '' }}批次 {{ r.run_id.slice(0, 8) }} ·
            {{ (r.step === 'LOGIN' ? loginStages : outcomes)[r.outcome || ''] || '历史记录' }}
          </small>
          <span>
            {{ r.step === 'LEGACY' ? 'Token 未知' : consumption(r) }} ·
            {{
              r.outcome === 'RUNNING'
                ? '执行中'
                : r.target && r.elapsed_ms == null
                  ? '尚未结束'
                  : duration(r.elapsed_ms)
            }}
          </span>
          <small v-if="r.browser_seconds != null">浏览器计量 {{ r.browser_seconds }} 秒</small>
        </span>
        <span v-if="!task" class="tag">
          {{
            source === 'tasks'
              ? '查看任务结果'
              : source === 'sync' || source === 'analytics'
                ? '查看读取结果'
                : source === 'trials'
                  ? selected === r.run_id
                    ? '收起评测'
                    : '查看评测结果'
                  : '查看操作详情'
          }}
          ↗
        </span>
      </component>
      <div
        class="inset"
        v-if="r.step === 'TRIAL' && selected === r.run_id && detail"
        aria-label="本次评测明细"
      >
        <strong>
          {{ r.engine === 'REPLAY' ? '模拟计量' : '正式评测' }} ·
          {{ detail.meter_state === 'UNKNOWN' ? '预留' : '费用' }} {{ detail.cost }} USD
        </strong>
        <small>请求 {{ r.run_id }}</small>
        <template v-if="detail.result">
          <p>本次评测通过 {{ detail.result.passed }} / {{ detail.result.rows.length }}</p>
          <p v-for="a in detail.result.rows" :key="a.label" :class="{ alert: !a.passed }">
            {{ a.label }} · 预期 {{ a.expected.map((i) => a.products?.[i - 1] || i).join(' → ') }} · 实际
            {{ a.actual.map((i) => a.products?.[i - 1] || i).join(' → ') || '无有效答案' }}
          </p>
        </template>
        <p v-else>
          {{
            detail.meter_state === 'RELEASED'
              ? '未调用模型，预算已释放'
              : detail.meter_state === 'SETTLED'
                ? '已按账单补记用量，暂无评测结果'
                : '回执待核对，暂不重复发起'
          }}
        </p>
      </div>
    </template>
    <div v-if="more || offset" class="actions">
      <button :disabled="busy || !offset" @click="load(offset - 20)">上一页</button>
      <span>第 {{ offset / 20 + 1 }} 页</span>
      <button :disabled="busy || !more" @click="load(offset + 20)">下一页</button>
    </div>
  </section>
</template>
<style scoped>
select {
  width: auto;
  max-width: 100%;
}
.section-head {
  flex-wrap: wrap;
}
.entry {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  width: 100%;
  padding: 14px 0;
  text-align: left;
  white-space: normal;
  border: 0;
  border-radius: 0;
  border-bottom: 1px solid var(--line, #dde5eb);
  background: transparent;
  font-weight: 400;
  color: inherit;
}
button.entry:hover {
  background: #eff8f6;
}
.entry .grow {
  flex: 1 1 260px;
  min-width: 0;
  overflow-wrap: anywhere;
}
.entry small {
  display: block;
  margin: 4px 0;
}
</style>
