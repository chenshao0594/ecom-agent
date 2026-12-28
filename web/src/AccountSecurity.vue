<script setup lang="ts">
import { ref, onMounted } from 'vue'
import { time } from './api'
import { system, logoutApi } from './auth'

const props = defineProps<{
  canAudit: boolean
  members?: { user_id: number; login: string }[]
  login?: string
}>()
type Log = {
  id: number
  username: string
  client_type: number
  result: string
  login_ip: string
  created_at: string
}
const labels: Record<string, string> = {
  SUCCESS: '登录成功',
  LOGOUT: '退出登录',
  PASSWORD_CHANGED: '修改密码',
  PASSWORD_RESET: '管理员重置密码',
  CAPTCHA_ERROR: '滑块验证失败',
  BAD_CREDENTIALS: '账号或密码错误',
  USER_DISABLED: '账号停用',
  TENANT_DISABLED: '企业停用或过期',
}
const list = ref<Log[]>([]),
  page = ref(1),
  total = ref(0),
  target = ref(0)
const old = ref(''),
  next = ref(''),
  confirm = ref(''),
  busy = ref(false),
  message = ref(''),
  error = ref('')
async function logs(number = 1) {
  if (!props.canAudit) return
  try {
    const data = await system<{ list: Log[]; total: number }>(
      '/login-log/page?pageNo=' + number + '&pageSize=10',
    )
    page.value = number
    total.value = data.total
    list.value = data.list
  } catch (e) {
    error.value = (e as Error).message
  }
}
function reset() {
  old.value = next.value = confirm.value = message.value = error.value = ''
}
async function save() {
  message.value = error.value = ''
  if (next.value !== confirm.value) {
    error.value = '两次输入的新密码不一致'
    return
  }
  busy.value = true
  try {
    if (target.value) {
      await system('/user/update-password', 'PUT', { id: target.value, password: next.value })
      reset()
      message.value = '密码已重置，成员需要重新登录'
      await logs()
    } else {
      await system('/user/profile/update-password', 'PUT', {
        oldPassword: old.value,
        newPassword: next.value,
      })
      reset()
      await logoutApi('密码已修改，请重新登录').catch(() => {})
    }
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
onMounted(() => logs())
</script>
<template>
  <section class="panel">
    <h2>账号安全</h2>
    <form class="fields inputs" @submit.prevent="save">
      <label v-if="canAudit && members">
        修改对象
        <select v-model="target" @change="reset">
          <option :value="0">我的账号</option>
          <option v-for="m in members.filter((m) => m.login !== login)" :key="m.user_id" :value="m.user_id">
            {{ m.login }}
          </option>
        </select>
      </label>
      <label v-if="!target">
        当前密码
        <input v-model="old" type="password" required autocomplete="current-password" />
      </label>
      <label>
        新密码
        <input
          v-model="next"
          type="password"
          required
          autocomplete="new-password"
          minlength="10"
          placeholder="至少 10 位"
        />
      </label>
      <label>
        确认新密码
        <input v-model="confirm" type="password" required autocomplete="new-password" minlength="10" />
      </label>
      <button :disabled="busy">{{ target ? '重置成员密码' : '修改密码' }}</button>
    </form>
    <small>修改成功后，该账号在本企业的所有终端都需要重新登录。</small>
    <p v-if="error" role="alert" class="alert">{{ error }}</p>
    <p v-if="message" class="success">{{ message }}</p>
  </section>
  <section class="panel" v-if="canAudit">
    <div class="section-head">
      <h2>登录日志</h2>
      <button class="link" @click="logs()">刷新记录</button>
    </div>
    <div class="record" v-for="row in list" :key="row.id">
      <div class="grow">
        <strong>{{ row.username }} · {{ labels[row.result] || row.result }}</strong>
        <small>{{ row.client_type === 1 ? 'Web 端' : 'App 端' }} · {{ row.login_ip }}</small>
      </div>
      <small>{{ time(row.created_at) }}</small>
    </div>
    <div class="actions" v-if="total > 10">
      <button :disabled="page === 1" @click="logs(page - 1)">上一页</button>
      <span>{{ page }} / {{ Math.ceil(total / 10) }}</span>
      <button :disabled="page * 10 >= total" @click="logs(page + 1)">下一页</button>
    </div>
  </section>
</template>
