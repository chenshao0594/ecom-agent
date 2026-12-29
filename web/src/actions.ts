export type ActionKind = 'CREATE_DRAFT' | 'PUBLISH' | 'PRICE' | 'AD_BUDGET' | 'PURCHASE'
export type ActionMode = 'DEMO' | 'LIVE' | 'DOCUMENT'
export const actionNames: Record<ActionKind, string> = {
  CREATE_DRAFT: '新建平台草稿',
  PUBLISH: '商品发布',
  PRICE: 'SKU 调价',
  AD_BUDGET: '广告日预算',
  PURCHASE: '采购下单',
}
export const modeNames: Record<ActionMode, string> = {
  DEMO: '本地演示',
  LIVE: '正式授权账号',
  DOCUMENT: '采购单与供应商回执',
}
export const actionStates: Record<string, string> = {
  PENDING: '待审批',
  APPROVED: '已批准，待执行',
  SENDING: '提交中',
  SUBMITTED: '已提交，待回执',
  CONFIRMED: '已核实',
  REVIEWED: '已复盘',
  REJECTED: '已驳回',
  EXPIRED: '已过期',
  STALE: '依据已变化',
  CANCELLED: '已撤销',
  UNCERTAIN: '结果待核验',
  NO_EFFECT: '已核实未生效',
}
export const fieldNames: Record<string, string> = {
  attribute: '销售属性 ID',
  variants: '商家 SKU | 各属性值 | 售价',
  galleryDigests: '本机附图指纹（按顺序）',
  imageDigest: '主图指纹',
  imageType: '主图类型',
  localImage: '素材处理',
  category: '末级类目',
  gallery: '平台附图 URI（按展示顺序）',
  imageUri: '平台主图 URI',
  warehouse: '仓库 ID',
  kilograms: '包裹重量 kg',
  inventory: '建稿库存',
  shopId: '店铺编号',
  status: '接收方状态',
  sellerSku: '商家 SKU',
  amount: '金额',
  currency: '币种',
  title: '刊登标题',
  description: '刊登描述',
  images: '主图数',
  categories: '类目层级数',
  leafCategory: '末级类目',
  crossSource: '跨站来源商品档案',
  crossBinding: '同款关联版本指纹',
  verification: '资质名册核对',
  requiredChecks: '平台草稿必填项预检',
  budgetMode: '预算类型',
  checks: '发布核查依据',
  draftVersion: '刊登草案版本',
  manualChanges: '人工改稿次数',
  trackedFrom: '改稿统计起始版本',
  supplier: '供应商',
  quantity: '采购件数',
  unitPrice: '采购单价',
  total: '采购总额',
  validUntil: '报价有效期',
  quoteBatch: '报价批次',
  quoteLine: '报价行',
  sourceTask: '选品任务',
  stockRef: '平台库存依据',
  stockBasis: '库存测算',
  experimentId: '实验编号',
  adSource: '投放依据',
  adControl: '分组对照',
  maxAd: '单笔广告费上限',
  adSpend: '实验花费',
  attributed: '归因订单',
  advice: '投放建议',
  adReasons: '复查项',
  incremental: '估计新增订单',
  incrementalCost: '单笔增量成本',
  shortage: '到货前缺口',
  incrementalContribution: '新增贡献',
  changed: '平台版本时间',
  terms: '平台草稿指纹',
  reference: '回执编号',
  source: '证据来源',
  observedOn: '观察日期',
  filename: '文件名',
  digest: '文件指纹',
}
export type ActionRow = {
  id: string
  kind: ActionKind
  source_mode: ActionMode
  object_id: string
  requester: string
  approver: string | null
  reason: string
  state: string
  revision: number
  created_at: string
  expires_at: string
}
export type ActionDetail = ActionRow & {
  account_id: string
  sku_id: string
  galleryImages?: {
    slot: number
    image_type: string
    content: string
    remote_uri?: string
    upload_ref?: string
  }[]
  image?: { content: string; remote_uri?: string; upload_ref?: string }
  submit_ref: string | null
  product_id: string | null
  before_data: { values: Record<string, string>; reference: string }
  proposed: Record<string, string>
  timing?: Partial<
    Record<'research' | 'preparation' | 'approval' | 'executionWait' | 'verification' | 'total', number>
  >
  events: {
    revision: number
    state: string
    actor: string
    note: string
    created_at: string
    evidence: Record<string, unknown>
  }[]
}
