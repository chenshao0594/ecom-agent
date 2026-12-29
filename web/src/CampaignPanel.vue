<script setup lang="ts">
import { computed, nextTick, onMounted, ref } from 'vue'
import { api, time } from './api'
import { can } from './access'
const props = defineProps<{ path: string; enabled: boolean; focus: boolean }>()
type Metrics = { spend: number; impressions: number; clicks: number; ctr?: number; cpc?: number }
type Report = {
  history: {
    id: string
    advertiser: string
    report_day: string
    revision: number
    actor: string
    checked_at: string
  }[]
  owner?: string
  error?: string
  id?: string
  requests?: string[]
  payload?: { zone: string; currency: string; campaigns: Record<string, Metrics> }
}
const data = ref<Report>(),
  busy = ref(false),
  error = ref(''),
  day = ref('')
const selected = computed(() => data.value?.history.find((h) => h.id === data.value?.id))
async function read(id = '', action?: 'pull' | 'switch') {
  busy.value = true
  error.value = ''
  try {
    if (action === 'pull')
      id = (await api<{ id: string }>(props.path + (day.value ? '?day=' + day.value : ''), 'POST')).id
    if (action === 'switch') await api(props.path + '?enabled=' + !data.value?.owner, 'PUT')
    data.value = await api<Report>(props.path + (id ? '?id=' + encodeURIComponent(id) : ''))
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
const panel = ref<HTMLElement>()
onMounted(async () => {
  await read()
  await nextTick()
  if (props.focus) panel.value?.scrollIntoView({ block: 'start' })
})
</script>
<template>
  <section ref="panel" class="panel campaign" aria-label="广告活动日报">
    <h2>广告活动日报</h2>
    <p>
      按广告主时区读取完整自然日。留空取昨日，定时开启后每 6
      小时复核昨日。仅展示广告平台口径，不推断增量成交或更改预算。
    </p>
    <p v-if="data?.owner">定时读取中 · {{ data.owner }}</p>
    <p v-if="data?.error" class="alert">{{ data.error }}</p>
    <div class="actions">
      <template v-if="can('ecom:sync:run') && enabled">
        <label>
          广告日期
          <input type="date" v-model="day" />
        </label>
        <button :disabled="busy" @click="read('', 'pull')">读取广告日报</button>
        <button :disabled="busy || !data" @click="read('', 'switch')">
          {{ data?.owner ? '关闭' : '开启' }}定时读取
        </button>
      </template>
      <button :disabled="busy" @click="read()">刷新记录</button>
    </div>
    <p role="alert" v-if="error" class="alert">{{ error }}</p>
    <template v-if="data?.payload">
      <select
        v-if="data.history.length"
        aria-label="广告日报历史"
        :disabled="busy"
        :value="data.id"
        @change="read(($event.target as HTMLSelectElement).value)"
      >
        <option v-for="h in data.history" :key="h.id" :value="h.id">
          {{ h.report_day }} · {{ h.advertiser }} · 第 {{ h.revision }} 版
        </option>
      </select>
      <p>
        {{ data.payload.zone }} · {{ data.payload.currency }}
        <template v-if="selected">· {{ selected.actor }} 于 {{ time(selected.checked_at) }} 读取</template>
      </p>
      <div class="reports" v-if="Object.keys(data.payload.campaigns).length">
        <article v-for="(m, id) in data.payload.campaigns" :key="id">
          <strong>活动 {{ id }} · 花费 {{ m.spend }} {{ data.payload.currency }}</strong>
          <p>
            展示 {{ m.impressions }} · 点击 {{ m.clicks }} · 点击率 {{ m.ctr == null ? '—' : m.ctr + '%' }} ·
            每次点击成本 {{ m.cpc ?? '—' }}
          </p>
        </article>
      </div>
      <p v-else>该日无活动明细</p>
      <details>
        <summary>平台请求记录</summary>
        <p v-for="(r, i) in data.requests" :key="i">{{ r }}</p>
      </details>
    </template>
    <p v-else-if="!busy && !error">尚未读取广告日报</p>
  </section>
</template>
<style scoped>
.campaign {
  overflow-wrap: anywhere;
}
.actions {
  flex-wrap: wrap;
  margin-bottom: 14px;
}
select {
  max-width: 100%;
}
.reports {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 330px), 1fr));
  gap: 12px;
}
article {
  padding: 14px;
  background: var(--surface-soft, #f5f8fa);
  border-radius: 8px;
}
details {
  margin-top: 12px;
}
summary {
  cursor: pointer;
}
</style>
