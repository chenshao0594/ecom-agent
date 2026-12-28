<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { system } from './auth'
import { scopeNames, type RecordRow, type Resource } from './iam'
const props = defineProps<{ role: RecordRow; mode: 'menu' | 'scope' }>()
const emit = defineEmits<{ saved: []; cancel: [] }>()
const options = ref<RecordRow[]>([]),
  selected = ref<number[]>([]),
  resources = ref<Resource[]>([]),
  scope = ref<Record<string, number>>({}),
  query = ref(''),
  ready = ref(false),
  busy = ref(false),
  error = ref('')
const pages = computed(() =>
  options.value
    .filter((m) => m.type === 2)
    .map((page) => ({
      page,
      parent: options.value.find((n) => n.id === page.parentId)?.name,
      buttons: options.value.filter((n) => n.type === 3 && n.parentId === page.id),
    }))
    .filter((g) =>
      [g.page, ...g.buttons].some((item) => (item.name + item.permission).includes(query.value.trim())),
    ),
)
function select(ids: number[], add: boolean) {
  selected.value = add
    ? [...new Set([...selected.value, ...ids])]
    : selected.value.filter((id) => !ids.includes(id))
}
onMounted(async () => {
  try {
    if (props.mode === 'menu') {
      ;[options.value, selected.value] = await Promise.all([
        system<RecordRow[]>('/menu/simple-list'),
        system<number[]>('/permission/list-role-menus?roleId=' + props.role.id),
      ])
    } else {
      const [catalog, grants] = await Promise.all([
        system<Resource[]>('/permission/resources'),
        system<{ resourceCode: string; dataScope: number }[]>(
          '/permission/doc-scopes?roleId=' + props.role.id,
        ),
      ])
      resources.value = catalog
      for (const resource of catalog)
        scope.value[resource.resourceCode] =
          grants.find((g) => g.resourceCode === resource.resourceCode)?.dataScope || 0
    }
    ready.value = true
  } catch (e) {
    error.value = (e as Error).message
  }
})
async function save() {
  busy.value = true
  try {
    const roleId = props.role.id
    if (props.mode === 'menu')
      await system('/permission/assign-role-menu', 'POST', { roleId, menuIds: selected.value })
    else
      await system('/permission/doc-scopes', 'PUT', {
        roleId,
        scopes: Object.entries(scope.value)
          .filter(([, value]) => value)
          .map(([resourceCode, dataScope]) => ({ resourceCode, dataScope })),
      })
    emit('saved')
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
</script>
<template>
  <form @submit.prevent="save">
    <p class="alert" role="alert" v-if="error">{{ error }}</p>
    <template v-if="mode === 'menu'">
      <p>页面和操作分别授权。选中页面只开放对应入口，所需的上级目录会自动显示。</p>
      <div class="toolbar">
        <input v-model="query" type="search" placeholder="查找页面、操作或权限标识" aria-label="筛选菜单" />
        <button type="button" class="link" @click="selected = []">清空选择</button>
      </div>
      <section class="grant-page" v-for="{ page, parent, buttons } in pages" :key="page.id">
        <header>
          <label class="check">
            <input type="checkbox" v-model="selected" :value="page.id" :aria-label="page.name" />
            <b>{{ page.name }}</b>
          </label>
          <small>{{ parent }}</small>
          <button class="link" type="button" @click="select([page.id, ...buttons.map((b) => b.id)], true)">
            整页全选
          </button>
          <button class="link" type="button" @click="select([page.id, ...buttons.map((b) => b.id)], false)">
            取消
          </button>
        </header>
        <div class="actions" v-if="buttons.length">
          <label class="check" v-for="b in buttons" :key="b.id" :title="b.permission">
            <input type="checkbox" v-model="selected" :value="b.id" />
            {{ b.name }}
          </label>
        </div>
      </section>
      <p v-if="ready && !pages.length" class="empty">没有符合条件的菜单</p>
    </template>
    <template v-else>
      <p>部门决定默认范围。多个角色对同一单据的授权取并集，不影响其他单据。店铺范围和套餐限制始终生效。</p>
      <label class="scope" v-for="item in resources" :key="item.resourceCode">
        {{ item.resourceName }}
        <select v-model="scope[item.resourceCode]" :aria-label="item.resourceName">
          <option :value="0">沿用部门默认范围</option>
          <option v-for="value in item.scopes" :key="value" :value="value">
            追加 · {{ scopeNames[value] }}
          </option>
        </select>
      </label>
    </template>
    <footer>
      <small v-if="mode === 'menu'">已选 {{ selected.length }} 项</small>
      <button type="button" @click="emit('cancel')">取消</button>
      <button type="submit" class="primary" :disabled="!ready || busy">
        {{ busy ? '正在保存' : '保存授权' }}
      </button>
    </footer>
  </form>
</template>
<style scoped>
p {
  color: var(--muted);
  margin: 8px 0 14px;
}
.grant-page {
  border-top: 1px solid var(--border);
  padding: 12px 2px;
}
header,
.toolbar,
.scope,
footer {
  display: flex;
  align-items: center;
  gap: 12px;
}
header,
.toolbar {
  flex-wrap: wrap;
}
header small,
.toolbar input,
footer small {
  margin-right: auto;
}
.toolbar input {
  flex: 1;
  min-width: 140px;
}
.actions {
  margin: 10px 0 0;
  gap: 12px 20px;
}
.check {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  color: inherit;
}
.check input {
  width: 16px;
  height: 16px;
  accent-color: var(--blue);
}
.scope {
  justify-content: space-between;
  border-top: 1px solid var(--border);
  padding: 15px 0;
}
.scope select {
  width: 52%;
}
footer {
  position: sticky;
  bottom: 0;
  background: white;
  padding: 14px 0;
  justify-content: flex-end;
  border-top: 1px solid var(--border);
}
</style>
