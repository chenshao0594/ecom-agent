<script setup lang="ts">
import { ref, computed } from 'vue'
import { api, money, time, shopDay, stages, type Product, type Shop } from './api'
const p = defineProps<{ base: string; item: Product; shop: Shop; writable: boolean }>()
const emit = defineEmits<{ changed: [] }>()
const current = computed(() => p.item.stages[0])
const editing = ref(false),
  error = ref(''),
  busy = ref(false)
const stage = ref('SELECT'),
  goal = ref(''),
  constraints = ref(''),
  budget = ref(''),
  currency = ref(''),
  reviewOn = ref(''),
  revision = ref(1)
function edit() {
  const h = current.value
  revision.value = (h?.revision ?? 0) + 1
  stage.value = h?.stage ?? 'SELECT'
  goal.value = h?.goal ?? ''
  constraints.value = h?.constraints_note ?? ''
  budget.value = String(h?.budget ?? '')
  currency.value = h?.currency ?? p.item.candidate.candidate.forecast.currency
  reviewOn.value = shopDay(p.shop.time_zone, 14)
  editing.value = true
}
async function save() {
  busy.value = true
  error.value = ''
  try {
    await api(p.base + '/shops/' + p.shop.id + '/products/' + p.item.id + '/stage', 'PUT', {
      revision: revision.value,
      stage: stage.value,
      goal: goal.value,
      constraints: constraints.value,
      budget: budget.value,
      currency: currency.value,
      reviewOn: reviewOn.value,
    })
    editing.value = false
    emit('changed')
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
</script>
<template>
  <section class="panel">
    <div class="section-head">
      <h2>商品经营阶段</h2>
      <button v-if="writable && !editing" @click="edit">
        {{ current ? '更新经营阶段' : '建立阶段计划' }}
      </button>
    </div>
    <p v-if="error" class="alert" role="alert">{{ error }}</p>
    <template v-if="current">
      <p>
        <strong>{{ stages[current.stage] }}</strong>
        · {{ current.goal }}
      </p>
      <p>
        阶段预算 {{ money(current.budget, current.currency) }} · {{ current.review_on }} 复查
        <span class="tag" v-if="current.review_on <= shopDay(shop.time_zone)">待复查</span>
      </p>
      <p v-if="current.constraints_note">{{ current.constraints_note }}</p>
      <details>
        <summary>查看 {{ item.stages.length }} 次阶段记录</summary>
        <p v-for="h of item.stages" :key="h.revision">
          {{ time(h.created_at) }} · {{ h.actor }} · {{ stages[h.stage] }} · {{ h.goal }} ·
          {{ money(h.budget, h.currency) }} · {{ h.constraints_note }} · {{ h.review_on }} 复查
        </p>
      </details>
    </template>
    <form v-if="editing" @submit.prevent="save" class="form-stack">
      <div class="fields">
        <label>
          当前阶段
          <select v-model="stage">
            <option v-for="(name, k) in stages" :key="k" :value="k">{{ name }}</option>
          </select>
        </label>
        <label>
          阶段预算
          <input v-model="budget" type="number" min="0" step="any" required />
        </label>
        <label>
          阶段币种
          <input v-model.trim="currency" pattern="[A-Z]{3}" required />
        </label>
        <label>
          阶段复查日
          <input type="date" v-model="reviewOn" required />
        </label>
      </div>
      <label>
        本阶段经营目标
        <input v-model.trim="goal" maxlength="500" required />
      </label>
      <label>
        供应及投放限制
        <input v-model.trim="constraints" maxlength="500" />
      </label>
      <div class="actions">
        <button class="primary" :disabled="busy">保存阶段计划</button>
        <button type="button" @click="editing = false">取消</button>
      </div>
    </form>
  </section>
</template>
