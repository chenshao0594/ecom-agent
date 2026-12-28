<script setup lang="ts">
import { can } from './access'
import { computed, ref, watch } from 'vue'
import { api, money, time, type ListingPack, type Product } from './api'
const props = defineProps<{ base: string; item: Product; writable: boolean }>()
const emit = defineEmits<{ adopted: [] }>()
const language = ref('en'),
  localName = ref(''),
  localSpec = ref(''),
  busy = ref(false),
  error = ref(''),
  notice = ref('')
const preview = ref<{ pack: ListingPack; previewKey: string }>()
const pack = computed(() => preview.value?.pack ?? props.item.draft?.pack)
watch([language, localName, localSpec, () => props.item.task_id, () => props.item.draft_version], () => {
  preview.value = undefined
})
async function generate(save: boolean) {
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    const result = await api<{ pack: ListingPack; previewKey: string }>(
      props.base + '/products/' + props.item.id + '/listing',
      save ? 'PUT' : 'POST',
      {
        sourceTask: props.item.task_id,
        language: language.value,
        localName: localName.value || null,
        localSpec: localSpec.value || null,
        expectedVersion: props.item.draft_version,
        previewKey: save ? preview.value?.previewKey : null,
      },
    )
    if (save) {
      preview.value = undefined
      notice.value = '上架资料已采用并保存为草案'
      emit('adopted')
    } else preview.value = result
  } catch (e) {
    error.value = (e as Error).message
    if (save) preview.value = undefined
  } finally {
    busy.value = false
  }
}
</script>
<template>
  <section class="panel">
    <div class="section-head">
      <h2>上架资料生成</h2>
      <small v-if="pack">{{ preview ? '预览' : '已采用的生成版本' }}</small>
    </div>
    <form class="form-stack" @submit.prevent="generate(false)">
      <div class="fields">
        <label>
          刊登语言
          <select v-model="language">
            <option value="en">English</option>
            <option value="zh">中文</option>
          </select>
        </label>
        <label>
          已核实的本地品名
          <input v-model.trim="localName" maxlength="140" placeholder="默认使用报价中的目标语言品名" />
        </label>
        <label>
          已核实的本地规格
          <input v-model.trim="localSpec" maxlength="140" placeholder="默认使用报价中的目标语言规格" />
        </label>
      </div>
      <div class="actions">
        <button :disabled="busy">生成上架资料预览</button>
        <button
          type="button"
          v-if="preview && writable"
          class="primary"
          :disabled="busy"
          @click="generate(true)"
        >
          采用预览并更新草案
        </button>
      </div>
    </form>
    <p v-if="error" class="alert" role="alert">{{ error }}</p>
    <p v-if="notice" class="success" role="status">{{ notice }}</p>
    <div class="inputs" v-if="pack">
      <p v-if="pack.sourceTask !== item.task_id" class="alert">
        本资料依据较早的选品报告，可按当前报价重新预览。
      </p>
      <h3>{{ pack.title }}</h3>
      <p>{{ pack.description }}</p>
      <p>
        <strong>用户与场景</strong>
        · {{ pack.positioning }}
      </p>
      <p>
        <strong>搜索词</strong>
        · {{ pack.keywords.join(' · ') || '待核实本地词汇' }}
      </p>
      <p>
        <strong>有依据的卖点</strong>
        · {{ pack.points.join(' · ') || '待补充供应商资料' }}
      </p>
      <small v-if="pack.confirmedFields?.length">运营核实字段 · {{ pack.confirmedFields.join('、') }}</small>
      <small v-if="!preview && item.draft?.adoptedAt">
        由 {{ item.draft.adoptedBy }} 于 {{ time(item.draft.adoptedAt) }} 采用
      </small>
      <p v-if="pack.testReference">供方实测依据 · {{ pack.testReference }}</p>
      <a v-if="can('ecom:material:download')" :href="base + '/materials/' + pack.quoteBatch + '/file'">
        供应商依据 · 第 {{ pack.line }} 行
      </a>
      <details>
        <summary>市场样本、主图与视频脚本</summary>
        <p v-for="r in pack.evidence" :key="r.source">
          {{ r.source }} · {{ r.sample }} 条样本 · {{ r.demand }}
        </p>
        <p v-for="v in [...pack.visuals, ...pack.video]" :key="v">{{ v }}</p>
      </details>
      <h3>发布计划</h3>
      <p>
        售价 {{ money(pack.launch.price, pack.launch.currency) }} · 首批 {{ pack.launch.stock }} 件 ·
        广告测试预算 {{ money(pack.launch.adBudget, pack.launch.currency) }}
      </p>
      <p>{{ pack.launch.period }} · {{ pack.launch.stop }}</p>
      <small>发布前核对 · {{ pack.checks.join('、') }}</small>
    </div>
  </section>
</template>
