<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { aesEncrypt } from './captcha'
const p = defineProps<{ tenantId: string }>()
const emit = defineEmits<{ success: [verification: string]; cancel: [] }>()
type Puzzle = { originalImageBase64: string; jigsawImageBase64: string; token: string; secretKey: string }
const puzzle = ref<Puzzle>(),
  offset = ref(0),
  error = ref(''),
  busy = ref(false)
const popup = ref<HTMLDialogElement>()
async function request(action: string, fields: Record<string, string> = {}) {
  const response = await fetch('/admin-api/system/captcha/' + action, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'tenant-id': p.tenantId, 'client-type': '1' },
    body: JSON.stringify({ captchaType: 'blockPuzzle', ...fields }),
  })
  const result = await response.json()
  if (result.repCode !== '0000') throw new Error(result.repMsg || result.message || '验证失败，请重试')
  return result.repData as Puzzle
}
async function reload(message = '') {
  busy.value = true
  puzzle.value = undefined
  error.value = message
  offset.value = 0
  try {
    puzzle.value = await request('get')
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
// mes-ai common-ui verification/verify-slide.vue uses a 310px logical track.
async function verify() {
  if (busy.value || !puzzle.value) return
  busy.value = true
  const { token, secretKey } = puzzle.value
  const point = JSON.stringify({ x: offset.value, y: 5 })
  try {
    await request('check', { pointJson: aesEncrypt(point, secretKey), token })
    emit('success', aesEncrypt(token + '---' + point, secretKey))
  } catch {
    await reload('拼图位置不匹配或已过期，请重试')
  } finally {
    busy.value = false
  }
}
onMounted(() => {
  popup.value?.showModal()
  void reload()
})
</script>
<template>
  <dialog ref="popup" aria-label="登录安全验证" @cancel.prevent="emit('cancel')">
    <div class="section-head">
      <h2>拖动滑块完成拼图</h2>
      <button type="button" class="link" @click="emit('cancel')">取消</button>
    </div>
    <div v-if="puzzle" class="puzzle">
      <img :src="'data:image/png;base64,' + puzzle.originalImageBase64" alt="拼图背景" />
      <img
        class="piece"
        :style="{ left: (offset / 310) * 100 + '%' }"
        :src="'data:image/png;base64,' + puzzle.jigsawImageBase64"
        alt="滑块"
      />
    </div>
    <input
      v-if="puzzle"
      v-model.number="offset"
      aria-label="滑动拼图"
      type="range"
      min="0"
      max="263"
      :disabled="busy"
      @change="verify"
    />
    <p v-if="error" role="alert" class="alert">{{ error }}</p>
    <button class="link" type="button" :disabled="busy" @click="reload()">
      {{ busy ? '验证中…' : '换一张' }}
    </button>
  </dialog>
</template>
<style scoped>
dialog {
  border: none;
  max-width: 94vw;
  width: 350px;
  border-radius: 16px;
  padding: 20px;
  color: inherit;
}
dialog::backdrop {
  background: #0f253777;
}
.puzzle {
  position: relative;
  width: 100%;
  aspect-ratio: 2;
}
img {
  display: block;
  height: 100%;
}
.piece {
  position: absolute;
  top: 0;
}
input[type='range'] {
  width: 100%;
  padding: 0;
  cursor: grab;
  accent-color: #137267;
}
</style>
