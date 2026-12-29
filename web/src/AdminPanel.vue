<script setup lang="ts">
import { computed, ref, onMounted } from 'vue'
import { Plus, Download, Upload, Search, X, ShieldCheck, Network, Users, ListTree } from 'lucide-vue-next'
import { system } from './auth'
import { api, type Shop } from './api'
import { can, refreshAccess } from './access'
import {
  type Entity,
  type RecordRow,
  scopeNames,
  menuTypes,
  portals,
  labels,
  depthFirst,
  downloadSheet,
  importSheet,
} from './iam'
import RoleGrants from './RoleGrants.vue'
import EntityForm from './EntityForm.vue'
const p = defineProps<{
  page: string
  identity: { id: number; username: string }
  base: string
  shops: Shop[]
}>()
const kind = p.page.slice(0, -1) as Entity
const label = labels[kind],
  icon = { user: Users, role: ShieldCheck, dept: Network, menu: ListTree }[kind]
const query = ref(''),
  status = ref(''),
  deptFilter = ref(''),
  pageNo = ref(1),
  total = ref(0),
  size = 15
const error = ref(''),
  message = ref(''),
  busy = ref(false)
const rows = ref<RecordRow[]>([]),
  depts = ref<RecordRow[]>([]),
  roles = ref<RecordRow[]>([])
type Mode =
  'create' | 'edit' | 'menu' | 'scope' | 'roles' | 'password' | 'shops' | 'import' | 'delete' | 'status'
const mode = ref<Mode>(),
  current = ref<RecordRow>(),
  dialog = ref<HTMLDialogElement>(),
  modalError = ref('')
const titles: Record<Mode, string> = {
  create: '新增' + label,
  edit: '编辑' + label,
  menu: '菜单权限',
  scope: '数据权限',
  roles: '分配角色',
  password: '重置密码',
  shops: '分配店铺',
  import: '导入用户',
  delete: '删除' + label,
  status: '变更状态',
}
const opening = ref(false)
const saving = ref(false)
const roleOptions = ref<(Pick<RecordRow, 'id' | 'name' | 'code' | 'status'> & { assigned: number })[]>([])
const choices = ref<(number | string)[]>([]),
  password = ref(''),
  file = ref<File>()
const allowed = (op: string) => can('system:' + kind + ':' + op)
const isTree = kind === 'menu' || kind === 'dept'
const tree = computed(() => (isTree ? depthFirst(rows.value) : rows.value.map((r) => ({ ...r, depth: 0 }))))
const visible = computed(() =>
  tree.value.filter(
    (row) =>
      !isTree ||
      ((row.name + row.permission).includes(query.value.trim()) &&
        (status.value === '' || row.status === Number(status.value))),
  ),
)
async function load() {
  busy.value = true
  error.value = ''
  try {
    if (isTree) {
      rows.value = await system<RecordRow[]>('/' + kind + '/list')
    } else {
      const filters = new URLSearchParams({ pageNo: String(pageNo.value), pageSize: String(size) })
      if (query.value.trim()) filters.set(kind === 'user' ? 'username' : 'name', query.value.trim())
      if (status.value !== '') filters.set('status', status.value)
      if (kind === 'user' && deptFilter.value) filters.set('deptId', deptFilter.value)
      const result = await system<{ list: RecordRow[]; total: number }>('/' + kind + '/page?' + filters)
      rows.value = result.list
      total.value = result.total
      if (kind === 'user') {
        depts.value = await system<RecordRow[]>('/dept/simple-list')
        if (can('system:permission:assign-user-role'))
          roles.value = await system<RecordRow[]>('/role/simple-list')
      }
    }
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
async function open(action: Mode, row?: RecordRow) {
  if (busy.value || opening.value || saving.value || mode.value) return
  opening.value = true
  modalError.value = error.value = message.value = ''
  try {
    let selected: (number | string)[] = []
    if (action === 'roles') {
      const options = await system<typeof roleOptions.value>(
        '/permission/list-user-roles?includeOptions=true&userId=' + row!.id,
      )
      roleOptions.value = options
      selected = options.filter((role) => role.assigned).map((role) => role.id)
    }
    if (action === 'shops') selected = await api<string[]>(p.base + '/members/' + row!.username + '/shops')
    if (!dialog.value?.isConnected) return
    current.value = row
    choices.value = selected
    password.value = ''
    file.value = undefined
    mode.value = action
    dialog.value.showModal()
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    opening.value = false
  }
}
function close() {
  if (saving.value) return
  dialog.value?.close()
  mode.value = undefined
  password.value = ''
  file.value = undefined
}
function saved(note = '已保存') {
  if (mode.value === 'delete' && rows.value.length === 1 && pageNo.value > 1) pageNo.value--
  saving.value = false
  close()
  message.value = note
  void load()
  refreshAccess()
}
async function save() {
  if (saving.value) return
  saving.value = true
  const action = mode.value
  const selected = [...choices.value]
  modalError.value = ''
  try {
    const row = current.value
    if (action === 'import') {
      if (!file.value) throw new Error('请选择工作簿')
      const count = await importSheet(file.value)
      saved('已导入 ' + count + ' 个用户，请分配角色与店铺范围')
      return
    }
    if (!row) return
    if (action === 'roles')
      await system('/permission/assign-user-role', 'POST', {
        userId: row.id,
        roleIds: selected,
        expectedRoleIds: roleOptions.value.filter((role) => role.assigned).map((role) => role.id),
      })
    if (action === 'shops')
      await api(p.base + '/members/' + row.username + '/shops', 'PUT', { shops: selected })
    if (action === 'password')
      await system('/user/update-password', 'PUT', { id: row.id, password: password.value })
    if (action === 'status')
      await system('/user/update-status', 'PUT', { id: row.id, status: row.status === 0 ? 1 : 0 })
    if (action === 'delete') await system('/' + kind + '/delete?id=' + row.id, 'DELETE')
    saved()
  } catch (e) {
    modalError.value = (e as Error).message
  } finally {
    saving.value = false
  }
}
async function download(template = false) {
  try {
    await downloadSheet(
      template ? 'user/get-import-template' : kind === 'user' ? 'user/export' : 'role/export-excel',
      template ? '用户导入模板' : label + '列表',
    )
  } catch (e) {
    if (mode.value) modalError.value = (e as Error).message
    else error.value = (e as Error).message
  }
}
function move(delta: number) {
  pageNo.value += delta
  void load()
}
function search() {
  pageNo.value = 1
  void load()
}
onMounted(load)
</script>
<template>
  <section class="iam">
    <div class="page-heading" v-if="base">
      <h1>{{ label }}管理</h1>
    </div>
    <div class="panel">
      <div class="section-head">
        <h2>
          <component :is="icon" :size="19" />
          {{ label }}列表
          <small>{{ isTree ? visible.length : total }}</small>
        </h2>
        <div class="actions">
          <button v-if="kind === 'user' && allowed('import')" @click="open('import')">
            <Upload :size="15" />
            导入
          </button>
          <button v-if="allowed('export')" @click="download()">
            <Download :size="15" />
            导出
          </button>
          <button v-if="allowed('create')" class="primary" @click="open('create')">
            <Plus :size="16" />
            新增{{ label }}
          </button>
        </div>
      </div>
      <form class="filters" @submit.prevent="search">
        <input
          type="search"
          v-model="query"
          :aria-label="'搜索' + label"
          :placeholder="kind === 'user' ? '账号或姓名' : label + '名称'"
        />
        <select v-if="kind === 'user'" v-model="deptFilter" aria-label="按部门筛选" @change="search">
          <option value="">全部部门</option>
          <option v-for="d in depthFirst(depts)" :key="d.id" :value="String(d.id)">
            {{ '　'.repeat(d.depth) + d.name }}
          </option>
        </select>
        <select v-model="status" aria-label="按状态筛选" @change="search">
          <option value="">全部状态</option>
          <option value="0">启用</option>
          <option value="1">停用</option>
        </select>
        <button :disabled="busy">
          <Search :size="16" />
          查询
        </button>
      </form>
      <p v-if="error" role="alert" class="alert">{{ error }}</p>
      <p v-if="message" role="status" class="success">{{ message }}</p>
      <div class="table-frame">
        <table>
          <thead>
            <tr>
              <th>{{ label }}名称</th>
              <th>
                {{ { user: '部门与角色', role: '角色类型', menu: '类型与入口', dept: '默认数据范围' }[kind] }}
              </th>
              <th>状态</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="r in visible" :key="r.id">
              <td :style="{ paddingLeft: 12 + r.depth * 19 + 'px' }">
                <strong>{{ kind === 'user' ? r.nickname : r.name }}</strong>
                <small>
                  {{
                    kind === 'user'
                      ? r.username
                      : kind === 'role'
                        ? r.code
                        : kind === 'menu'
                          ? r.permission || r.path
                          : '编号 ' + r.id
                  }}
                </small>
              </td>
              <td v-if="kind === 'user'">
                {{ r.deptName || '未分配部门' }}
                <small>{{ r.roleNames.join('、') || '未分配角色' }}</small>
              </td>
              <td v-if="kind === 'role'">
                {{ r.type === 1 ? '内置角色' : '自定义角色' }}
                <small>{{ r.remark }}</small>
              </td>
              <td v-if="kind === 'dept'">{{ scopeNames[r.dataScopeType] }}</td>
              <td v-if="kind === 'menu'">
                {{ menuTypes[r.type] }}
                <small>{{ portals[r.portal] }} {{ r.visible ? '' : ' · 隐藏' }}</small>
              </td>
              <td>
                <span class="state" :class="{ off: r.status }">{{ r.status ? '停用' : '启用' }}</span>
              </td>
              <td>
                <small v-if="kind === 'user' && r.id === identity.id">当前账号</small>
                <small v-else-if="kind === 'role' && r.type === 1">内置授权</small>
                <div class="ops" v-else>
                  <button class="link" v-if="allowed('update')" @click="open('edit', r)">编辑</button>
                  <template v-if="kind === 'user'">
                    <button
                      class="link"
                      v-if="can('system:permission:assign-user-role')"
                      @click="open('roles', r)"
                    >
                      分配角色
                    </button>
                    <button
                      class="link"
                      v-if="base && can('system:shop:assign') && !r.roleNames.includes('系统管理员')"
                      @click="open('shops', r)"
                    >
                      分配店铺
                    </button>
                    <button class="link" v-if="allowed('update-password')" @click="open('password', r)">
                      重置密码
                    </button>
                    <button class="link" v-if="allowed('update')" @click="open('status', r)">
                      {{ r.status ? '启用' : '停用' }}
                    </button>
                  </template>
                  <template v-if="kind === 'role'">
                    <button
                      class="link"
                      v-if="can('system:permission:assign-role-menu')"
                      @click="open('menu', r)"
                    >
                      菜单权限
                    </button>
                    <button
                      class="link"
                      v-if="can('system:permission:assign-user-role')"
                      @click="open('scope', r)"
                    >
                      数据权限
                    </button>
                  </template>
                  <button
                    v-if="allowed('delete') && !r.builtin"
                    class="link danger"
                    @click="open('delete', r)"
                  >
                    删除
                  </button>
                </div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <p v-if="!visible.length" class="empty">{{ busy ? '正在读取…' : '没有符合条件的' + label }}</p>
      <div v-if="!isTree && total > size" class="actions">
        <button :disabled="busy || pageNo === 1" @click="move(-1)">上一页</button>
        <span>{{ pageNo }} / {{ Math.ceil(total / size) }}</span>
        <button :disabled="busy || pageNo * size >= total" @click="move(1)">下一页</button>
      </div>
    </div>
    <dialog ref="dialog" aria-labelledby="panel-title" @cancel.prevent="close">
      <template v-if="mode">
        <header class="section-head">
          <h2 id="panel-title">
            {{ titles[mode] }}{{ current ? ' · ' + (current.name || current.username) : '' }}
          </h2>
          <button class="icon" aria-label="关闭" :disabled="saving" @click="close"><X :size="19" /></button>
        </header>
        <EntityForm
          v-if="mode === 'create' || mode === 'edit'"
          :kind="kind"
          :row="current"
          :roles="roles"
          :depts="depts"
          :items="rows"
          :shops="shops"
          :merchant="!!base"
          @saved="saved()"
          @cancel="close"
        />
        <RoleGrants
          v-else-if="(mode === 'menu' || mode === 'scope') && current"
          :role="current"
          :mode="mode"
          @saved="saved()"
          @cancel="close"
        />
        <form v-else class="form-stack" @submit.prevent="save">
          <p class="alert" v-if="modalError" role="alert">{{ modalError }}</p>
          <template v-if="mode === 'roles'">
            <p>多个角色的授权合并生效。取消所有角色后，该用户将失去所有菜单与按钮权限。</p>
            <label v-for="r in roleOptions" :key="r.id" class="choice">
              <input type="checkbox" :value="r.id" v-model="choices" />
              {{ r.name }}
              <small>{{ r.code }}{{ r.status === 1 ? ' · 已停用，取消后不可重新分配' : '' }}</small>
            </label>
          </template>
          <template v-if="mode === 'shops'">
            <p>用户只能访问所选店铺中符合数据权限的记录。</p>
            <label v-for="shop in shops" :key="shop.id" class="choice">
              <input type="checkbox" :value="shop.id" v-model="choices" />
              {{ shop.name }}
            </label>
          </template>
          <label v-if="mode === 'password'">
            新密码
            <input
              v-model="password"
              type="password"
              minlength="10"
              maxlength="70"
              autocomplete="new-password"
              required
            />
            重置后该用户的所有终端均须重新登录。
          </label>
          <template v-if="mode === 'import'">
            <button type="button" class="link" @click="download(true)">下载用户导入模板</button>
            <p>仅新增账号。请在模板中填写账号、姓名和初始密码，可指定部门编号。导入后分配角色和店铺。</p>
            <input
              type="file"
              accept=".xlsx"
              @change="file = ($event.target as HTMLInputElement).files?.[0]"
              required
            />
          </template>
          <p v-if="mode === 'delete'">
            确定删除该{{ label }}？已有授权会一并撤销。{{
              kind === 'user' ? '历史记录保留原归属，账号名不会重用。' : ''
            }}
          </p>
          <p v-if="mode === 'status'">
            {{ current?.status ? '确定重新启用账号？' : '停用后将立即退出该用户所有终端，确定继续？' }}
          </p>
          <div class="actions">
            <button type="button" :disabled="saving" @click="close">取消</button>
            <button :disabled="busy || saving" class="primary">确认</button>
          </div>
        </form>
      </template>
    </dialog>
  </section>
</template>
<style scoped>
.iam {
  min-width: 0;
}
.iam .panel {
  padding: 20px;
}
.section-head,
.filters,
.ops {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
}
.section-head {
  justify-content: space-between;
}
.section-head .actions {
  margin: 0;
}
.filters {
  margin: 18px 0;
}
.filters input {
  flex: 1;
  max-width: 300px;
  min-width: 145px;
}
.filters select {
  width: auto;
  max-width: 180px;
}
.table-frame {
  overflow: auto;
  max-width: 100%;
}
table {
  border-collapse: collapse;
  width: 100%;
  text-align: left;
  min-width: 600px;
}
th {
  background: #f4f7fb;
  font-size: 13px;
  color: #52637b;
}
td,
th {
  padding: 13px 12px;
  border-bottom: 1px solid #e9eef5;
  vertical-align: middle;
}
td {
  min-width: 72px;
  white-space: normal;
  overflow-wrap: anywhere;
}
td:first-child {
  min-width: 175px;
}
td:last-child {
  width: 38%;
}
td small {
  display: block;
  overflow-wrap: anywhere;
}
.state {
  display: inline-flex;
  font-size: 12px;
  padding: 3px 9px;
  background: #e4f6ef;
  color: #146f54;
  border-radius: 8px;
  white-space: nowrap;
}
.state.off {
  background: #f0f2f6;
  color: #617188;
}
.danger {
  color: #bc4453;
}
.ops button {
  font-size: 13px;
  padding: 0;
}
dialog {
  width: min(650px, 94vw);
  max-height: 88dvh;
  border: 1px solid var(--border);
  padding: 0 22px 12px;
  color: inherit;
  border-radius: 16px;
  box-shadow: 0 14px 40px #12254720;
}
dialog::backdrop {
  background: #12234066;
}
dialog header {
  position: sticky;
  top: 0;
  background: white;
  padding: 17px 0;
  z-index: 1;
  border-bottom: 1px solid var(--border);
  margin-bottom: 15px;
}
.choice {
  display: flex;
  align-items: center;
  gap: 10px;
}
.choice input {
  width: 16px;
  height: 16px;
  accent-color: var(--blue);
}
@media (max-width: 680px) {
  .iam .panel {
    padding: 12px;
  }
  .filters input {
    max-width: none;
    width: 100%;
  }
  .filters select {
    max-width: 100%;
  }
  .filters {
    gap: 7px;
  }
}
</style>
