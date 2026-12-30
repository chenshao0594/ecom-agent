<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { api, time } from './api'
import { can } from './access'
const props = defineProps<{ base: string; product: string }>()
const emit = defineEmits<{ open: [shop: string, id: string]; publish: [shop: string, id: string] }>()
const path = props.base + '/products/' + props.product + '/sites'
type Stock = {
  connection_id: string
  sku_id: string
  warehouse_id: string
  remote_id: string
  source_mode: string
  available_qty: number
  observed_at: string
  pool?: string
  request_id: string
  run_id: string
}
type Site = {
  blockers: string[]
  draftCurrency: string
  stockIssues: string[]
  id: string
  enabled: boolean
  market: string
  name: string
  shop_id: string
  sku: string
  spec: string
  title?: string
  draft_version: number
  allocation: Record<string, number>
  stock: Stock[]
}
type Lock = {
  id: string
  pool: string
  units: number
  state: string
  source_mode: string
  requester: string
  approver?: string
  lock_ref?: string
  release_ref?: string
}
const lockStates: Record<string, string> = {
  PENDING: '等待审批',
  LOCKING: '锁库待核实',
  LOCKED: '仓库已锁定',
  RELEASING: '释放待核实',
  RELEASED: '仓库已释放',
  REJECTED: '仓库拒绝',
  CANCELLED: '已取消',
}
type View = {
  locks?: Lock[]
  complete?: boolean
  free?: Record<string, number>
  link: {
    shop_id: string
    allocation: Record<string, number>
    revision: number | null
    group_code: string | null
    connection_id: string | null
    sku_id: string | null
    pools: Record<string, string> | null
  }
  available: Stock[]
  sites: Site[]
  total: number | null
  poolCount: number
  issues: string[]
}
const view = ref<View>(),
  busy = ref(false),
  error = ref(''),
  editing = ref(false)
const targets = computed(() => view.value?.sites.filter((s) => s.shop_id !== view.value?.link.shop_id) ?? [])
const ready = computed(() => targets.value.filter((s) => !s.blockers.length))
const pendingOnly = ref(false)
const visibleSites = computed(() =>
  pendingOnly.value && targets.value.length
    ? targets.value.filter((s) => s.blockers.length || s.stockIssues.length)
    : view.value?.sites,
)
const target = ref(''),
  code = ref(''),
  pools = ref<Record<string, string>>({})
const key = (w: Stock) => JSON.stringify([w.connection_id, w.sku_id])
const options = computed(() => Array.from(new Map(view.value?.available.map((w) => [key(w), w])).values()))
const selected = computed(() => view.value?.available.filter((w) => key(w) === target.value) || [])
const quantities = ref<Record<string, number>>({})
function activeLock(pool: string) {
  return view.value?.locks?.find(
    (l) => l.pool === pool && ['PENDING', 'LOCKING', 'LOCKED', 'RELEASING'].includes(l.state),
  )
}
async function lockAction(pool: string, command = '', row?: Lock) {
  if (!view.value || busy.value) return
  const units = view.value.link.allocation[pool]
  if (
    row &&
    ['approve', 'release'].includes(command) &&
    !confirm(
      (row.source_mode === 'DEMO' ? '合成仓库' : '正式仓库') +
        ' · ' +
        pool +
        ' · 确认' +
        (command === 'approve' ? '锁定' : '释放') +
        ' ' +
        units +
        ' 件？',
    )
  )
    return
  busy.value = true
  error.value = ''
  try {
    if (row) await api(path + '/locks/' + row.id + '/' + command, 'POST')
    else await api(path + '/locks', 'POST', { revision: view.value.link.revision, pool, units })
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    try {
      await load()
    } catch (e) {
      error.value = (e as Error).message
    }
    busy.value = false
  }
}
async function reserve(pool: string) {
  if (!view.value) return
  busy.value = true
  error.value = ''
  try {
    await api(path + '/allocation', 'PUT', {
      pool,
      revision: view.value.link.revision,
      units: quantities.value[pool],
    })
    await load()
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
async function load() {
  const result = await api<View>(path)
  view.value = result
  quantities.value = Object.fromEntries(
    [...new Set(Object.values(result.link.pools || {}))].map((pool) => [
      pool,
      result.link.allocation[pool] || 0,
    ]),
  )
  code.value = result.link.group_code || ''
  target.value = result.link.connection_id
    ? JSON.stringify([result.link.connection_id, result.link.sku_id])
    : options.value[0]
      ? key(options.value[0])
      : ''
  pools.value = { ...result.link.pools }
  editing.value = false
}
async function act(mode: 'read' | 'save' | 'clear') {
  busy.value = true
  error.value = ''
  try {
    if (mode !== 'read' && view.value) {
      const w = selected.value[0]
      const revision = view.value.link.revision || 0
      await api(
        path,
        'PUT',
        mode === 'clear'
          ? { revision, pools: {} }
          : {
              revision,
              groupCode: code.value,
              connectionId: w.connection_id,
              skuId: w.sku_id,
              pools: Object.fromEntries(
                selected.value.map((row) => [row.warehouse_id, pools.value[row.warehouse_id]]),
              ),
            },
      )
    }
    await load()
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
onMounted(() => act('read'))
</script>
<template>
  <section class="panel sites" aria-label="跨站刊登与共享库存">
    <div class="section-head">
      <h2>跨站刊登与共享库存</h2>
      <button :disabled="busy" @click="act('read')">刷新库存</button>
    </div>
    <p v-if="error" class="alert">{{ error }}</p>
    <template v-if="view">
      <p v-if="view.link.group_code">
        同款 {{ view.link.group_code }} · 可见档案 {{ view.sites.length }} 份 ·
        {{ view.poolCount }} 个实物库存池
      </p>
      <strong v-if="view.total != null">授权范围去重可售 {{ view.total }} 件</strong>
      <p v-for="msg in view.issues" :key="msg" class="alert">{{ msg }}，暂停汇总。</p>
      <section v-if="targets.length" aria-label="跨站准备检查">
        <div class="actions">
          <strong>跨站准备检查 · {{ ready.length }} / {{ targets.length }} 份目标档案可进入申请</strong>
          <button :disabled="busy || editing" @click="act('read')">重新检查所有站点</button>
          <button :aria-pressed="pendingOnly" @click="pendingOnly = !pendingOnly">
            {{ pendingOnly ? '显示全部站点' : '只看待处理目标' }}
          </button>
        </div>
        <p>
          仅检查可见目标的店铺状态、本地草案和库存快照。库存提醒不阻止准备申请。各站的类目、图片、资质仍须逐项核验和审批。
        </p>
        <p v-if="pendingOnly && !visibleSites?.length">当前没有待处理的目标档案。</p>
      </section>
      <article class="inset" v-for="site in visibleSites" :key="site.id">
        <strong>{{ site.market }} · {{ site.name }} · {{ site.sku }} / {{ site.spec }}</strong>
        <p>{{ site.title || '暂无内部刊登草案' }} · v{{ site.draft_version }}</p>
        <template v-if="site.shop_id !== view.link.shop_id">
          <p v-if="site.blockers.length" class="alert">{{ site.blockers.join('，') }}</p>
          <p v-else>本站文案符合基础要求</p>
          <small>
            {{ site.draftCurrency ? '新建草稿币种 ' + site.draftCurrency : '本站暂不支持新建平台草稿' }}
          </small>
          <p v-for="msg in site.stockIssues" :key="msg" class="alert">{{ msg }}</p>
        </template>
        <p v-for="w in site.stock" :key="w.warehouse_id">
          {{ w.source_mode === 'DEMO' ? '合成演示' : '卖家授权' }} · TikTok Shop {{ w.sku_id }} /
          {{ w.warehouse_id }} · {{ w.available_qty }} 件 · 库存池 {{ w.pool }}
          <small>{{ time(w.observed_at) }} · 请求 {{ w.request_id }} · 批次 {{ w.run_id }}</small>
        </p>
        <small v-for="(n, k) in site.allocation" :key="k">库存池 {{ k }} · 本站预留 {{ n }} 件</small>
        <button v-if="site.id !== product" @click="emit('open', site.shop_id, site.id)">
          打开本站商品档案
        </button>
        <button
          v-if="
            site.id !== product &&
            !site.blockers.length &&
            site.shop_id !== view.link.shop_id &&
            can('ecom:action:create') &&
            can('ecom:action:query')
          "
          @click="emit('publish', site.shop_id, site.id)"
        >
          跨站刊登到 {{ site.name }}
        </button>
      </article>
      <p v-if="!view.link.group_code">此商品尚未关联同款。须先同步本店的 TikTok Shop 库存。</p>
      <details v-if="view.link.group_code && can('ecom:product:allocate')">
        <summary>分配本站库存</summary>
        <p>填写本站预留总量，填 0 释放。预留只用于内部规划，不修改 TikTok Shop 库存。</p>
        <p v-if="!view.free">权限或库存快照不完整，仅允许减少当前预留。</p>
        <form
          class="fields"
          v-for="pool of Object.keys(quantities)"
          :key="pool"
          @submit.prevent="reserve(pool)"
        >
          <label>
            库存池 {{ pool }} · 本站预留
            <input type="number" v-model.number="quantities[pool]" min="0" step="1" required />
          </label>
          <span v-if="view.free" :class="{ alert: view.free[pool] < 0 }">
            剩余可分配 {{ view.free[pool] }} 件{{ view.free[pool] < 0 ? '，请减少预留' : '' }}
          </span>
          <button
            :disabled="busy || !!activeLock(pool) || quantities[pool] === (view.link.allocation[pool] || 0)"
          >
            保存 {{ pool }}
          </button>
        </form>
        <template v-if="view.locks">
          <h4>仓库锁库单</h4>
          <p>保存内部预留后可申请锁库，批准后发送给对应仓库。释放仓库锁定后还需单独调整本站预留。</p>
          <template v-for="(n, pool) in view.link.allocation" :key="pool">
            <button
              v-if="n && !activeLock(String(pool)) && view.free"
              :disabled="busy"
              @click="lockAction(String(pool))"
            >
              申请锁库 {{ pool }} · {{ n }} 件
            </button>
          </template>
          <article v-for="row in view.locks" :key="row.id">
            <b>
              {{ row.source_mode === 'DEMO' ? '合成仓库' : '正式仓库' }} · {{ row.pool }} · {{ row.units }} 件
              · {{ lockStates[row.state] }}
            </b>
            <p>{{ row.id }} · 申请 {{ row.requester }} {{ row.approver ? ' · 确认 ' + row.approver : '' }}</p>
            <small v-if="row.lock_ref">
              锁库查回 {{ row.lock_ref }} {{ row.release_ref ? ' · 释放查回 ' + row.release_ref : '' }}
            </small>
            <button
              v-if="['LOCKING', 'RELEASING'].includes(row.state)"
              :disabled="busy"
              @click="lockAction(row.pool, 'verify', row)"
            >
              只读核实仓库回执
            </button>
            <button
              v-if="['PENDING', 'LOCKING'].includes(row.state)"
              :disabled="busy"
              @click="lockAction(row.pool, 'approve', row)"
            >
              {{ row.state === 'PENDING' ? '批准并锁库' : '原单重试锁库' }}
            </button>
            <button
              v-if="row.state === 'PENDING'"
              :disabled="busy"
              @click="lockAction(row.pool, 'cancel', row)"
            >
              取消锁库申请
            </button>
            <button
              v-if="['LOCKED', 'RELEASING'].includes(row.state)"
              :disabled="busy"
              @click="lockAction(row.pool, 'release', row)"
            >
              {{ row.state === 'LOCKED' ? '确认释放仓库锁定' : '原单重试释放' }}
            </button>
          </article>
        </template>
      </details>
      <template v-if="can('ecom:product:sites')">
        <div class="actions">
          <button :disabled="!options.length || busy" @click="editing = !editing">
            {{ editing ? '收起关联表单' : '设置同款关联' }}
          </button>
          <button v-if="view.link.group_code && editing" :disabled="busy" @click="act('clear')">
            解除本站关联
          </button>
        </div>
        <form class="form-stack" v-if="editing" @submit.prevent="act('save')">
          <small>
            仅将同一实物规格填成相同的同款编码。共用数量的仓库填写相同库存池，独立库存请使用不同编码。编码用字母、数字、短横线或下划线。各站点草案单独维护和送审。
          </small>
          <label>
            同款编码
            <input v-model.trim="code" maxlength="64" required />
          </label>
          <label>
            平台商品
            <select v-model="target" @change="pools = {}" required>
              <option v-for="w in options" :value="key(w)" :key="key(w)">
                {{ w.source_mode }} · {{ w.remote_id }} · {{ w.sku_id }}
              </option>
            </select>
          </label>
          <label v-for="w in selected" :key="w.warehouse_id">
            {{ w.warehouse_id }} 实物库存池
            <input v-model.trim="pools[w.warehouse_id]" required maxlength="64" />
          </label>
          <button class="primary" :disabled="busy || !selected.length">保存本站关联</button>
        </form>
      </template>
    </template>
  </section>
</template>
<style scoped>
.sites {
  overflow-wrap: anywhere;
}
.sites small {
  display: block;
}
.sites .inset {
  margin: 12px 0;
}
.sites select {
  width: 100%;
}
</style>
