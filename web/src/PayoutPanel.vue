<script setup lang="ts">
import { ref, onMounted, computed, nextTick } from 'vue'
import { api, time, type Material } from './api'
import { can } from './access'
const p = defineProps<{
  path: string
  initial?: string
  base: string
  materials: Material[]
  enabled: boolean
}>()
type Side = {
  amount?: number
  currency: string
  refs: { id: string; document?: string; date: string; line: number; amount: number }[]
}
type Line = { outcome: string; difference?: number; statement: Side; bank: Side }
type Review = {
  payout_id: string
  state: 'OPEN' | 'REVIEWED'
  revision: number
  actor: string
  created_at: string
  note: string
}
type Detail = {
  id?: string
  reviews?: Review[]
  history: { id: string; statement_book: string; bank_book: string; actor: string; created_at: string }[]
  report?: { start: string; end: string; lines: Record<string, Line>; exceptions: number }
}
const selected = ref<Detail>(),
  error = ref(''),
  busy = ref(false),
  statement = ref(''),
  bank = ref(''),
  only = ref(false)
const choices = (kind: string) => p.materials.filter((m) => m.kind === kind)
const origin = computed(() => selected.value?.history.find((h) => h.id === selected.value?.id))
const panel = ref<HTMLElement>()
const notes = ref(new Map<string, string>())
const reviews = computed(() => {
  const index = new Map<string, Review[]>()
  for (const r of selected.value?.reviews || []) {
    if (!index.has(r.payout_id)) index.set(r.payout_id, [])
    index.get(r.payout_id)!.push(r)
  }
  return index
})
const done = (id: string) => reviews.value.get(id)?.[0]?.state === 'REVIEWED'
const pending = computed(
  () =>
    Object.entries(selected.value?.report?.lines || {}).filter(([id, r]) => r.outcome !== '一致' && !done(id))
      .length,
)
async function load(id = '', create = false, payout?: string) {
  busy.value = true
  error.value = ''
  try {
    if (payout)
      await api(p.path + '/' + encodeURIComponent(id) + '/review', 'PUT', {
        payout,
        revision: reviews.value.get(payout)?.[0]?.revision ?? 0,
        reviewed: !done(payout),
        note: notes.value.get(payout)?.trim(),
      })
    if (create)
      id = (
        await api<{ id: string }>(p.path, 'POST', { statementBook: statement.value, bankBook: bank.value })
      ).id
    selected.value = await api<Detail>(p.path + (id ? '?id=' + encodeURIComponent(id) : ''))
    if (payout) notes.value.delete(payout)
    else notes.value.clear()
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
onMounted(async () => {
  await load(p.initial)
  await nextTick()
  if (p.initial) panel.value?.scrollIntoView({ block: 'start' })
})
</script>
<template>
  <section ref="panel" class="panel payouts" aria-label="账期与银行到账">
    <h2>账期与银行到账</h2>
    <p>
      先在企业资料导入同一账期的打款明细与脱敏到账记录。按打款编号汇总分笔到账，差额为银行减平台。请人工核对两份文件是否完整。
    </p>
    <div v-if="enabled" class="fields">
      <label>
        平台打款明细
        <select v-model="statement">
          <option value="">请选择</option>
          <option v-for="m in choices('PAYOUT_BOOK')" :key="m.id" :value="m.id">{{ m.filename }}</option>
        </select>
      </label>
      <label>
        银行到账明细
        <select v-model="bank">
          <option value="">请选择</option>
          <option v-for="m in choices('BANK_BOOK')" :key="m.id" :value="m.id">{{ m.filename }}</option>
        </select>
      </label>
      <button :disabled="busy || !bank || !statement" @click="load('', true)">核对到账</button>
    </div>
    <p v-if="error" class="alert">
      {{ error }}
      <button :disabled="busy" @click="load(selected?.id)">刷新核对结果</button>
    </p>
    <template v-if="selected?.report && origin">
      <div class="actions">
        <select
          aria-label="到账核对历史"
          :value="selected.id"
          :disabled="busy"
          @change="load(($event.target as HTMLSelectElement).value)"
        >
          <option v-for="h in selected.history" :key="h.id" :value="h.id">
            {{ time(h.created_at) }} · {{ h.actor }}
          </option>
        </select>
        <template v-if="can('ecom:material:download')">
          <a :href="base + '/materials/' + origin.statement_book + '/file'">打款原件</a>
          <a :href="base + '/materials/' + origin.bank_book + '/file'">到账原件</a>
        </template>
      </div>
      <p>
        {{ selected.report.start }} 至 {{ selected.report.end }} ·
        {{ Object.keys(selected.report.lines).length }} 组 · 原始差异 {{ selected.report.exceptions }} 组 ·
        {{ pending }} 组待核
      </p>
      <label>
        <input type="checkbox" v-model="only" />
        仅列待核
      </label>
      <template v-for="(r, id) in selected.report.lines" :key="id">
        <details v-if="!only || (r.outcome !== '一致' && !done(id))">
          <summary>
            {{ id }} · {{ r.outcome }} {{ done(id) ? '（已复核）' : '' }} · 平台
            {{ r.statement.amount ?? '—' }} {{ r.statement.currency }} · 到账 {{ r.bank.amount ?? '—' }}
            {{ r.bank.currency }}
            <span v-if="r.difference != null">· 差额 {{ r.difference }} {{ r.bank.currency }}</span>
          </summary>
          <p v-for="f in r.statement.refs" :key="'p' + f.id">
            账单 {{ f.document }} · 交易 {{ f.id }} · {{ f.date }} · {{ f.amount }} · 第 {{ f.line }} 行
          </p>
          <p v-for="f in r.bank.refs" :key="'b' + f.id">
            到账 {{ f.id }} · {{ f.date }} · {{ f.amount }} · 第 {{ f.line }} 行
          </p>
          <p v-for="v in reviews.get(id)" :key="v.revision">
            {{ v.state === 'REVIEWED' ? '已复核' : '重新打开' }} · {{ v.actor }} · {{ time(v.created_at) }} ·
            {{ v.note }}
          </p>
          <form
            v-if="r.outcome !== '一致' && enabled && can('ecom:sync:review')"
            class="fields"
            @submit.prevent="load(selected?.id, false, id)"
          >
            <label>
              到账复核依据
              <input
                maxlength="500"
                required
                :value="notes.get(id) ?? ''"
                :disabled="busy"
                @input="notes.set(id, ($event.target as HTMLInputElement).value)"
              />
            </label>
            <button :disabled="busy || !notes.get(id)?.trim()">
              {{ done(id) ? '重新打开差异' : '标记已复核' }}
            </button>
          </form>
        </details>
      </template>
    </template>
  </section>
</template>
<style scoped>
.payouts {
  overflow-wrap: anywhere;
}
.actions {
  flex-wrap: wrap;
  margin-top: 12px;
}
select {
  max-width: 100%;
}
details {
  padding: 10px 0;
}
summary {
  cursor: pointer;
}
</style>
