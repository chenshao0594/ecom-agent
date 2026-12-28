<script setup lang="ts">
import { ref, onMounted } from 'vue'
import { api, time, type Strategy } from './api'
const p = defineProps<{ base: string; shop: string; admin: boolean }>()
const url = p.base + '/shops/' + p.shop + '/strategy'
const records = ref<{ strategy: Strategy; actor: string; created_at: string }[]>([])
const form = ref({
  positioning: '',
  exclusions: '',
  maxMoq: '',
  marginFloor: '',
  capital: '',
  currency: 'USD',
})
const error = ref(''),
  busy = ref(false),
  loaded = ref(false)
async function load() {
  records.value = await api(url)
  const latest = records.value[0]?.strategy
  if (latest)
    form.value = {
      positioning: latest.positioning,
      exclusions: latest.exclusions ?? '',
      maxMoq: String(latest.maxMoq ?? ''),
      marginFloor: String(latest.marginFloor ?? ''),
      capital: String(latest.capital ?? ''),
      currency: latest.currency ?? 'USD',
    }
  loaded.value = true
}
async function save() {
  busy.value = true
  error.value = ''
  try {
    const v = form.value
    await api(url, 'PUT', {
      revision: (records.value[0]?.strategy.revision ?? 0) + 1,
      positioning: v.positioning,
      exclusions: v.exclusions,
      maxMoq: v.maxMoq === '' ? null : v.maxMoq,
      marginFloor: v.marginFloor === '' ? null : v.marginFloor,
      capital: v.capital === '' ? null : v.capital,
      currency: v.capital === '' ? null : v.currency,
    })
    await load()
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
onMounted(() => load().catch((e) => (error.value = e.message)))
</script>
<template>
  <section class="panel">
    <div class="section-head">
      <h2>店铺选品策略</h2>
      <small v-if="records.length">
        第 {{ records[0].strategy.revision }} 版 · {{ records[0].actor }} · {{ time(records[0].created_at) }}
      </small>
    </div>
    <p class="alert" role="alert" v-if="error">{{ error }}</p>
    <form v-if="admin && loaded" class="form-stack" @submit.prevent="save">
      <label>
        品牌与目标客户
        <input v-model.trim="form.positioning" maxlength="500" required />
      </label>
      <label>
        排除词（匹配品名、规格和 SKU，逗号分隔）
        <input v-model.trim="form.exclusions" maxlength="500" />
      </label>
      <div class="fields">
        <label>
          可接受起订量上限
          <input type="number" min="1" max="10000000" v-model="form.maxMoq" />
        </label>
        <label>
          保守贡献利润率下限（%）
          <input type="number" min="0" max="100" step=".01" v-model="form.marginFloor" />
        </label>
        <label>
          单款首批投入限额
          <input type="number" min=".000001" step="any" v-model="form.capital" />
        </label>
        <label v-if="form.capital !== ''">
          限额币种
          <input v-model.trim="form.currency" required pattern="[A-Z]{3}" />
        </label>
      </div>
      <small>保存后用于新建的调研任务。限额、利润率或起订量留空可取消该项限制。</small>
      <button :disabled="busy">保存选品策略</button>
    </form>
    <details v-if="records.length" :open="!admin">
      <summary>策略历史</summary>
      <p v-for="{ strategy: s, actor, created_at } of records" :key="s.revision">
        第 {{ s.revision }} 版 · {{ actor }} · {{ time(created_at) }} · {{ s.positioning }} · 排除
        {{ s.exclusions || '无' }} · 起订上限 {{ s.maxMoq ?? '不限' }} · 利润率下限
        {{ s.marginFloor == null ? '不限' : s.marginFloor + '%' }} · 限额 {{ s.capital ?? '不限' }}
        {{ s.currency }}
      </p>
    </details>
    <p v-else-if="!admin && loaded" class="empty">当前店铺尚未设置选品策略。</p>
  </section>
</template>
