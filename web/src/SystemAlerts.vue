<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { api, time } from './api'
import { can } from './access'
import AlertDuty from './AlertDuty.vue'
type EventRow = {
  id: string
  tenant: string
  login_name: string
  name: string
  category: string
  revision: number
  amount: number
  created_at: string
  is_current: boolean | null
  actor: string | null
  note: string | null
  ack_at: string | null
  delivery: string
  attempts: number
  assignee?: string
  assigned_by?: string
  duty_revision?: number
  duty_state?: string
  assignment_version: number
  escalated_version?: number
  respond_by?: string
  status_code: number | null
  sent_at: string | null
}
type View = { rows: EventRow[]; demo: boolean; enabled: boolean; more: boolean; scanned_at: string | null }
const labels: Record<string, string> = {
  ACTION: '执行回执待核验',
  ACTION_TEST: '执行回执待核验（模拟）',
  METER: '模型用量待核账',
  METER_TEST: '模型用量待核账（模拟）',
  QUEUE: '模型排队超过 60 秒',
  DAILY: 'TikTok Shop 日报已暂停',
  ARCHIVE: '原件待归档超过 60 秒',
  FOLLOWUP: '商品问题复查逾期',
  FOLLOWUP_TEST: '商品问题复查逾期（模拟）',
}
const routing: Record<string, string> = {
  AUTO: '已自动分派',
  TRANSFERRED: '首接超时，已转交升级处理人',
  UNAVAILABLE: '首接时账号不可用',
  BACKUP_UNAVAILABLE: '升级时处理人不可用',
  NOTIFIED: '超时升级，保留原处理人',
}
function dutyMessage(row: EventRow) {
  const state = row.duty_state
  if (!state) return ''
  const initialFailure = state === 'UNAVAILABLE'
  // A failed first assignment leaves version 0. The first manual assignment becomes version 1.
  if (row.assignment_version > (initialFailure ? 0 : 1)) {
    return routing[state] + (initialFailure ? ' · 已人工分派' : ' · 已人工转派')
  }
  if (row.is_current && !row.ack_at && (initialFailure || state === 'BACKUP_UNAVAILABLE')) {
    return routing[state] + (initialFailure ? '，请人工分派' : '，请人工转派')
  }
  return routing[state]
}
const states: Record<string, string> = {
  PENDING: '等待投递',
  SENDING: '投递中',
  DELIVERED: '已投递',
  DISABLED: '未启用投递',
  FAILED: '投递失败',
  SUPERSEDED: '被新版替代',
}
const endpoint = '/api/platform/usage/alerts'
const view = ref<View>()
const busy = ref(false),
  error = ref(''),
  message = ref(''),
  tenant = ref(''),
  history = ref(false),
  page = ref(0)
const assignees = ref<Record<string, string>>({})
const minutes = ref<Record<string, number>>({})
const notes = ref<Record<string, string>>({})
async function load(action = '', row?: EventRow, offset = 0) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  message.value = ''
  try {
    if (action === 'test') {
      const receipt = await api<{ code: number; id: string }>(endpoint + '/test', 'POST')
      message.value = '本机模拟接收端已接收 · HTTP ' + receipt.code + ' · ' + receipt.id
    } else if (action === 'scan') await api(endpoint + '/scan', 'POST')
    else if (row)
      await api(
        endpoint + '/' + row.id + '/' + action,
        'POST',
        action === 'ack'
          ? { note: notes.value[row.id], version: row.assignment_version }
          : action === 'assign'
            ? {
                assignee: assignees.value[row.id],
                minutes: minutes.value[row.id] ?? 30,
                version: row.assignment_version,
              }
            : undefined,
      )
    view.value = await api<View>(
      endpoint +
        '?tenant=' +
        encodeURIComponent(tenant.value.trim()) +
        '&history=' +
        history.value +
        '&page=' +
        offset,
    )
    page.value = offset
    if (action === 'assign' && row) {
      delete assignees.value[row.id]
      delete minutes.value[row.id]
    }
    if (action === 'ack' && row) delete notes.value[row.id]
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
onMounted(() => load())
</script>
<template>
  <section aria-label="运行告警" class="inset">
    <div class="actions">
      <strong>运行告警</strong>
      <span class="tag" v-if="view">
        {{ !view.enabled ? '仅站内' : view.demo ? '本机模拟接收' : '站外告警' }} ·
        {{ view.scanned_at ? '最近检查 ' + time(view.scanned_at) : '待检查' }}
      </span>
      <button v-if="can('system:usage:configure')" :disabled="busy" @click="load('scan')">立即检查</button>
      <button
        v-if="view?.demo && view.enabled && can('system:usage:configure')"
        :disabled="busy"
        @click="load('test')"
      >
        测试告警投递
      </button>
    </div>
    <p>
      每 30
      秒按企业检查执行回执、模型用量、排队、日报、资料归档与商品问题复查。异常对象变化会生成新版。每次分派超时未确认时升级一次。确认仅登记跟进，异常清零后自动恢复。
    </p>
    <div class="actions">
      <label>
        企业简称
        <input
          v-model="tenant"
          aria-label="告警企业简称"
          placeholder="全部企业"
          maxlength="64"
          :disabled="busy"
          @keyup.enter="load()"
        />
      </label>
      <label>
        <input type="checkbox" v-model="history" :disabled="busy" @change="load()" />
        包含历史和恢复记录
      </label>
      <button :disabled="busy" @click="load()">刷新告警</button>
    </div>
    <AlertDuty v-if="can('system:usage:configure')" :labels="labels" :tenant="tenant" />
    <p role="status" v-if="message">{{ message }}</p>
    <p class="alert" v-if="error">{{ error }}</p>
    <template v-else-if="view">
      <p v-if="!view.rows.length" class="muted">
        {{ history ? '暂无告警记录' : '暂无待跟进或待投递的告警' }}
      </p>
      <article v-for="r in view.rows" :key="r.id">
        <strong>
          {{ r.name }} · {{ r.login_name }} · {{ labels[r.category] ?? r.category }} ·
          {{ r.amount ? r.amount + ' 项' : '已恢复' }}
        </strong>
        <p>
          v{{ r.revision }}{{ r.is_current ? '' : '（历史）' }} · {{ time(r.created_at) }} ·
          {{ states[r.delivery] }}
          <template v-if="r.attempts">
            · 第 {{ r.attempts }} 次{{
              r.status_code == null
                ? ''
                : r.status_code === -1
                  ? ' · 请核对接收配置'
                  : r.status_code === 0
                    ? ' · 连接失败'
                    : ' · HTTP ' + r.status_code
            }}
          </template>
          <template v-if="r.sent_at">· {{ time(r.sent_at) }}</template>
        </p>
        <p v-if="r.duty_state">值班规则 v{{ r.duty_revision }} · {{ dutyMessage(r) }}</p>
        <p v-if="r.respond_by">
          {{ r.assigned_by }} 分派给 {{ r.assignee }} ·
          {{ r.duty_state === 'TRANSFERRED' && r.assignment_version === 1 ? '首接截止' : '响应截止' }}
          {{ time(r.respond_by) }}
        </p>
        <p v-if="r.escalated_version" class="alert">第 {{ r.escalated_version }} 次分派超时，已升级</p>
        <form
          v-if="r.is_current && r.amount && !r.ack_at && can('system:usage:configure')"
          class="actions"
          @submit.prevent="load('assign', r, page)"
        >
          <label>
            值班平台账号
            <input v-model.trim="assignees[r.id]" maxlength="64" required placeholder="有处理权限的账号" />
          </label>
          <label>
            响应时限（分钟）
            <input
              type="number"
              min="1"
              max="1440"
              step="1"
              :value="minutes[r.id] ?? 30"
              @input="minutes[r.id] = Number(($event.target as HTMLInputElement).value)"
              required
            />
          </label>
          <button :disabled="busy || !assignees[r.id]">{{ r.assignee ? '重新分派' : '分派告警' }}</button>
        </form>
        <p v-if="r.ack_at">{{ time(r.ack_at) }} · {{ r.actor }} 已确认 · {{ r.note }}</p>
        <div v-if="r.is_current && can('system:usage:configure')" class="actions">
          <template v-if="r.amount && !r.ack_at">
            <input
              aria-label="告警跟进说明"
              placeholder="登记跟进说明"
              maxlength="240"
              v-model="notes[r.id]"
            />
            <button :disabled="busy || !notes[r.id]?.trim()" @click="load('ack', r, page)">确认告警</button>
          </template>
          <button
            v-if="view.enabled && (r.delivery === 'FAILED' || (r.delivery === 'DISABLED' && r.amount > 0))"
            :disabled="busy"
            @click="load('retry', r, page)"
          >
            {{ r.delivery === 'DISABLED' ? '补发告警' : '重试投递' }}
          </button>
        </div>
      </article>
      <div v-if="page || view.more" class="actions">
        <button :disabled="busy || !page" @click="load('', undefined, page - 1)">上一页告警</button>
        <span>第 {{ page + 1 }} 页</span>
        <button :disabled="busy || !view.more" @click="load('', undefined, page + 1)">下一页告警</button>
      </div>
    </template>
  </section>
</template>
<style scoped>
article {
  margin-block: 0.75rem;
  border-top: 1px solid var(--line);
  padding-top: 0.75rem;
}
section {
  overflow-wrap: anywhere;
}
label,
input {
  min-width: 0;
  max-width: 100%;
}
input[type='checkbox'] {
  width: auto;
}
</style>
