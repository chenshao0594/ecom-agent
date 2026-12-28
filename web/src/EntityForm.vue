<script setup lang="ts">
import { computed, ref, reactive } from 'vue'
import { type Entity, type RecordRow, labels, scopeNames, portals, menuTypes, depthFirst } from './iam'
import { can } from './access'
import { type Shop } from './api'
import { system } from './auth'
const p = defineProps<{
  kind: Entity
  row?: RecordRow
  items: RecordRow[]
  roles: RecordRow[]
  depts: RecordRow[]
  shops: Shop[]
  merchant: boolean
}>()
const emit = defineEmits<{ saved: []; cancel: [] }>()
const f = reactive({
  id: p.row?.id,
  name: p.row?.name || '',
  username: p.row?.username || '',
  nickname: p.row?.nickname || '',
  email: p.row?.email || '',
  mobile: p.row?.mobile || '',
  password: '',
  remark: p.row?.remark || '',
  deptId: p.row?.deptId || null,
  status: p.row?.status || 0,
  sort: p.row?.sort || 0,
  roleIds: [] as number[],
  shopIds: [] as string[],
  code: p.row?.code || '',
  parentId: p.row?.parentId || 0,
  dataScopeType: p.row?.dataScopeType || 5,
  type: p.row?.type || 1,
  permission: p.row?.permission || '',
  path: p.row?.path || '',
  component: p.row?.component || '',
  capability: p.row?.capability || '',
  portal: p.row?.portal || 'W',
  visible: p.row?.visible ?? true,
  icon: p.row?.icon || '',
  keepAlive: p.row?.keepAlive ?? true,
})
const error = ref(''),
  busy = ref(false)
const parent = computed(() => p.items.find((x) => x.id === f.parentId))
const options = computed(() =>
  depthFirst(p.items).filter(
    (t) => t.id !== f.id && (p.kind === 'dept' || t.type === (f.type === 3 ? 2 : 1)),
  ),
)
const registered = computed(() =>
  p.items.filter((x) => x.type === 2 && x.builtin && (x.portal === f.portal || x.portal === 'A')),
)
function typeChanged() {
  f.parentId = 0
  f.path = ''
  f.component = ''
  f.permission = ''
  f.capability = ''
}
function parentChanged() {
  const item = parent.value
  if (!item) return
  if (item.portal !== 'A') f.portal = item.portal
  f.capability = item.capability
}
function selectComponent() {
  const item = registered.value.find((x) => x.component === f.component)
  if (item) {
    f.permission = item.permission
    f.capability = item.capability
  }
}
async function save() {
  const {
    id,
    name,
    sort,
    status,
    remark,
    username,
    nickname,
    password,
    deptId,
    mobile,
    email,
    code,
    roleIds,
    shopIds,
    parentId,
    dataScopeType,
    type,
    path,
    component,
    permission,
    portal,
    capability,
    visible,
    icon,
    keepAlive,
  } = f
  const payload = {
    user: {
      id,
      username,
      nickname,
      mobile,
      email,
      deptId,
      remark,
      status,
      password: id ? undefined : password,
      roleIds: !id && can('system:permission:assign-user-role') ? roleIds : undefined,
      shopIds: !id && p.merchant && can('system:shop:assign') ? shopIds : undefined,
    },
    role: { id, name, code, status, sort, remark },
    dept: { id, name, parentId, dataScopeType, status, sort },
    menu: {
      id,
      name,
      parentId,
      type,
      path,
      component,
      permission,
      sort,
      status,
      portal,
      capability,
      visible,
      icon,
      keepAlive,
    },
  }[p.kind]
  busy.value = true
  error.value = ''
  try {
    await system('/' + p.kind + (id ? '/update' : '/create'), id ? 'PUT' : 'POST', payload)
    emit('saved')
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
</script>
<template>
  <form class="form-stack" @submit.prevent="save">
    <div class="grid">
      <template v-if="kind === 'user'">
        <label>
          登录账号
          <input
            v-model.trim="f.username"
            required
            minlength="2"
            maxlength="40"
            autocomplete="off"
            :readonly="!!row"
          />
        </label>
        <label>
          用户姓名
          <input v-model.trim="f.nickname" required maxlength="64" />
        </label>
        <label v-if="!row">
          初始密码
          <input
            type="password"
            v-model="f.password"
            minlength="10"
            maxlength="70"
            required
            placeholder="至少 10 位"
            autocomplete="new-password"
          />
        </label>
        <label>
          所属部门
          <select v-model="f.deptId">
            <option :value="null">未分配部门</option>
            <option v-for="d in depthFirst(depts)" :key="d.id" :value="d.id">
              {{ '　'.repeat(d.depth) + d.name }}
            </option>
          </select>
        </label>
        <label>
          手机号码
          <input type="tel" v-model.trim="f.mobile" maxlength="32" />
        </label>
        <label>
          邮箱
          <input type="email" v-model.trim="f.email" maxlength="128" />
        </label>
      </template>
      <template v-else>
        <label>
          {{ labels[kind] }}名称
          <input v-model.trim="f.name" maxlength="64" required />
        </label>
        <label v-if="kind === 'role'">
          角色标识
          <input v-model.trim="f.code" required maxlength="64" placeholder="如 store_sales" />
        </label>
        <label v-if="kind === 'menu'">
          菜单类型
          <select v-model="f.type" :disabled="!!row" @change="typeChanged">
            <option v-for="(label, id) in menuTypes" :key="id" :value="Number(id)">{{ label }}</option>
          </select>
        </label>
        <label v-if="kind === 'dept' || kind === 'menu'">
          上级{{ labels[kind] }}
          <select v-model="f.parentId" :disabled="row?.builtin" @change="parentChanged">
            <option v-if="kind === 'dept' || f.type !== 3" :value="0">顶级</option>
            <option v-for="n in options" :key="n.id" :value="n.id">
              {{ '　'.repeat(n.depth) + n.name }}
            </option>
          </select>
        </label>
        <label v-if="kind === 'dept'">
          默认数据范围
          <select v-model="f.dataScopeType">
            <option v-for="(text, value) in scopeNames" :key="value" :value="Number(value)">
              {{ text }}
            </option>
          </select>
        </label>
        <template v-if="kind === 'menu'">
          <label>
            应用入口
            <select v-model="f.portal" :disabled="!!row || (!!parent && parent.portal !== 'A')">
              <option v-for="(name, key) in portals" :key="key" :value="key">{{ name }}</option>
            </select>
          </label>
          <label v-if="f.type === 2">
            页面组件
            <select v-model="f.component" @change="selectComponent" :disabled="row?.builtin" required>
              <option value="">请选择已注册页面</option>
              <option v-for="c in registered" :key="c.id" :value="c.component">{{ c.name }}</option>
            </select>
          </label>
          <label v-if="f.type === 2">
            路由路径
            <input v-model.trim="f.path" required :readonly="row?.builtin" placeholder="如 my-orders" />
          </label>
          <label v-if="f.type !== 1">
            权限标识
            <input
              v-model.trim="f.permission"
              maxlength="100"
              :readonly="row?.builtin || f.type === 2"
              required
              placeholder="如 ecom:order:export"
            />
          </label>
          <label v-if="f.type !== 3" class="choice">
            <input type="checkbox" v-model="f.visible" />
            在导航中显示
          </label>
        </template>
        <label>
          显示顺序
          <input type="number" v-model.number="f.sort" min="0" required />
        </label>
      </template>
      <label>
        状态
        <select v-model="f.status">
          <option :value="0">启用</option>
          <option :value="1">停用</option>
        </select>
      </label>
    </div>
    <label v-if="kind === 'role' || kind === 'user'">
      备注
      <input v-model.trim="f.remark" maxlength="500" />
    </label>
    <template v-if="kind === 'user' && !row">
      <fieldset v-if="can('system:permission:assign-user-role')">
        <legend>分配角色</legend>
        <label class="choice" v-for="role in roles" :key="role.id">
          <input type="checkbox" v-model="f.roleIds" :value="role.id" />
          {{ role.name }}
        </label>
      </fieldset>
      <fieldset v-if="merchant && can('system:shop:assign')">
        <legend>可访问店铺</legend>
        <label class="choice" v-for="shop in shops" :key="shop.id">
          <input type="checkbox" v-model="f.shopIds" :value="shop.id" />
          {{ shop.name }}
        </label>
      </fieldset>
      <small>新用户默认没有菜单权限。企业系统管理员可以访问本企业所有店铺。</small>
    </template>
    <small v-if="kind === 'role'">保存后可在角色列表中分配菜单、按钮和各类单据的数据范围。</small>
    <small v-if="kind === 'dept'">部门默认范围是所有单据的基础。角色只能追加范围。</small>
    <small v-if="kind === 'menu'">
      菜单目录由平台统一维护。停用目录会停用子项，隐藏仅影响导航。新按钮需在对应功能中使用相同的权限标识。
    </small>
    <p v-if="error" class="alert" role="alert">{{ error }}</p>
    <div class="actions">
      <button type="button" @click="emit('cancel')">取消</button>
      <button class="primary" :disabled="busy">{{ busy ? '正在保存' : '保存' }}</button>
    </div>
  </form>
</template>
<style scoped>
.grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 14px;
}
.grid label {
  min-width: 0;
}
.grid input,
.grid select {
  width: 100%;
  min-width: 0;
}
fieldset {
  display: flex;
  gap: 12px;
  flex-wrap: wrap;
  border: 1px solid var(--border);
  border-radius: 10px;
  padding: 14px;
}
.choice {
  display: inline-flex;
  gap: 7px;
  align-items: center;
}
.choice input {
  width: 16px;
  height: 16px;
  accent-color: var(--blue);
}
@media (max-width: 570px) {
  .grid {
    grid-template-columns: 1fr;
  }
}
</style>
