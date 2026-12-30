<script setup lang="ts">
import type { AnalyticsLink } from './analyticsLink'
import { ref, computed, onMounted, watch, nextTick } from 'vue'
import { can } from './access'
import { api, time } from './api'
import ShopInsight from './ShopInsight.vue'
const p = defineProps<{ path: string; enabled: boolean; focus?: AnalyticsLink }>()
const base = p.path + '/analytics/SCORES'
type Row = {
  id: string
  name?: string
  category?: string
  score?: number
  tier?: string
  status?: string
  orders?: number
  share?: number
}
type Version = { id: string; checked_at: string; revision: number; actor: string }
type Report = {
  mode: string
  history: Version[]
  data?: { zone: string; rows: Row[] }
  requests?: string[]
  id?: string
}
type Receipt = { id: string; reused: boolean; requests: string[] }
const busy = ref(false),
  error = ref(''),
  report = ref<Report>(),
  receipt = ref<Receipt>()
const search = ref(''),
  low = ref(false),
  page = ref(0),
  size = 20
const rows = computed(() => {
  const selected = (report.value?.data?.rows || []).filter(
    (r) => r.id.includes(search.value) || r.name?.includes(search.value),
  )
  return low.value ? selected.sort((a, b) => (a.score ?? 6) - (b.score ?? 6)) : selected
})
watch([low, search], () => (page.value = 0))
async function load(id = '', pull = false) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  receipt.value = undefined
  try {
    const result = pull ? await api<Receipt>(base + '/current', 'POST') : undefined
    if (result) id = result.id
    report.value = await api<Report>(base + (id ? '?id=' + encodeURIComponent(id) : ''))
    receipt.value = result
    page.value = 0
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
const panel = ref<HTMLElement>()
onMounted(async () => {
  const link = p.focus
  await load(link?.report)
  if (!link) return
  search.value = link.item || ''
  await nextTick()
  if (link.item && !error.value)
    page.value = Math.max(0, Math.floor(rows.value.findIndex((r) => r.id === link.item) / size))
  else panel.value?.scrollIntoView({ block: 'start' })
})
</script>
<template>
  <section ref="panel" class="panel" aria-label="全店商品评分">
    <h2>全店商品评分</h2>
    <p>
      {{ report?.mode === 'DEMO' ? '演示数据' : 'TikTok Shop' }} ·
      仅保存读取时的评分。未出分的商品保留在列表中，低分优先时排在末尾。
    </p>
    <button v-if="can('ecom:sync:run')" :disabled="busy || !enabled" @click="load('', true)">
      读取全店评分
    </button>
    <p v-if="error" class="alert">{{ error }}</p>
    <template v-if="report?.data && report.id">
      <label>
        评分快照
        <select
          :value="report.id"
          :disabled="busy"
          @change="load(($event.target as HTMLSelectElement).value)"
        >
          <option v-for="v of report.history" :key="v.id" :value="v.id">
            {{ time(v.checked_at) }} · v{{ v.revision }} · {{ v.actor }}
          </option>
        </select>
      </label>
      <div class="fields">
        <label>
          筛选评分商品或编号
          <input v-model.trim="search" type="search" />
        </label>
        <label>
          <input type="checkbox" v-model="low" />
          低分优先
        </label>
      </div>
      <p>{{ rows.length }} / {{ report.data.rows.length }} 款 · {{ low ? '按评分升序' : '按订单数降序' }}</p>
      <div class="reports">
        <article v-for="r in rows.slice(page * size, (page + 1) * size)" :key="r.id">
          <strong>{{ r.name }} · {{ r.id }}</strong>
          <p>
            {{ r.category }} · {{ r.score == null ? '未出分' : r.score + ' / 5' }} {{ r.tier || r.status }}
          </p>
          <p>
            订单 {{ r.orders ?? '未提供' }} · 占比
            {{ r.share == null ? '未提供' : Number((100 * r.share).toFixed(2)) + '%' }}
          </p>
          <ShopInsight
            :path="base + '/' + r.id + '/insights'"
            :report="report.id"
            :key="report.id + '-' + r.id"
            :enabled="enabled && can('ecom:sync:run')"
            :initial-metric="
              p.focus?.report === report.id && p.focus.item === r.id ? p.focus.metric : undefined
            "
            :initial-revision="
              p.focus?.report === report.id && p.focus.item === r.id ? p.focus.revision : undefined
            "
            :video="false"
          />
        </article>
      </div>
      <template v-if="rows.length > size">
        <button :disabled="page === 0" @click="page--">上一页</button>
        {{ page + 1 }} / {{ Math.ceil(rows.length / size) }}
        <button :disabled="(page + 1) * size >= rows.length" @click="page++">下一页</button>
      </template>
      <details>
        <summary>查看请求记录{{ receipt?.reused ? ' · 数据未变，沿用原版本' : '' }}</summary>
        <p>原版本 {{ report.id }} · {{ report.requests?.join(' / ') }}</p>
        <p v-if="receipt?.reused">本次读取 {{ receipt.requests.join(' / ') }}</p>
      </details>
    </template>
  </section>
</template>
