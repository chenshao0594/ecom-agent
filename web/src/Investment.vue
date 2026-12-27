<script setup lang="ts">
import { money, type Investment } from './api'
defineProps<{ value: Investment }>()
</script>
<template>
  <div class="inset" aria-label="首批投入测算">
    <div class="section-head">
      <h3>首批投入 · {{ value.quantity }} 件</h3>
      <span class="tag">{{ value.status }}</span>
    </div>
    <b>{{ money(value.totalLow, value.currency) }} ～ {{ money(value.totalHigh, value.currency) }}</b>
    <p>
      采购 {{ money(value.purchaseTotal, value.currency) }} · 物流及关税
      {{ money(value.freightLow, value.currency) }} ～ {{ money(value.freightHigh, value.currency) }} ·
      广告预留 {{ money(value.adReserve, value.currency) }}
    </p>
    <small>按整批备货并预留首轮广告费。平台费和售后损失计入贡献利润。</small>
    <p v-if="value.capitalLimit !== null">
      单款资金上限 {{ money(value.capitalLimit, value.budgetCurrency!) }}
    </p>
    <p v-if="value.missing.length" class="alert">首批投入待核实 · {{ value.missing.join('、') }}</p>
  </div>
</template>
