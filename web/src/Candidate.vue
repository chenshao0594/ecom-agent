<script setup lang="ts">
import { can } from './access'
import { FileText, Quote } from 'lucide-vue-next'
import Investment from './Investment.vue'
import { money, type Item } from './api'
defineProps<{ item: Item; base: string }>()
const costs: Record<string, string> = {
  price: '预计售价',
  purchase: '采购报价',
  freight_low: '物流及关税下限',
  freight_high: '物流及关税上限',
  fees: '平台及支付费用',
  after_sale: '售后损失',
  ad: '预计广告费',
  target: '目标贡献利润',
}
</script>
<template>
  <article class="candidate">
    <div class="section-head">
      <div>
        <small>{{ item.candidate.sku }} · {{ item.candidate.spec }}</small>
        <h3>{{ item.candidate.name }}</h3>
      </div>
      <span class="tag">{{ item.candidate.forecast.currency }} · 选品预测</span>
    </div>
    <p>{{ item.reason }}</p>
    <div class="figures">
      <div>
        <small>每单贡献利润</small>
        <b>
          {{ money(item.candidate.forecast.profitLow, item.candidate.forecast.currency) }}
          <template v-if="item.candidate.forecast.profitLow !== item.candidate.forecast.profitHigh">
            ~ {{ money(item.candidate.forecast.profitHigh, item.candidate.forecast.currency) }}
          </template>
        </b>
      </div>
      <div>
        <small>保守广告费上限 / 单</small>
        <b v-if="item.candidate.forecast.maxAd !== null && item.candidate.forecast.maxAd < 0">目标利润未达</b>
        <b v-else>{{ money(item.candidate.forecast.maxAd, item.candidate.forecast.currency) }}</b>
      </div>
      <div>
        <small>盈亏平衡广告费 / 单</small>
        <b>{{ money(item.candidate.forecast.breakEvenAd, item.candidate.forecast.currency) }}</b>
      </div>
    </div>
    <p v-if="item.candidate.forecast.marginLow != null || item.candidate.forecast.marginHigh != null">
      预计贡献利润率（含广告费） · {{ item.candidate.forecast.marginLow ?? '待补' }}% ～
      {{ item.candidate.forecast.marginHigh ?? '待补' }}%
    </p>
    <Investment v-if="item.candidate.investment" :value="item.candidate.investment" />
    <p class="alert" v-if="item.candidate.forecast.missing.length">
      待核实费用 · {{ item.candidate.forecast.missing.join('、') }}
    </p>
    <details>
      <summary>查看成本与证据（{{ item.candidate.evidence.length }} 条）</summary>
      <div class="cost-grid">
        <span v-for="(label, key) in costs" :key="key">
          {{ label }}
          <b>
            {{ item.candidate.quote[key] || '待补' }}
            {{ key === 'purchase' ? item.candidate.quote.purchase_currency : item.candidate.quote.currency }}
          </b>
        </span>
      </div>
      <p>
        预计到岸成本 {{ money(item.candidate.forecast.landedLow, item.candidate.forecast.currency) }} ～
        {{ money(item.candidate.forecast.landedHigh, item.candidate.forecast.currency) }} · 起订
        {{ item.candidate.quote.moq }} 件 · 报价有效至 {{ item.candidate.quote.valid_until }}
      </p>
      <p v-if="item.candidate.quote.currency !== item.candidate.quote.purchase_currency">
        换算汇率 {{ item.candidate.quote.fx_rate || '待补' }} · 汇率日期
        {{ item.candidate.quote.fx_date || '待补' }}
      </p>
      <a v-if="can('ecom:material:download')" :href="base + '/materials/' + item.quoteBatch + '/file'">
        <FileText :size="15" />
        原始供应商报价 · 第 {{ item.candidate.line }} 行
      </a>
      <blockquote v-for="(r, i) in item.candidate.evidence" :key="i">
        <b>
          <Quote :size="14" />
          {{ r.source }}
        </b>
        <small>{{ r.collectedOn }} · {{ r.sample }} 条样本</small>
        <p>需求 · {{ r.demand }}</p>
        <p>竞品 · {{ r.competitor }}</p>
        <p>差评 · {{ r.complaint }}</p>
        <a v-if="r.batch && can('ecom:material:download')" :href="base + '/materials/' + r.batch + '/file'">
          查看原始资料 · 第 {{ r.line }} 行
        </a>
        <a
          v-else-if="r.source.startsWith('https://')"
          :href="r.source"
          target="_blank"
          rel="noopener noreferrer"
        >
          打开原始资料页
        </a>
      </blockquote>
    </details>
  </article>
</template>
