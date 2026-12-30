<script setup lang="ts">
import { computed, ref } from 'vue'
import { api, money, time } from './api'

const p = defineProps<{
  base: string
  experiment: string
  url: string
  exposed: number
  holdout: number
  writable: boolean
}>()
type Group = {
  audience: number
  orders: number
  refunds: number
  sales: number
  directCosts: number
  allocatedAds: number
  beforeAds: number
}
type Order = {
  order: string
  exposed: boolean
  day: string
  material: string
  line: number
  refunded: boolean
  sales: number
  directCosts: number
  allocatedAds: number
}
type Report = {
  rosterDigest?: string
  currency: string
  zone: string
  demo: boolean
  exposed: Group
  holdout: Group
  scaledControl: number
  spend: number
  spendDifference: number
  estimatedContribution: number
  uncertain: boolean
  orders: Order[]
  daily: { day: string; id: string; revision: number; spend: number }[]
}
const testOrders = ref(''),
  controlOrders = ref(''),
  certified = ref(false)
type Preview = { report: Report; digest: string; revision: number }
type Archive = {
  current: boolean
  report: Report | null
  revision: number
  latest: number
  actor: string
  checkedAt: string
}
const pending = ref<Preview>()
const saved = ref<Archive>()
const report = computed(() => pending.value?.report || saved.value?.report)
const busy = ref(false),
  error = ref('')
const groups = { exposed: '投放组', holdout: '对照组' }
const split = (s: string) =>
  s
    .split(/\r?\n/)
    .map((v) => v.trim())
    .filter(Boolean)
const roster = ref(''),
  filename = ref('')
const template =
  'data:text/csv;charset=utf-8,' +
  encodeURIComponent(
    'experiment_id,participant_key,group,order_id\n' +
      p.experiment +
      ',anon_1,EXPOSED,order_1\n' +
      p.experiment +
      ',anon_2,HOLDOUT,\n',
  )
function manual() {
  unbind()
  edit()
}
function unbind() {
  roster.value = ''
  filename.value = ''
}
async function pick(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  if (!file || busy.value) return
  input.value = ''
  edit()
  busy.value = true
  try {
    if (!file.size || file.size > 500000) throw new Error('分组表请使用非空、500 KB 以内的 CSV')
    const text = new TextDecoder('utf-8', { fatal: true }).decode(await file.arrayBuffer())
    if (!text.trim()) throw new Error('分组表内容为空')
    roster.value = text
    filename.value = file.name
  } catch (e) {
    error.value = e instanceof TypeError ? '分组表请使用 UTF-8 编码' : (e as Error).message
  } finally {
    busy.value = false
  }
}
const assignment = () =>
  roster.value
    ? { exposed: [], holdout: [], certified: certified.value, roster: roster.value }
    : {
        exposed: split(testOrders.value),
        holdout: split(controlOrders.value),
        certified: certified.value,
      }
function clear() {
  pending.value = undefined
  saved.value = undefined
  error.value = ''
}
function edit() {
  certified.value = false
  clear()
}
function restore() {
  const orders = saved.value?.report?.orders
  if (!orders) return
  unbind()
  testOrders.value = orders
    .filter((o) => o.exposed)
    .map((o) => o.order)
    .join('\n')
  controlOrders.value = orders
    .filter((o) => !o.exposed)
    .map((o) => o.order)
    .join('\n')
  edit()
}
async function run(kind: 'preview' | 'history' | 'save', revision?: number) {
  if (busy.value) return
  const current = pending.value
  clear()
  busy.value = true
  try {
    if (kind === 'preview') {
      pending.value = await api<Preview>(p.url + '/preview', 'POST', assignment())
    } else if (kind === 'save' && current) {
      saved.value = await api<Archive>(p.url, 'POST', {
        input: assignment(),
        digest: current.digest,
        revision: current.revision,
      })
      if (roster.value) {
        unbind()
        certified.value = false
        testOrders.value = ''
        controlOrders.value = ''
      }
    } else {
      saved.value = await api<Archive>(p.url + (revision ? '?revision=' + revision : ''))
    }
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
</script>
<template>
  <details class="inset">
    <summary>按销售台账复算实验贡献</summary>
    <p>
      先导入含件数和退款标记的销售台账，读齐实验期间的 TikTok Shop
      广告日报。按原分组每行填写一个订单号，两组合计最多 500 笔，无需客户资料。
    </p>
    <details>
      <summary>从匿名分组表核对</summary>
      <p>
        实验编号 {{ experiment }}。每位成员一行，组别用 EXPOSED 或
        HOLDOUT。未下单的订单号留空。请使用实验内唯一的匿名编号，勿上传买家个人信息。
      </p>
      <a :href="template" download="experiment.csv">下载本实验分组表模板</a>
      <p>
        按实际分组替换模板示例。服务器核对人数、订单数和重复成员，只保留分组摘要及订单依据。分组随机性仍需人工核实。
      </p>
      <label v-if="!roster">
        匿名分组 CSV
        <input type="file" accept=".csv" :disabled="busy" @change="pick" />
      </label>
    </details>
    <p v-if="roster">
      {{ filename }} · 本次使用分组表
      <button :disabled="busy" @click="manual">改为手填</button>
    </p>
    <div v-else class="fields">
      <label>
        投放组订单号（{{ exposed }} 笔）
        <textarea v-model="testOrders" :disabled="busy" maxlength="81000" rows="3" @input="edit" />
      </label>
      <label>
        对照组订单号（{{ holdout }} 笔）
        <textarea v-model="controlOrders" :disabled="busy" maxlength="81000" rows="3" @input="edit" />
      </label>
    </div>
    <label class="check">
      <input type="checkbox" v-model="certified" :disabled="busy" @change="clear" />
      已核对随机分组和完整订单名单，每人一单一件，期间活动只服务本实验
    </label>
    <button :disabled="busy || !certified" @click="run('preview')">核对订单并复算</button>
    <button :disabled="busy" @click="run('history')">查看最新复算记录</button>
    <p v-if="saved && !saved.report">尚未保存复算记录。</p>
    <template v-if="saved?.report">
      <p>
        已保存 v{{ saved.revision }} / {{ saved.latest }} · {{ time(saved.checkedAt) }} · {{ saved.actor }}
        <strong v-if="saved.revision !== saved.latest">历史版本，仅供追溯</strong>
        <strong v-else-if="!saved.current" class="alert">
          复算依据已变化或不可用，关联预算已拦截。请核对订单与活动日报，重新复算并保存。
        </strong>
      </p>
      <button v-if="saved.revision > 1" @click="run('history', saved.revision - 1)">上一版</button>
      <button v-if="saved.revision < saved.latest" @click="run('history', saved.revision + 1)">下一版</button>
      <button v-if="saved.revision === saved.latest" @click="restore">载入订单重新核对</button>
    </template>
    <p v-if="error" class="alert" role="alert">{{ error }}</p>
    <template v-if="report">
      <p class="alert" v-if="report.demo">演示活动使用模拟广告花费，结果仅供演练。</p>
      <p v-if="report.rosterDigest" style="overflow-wrap: anywhere">
        已核对完整分组表 · 摘要 {{ report.rosterDigest }}
      </p>
      <p>店铺时区 {{ report.zone }} · {{ report.currency }}</p>
      <article v-for="(label, group) in groups" :key="group">
        <strong>
          {{ label }} · {{ report[group].orders }} 单 / {{ report[group].audience }} 人 · 含退款
          {{ report[group].refunds }} 单
        </strong>
        <p>
          销售净额 {{ report[group].sales }} − 直接成本 {{ report[group].directCosts }} = 广告前贡献
          {{ report[group].beforeAds }}
        </p>
        <small>订单已分摊广告 {{ report[group].allocatedAds }}，仅供核对</small>
      </article>
      <p>
        投放组广告前贡献 {{ report.exposed.beforeAds }} − 按人数折算的对照组贡献 {{ report.scaledControl }} −
        平台花费 {{ report.spend }}
      </p>
      <strong>台账对照估计 {{ money(report.estimatedContribution, report.currency) }}</strong>
      <p>
        平台花费较登记金额差
        {{
          report.spendDifference
        }}。按复算时可见的最新订单修订计算，直接成本含货品、物流、平台费用和售后，广告只扣一次。分组依赖商家确认，估算不证明因果，也不计入已核实经营收益。
      </p>
      <p v-if="report.uncertain" class="alert">样本偏少或下单增量区间未显示稳定正值，暂缓放量。</p>
      <template v-if="pending">
        <p>预览未保存。仅最新版本占用本店订单和该活动的当日花费，其他实验不能重复保存这些依据。</p>
        <button v-if="writable" @click="run('save')">保存复算记录</button>
      </template>
      <details>
        <summary>订单与花费依据 · {{ report.orders.length }} 笔 / {{ report.daily.length }} 天</summary>
        <p v-for="d in report.daily" :key="d.id">
          {{ d.day }} · 平台花费 {{ d.spend }} · 日报 v{{ d.revision }} · {{ d.id }}
        </p>
        <p v-for="o in report.orders" :key="o.order">
          {{ o.exposed ? '投放组' : '对照组' }} · {{ o.order }} · {{ o.day }}
          {{ o.refunded ? '已退款' : '' }} · 净额 {{ o.sales }} · 直接成本 {{ o.directCosts }} · 已分摊广告
          {{ o.allocatedAds }}
          <a :href="base + '/materials/' + o.material + '/file'">台账第 {{ o.line }} 行</a>
        </p>
      </details>
    </template>
  </details>
</template>

<style scoped>
.inset {
  overflow-wrap: anywhere;
}
textarea {
  width: 100%;
  min-width: 0;
}
</style>
