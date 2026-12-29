<script setup lang="ts">
import { ref } from 'vue'
import { api, money } from './api'

const p = defineProps<{ url: string; tenant: string; currency: string }>()
type Sample = {
  id: string
  start: string
  end: string
  spend: number
  audience: number
  incremental: number
  interval?: { low: number; high: number }
}
type FollowUp = {
  action: string
  zone: string
  message: string
  oldBudget: string
  budget: string
  confirmed?: string
  from?: string
  to?: string
  before?: Sample
  after?: Sample
  spendChange?: number
  beforeContribution?: number
  afterContribution?: number
  contributionChange?: number
}

const results = ref<FollowUp[]>()
const busy = ref(false)
const error = ref('')
async function check() {
  busy.value = true
  error.value = ''
  results.value = undefined
  try {
    results.value = await api<FollowUp[]>(p.url)
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <details>
    <summary>预算调整前后对比</summary>
    <p>
      按原实验关联的审批单查回，从确认次日起观察同样天数。需保持商品与报价、阶段、定价、广告主、活动、来源、分组和归因窗口一致。
    </p>
    <button :disabled="busy" @click="check">{{ busy ? '正在读取…' : '核对审批后变化' }}</button>
    <p v-if="error" role="alert" class="alert">{{ error }}</p>
    <p v-if="results?.length === 0">未找到已确认且可见的关联预算审批单。</p>
    <article v-for="r in results" :key="r.action" class="inset">
      <a :href="'#/' + tenant + '/actions/' + r.action">
        日预算 {{ r.oldBudget }} → {{ r.budget }} {{ currency }} · 查看审批
      </a>
      <p v-if="r.confirmed">{{ r.confirmed }} 确认 · 观察期 {{ r.from }} 至 {{ r.to }} · {{ r.zone }}</p>
      <p>{{ r.message }}</p>
      <template v-for="(m, index) in [r.before, r.after]" :key="index">
        <p v-if="m">
          {{ index ? '后期' : '原实验' }} {{ m.start }} 至 {{ m.end }} · 投放 {{ m.audience }} 人 · 花费
          {{ money(m.spend, currency) }} · 估计新增 {{ m.incremental }} 单
          <span v-if="m.interval">（95% 区间 {{ m.interval.low }} 至 {{ m.interval.high }}）</span>
          <small>实验编号 {{ m.id }}</small>
        </p>
      </template>
      <p v-if="r.spendChange != null">实验花费变化 {{ money(r.spendChange, currency) }}</p>
      <p v-if="r.contributionChange != null">
        预计增量贡献 {{ money(r.beforeContribution ?? null, currency) }} →
        {{ money(r.afterContribution ?? null, currency) }} · 变化 {{ money(r.contributionChange, currency) }}
      </p>
      <small>两期差额仅供观察，无法单独归因于调预算，未计入实际收益。</small>
    </article>
  </details>
</template>
