<script setup lang="ts">
import OperationLog from './OperationLog.vue'
import { computed, defineAsyncComponent, onMounted, ref, watch } from 'vue'
import { can, iamPages, type Page } from './access'
import AccountSecurity from './AccountSecurity.vue'
import { ShieldCheck, Users, Network, LockKeyhole } from 'lucide-vue-next'
const AdminPanel = defineAsyncComponent(() => import('./AdminPanel.vue'))
import {
  Activity,
  ArrowRight,
  Boxes,
  Building2,
  ChartNoAxesCombined,
  CheckCheck,
  ChevronDown,
  CircleDollarSign,
  ClipboardList,
  Files,
  LayoutDashboard,
  LogOut,
  PackageSearch,
  Settings2,
  Sparkles,
} from 'lucide-vue-next'
import { api, states, time, wsPath, type Overview, type Workspace } from './api'
import ResearchForm from './ResearchForm.vue'
import TaskDetail from './TaskDetail.vue'
import Business from './Business.vue'
import DailyBrief from './DailyBrief.vue'
import { actionNames, actionStates } from './actions'
import { downloadFile } from './auth'
import logo from './assets/logo.svg'
import plane from './assets/plane.svg'
const props = defineProps<{
  org: Workspace
  menus: Page[]
  identity: { id: number; username: string }
  roles: string[]
  canSwitch: boolean
  login: string
  route: string
  itemId: string
  linkedShop?: string
}>()
defineEmits<{ logout: []; switchTenant: [] }>()
const data = ref<Overview>(),
  error = ref(''),
  base = wsPath(props.org.id)
const canWrite = can('ecom:task:create'),
  caps = props.org.capabilities.split(',')
const icons: Record<string, typeof Users> = {
  home: LayoutDashboard,
  tasks: ClipboardList,
  products: Boxes,
  diagnosis: ChartNoAxesCombined,
  sync: Activity,
  actions: ClipboardList,
  materials: Files,
  settings: Settings2,
  users: Users,
  roles: ShieldCheck,
  depts: Network,
  logins: LockKeyhole,
}
const nav = props.menus.filter((n) => n.visible)
const section = computed(() => props.menus.find((n) => n.path === props.route))
const page = computed(() => section.value?.component || '')
const roleLabels: Record<string, string> = {
  tenant_admin: '企业管理员',
  operator: '运营成员',
  viewer: '只读成员',
}
const shopId = ref(props.linkedShop || '')
watch(
  () => props.linkedShop,
  (id) => {
    if (id && data.value?.shops.some((s) => s.id === id)) shopId.value = id
  },
)
const shop = computed(() => data.value?.shops.find((s) => s.id === shopId.value) || data.value?.shops[0])
function switchShop(event: Event) {
  const next = (event.target as HTMLSelectElement).value
  if (next === shopId.value) return
  if (props.itemId) go(props.route)
  shopId.value = next
}
function go(page: string, id = '', targetShop?: string) {
  if (targetShop) shopId.value = targetShop
  const target = props.menus.find((n) => n.path === page) ?? props.menus.find((n) => n.component === page)
  if (target)
    location.hash =
      '/' +
      props.org.id +
      '/' +
      target.path +
      (id ? '/' + id : '') +
      (targetShop && id && ['sync', 'actions'].includes(page) ? '/' + encodeURIComponent(targetShop) : '')
}
function download(event: MouseEvent) {
  void downloadFile(event).catch((e) => (error.value = e.message))
}
async function refresh() {
  if (!props.menus.length) return
  try {
    data.value = await api<Overview>(base + '/overview')
    if (!data.value.shops.some((s) => s.id === shopId.value)) shopId.value = data.value.shops[0]?.id ?? ''
    error.value = ''
  } catch (e) {
    error.value = (e as Error).message
  }
}
onMounted(refresh)
watch(page, (page, previous) => {
  if ((previous === 'sync' || previous === 'actions') && (page === 'home' || page === 'diagnosis'))
    void refresh()
})
const shopTasks = computed(() => data.value?.tasks.filter((t) => t.shop_id === shop.value?.id) ?? [])
const alerts = computed(() => data.value?.trialAlerts.filter((t) => t.shop_id === shop.value?.id) ?? [])
const inbox = computed(() => data.value?.actionInbox.filter((a) => a.shop_id === shop.value?.id) ?? [])
const issues = computed(
  () => data.value?.syncAlerts?.issues?.filter((c) => c.shop_id === shop.value?.id) ?? [],
)
const payouts = computed(
  () => data.value?.syncAlerts?.payouts.filter((c) => c.shop_id === shop.value?.id) ?? [],
)
const adsPaused = computed(
  () => data.value?.syncAlerts?.ads.filter((c) => c.shop_id === shop.value?.id) ?? [],
)
const settlementChecks = computed(
  () => data.value?.settlementChecks.filter((c) => c.shop_id === shop.value?.id) ?? [],
)
const platformChecks = computed(
  () => data.value?.platformChecks.filter((c) => c.shop_id === shop.value?.id) ?? [],
)
const waiting = computed(
  () =>
    shopTasks.value.filter((t) =>
      ['WAITING_INPUT', 'WAITING_REVIEW', 'MANUAL', 'PAUSED'].includes(t.status),
    ) ?? [],
)
const metrics = computed(() => [
  { label: '已交付任务', value: data.value?.usage.billed ?? 0, icon: CheckCheck, color: 'mint' },
  { label: '执行中与排队', value: data.value?.usage.reserved ?? 0, icon: Activity, color: 'blue' },
  { label: '待我处理', value: waiting.value.length, icon: ClipboardList, color: 'amber' },
  {
    label: '剩余任务额度',
    value: data.value
      ? Math.max(0, data.value.usage.quota - data.value.usage.billed - data.value.usage.reserved)
      : 0,
    icon: CircleDollarSign,
    color: 'violet',
  },
])
</script>
<template>
  <div class="shell" @click.capture="download">
    <aside class="sidebar">
      <div class="brand">
        <img :src="logo" alt="" />
        Ecom Agent
      </div>
      <div class="org-switch">
        <span class="org-icon"><Building2 :size="17" /></span>
        <span class="company-name">{{ org.name }}</span>
        <button
          v-if="canSwitch"
          class="icon"
          aria-label="切换企业"
          title="切换企业并重新登录"
          @click="$emit('switchTenant')"
        >
          <ChevronDown :size="16" />
        </button>
      </div>
      <nav>
        <template v-for="(n, i) in nav" :key="n.id">
          <small v-if="n.group && i > 0 && n.group !== nav[i - 1].group" class="nav-group">
            {{ n.group }}
          </small>
          <a
            :href="'#/' + org.id + '/' + n.path"
            :class="{ selected: route === n.path }"
            :aria-current="route === n.path ? 'page' : undefined"
          >
            <component :is="icons[n.component] || Files" :size="18" />
            {{ n.name }}
          </a>
        </template>
      </nav>
      <footer>
        <span class="avatar">{{ login.slice(0, 1).toUpperCase() }}</span>
        <div>
          <strong>{{ login }}</strong>
          <small>{{ roles.map((r) => roleLabels[r] || r).join('、') || '未分配角色' }}</small>
        </div>
        <button class="icon" aria-label="退出登录" @click="$emit('logout')"><LogOut :size="16" /></button>
      </footer>
    </aside>
    <div class="main">
      <header class="topbar">
        <span>
          {{ org.name }}
          <i>/</i>
          <b>{{ section?.name || '企业工作台' }}</b>
        </span>
        <select
          v-if="data?.shops.length && !iamPages.includes(page) && page !== 'logins'"
          :value="shopId"
          @change="switchShop"
          aria-label="当前店铺"
        >
          <option v-for="sh in data.shops" :key="sh.id" :value="sh.id">{{ sh.name }}</option>
        </select>
      </header>
      <main class="content">
        <p v-if="error" class="alert" role="alert">
          {{ error }}
          <button @click="refresh">重新加载</button>
        </p>
        <AdminPanel
          v-if="iamPages.includes(page)"
          :key="page"
          :page="page"
          :identity="identity"
          :shops="data?.shops || []"
          :base="base"
        />
        <AccountSecurity v-else-if="page === 'logins'" :can-audit="can('system:login-log:query')" />
        <p v-else-if="!section" class="empty">当前账号未获得该页面权限，请联系企业管理员。</p>
        <template v-else-if="data && shop">
          <template v-if="page === 'home'">
            <header class="hero">
              <div>
                <h1>运营工作台</h1>
                <p>
                  {{
                    waiting.length
                      ? '有 ' + waiting.length + ' 项任务需要核对或补充资料。'
                      : '从一个经营目标开始，查看进度和交付结果。'
                  }}
                </p>
              </div>
              <img :src="plane" alt="" />
            </header>
            <ResearchForm
              v-if="can('ecom:task:query') && canWrite"
              :base="base"
              :shop="shop"
              :materials="data.materials"
              :browser="caps.includes('browser')"
              @changed="refresh"
              @open="(id) => go('tasks', id)"
            />
            <div class="section-head">
              <h2>企业概览</h2>
              <small>{{ org.package_name }}</small>
            </div>
            <div class="metrics">
              <div v-for="m in metrics" :key="m.label" class="metric">
                <span class="metric-label">
                  <span class="metric-icon" :class="m.color"><component :is="m.icon" :size="16" /></span>
                  {{ m.label }}
                </span>
                <b>{{ m.value }}</b>
              </div>
            </div>
            <DailyBrief
              v-if="can('ecom:diagnosis:query')"
              :key="shop.id"
              :base="base"
              :shop="shop"
              :writable="can('ecom:diagnosis:update')"
              compact
              @open="go('diagnosis')"
            />
            <section class="panel" v-if="inbox.length">
              <h2>待处理经营操作</h2>
              <div class="record" v-for="a in inbox" :key="a.id">
                <div class="grow">
                  <a :href="'#/' + org.id + '/actions/' + a.id">
                    {{ actionNames[a.kind] }} · {{ a.object_id }}
                  </a>
                  <small>{{ a.reason }}</small>
                </div>
                <span class="tag">{{ actionStates[a.state] }}</span>
              </div>
            </section>
            <section
              class="panel"
              v-if="issues.length || platformChecks.length || settlementChecks.length || payouts.length || adsPaused.length"
            >
              <h2>平台对账待复查</h2>
              <p v-for="c in issues" :key="'issue-' + c.connection_id">
                <a href="#" @click.prevent="go('sync', c.connection_id + '~issues', shop?.id)">
                  商品问题 · {{ c.pending }} 项待复查 · {{ c.overdue }} 项逾期
                </a>
                <small>{{ c.source_mode === 'DEMO' ? '合成演示' : '卖家授权' }} · 最早复查日 {{ c.earliest }}</small>
              </p>
              <p v-for="c in platformChecks" :key="c.connection_id">
                <a href="#" @click.prevent="go('sync', c.connection_id)">
                  TikTok Shop · {{ c.pending }} 项差异
                </a>
                <small>
                  {{ c.source_mode === 'DEMO' ? '合成演示' : '卖家授权' }} · {{ time(c.created_at) }}
                </small>
              </p>
              <p v-for="c in payouts" :key="c.id">
                <a href="#" @click.prevent="go('sync', [c.connection_id, 'payout', c.id].join('~'))">
                  银行到账 · {{ c.pending }} 项待复核
                </a>
                <small>
                  {{ c.source_mode === 'DEMO' ? '合成演示' : '卖家授权' }} · {{ c.cycle_start }} 至
                  {{ c.cycle_end }}
                </small>
              </p>
              <p v-for="c in adsPaused" :key="c.id">
                <a href="#" @click.prevent="go('sync', c.id + '~ads')">广告日报 · 同步暂停</a>
                <small>{{ c.source_mode === 'DEMO' ? '合成演示' : '卖家授权' }} · {{ c.ads_error }}</small>
              </p>
              <p v-for="c in settlementChecks" :key="c.id">
                <a href="#" @click.prevent="go('sync', [c.connection_id, c.run_id, c.id].join('~'))">
                  卖家结算 · {{ c.pending }} 项待核对
                </a>
                <small>
                  {{ c.source_mode === 'DEMO' ? '合成演示' : '卖家授权' }} · 下单日 {{ c.business_date }}
                </small>
              </p>
            </section>
            <section v-if="alerts.length" class="panel">
              <h2>试卖提醒</h2>
              <div class="record" v-for="a in alerts" :key="a.id">
                <div class="grow">
                  <a href="#" @click.prevent="go('products', a.product_id)">
                    {{ a.sku }} · {{ a.tracking.alerts.join('、') }}
                  </a>
                  <small>负责人 {{ a.owner_login }} · 投放操作需到店铺平台处理</small>
                </div>
              </div>
            </section>
            <section class="panel">
              <div class="section-head">
                <h2>最近任务</h2>
                <a v-if="can('ecom:task:query')" href="#" @click.prevent="go('tasks')">
                  全部任务
                  <ArrowRight :size="14" />
                </a>
              </div>
              <div v-for="t in shopTasks.slice(0, 4)" :key="t.id" class="record">
                <span class="tile blue"><PackageSearch :size="19" /></span>
                <div class="grow">
                  <a @click.prevent="go('tasks', t.id)" href="#">{{ t.goal }}</a>
                  <small>{{ t.message }}</small>
                </div>
                <span class="tag" :data-status="t.status">{{ states[t.status] }}</span>
              </div>
              <p v-if="!shopTasks.length" class="empty">暂无调研任务。提交目标后可在这里跟进。</p>
            </section>
          </template>
          <TaskDetail
            v-else-if="page === 'tasks' && itemId && section"
            :key="itemId"
            :id="itemId"
            :base="base"
            :can-write="can('ecom:task:update')"
            :login="login"
            :materials="data.materials"
            @changed="refresh"
            @go="go"
          />
          <template v-else-if="page === 'tasks' && section">
            <div class="page-heading">
              <h1>任务中心</h1>
              <button v-if="canWrite && can('ecom:home:query')" class="primary" @click="go('home')">
                <Sparkles :size="16" />
                委派任务
              </button>
            </div>
            <ResearchForm
              v-if="canWrite && !can('ecom:home:query')"
              :base="base"
              :shop="shop"
              :materials="data.materials"
              :browser="caps.includes('browser')"
              @changed="refresh"
              @open="(id) => go('tasks', id)"
            />
            <OperationLog
              :base="base"
              :shop="shop.id"
              :browser="caps.includes('browser')"
              :sync-enabled="menus.some((m) => m.component === 'sync')"
              :actions-enabled="menus.some((m) => m.component === 'actions')"
              @open="(id, kind) => go(kind, id, shop?.id)"
            />
            <section class="panel">
              <p v-if="!shopTasks.length" class="empty">暂无任务</p>
              <div v-for="t in shopTasks" :key="t.id" class="record">
                <span class="tile blue"><ClipboardList :size="18" /></span>
                <div class="grow">
                  <a href="#" @click.prevent="go('tasks', t.id)">{{ t.goal }}</a>
                  <small>{{ time(t.created_at) }} · {{ t.owner_login }}</small>
                </div>
                <span class="tag" :data-status="t.status">{{ states[t.status] }}</span>
              </div>
            </section>
          </template>
          <Business
            v-else-if="section"
            :key="page + '-' + shop.id + '-' + itemId"
            :page="page"
            :id="itemId"
            :org="org"
            :base="base"
            :shop="shop"
            :data="data"
            :login="login"
            @changed="refresh"
            @go="go"
          />
          <p v-else class="empty">
            该功能未在当前企业开放。
            <a href="#" @click.prevent="go('home')">返回工作台</a>
          </p>
        </template>
        <p v-else-if="data" class="empty">尚未分配可访问的店铺，请联系企业管理员。</p>
        <p v-else-if="!error" class="empty">正在读取企业工作区…</p>
      </main>
    </div>
  </div>
</template>
<style scoped>
.company-name {
  flex: 1;
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
}
</style>
