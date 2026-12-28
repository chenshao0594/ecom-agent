<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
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
  menus: string[]
  canSwitch: boolean
  login: string
  page: string
  itemId: string
}>()
defineEmits<{ logout: []; switchTenant: [] }>()
const data = ref<Overview>(),
  error = ref(''),
  base = wsPath(props.org.id)
const canWrite = props.org.role !== 'VIEWER',
  caps = props.org.capabilities.split(',')
const nav = [
  { id: 'home', title: '工作台', icon: LayoutDashboard, enabled: true },
  { id: 'tasks', title: '任务中心', icon: ClipboardList, enabled: caps.includes('research') },
  { id: 'products', title: '商品中心', icon: Boxes, enabled: caps.includes('research') },
  { id: 'diagnosis', title: '经营分析', icon: ChartNoAxesCombined, enabled: caps.includes('diagnosis') },
  { id: 'sync', title: '平台同步与对账', icon: Activity, enabled: caps.includes('diagnosis') },
  { id: 'actions', title: '操作审批', icon: ClipboardList, enabled: caps.includes('execution') },
  { id: 'materials', title: '企业资料', icon: Files, enabled: caps.length > 0 },
  { id: 'settings', title: '企业设置', icon: Settings2, enabled: true },
].filter((n) => n.enabled && props.menus.includes(n.id))
const section = computed(() => nav.find((n) => n.id === props.page))
const shopId = ref('')
const shop = computed(() => data.value?.shops.find((s) => s.id === shopId.value) || data.value?.shops[0])
function go(page: string, id = '') {
  location.hash = '/' + props.org.id + '/' + page + (id ? '/' + id : '')
}
function download(event: MouseEvent) {
  void downloadFile(event).catch((e) => (error.value = e.message))
}
async function refresh() {
  try {
    data.value = await api<Overview>(base + '/overview')
    if (!data.value.shops.some((s) => s.id === shopId.value)) shopId.value = data.value.shops[0]?.id ?? ''
    error.value = ''
  } catch (e) {
    error.value = (e as Error).message
  }
}
onMounted(refresh)
watch(
  () => props.page,
  (page, previous) => {
    if ((previous === 'sync' || previous === 'actions') && (page === 'home' || page === 'diagnosis'))
      void refresh()
  },
)
const shopTasks = computed(() => data.value?.tasks.filter((t) => t.shop_id === shop.value?.id) ?? [])
const alerts = computed(() => data.value?.trialAlerts.filter((t) => t.shop_id === shop.value?.id) ?? [])
const inbox = computed(() => data.value?.actionInbox.filter((a) => a.shop_id === shop.value?.id) ?? [])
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
        <a
          v-for="n in nav"
          :key="n.id"
          :href="'#/' + org.id + '/' + n.id"
          :class="{ selected: page === n.id }"
          :aria-current="page === n.id ? 'page' : undefined"
        >
          <component :is="n.icon" :size="18" />
          {{ n.title }}
        </a>
      </nav>
      <footer>
        <span class="avatar">{{ login.slice(0, 1).toUpperCase() }}</span>
        <div>
          <strong>{{ login }}</strong>
          <small>{{ { ADMIN: '企业管理员', OPERATOR: '运营成员', VIEWER: '只读成员' }[org.role] }}</small>
        </div>
        <button class="icon" aria-label="退出登录" @click="$emit('logout')"><LogOut :size="16" /></button>
      </footer>
    </aside>
    <div class="main">
      <header class="topbar">
        <span>
          {{ org.name }}
          <i>/</i>
          <b>{{ section?.title || '企业工作台' }}</b>
        </span>
        <select v-if="data?.shops.length" v-model="shopId" aria-label="当前店铺">
          <option v-for="sh in data.shops" :key="sh.id" :value="sh.id">{{ sh.name }}</option>
        </select>
      </header>
      <main class="content">
        <p v-if="error" class="alert" role="alert">
          {{ error }}
          <button @click="refresh">重新加载</button>
        </p>
        <template v-if="data && shop">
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
              v-if="caps.includes('research') && canWrite"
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
              v-if="caps.includes('diagnosis')"
              :key="shop.id"
              :base="base"
              :shop="shop"
              :writable="canWrite"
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
            <section class="panel" v-if="platformChecks.length || settlementChecks.length">
              <h2>平台对账待复查</h2>
              <p v-for="c in platformChecks" :key="c.connection_id">
                <a href="#" @click.prevent="go('sync', c.connection_id)">
                  TikTok Shop · {{ c.pending }} 项差异
                </a>
                <small>
                  {{ c.source_mode === 'DEMO' ? '合成演示' : '卖家授权' }} · {{ time(c.created_at) }}
                </small>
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
                <a v-if="caps.includes('research')" href="#" @click.prevent="go('tasks')">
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
            :can-write="canWrite"
            :login="login"
            :materials="data.materials"
            @changed="refresh"
            @go="go"
          />
          <template v-else-if="page === 'tasks' && section">
            <div class="page-heading">
              <h1>任务中心</h1>
              <button v-if="canWrite" class="primary" @click="go('home')">
                <Sparkles :size="16" />
                委派任务
              </button>
            </div>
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
