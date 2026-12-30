<script setup lang="ts">
import { computed, ref } from 'vue'
import { time } from './api'

type Entry = {
  id: string
  order: string
  status: string
  type: string
  reason?: string
  updated: number
}
export type ReturnData = {
  source: { revision: number; issues: number; unmatched: number; orders: string[] }
  entries: Entry[]
}
const p = defineProps<{ snapshot: ReturnData }>()
const emit = defineEmits<{ origin: [revision: number] }>()
const search = ref('')
const filter = ref('')
const page = ref(0)
const labels: Record<string, string> = {
  RETURN_OR_REFUND_REQUEST_PENDING: '待处理',
  RETURN_OR_REFUND_REQUEST_SUCCESS: '已批准，待完成退款',
  RETURN_OR_REFUND_REQUEST_COMPLETE: '已完成退款',
  RETURN_OR_REFUND_REQUEST_CANCEL: '申请已取消',
  REFUND_OR_RETURN_REQUEST_REJECT: '申请已拒绝',
  AWAITING_BUYER_SHIP: '等待买家寄回',
  REJECT_RECEIVE_PACKAGE: '退货包裹已拒收',
  REPLACEMENT_REQUEST_PENDING: '换货待处理',
  REPLACEMENT_REQUEST_REJECT: '换货申请已拒绝',
  REPLACEMENT_REQUEST_REFUND_SUCCESS: '缺货转退款',
  REPLACEMENT_REQUEST_CANCEL: '换货申请已取消',
  REPLACEMENT_REQUEST_COMPLETE: '换货申请已批准',
  BUYER_SHIPPED_ITEM: '买家已发货',
  AWAITING_BUYER_RESPONSE: '等待买家回应',
}
const statuses = computed(() => [...new Set(p.snapshot.entries.map((r) => r.status))])
const missing = computed(() => {
  const found = new Set(p.snapshot.entries.map((r) => r.order))
  return p.snapshot.source.orders.filter((order) => !found.has(order))
})
const rows = computed(() =>
  p.snapshot.entries.filter((r) => (!filter.value || r.status === filter.value) &&
    (!search.value || [r.order, r.id, r.reason].some((v) => v?.includes(search.value))))
)
</script>
<template>
  <section aria-label="订单售后单">
    <strong>查询 {{ snapshot.source.orders.length }} 笔订单 · 返回 {{ snapshot.entries.length }} 张售后单</strong>
    <p>
      原诊断 {{ snapshot.source.issues }} 条，跳过未匹配 {{ snapshot.source.unmatched }} 条。
      售后单按订单查询，可能涉及同单其他商品。此处不计入销售退款或结算金额。
    </p>
    <button @click="emit('origin', snapshot.source.revision)">查看退货退款诊断 v{{ snapshot.source.revision }}</button>
    <p v-if="missing.length">未查到售后单的订单 {{ missing.join('、') }}，请核对授权和平台可查询范围。</p>
    <template v-if="snapshot.entries.length">
      <div class="actions">
        <label>售后单筛选<input type="search" v-model.trim="search" placeholder="订单、售后单或原因" @input="page = 0" /></label>
        <select v-model="filter" aria-label="售后单状态" @change="page = 0">
          <option value="">全部状态</option>
          <option v-for="code in statuses" :key="code" :value="code">{{ labels[code] || code }}</option>
        </select>
      </div>
      <p v-if="!rows.length">没有符合条件的售后单</p>
      <div v-for="r in rows.slice(page * 20, page * 20 + 20)" :key="r.id" class="inset">
        <strong>{{ labels[r.status] || r.status }} · 售后单 {{ r.id }}</strong>
        <p>订单 {{ r.order }} · {{ r.type }} · {{ r.reason || '未提供原因' }}</p>
        <small>平台状态 {{ r.status }} · 更新于 {{ time(new Date(r.updated * 1000).toISOString()) }}</small>
      </div>
      <div v-if="rows.length > 20" class="actions">
        <button @click="page--" :disabled="!page">上一页</button>
        {{ page + 1 }} / {{ Math.ceil(rows.length / 20) }}
        <button @click="page++" :disabled="(page + 1) * 20 >= rows.length">下一页</button>
      </div>
    </template>
  </section>
</template>
