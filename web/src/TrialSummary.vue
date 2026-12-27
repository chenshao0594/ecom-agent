<script setup lang="ts">
import { money, type Tracking } from './api'
defineProps<{ tracking: Tracking }>()
</script>
<template>
  <div class="trial-stats">
    <div>
      <small>实际广告费 / 预算</small>
      <strong>
        {{ money(tracking.spent, tracking.currency) }} / {{ money(tracking.budget, tracking.currency) }}
      </strong>
    </div>
    <div>
      <small>剩余广告预算</small>
      <strong>{{ money(tracking.remaining, tracking.currency) }}</strong>
    </div>
    <div>
      <small>实际 / 目标每件利润</small>
      <strong>
        {{ money(tracking.perUnitProfit, tracking.currency) }} /
        {{ money(tracking.targetProfit, tracking.currency) }}
      </strong>
    </div>
  </div>
  <p v-if="tracking.alerts.length" class="trial-warning">{{ tracking.alerts.join('；') }}</p>
</template>
