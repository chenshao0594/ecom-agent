<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { api, time } from './api'
import { can } from './access'

type Limit = {
  revision: number
  global_limit: number
  tenant_limit: number
  actor: string
  created_at: string
}
type Tenant = {
  id: string
  name: string
  research: number
  trials: number
  queued: number
  wait_seconds: number
}
const endpoint = '/api/platform/usage/capacity'
const state = ref<{ history: Limit[]; tenants: Tenant[] }>()
const current = computed(() => state.value?.history[0])
const active = computed(() => state.value?.tenants.reduce((n, t) => n + t.research + t.trials, 0) ?? 0)
const queued = computed(() => state.value?.tenants.reduce((n, t) => n + t.queued, 0) ?? 0)
const busy = ref(false),
  error = ref(''),
  total = ref(0),
  perTenant = ref(0)
const valid = computed(
  () =>
    Number.isInteger(total.value) &&
    Number.isInteger(perTenant.value) &&
    perTenant.value >= 1 &&
    total.value >= perTenant.value &&
    total.value <= 64,
)
const changed = computed(
  () =>
    current.value &&
    (current.value.global_limit !== total.value || current.value.tenant_limit !== perTenant.value),
)

async function refresh(save = false) {
  if (busy.value) return
  if (
    save &&
    (!valid.value || !changed.value || !window.confirm('调整全平台选品和评测并发名额？在途调用将继续完成。'))
  )
    return
  busy.value = true
  error.value = ''
  try {
    if (save)
      await api(endpoint, 'PUT', {
        revision: current.value?.revision,
        globalLimit: total.value,
        tenantLimit: perTenant.value,
      })
    state.value = await api(endpoint)
    total.value = current.value!.global_limit
    perTenant.value = current.value!.tenant_limit
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
onMounted(() => refresh())
</script>
<template>
  <section aria-label="模型并发" class="inset">
    <div class="actions">
      <strong>模型并发</strong>
      <span class="tag" v-if="current">
        占用 {{ active }} / {{ current.global_limit }} · 单企业上限 {{ current.tenant_limit }} · 排队
        {{ queued }}
      </span>
      <button :disabled="busy" @click="refresh()">刷新容量</button>
    </div>
    <p v-if="error" class="alert">{{ error }}</p>
    <template v-if="current && state">
      <p v-if="active >= current.global_limit" class="alert">
        全局名额已满，新增选品将排队，评测请稍后再试。
      </p>
      <p v-for="t in state.tenants" :key="t.id" :class="{ alert: t.wait_seconds >= 60 }">
        {{ t.name }} · 选品 {{ t.research }} · 评测 {{ t.trials }} · 等待 {{ t.queued }} 项
        <template v-if="t.queued">
          · 最久 {{ t.wait_seconds }} 秒{{ t.wait_seconds >= 60 ? '，请检查模型响应时间和限额' : '' }}
        </template>
        <template v-if="t.research + t.trials >= current.tenant_limit">· 企业名额已满</template>
      </p>
      <details v-if="can('system:usage:configure')">
        <summary>调整模型并发 · v{{ current.revision }}</summary>
        <p>
          部署模型与模拟计量共用名额。规则选品和浏览器独立运行。调低后等待在途调用完成，调整不改变预算或套餐额度。
        </p>
        <form class="fields" @submit.prevent="refresh(true)">
          <label>
            全局名额
            <input type="number" required min="1" max="64" :disabled="busy" v-model.number="total" />
          </label>
          <label>
            单企业名额
            <input type="number" required min="1" :max="total" :disabled="busy" v-model.number="perTenant" />
          </label>
          <button :disabled="busy || !valid || !changed">保存并发上限</button>
        </form>
        <small v-if="!valid" class="alert">单企业名额不能超过全局，全局可设置 1 至 64 个名额。</small>
        <p v-for="h in state.history" :key="h.revision">
          v{{ h.revision }} · 全局 {{ h.global_limit }} · 单企业 {{ h.tenant_limit }} · {{ h.actor }} ·
          {{ time(h.created_at) }}
        </p>
      </details>
    </template>
  </section>
</template>
