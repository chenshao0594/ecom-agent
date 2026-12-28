<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { Activity, Building2, Layers, LogOut, LockKeyhole, Plus, ScrollText } from 'lucide-vue-next'
import { api, time } from './api'
import AccountSecurity from './AccountSecurity.vue'
import logo from './assets/logo.svg'
defineEmits<{ logout: [] }>()
interface Tenant {
  tenant_id: number
  login_name: string
  website: string | null
  id: string
  name: string
  package_id: string
  package_name: string
  active: boolean
  available: boolean
  expires_at: string | null
  quota: number
  concurrency: number
  member_limit: number
}
interface Usage {
  id: string
  name: string
  quota: number
  delivered: number
  reserved: number
  failed: number
  manual_tasks: number
  browser_seconds: number
  model_input: number
  model_output: number
}
const usage = ref<Usage[]>([])
interface Plan {
  id: string
  name: string
  active: boolean
  capabilities: string
}
const tenants = ref<Tenant[]>([]),
  plans = ref<Plan[]>([]),
  tab = ref('tenants'),
  editing = ref(false),
  isNew = ref(false),
  busy = ref(false),
  error = ref('')
function blank() {
  return {
    id: '',
    name: '',
    loginName: '',
    website: '',
    packageId: 'pilot',
    active: true,
    expires: '',
    memberLimit: 10,
    quota: 100,
    concurrency: 3,
    admin: '',
    password: '',
  }
}
const form = ref(blank()),
  plan = ref({ id: '', name: '', active: true, capabilities: [] as string[] })
const labels: Record<string, string> = {
  research: '选品与商品档案',
  browser: '只读网页调研',
  diagnosis: '经营分析',
  execution: '逐次审批执行',
  procurement: '采购签发',
}
const tabs = [
  { id: 'tenants', title: '企业管理', icon: Building2 },
  { id: 'plans', title: '套餐管理', icon: Layers },
  { id: 'usage', title: '资源用量', icon: Activity },
  { id: 'audit', title: '授权审计', icon: ScrollText },
  { id: 'logins', title: '账号安全', icon: LockKeyhole },
]
const audit = ref<
  { id: number; tenant: string; actor: string; resource: string; reason: string; created_at: string }[]
>([])
async function openTab(id: string) {
  tab.value = id
  editing.value = false
  error.value = ''
  if (id === 'audit' || id === 'usage') {
    try {
      if (id === 'usage') usage.value = await api('/api/platform/usage')
      else audit.value = await api('/api/platform/audit')
    } catch (e) {
      error.value = (e as Error).message
    }
  }
}
async function load() {
  ;[tenants.value, plans.value] = await Promise.all([
    api<Tenant[]>('/api/platform/workspaces'),
    api<Plan[]>('/api/platform/packages'),
  ])
}
function newForm() {
  error.value = ''
  editing.value = true
  isNew.value = true
  form.value = blank()
  plan.value = { id: '', name: '', active: true, capabilities: [] }
}
function editTenant(t: Tenant) {
  newForm()
  isNew.value = false
  form.value = {
    ...blank(),
    id: t.id,
    name: t.name,
    loginName: t.login_name,
    website: t.website || '',
    packageId: t.package_id,
    active: t.active,
    expires: t.expires_at?.slice(0, 10) ?? '',
    memberLimit: t.member_limit,
    quota: t.quota,
    concurrency: t.concurrency,
  }
}
function editPlan(item: Plan) {
  newForm()
  isNew.value = false
  plan.value = { ...item, capabilities: item.capabilities.split(',').filter(Boolean) }
}
async function save() {
  busy.value = true
  error.value = ''
  try {
    if (tab.value === 'plans')
      await api(
        '/api/platform/packages/' + plan.value.id,
        'PUT',
        plan.value.id
          ? { name: plan.value.name, active: plan.value.active, capabilities: plan.value.capabilities }
          : undefined,
      )
    else {
      const f = form.value,
        subscription = {
          name: f.name,
          loginName: f.loginName.trim().toLowerCase() || f.id,
          website: f.website.trim(),
          packageId: f.packageId,
          active: f.active,
          expiresAt: f.expires ? f.expires + 'T23:59:59Z' : null,
          memberLimit: f.memberLimit,
          quota: f.quota,
          concurrency: f.concurrency,
        }
      if (isNew.value)
        await api('/api/platform/workspaces', 'POST', {
          id: f.id,
          subscription,
          admin: { login: f.admin, password: f.password || null, role: 'ADMIN' },
        })
      else await api('/api/platform/workspaces/' + f.id, 'PUT', subscription)
    }
    await load()
    editing.value = false
    form.value.password = ''
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
onMounted(() =>
  load().catch((e) => {
    error.value = e.message
  }),
)
</script>
<template>
  <div class="shell">
    <aside class="sidebar">
      <div class="brand">
        <img :src="logo" alt="" />
        Ecom Agent
      </div>
      <strong class="platform-name">平台管理</strong>
      <nav>
        <button v-for="n in tabs" :key="n.id" :class="{ selected: tab === n.id }" @click="openTab(n.id)">
          <component :is="n.icon" :size="17" />
          {{ n.title }}
        </button>
      </nav>
      <footer>
        <button @click="$emit('logout')">
          <LogOut :size="16" />
          退出登录
        </button>
      </footer>
    </aside>
    <main class="main content">
      <div class="page-heading">
        <h1>{{ tabs.find((n) => n.id === tab)?.title }}</h1>
        <button v-if="tab === 'plans' || tab === 'tenants'" class="primary" @click="newForm">
          <Plus :size="16" />
          {{ tab === 'tenants' ? '开通企业' : '创建套餐' }}
        </button>
      </div>
      <p v-if="error" class="alert" role="alert">{{ error }}</p>
      <form v-if="editing" class="panel form-stack" @submit.prevent="save">
        <template v-if="tab === 'tenants'">
          <h2>{{ isNew ? '开通企业' : '调整企业订阅' }}</h2>
          <div class="fields">
            <label>
              企业编号
              <input v-model="form.id" required pattern="[a-z0-9_-]{2,40}" :readonly="!isNew" />
            </label>
            <label>
              企业名称
              <input v-model="form.name" required />
            </label>
            <label>
              企业简称
              <input v-model.trim="form.loginName" :placeholder="form.id || '默认使用企业编号'" />
            </label>
            <label>
              登录域名（选填）
              <input v-model.trim="form.website" placeholder="shop.example.com" />
            </label>
            <label>
              套餐
              <select v-model="form.packageId">
                <option v-for="p in plans.filter((p) => p.active)" :value="p.id" :key="p.id">
                  {{ p.name }}
                </option>
              </select>
            </label>
          </div>
          <div class="fields">
            <label>
              到期日期（UTC）
              <input type="date" v-model="form.expires" />
            </label>
            <label>
              账号额度
              <input type="number" min="1" v-model.number="form.memberLimit" required />
            </label>
            <label>
              任务额度
              <input type="number" min="0" v-model.number="form.quota" required />
            </label>
            <label>
              并发上限
              <input type="number" min="1" v-model.number="form.concurrency" required />
            </label>
          </div>
          <div v-if="isNew" class="fields">
            <label>
              首位管理员账号
              <input v-model="form.admin" pattern="[A-Za-z0-9_-]{2,40}" required />
            </label>
            <label>
              新账号初始密码
              <input
                type="password"
                v-model="form.password"
                autocomplete="new-password"
                minlength="10"
                required
                placeholder="至少 10 位"
              />
            </label>
          </div>
          <label class="check">
            <input type="checkbox" v-model="form.active" />
            启用企业
          </label>
        </template>
        <template v-else>
          <h2>{{ isNew ? '创建套餐' : '调整套餐' }}</h2>
          <div class="fields">
            <label>
              套餐编号
              <input v-model="plan.id" required pattern="[a-z0-9_-]{2,40}" :readonly="!isNew" />
            </label>
            <label>
              套餐名称
              <input v-model="plan.name" required />
            </label>
          </div>
          <div class="actions">
            <label v-for="(label, key) in labels" class="check" :key="key">
              <input type="checkbox" v-model="plan.capabilities" :value="key" />
              {{ label }}
            </label>
          </div>
          <label class="check">
            <input type="checkbox" v-model="plan.active" />
            启用套餐
          </label>
        </template>
        <div class="actions">
          <button class="primary" :disabled="busy">保存</button>
          <button type="button" @click="editing = false">取消</button>
        </div>
      </form>
      <section class="panel" v-if="tab === 'tenants'">
        <div v-for="t in tenants" class="record" :key="t.id">
          <div class="grow">
            <strong>{{ t.name }}</strong>
            <small>
              租户 {{ t.tenant_id }} · 登录简称 {{ t.login_name }} {{ t.website ? ' · ' + t.website : '' }}
            </small>
            <small>
              {{ t.id }} · {{ t.package_name }} · {{ t.member_limit }} 个账号 · {{ t.quota }} 次任务
            </small>
          </div>
          <span class="tag">{{ t.available ? '可用' : '已停用或到期' }}</span>
          <button @click="editTenant(t)">调整订阅</button>
        </div>
        <p v-if="!tenants.length" class="empty">暂无企业</p>
      </section>
      <section class="panel" v-else-if="tab === 'plans'">
        <div v-for="p in plans" class="record" :key="p.id">
          <div class="grow">
            <strong>{{ p.name }}</strong>
            <small>
              {{
                p.capabilities
                  .split(',')
                  .map((k) => labels[k])
                  .join('、')
              }}
            </small>
          </div>
          <span class="tag">{{ p.active ? '启用' : '停用' }}</span>
          <button @click="editPlan(p)">调整套餐</button>
        </div>
      </section>
      <section class="panel" v-else-if="tab === 'usage'">
        <div v-for="u in usage" class="record" :key="u.id">
          <div class="grow">
            <strong>{{ u.name }}</strong>
            <small>
              交付 {{ u.delivered }} / {{ u.quota }} 次 · 预留 {{ u.reserved }} 次 · 失败 {{ u.failed }} 次 ·
              人工接管 {{ u.manual_tasks }} 项
            </small>
            <small>
              浏览器 {{ u.browser_seconds }} 秒 · 模型输入 {{ u.model_input }} Token · 输出
              {{ u.model_output }} Token
            </small>
          </div>
        </div>
        <p v-if="!usage.length" class="empty">暂无企业用量</p>
      </section>
      <AccountSecurity v-else-if="tab === 'logins'" :can-audit="true" />
      <section class="panel" v-else>
        <div v-for="row in audit" :key="row.id" class="record">
          <div class="grow">
            <strong>{{ row.reason }}</strong>
            <small>{{ row.tenant || '平台' }} · {{ row.actor }} · {{ row.resource }}</small>
          </div>
          <small>{{ time(row.created_at) }}</small>
        </div>
        <p v-if="!audit.length" class="empty">暂无授权审计记录</p>
      </section>
    </main>
  </div>
</template>
