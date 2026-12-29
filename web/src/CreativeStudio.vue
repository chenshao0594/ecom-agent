<script setup lang="ts">
import { ref, onMounted, onBeforeUnmount, watch } from 'vue'
import type { Draft } from './api'
const p = defineProps<{ draft: Draft; sku: string; version: number }>()
const canvas = ref<HTMLCanvasElement>()
const headline = ref(p.draft.title.slice(0, 60))
const caption = ref('')
const error = ref(''),
  busy = ref(false),
  progress = ref(0)
let photo: ImageBitmap | undefined,
  recorder: MediaRecorder | undefined,
  frame = 0,
  closed = false

function draw(t = 0) {
  const ctx = canvas.value!.getContext('2d')!
  const grad = ctx.createLinearGradient(0, 0, 720, 1280)
  grad.addColorStop(0, '#153739')
  grad.addColorStop(1, '#081c22')
  ctx.fillStyle = grad
  ctx.fillRect(0, 0, 720, 1280)
  ctx.fillStyle = '#c9fa97'
  ctx.beginPath()
  ctx.arc(638, 80, 12, 0, Math.PI * 2)
  ctx.fill()
  ctx.font = 'bold 26px sans-serif'
  ctx.fillText(p.sku, 54, 88, 530)
  ctx.save()
  ctx.beginPath()
  ctx.roundRect(48, 140, 624, 640, 30)
  ctx.clip()
  ctx.fillStyle = '#e7efe7'
  ctx.fillRect(48, 140, 624, 640)
  if (photo) {
    const scale = Math.min(624 / photo.width, 640 / photo.height)
    const w = scale * photo.width,
      h = scale * photo.height
    ctx.drawImage(photo, 360 - w / 2, 460 - h / 2, w, h)
  } else {
    for (let i = 0; i < 7; i++) {
      ctx.strokeStyle = i % 2 ? '#31735e' : '#acd07d'
      ctx.lineWidth = 38
      ctx.beginPath()
      ctx.arc(360, 460, i * 67 + 40, i * 0.6 + t * 2, i * 0.6 + 4.9 + t * 2)
      ctx.stroke()
    }
  }
  ctx.restore()
  ctx.fillStyle = '#f8fbec'
  const lines: string[] = []
  let line = ''
  ctx.font = 'bold 54px sans-serif'
  for (const word of headline.value.match(/[a-z0-9'-]+|./giu) ?? []) {
    if (line && ctx.measureText(line + word).width > 615) {
      lines.push(line.trim())
      line = ''
    }
    line += word
  }
  lines.push(line.trim())
  const size = Math.min(54, Math.floor(210 / lines.length))
  ctx.font = 'bold ' + size + 'px sans-serif'
  lines.forEach((str, i) => ctx.fillText(str, 52, 868 + i * size * 1.12 - 14 * Math.sin(t * Math.PI), 615))
  ctx.fillStyle = '#c9fa97'
  ctx.font = '34px sans-serif'
  ctx.fillText(caption.value, 54, 1128, 610)
  ctx.fillRect(54, 1192, Math.max(4, 612 * t), 7)
}
watch([headline, caption], () => draw())
onMounted(() => draw())
async function pick(event: Event) {
  const input = event.target as HTMLInputElement,
    file = input.files?.[0]
  if (!file) return
  input.value = ''
  error.value = ''
  busy.value = true
  try {
    if (!['image/jpeg', 'image/png', 'image/webp'].includes(file.type) || file.size > 8000000)
      throw Error('请选择 8 MB 以内的 PNG、JPEG 或 WebP')
    const next = await createImageBitmap(file)
    if (closed || next.width * next.height > 24000000) {
      next.close()
      throw Error('图片尺寸过大')
    }
    photo?.close()
    photo = next
    draw()
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
function download(blob: Blob, ext: string) {
  if (closed) return
  const link = document.createElement('a')
  link.href = URL.createObjectURL(blob)
  link.download = p.sku + '-v' + p.version + '.' + ext
  link.click()
  setTimeout(() => URL.revokeObjectURL(link.href), 30000)
}
function poster() {
  draw(1)
  canvas.value!.toBlob((blob) => {
    if (blob) download(blob, 'png')
  })
}
function clip() {
  error.value = ''
  let stream: MediaStream | undefined
  try {
    const mime = ['video/webm;codecs=vp8', 'video/webm', 'video/mp4'].find((m) =>
      MediaRecorder.isTypeSupported(m),
    )
    if (!mime) throw Error('当前浏览器不支持录制')
    stream = canvas.value!.captureStream(24)
    const output = new MediaRecorder(stream, { mimeType: mime, videoBitsPerSecond: 3000000 })
    const parts: Blob[] = []
    recorder = output
    output.ondataavailable = (e) => {
      if (e.data.size) parts.push(e.data)
    }
    output.onerror = () => {
      error.value = '导出失败，请使用支持录制的浏览器'
    }
    output.onstop = () => {
      stream?.getTracks().forEach((track) => track.stop())
      busy.value = false
      if (closed) return
      if (parts.length && !error.value)
        download(new Blob(parts, { type: mime }), mime.startsWith('video/mp4') ? 'mp4' : 'webm')
      else error.value = '导出失败，请重新录制'
      draw()
    }
    output.start()
    busy.value = true
    const start = performance.now()
    function tick() {
      if (closed || output.state !== 'recording') return
      progress.value = Math.min(1, (performance.now() - start) / 6000)
      draw(progress.value)
      if (progress.value < 1) frame = requestAnimationFrame(tick)
      else output.stop()
    }
    tick()
  } catch (e) {
    stream?.getTracks().forEach((t) => t.stop())
    busy.value = false
    error.value = (e as Error).message
  }
}
onBeforeUnmount(() => {
  closed = true
  cancelAnimationFrame(frame)
  if (recorder?.state === 'recording') recorder.stop()
  photo?.close()
})
</script>
<template>
  <details class="panel creative">
    <summary>导出宣传图与短视频 · 草案 v{{ version }}</summary>
    <div class="design">
      <canvas ref="canvas" width="720" height="1280" aria-label="竖版素材预览"></canvas>
      <div class="form-stack">
        <p>
          9∶16 竖版 · 720 × 1280 · 6
          秒静音视频。仅在本机合成。可用已获授权的实拍图替换图形，请在使用前核对文案及图片权利。
        </p>
        <label>
          上传实拍图
          <input type="file" accept="image/jpeg,image/png,image/webp" :disabled="busy" @change="pick" />
        </label>
        <label>
          宣传标题
          <input v-model="headline" maxlength="60" :disabled="busy" />
        </label>
        <label>
          短句
          <input v-model="caption" maxlength="32" :disabled="busy" />
        </label>
        <p v-if="error" class="alert">{{ error }}</p>
        <div class="actions">
          <button :disabled="busy || !headline.trim()" @click="poster">导出宣传图</button>
          <button class="primary" :disabled="busy || !headline.trim()" @click="clip">
            {{ busy ? '处理中 ' + Math.floor(progress * 100) + '%' : '导出短视频' }}
          </button>
        </div>
      </div>
    </div>
  </details>
</template>
<style scoped>
.creative summary {
  cursor: pointer;
  font-weight: 600;
}
.design {
  display: grid;
  grid-template-columns: minmax(0, 210px) minmax(0, 1fr);
  align-items: center;
  gap: 24px;
  margin-top: 18px;
}
canvas {
  width: 100%;
  border-radius: 14px;
}
input {
  max-width: 100%;
}
@media (max-width: 650px) {
  .design {
    grid-template-columns: minmax(0, 1fr);
  }
  canvas {
    max-width: 220px;
    margin: auto;
  }
}
</style>
