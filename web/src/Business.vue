<script setup lang="ts">
import { can } from './access'
import AccountSecurity from './AccountSecurity.vue'
import { computed, onMounted, ref } from 'vue'
import { Download, FileSpreadsheet, Store as ShopIcon, Upload, Users } from 'lucide-vue-next'
import {
  api,
  kindNames,
  money,
  time,
  shopDay,
  type Metric,
  type Material,
  type Overview,
  type Shop,
  type Workspace,
} from './api'
import { samples, sampleFile, upload } from './samples'
import stockPlan from '../../examples/tiktok-stock-plan.csv?raw'
import operatingImpact from '../../examples/operating-impact.csv?raw'
import returns from '../../examples/returns.csv?raw'
import ShopSync from './ShopSync.vue'
import MerchantActions from './MerchantActions.vue'
import Products from './Products.vue'
import DailyBrief from './DailyBrief.vue'
import PeriodReview from './PeriodReview.vue'
import Performance from './Performance.vue'
import ShopStrategy from './ShopStrategy.vue'
const p = defineProps<{
  page: string
  id: string
  base: string
  org: Workspace
  shop: Shop
  data: Overview
  login: string
}>()
const emit = defineEmits<{ changed: []; go: [page: string, id?: string, shop?: string] }>()
const caps = p.org.capabilities.split(','),
  kinds = Object.keys(kindNames).filter(
    (k) =>
      (!['PAYOUT_BOOK', 'BANK_BOOK'].includes(k) || can('ecom:sync:payout')) &&
      caps.includes(
        [
          'SALES',
          'OBSERVATION',
          'ORDER_BOOK',
          'STOCK_BOOK',
          'SETTLEMENT_BOOK',
          'PAYOUT_BOOK',
          'BANK_BOOK',
          'PERFORMANCE',
        ].includes(k)
          ? 'diagnosis'
          : 'research',
      ),
  )
const kind = ref(kinds[0]),
  file = ref<File>(),
  busy = ref(false),
  error = ref(''),
  message = ref('')
const shopCode = ref(''),
  shopName = ref(''),
  market = ref('US'),
  zone = ref('America/Los_Angeles')
async function createShop() {
  await run(async () => {
    await api(p.base + '/shops', 'POST', {
      id: shopCode.value,
      name: shopName.value,
      market: market.value,
      timeZone: zone.value,
    })
    shopCode.value = ''
    shopName.value = ''
    emit('changed')
    message.value = '店铺已添加，可分配给成员'
  })
}
const meters: Record<string, string> = {
  browser_seconds: '浏览器秒数',
  replay_input: '模拟输入单位',
  replay_output: '模拟输出单位',
  model_input: '模型输入 Token',
  model_output: '模型输出 Token',
}
const from = ref(shopDay(p.shop.time_zone, -29)),
  to = ref(shopDay(p.shop.time_zone)),
  metrics = ref<Metric[]>([])
const assets = computed(() => p.data.materials.filter((f) => f.shop_id === p.shop.id))
const daily = ref<{ business_date: string; known_at: string; metrics: Metric[] }[]>([])
async function run(fn: () => Promise<void>) {
  busy.value = true
  error.value = ''
  message.value = ''
  try {
    await fn()
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
async function move(f: Material, action: 'archive' | 'restore' | 'verify') {
  if (action === 'restore' && !window.confirm('将核验后的原件重新存入 MySQL？对象存储中的备份会保留。'))
    return
  await run(async () => {
    await api(p.base + '/materials/' + f.id + '/' + action + '?version=' + f.archive_version, 'POST')
    message.value =
      f.filename +
      ' · ' +
      { archive: '归档并读回校验通过', restore: '原件已回迁', verify: '原件摘要校验通过' }[action]
    emit('changed')
  })
}
async function save(f?: File) {
  if (!f) return
  await run(async () => {
    const r = await upload(p.base, p.shop.id, kind.value, f)
    message.value = r.duplicate ? '该资料已经导入，保留原有批次。' : '已导入 ' + r.count + ' 行。'
    if (r.archivePending) message.value += '原件仍在数据库，归档失败，请在批次中重试。'
    if (r.archived) message.value += '原件已归档并核验。'
    emit('changed')
  })
}
async function query() {
  await run(async () => {
    metrics.value = await api<Metric[]>(
      p.base + '/diagnosis?' + new URLSearchParams({ shop: p.shop.id, from: from.value, to: to.value }),
    )
    daily.value = await api(p.base + '/shops/' + p.shop.id + '/daily')
  })
}
function showSamplePeriod() {
  from.value = '2026-10-01'
  to.value = '2026-10-31'
  void query()
}
async function access(resource: string, id: string, enabled: boolean) {
  await run(async () => {
    await api(p.base + '/access/' + resource + '/' + id, 'PUT', { enabled })
    emit('changed')
  })
}
onMounted(() => {
  if (p.page === 'diagnosis') void query()
})
</script>
<template>
  <p v-if="error" class="alert" role="alert">{{ error }}</p>
  <p v-if="message" class="success" role="status">{{ message }}</p>
  <Products
    v-if="page === 'products'"
    :base="base"
    :id="id"
    :shop="shop"
    :org="org"
    @go="(p, id, targetShop) => emit('go', p, id, targetShop)"
  />
  <MerchantActions
    v-else-if="page === 'actions'"
    :base="base"
    :org="org"
    :shop="shop"
    :login="login"
    :id="id"
    @go="(page, id) => emit('go', page, id)"
    @changed="emit('changed')"
  />
  <ShopSync
    v-else-if="page === 'sync'"
    :base="base"
    :shop="shop"
    :org="org"
    :materials="data.materials"
    :initial-connection="id"
    @source="(target) => emit('go', 'sync', target, shop.id)"
    @materials="emit('go', 'materials')"
  />
  <template v-else-if="page === 'materials'">
    <div class="page-heading">
      <div>
        <h1>企业资料</h1>
        <p>按批次保存供应商报价、市场证据与经营报表。</p>
      </div>
    </div>
    <section class="panel" v-if="can('ecom:material:create')">
      <h2>
        <Upload :size="18" />
        导入资料
      </h2>
      <form class="fields" @submit.prevent="save(file)">
        <label>
          资料类型
          <select v-model="kind">
            <option v-for="k in kinds" :key="k" :value="k">{{ kindNames[k] }}</option>
          </select>
        </label>
        <label>
          CSV 或 XLSX · 上限 {{ data.archiveEnabled ? 4 : 1 }} MB
          <input
            type="file"
            accept=".csv,.xlsx"
            required
            @change="file = ($event.target as HTMLInputElement).files?.[0]"
          />
        </label>
        <button class="primary" :disabled="busy || !file || !shop.enabled">导入文件</button>
      </form>
      <div class="actions">
        <a
          :href="'data:text/csv;charset=utf-8,' + encodeURIComponent(samples[kind].text)"
          :download="samples[kind].name"
        >
          <Download :size="15" />
          下载格式样例
        </a>
        <small v-if="kind.endsWith('_BOOK')">
          将样例中的 STORE_ID 换成连接显示的平台店铺编号，并填写实际经营日或库存快照时点。
        </small>
        <button v-else class="link" @click="save(sampleFile(kind))" :disabled="busy || !shop.enabled">
          导入该类型合成样例
        </button>
      </div>
      <p v-if="kind === 'OBSERVATION'">
        <a
          :href="'data:text/csv;charset=utf-8,' + encodeURIComponent(stockPlan)"
          download="TikTok-单仓补货测算.csv"
        >
          下载 TikTok 单仓补货样例
        </a>
        · 填写实际平台店铺、模式、SKU 与仓库，销量和补货周期须与该仓口径一致。可另填在途和加急方案。
      </p>
      <p v-if="kind === 'PAYOUT_BOOK' || kind === 'BANK_BOOK'">
        同一店铺、同一完整账期一份文件。仅导入对账所需字段，请勿填写银行卡号和个人信息。到账日可晚于账期。
      </p>
      <p v-if="kind === 'SETTLEMENT_BOOK'">
        按下单经营日合并每个订单。成本仅填平台净额外的货品、物流、广告和售后费用，四项留空时不估算贡献。
      </p>
      <p v-if="kind === 'SALES'">
        <a :href="'data:text/csv;charset=utf-8,' + encodeURIComponent(returns)" download="订单退货修订.csv">
          下载退货修订样例
        </a>
        · 退货和退款分别填写 1 或 0，未知留空。按下单日起 7 天内的最后一次修订比较退货率。
      </p>
      <p v-if="kind === 'PERFORMANCE'">
        <a
          :href="'data:text/csv;charset=utf-8,' + encodeURIComponent(operatingImpact)"
          download="运营效果.csv"
        >
          下载运营效果样例
        </a>
        · 可附工时、返工、复查和漏报记录，核实收益需填写依据。
        店铺费用组填写未分摊到订单的广告费和固定经营费用，确认为零请填
        0。每天一行完整修订，同期订单已计的费用无需再填。
      </p>
    </section>
    <section class="panel">
      <div class="section-head">
        <h2>已导入资料</h2>
        <small>{{ assets.length }} 个批次</small>
      </div>
      <p v-if="data.archiveEnabled">
        超过 1 MB
        的新原件自动归档。写入后会读回并校验摘要，通过后才移除数据库内的原件。解析结果和下载权限保持不变。
      </p>
      <div v-for="f in assets" :key="f.id" class="record">
        <span class="tile mint"><FileSpreadsheet :size="18" /></span>
        <div class="grow">
          <strong>{{ f.filename }}</strong>
          <small>{{ kindNames[f.kind] }} · {{ f.count }} 行 · {{ time(f.created_at) }}</small>
          <small>
            {{ f.archived ? '对象存储' : '数据库'
            }}{{ f.verified_at ? ' · 上次核验 ' + time(f.verified_at) : '' }}
          </small>
          <small v-if="f.archive_pending" class="alert">待归档 · 数据库原件仍可下载</small>
          <div v-if="data.archiveEnabled && shop.enabled" class="actions">
            <button v-if="!f.archived" :disabled="busy" @click="move(f, 'archive')">归档原件</button>
            <template v-else>
              <button :disabled="busy" @click="move(f, 'verify')">校验原件</button>
              <button :disabled="busy" @click="move(f, 'restore')">回迁原件</button>
            </template>
          </div>
        </div>
        <a v-if="can('ecom:material:download')" :href="base + '/materials/' + f.id + '/file'">下载原件</a>
      </div>
      <p v-if="!assets.length" class="empty">该店铺尚无导入资料</p>
    </section>
  </template>
  <template v-else-if="page === 'diagnosis'">
    <div class="page-heading">
      <div>
        <h1>经营分析</h1>
        <p>按订单日期汇总当前已知的最新修订，各币种单独核算。</p>
      </div>
    </div>
    <section v-if="data.platformChecks?.some((c) => c.shop_id === shop.id)" class="panel">
      <h2>平台对账待复查</h2>
      <p v-for="c in data.platformChecks.filter((c) => c.shop_id === shop.id)" :key="c.connection_id">
        <a href="#" @click.prevent="emit('go', 'sync', c.connection_id)">
          查看 {{ c.pending }} 项 TikTok Shop 差异
        </a>
        <small>{{ c.source_mode === 'DEMO' ? '合成演示' : '卖家授权' }} · {{ time(c.created_at) }}</small>
      </p>
    </section>
    <DailyBrief :base="base" :shop="shop" :writable="can('ecom:diagnosis:update')" />
    <PeriodReview :base="base" :shop="shop" />
    <Performance :base="base" :shop="shop" />
    <section class="panel">
      <form class="fields" @submit.prevent="query">
        <label>
          开始日期
          <input required type="date" v-model="from" />
        </label>
        <label>
          结束日期
          <input required type="date" v-model="to" />
        </label>
        <button class="primary" :disabled="busy">查看诊断</button>
      </form>
      <div v-for="m in metrics" :key="m.currency" class="inputs">
        <div class="section-head">
          <h3>{{ m.currency }} 结算口径</h3>
          <small>{{ m.orders }} 笔订单</small>
        </div>
        <div class="figures">
          <div>
            <small>净销售收入</small>
            <b>{{ money(m.sales, m.currency) }}</b>
          </div>
          <div>
            <small>贡献利润</small>
            <b>{{ money(m.profit, m.currency) }}</b>
          </div>
          <div>
            <small>广告投入</small>
            <b>{{ money(m.ads, m.currency) }}</b>
          </div>
        </div>
        <p v-if="m.operatingProfit != null">
          已计入未分摊广告费 {{ money(m.unallocatedAds ?? null, m.currency) }} · 固定经营费用
          {{ money(m.fixedExpenses ?? null, m.currency) }} · 经营利润
          <strong>{{ money(m.operatingProfit, m.currency) }}</strong>
        </p>
        <p v-else>
          仅计订单已分摊费用，经营利润待补齐{{
            m.expenseMissingDays ? m.expenseMissingDays + ' 天' : ''
          }}店铺费用。
        </p>
        <p>{{ m.diagnosis }}</p>
      </div>
      <p class="empty" v-if="!metrics.length">此期间暂无订单数据。可在企业资料导入经营报表。</p>
      <button
        v-if="assets.some((f) => f.kind === 'SALES' && f.filename.includes('样例'))"
        class="link"
        @click="showSamplePeriod"
      >
        查看样例经营期间 · 2026 年 10 月
      </button>
    </section>
    <section v-if="shop.daily_owner || daily.length" class="panel">
      <div class="section-head">
        <h2>每日诊断记录</h2>
        <small>{{ shop.time_zone }}</small>
      </div>
      <div v-for="d in daily" class="record" :key="d.business_date">
        <div class="grow">
          <strong>{{ d.business_date }}</strong>
          <p v-for="m in d.metrics" :key="m.currency">
            {{ m.orders }} 单 · 贡献利润 {{ money(m.profit, m.currency) }} · {{ m.diagnosis }}
          </p>
          <p v-if="!d.metrics.length">生成时尚未收到当日订单报表</p>
          <small>生成于 {{ time(d.known_at) }}</small>
        </div>
      </div>
      <p v-if="!daily.length" class="empty">正在等待首份每日诊断</p>
    </section>
  </template>
  <template v-else-if="page === 'settings'">
    <div class="page-heading">
      <div>
        <h1>企业设置</h1>
        <p>{{ org.name }} · {{ org.package_name }}</p>
      </div>
    </div>
    <section class="panel">
      <div class="section-head">
        <h2>
          <ShopIcon :size="18" />
          店铺授权
        </h2>
        <span class="tag">{{ shop.enabled ? '已启用' : '已停用' }}</span>
      </div>
      <div class="record">
        <div class="grow">
          <strong>{{ shop.name }}</strong>
          <small>{{ shop.market }} · 商家导入 / 只读资料页</small>
        </div>
        <button
          v-if="can('system:shop:manage')"
          @click="access('shops', shop.id, !shop.enabled)"
          :disabled="busy"
        >
          {{ shop.enabled ? '暂停授权' : '恢复授权' }}
        </button>
      </div>
      <div v-if="caps.includes('diagnosis')" class="record">
        <div class="grow">
          <strong>每日经营诊断</strong>
          <small>
            {{ shop.time_zone }} · {{ shop.daily_owner ? '负责人 ' + shop.daily_owner : '未启用' }}
          </small>
        </div>
        <button
          v-if="can('system:shop:manage')"
          :disabled="busy"
          @click="access('daily', shop.id, !shop.daily_owner)"
        >
          {{ shop.daily_owner ? '停止每日诊断' : '启用每日诊断' }}
        </button>
      </div>
      <details v-if="can('system:shop:manage')" class="inputs">
        <summary>添加店铺</summary>
        <form class="fields" @submit.prevent="createShop">
          <label>
            店铺编号
            <input v-model="shopCode" pattern="[a-z0-9_-]{2,40}" required />
          </label>
          <label>
            店铺名称
            <input v-model.trim="shopName" maxlength="80" required />
          </label>
          <label>
            站点代码
            <input v-model="market" pattern="[A-Z]{2}" required />
          </label>
          <label>
            站点时区
            <input v-model="zone" required />
          </label>
          <button :disabled="busy">保存店铺</button>
        </form>
      </details>
    </section>
    <ShopStrategy
      v-if="caps.includes('research')"
      :base="base"
      :shop="shop.id"
      :admin="can('system:shop:strategy') && shop.enabled"
    />
    <section class="panel" v-if="can('system:user:query')">
      <h2>
        <Users :size="18" />
        企业成员
      </h2>
      <p>在用户管理中维护部门、角色、店铺范围和登录状态。</p>
      <button class="link" @click="emit('go', 'users')">打开用户管理</button>
    </section>
    <AccountSecurity v-if="can('system:profile:query')" :can-audit="can('system:login-log:query')" />
    <section class="panel">
      <h2>用量</h2>
      <p>
        累计交付 {{ data.usage.billed }} 次，已预留 {{ data.usage.reserved }} 次，企业额度
        {{ data.usage.quota }} 次。
      </p>
      <p v-for="r in data.resources" :key="r.kind">{{ meters[r.kind] }} · {{ r.amount }}</p>
    </section>
  </template>
</template>
