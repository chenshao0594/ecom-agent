<script setup lang="ts">
import { ref, watch } from 'vue'
import { api, time } from './api'

const props = defineProps<{ labels: Record<string, string>; tenant: string }>()
type Rule = {
  revision: number
  enabled: boolean
  handler?: string
  backup?: string
  response_minutes: number
  actor: string
  created_at: string
}
type Snapshot = {
  workspace: { id: string; name: string; login_name: string }
  category: string
  rows: Rule[]
}
const endpoint = '/api/platform/usage/alerts/duty'
const category = ref('ACTION')
const current = ref<Snapshot>()
const handler = ref(''),
  backup = ref(''),
  minutes = ref(30),
  busy = ref(false),
  error = ref('')
let generation = 0
watch(
  () => [category.value, props.tenant],
  () => {
    generation++
    current.value = undefined
    handler.value = backup.value = error.value = ''
    busy.value = false
  },
)
async function load(publish?: boolean) {
  if (busy.value || !props.tenant.trim()) return
  const login = props.tenant.trim()
  const key = category.value
  const id = ++generation
  busy.value = true
  error.value = ''
  try {
    if (publish !== undefined) {
      if (!current.value || current.value.category !== key || current.value.workspace.login_name !== login)
        return
      await api(endpoint, 'POST', {
        tenant: current.value.workspace.id,
        category: key,
        revision: current.value.rows[0]?.revision || 0,
        handler: handler.value,
        backup: backup.value,
        minutes: minutes.value,
        enabled: publish,
      })
    }
    const result = await api<Snapshot>(endpoint + '?' + new URLSearchParams({ login, category: key }))
    if (id !== generation) return
    current.value = result
    handler.value = result.rows[0]?.handler || ''
    backup.value = result.rows[0]?.backup || ''
    minutes.value = result.rows[0]?.response_minutes || 30
  } catch (e) {
    if (id === generation) error.value = (e as Error).message
  } finally {
    if (id === generation) busy.value = false
  }
}
</script>
<template>
  <details>
    <summary>自动值班规则</summary>
    <p>先在上方填写一家企业的简称。规则用于此类新告警。已分派的告警保留原规则，人工转派优先。</p>
    <div class="actions">
      <label>
        值班告警类别
        <select v-model="category" :disabled="busy">
          <option v-for="(name, key) in labels" :key="key" :value="key">{{ name }}</option>
        </select>
      </label>
      <button :disabled="busy || !tenant.trim()" @click="load()">载入值班规则</button>
    </div>
    <p v-if="error" class="alert" role="alert">{{ error }}</p>
    <template v-if="current">
      <strong>
        {{ current.workspace.name }} · {{ labels[current.category] }} ·
        {{ current.rows[0]?.enabled ? '已启用' : '未启用' }} v{{ current.rows[0]?.revision || 0 }}
      </strong>
      <p>首接人和升级处理人须为不同的在用平台账号，且具有用量查询和配置权限。未填升级账号时只发升级提醒。</p>
      <form class="actions" @submit.prevent="load(true)">
        <label>
          首接账号
          <input v-model.trim="handler" required maxlength="64" :disabled="busy" />
        </label>
        <label>
          升级处理账号
          <input v-model.trim="backup" placeholder="选填" maxlength="64" :disabled="busy" />
        </label>
        <label>
          首次响应分钟数
          <input type="number" v-model.number="minutes" min="1" max="1440" required :disabled="busy" />
        </label>
        <button type="submit" :disabled="busy">发布值班规则</button>
        <button type="button" v-if="current.rows[0]?.enabled" :disabled="busy" @click="load(false)">
          停用值班规则
        </button>
      </form>
      <details v-if="current.rows.length">
        <summary>最近规则版本</summary>
        <p v-for="r in current.rows" :key="r.revision">
          v{{ r.revision }} · {{ time(r.created_at) }} · {{ r.actor }} ·
          {{
            r.enabled
              ? r.handler + ' / ' + r.response_minutes + ' 分钟 / ' + (r.backup || '只提醒')
              : '已停用'
          }}
        </p>
      </details>
    </template>
  </details>
</template>
