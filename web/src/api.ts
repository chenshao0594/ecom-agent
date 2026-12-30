import { authenticated } from './auth'
export interface Workspace {
  id: string
  name: string
  role: string
  capabilities: string
  package_name: string
}
export interface MenuNode {
  id: number
  parentId: number
  name: string
  path: string
  component: string | null
  visible: boolean
  children: MenuNode[]
}
export interface Session {
  user: { id: number; username: string; tenantId: number }
  roles: string[]
  permissions: string[]
  menus: MenuNode[]
  docScopes?: Record<string, number[]>
  shopIds?: string[]
  workspace?: Workspace
}
export interface Shop {
  id: string
  name: string
  market: string
  source_key: string
  time_zone: string
  daily_owner: string | null
  enabled: boolean
}
export interface Material {
  archive_version: number
  archived: number
  archive_pending: boolean
  verified_at?: string
  id: string
  kind: string
  shop_id: string
  filename: string
  created_at: string
  count: number
}
export interface Task {
  id: string
  goal: string
  market: string
  shop_id: string
  status: string
  message: string
  created_at: string
  wanted: number
  owner_login: string
}
export interface Tracking {
  currency: string
  budget: number
  spent: number | null
  remaining: number | null
  targetProfit: number
  perUnitProfit: number | null
  alerts: string[]
}
export interface Overview {
  archiveEnabled: boolean
  actionInbox: {
    id: string
    shop_id: string
    kind: import('./actions').ActionKind
    object_id: string
    state: string
    reason: string
  }[]
  syncAlerts: {
    issues: { shop_id: string; connection_id: string; source_mode: string; pending: number; overdue: number; earliest: string }[]
    payouts: {
      shop_id: string
      source_mode: string
      connection_id: string
      id: string
      cycle_start: string
      cycle_end: string
      pending: number
    }[]
    ads: { shop_id: string; source_mode: string; id: string; ads_error: string }[]
  }
  settlementChecks: {
    shop_id: string
    connection_id: string
    source_mode: string
    run_id: string
    id: string
    business_date: string
    pending: number
  }[]
  platformChecks: {
    shop_id: string
    connection_id: string
    source_mode: string
    created_at: string
    pending: number
  }[]
  trialAlerts: {
    id: string
    product_id: string
    sku: string
    shop_id: string
    owner_login: string
    tracking: Tracking
  }[]
  shops: Shop[]
  materials: Material[]
  tasks: Task[]
  usage: { quota: number; billed: number; reserved: number; concurrency: number }
  resources: { kind: string; amount: number }[]
}
export interface Forecast {
  marginLow?: number | null
  marginHigh?: number | null
  currency: string
  landedLow: number | null
  landedHigh: number | null
  profitLow: number | null
  profitHigh: number | null
  maxAd: number | null
  breakEvenAd: number | null
  missing: string[]
}
export interface Investment {
  currency: string
  quantity: number
  purchaseTotal: number | null
  freightLow: number | null
  freightHigh: number | null
  adReserve: number | null
  totalLow: number | null
  totalHigh: number | null
  capitalLimit: number | null
  budgetCurrency: string | null
  status: string
  missing: string[]
}
export interface ListingPack {
  title: string
  language: string
  description: string
  keywords: string[]
  points: string[]
  positioning: string
  visuals: string[]
  video: string[]
  launch: {
    currency: string
    price: number | null
    stock: number
    adBudget: number | null
    period: string
    stop: string
  }
  checks: string[]
  sourceTask: string
  quoteBatch: string
  line: number
  testReference?: string
  confirmedFields?: string[]
  evidence: Citation[]
}
export interface Citation {
  batch: string | null
  line: number | null
  source: string
  collectedOn: string
  sample: string
  demand: string
  competitor: string
  complaint: string
}
export interface Item {
  candidate: {
    line: number
    sku: string
    name: string
    spec: string
    quote: Record<string, string>
    forecast: Forecast
    investment?: Investment
    evidence: Citation[]
  }
  reason: string
  quoteBatch: string
  productId?: string
}
export interface Strategy {
  revision: number
  positioning: string
  exclusions: string | null
  maxMoq: number | null
  marginFloor: number | null
  capital: number | null
  currency: string | null
}
export interface Detail extends Task {
  grades?: {
    quote_line: number
    revision: number
    approved: boolean
    reason: string
    actor: string
    created_at: string
  }[]
  strategy_snapshot?: Strategy | null
  plan: string[]
  quote_id: string | null
  evidence_id: string | null
  use_page: boolean
  controller: string | null
  report: {
    items: Item[]
    gaps: string[]
    method: string
    analysisRevision?: number
    version: string
    generatedAt: string
  } | null
  events: { seq: number; code: string; message: string; created_at: string }[]
}
export interface Metric {
  currency: string
  orders: number
  sales: number
  ads: number
  profit: number
  unallocatedAds?: number
  fixedExpenses?: number
  operatingProfit?: number
  expenseMissingDays?: number
  diagnosis: string
  perUnitProfit?: number
}
export interface Draft {
  editTask?: string
  manualChanges?: number
  trackedFrom?: number
  pack?: ListingPack
  adoptedBy?: string
  adoptedAt?: string
  title: string
  description: string
  checks: string
}
export interface Pricing {
  inputs: {
    sourceTask: string
    price: number
    ad: number
    target: number
    quantity?: number
    adReserve?: number
    capitalLimit?: number
  }
  investment?: Investment
  forecast: Forecast
  quoteBatch: string
  asOf: string
}
export const stages: Record<string, string> = {
  SELECT: '选品期',
  PREPARE: '小批量准备',
  LAUNCH: '新品上架',
  TRIAL: '测款期',
  GROWTH: '成长期',
  MATURE: '成熟期',
  DECLINE: '衰退期',
  CLEARANCE: '清仓期',
}
export interface Product {
  stages: {
    revision: number
    stage: string
    goal: string
    budget: number
    currency: string
    constraints_note: string
    review_on: string
    actor: string
    created_at: string
  }[]
  shop_id: string
  id: string
  task_id: string
  candidate: Item
  draft_version: number
  draft: Draft | null
  pricing: Pricing | null
  reviews: {
    id: string
    scheduled?: boolean
    start_on: string | null
    checked_at: string | null
    tracking?: Tracking
    due_on: string
    criteria: string
    result: {
      tracking?: Tracking
      note: string
      actual: Metric[]
      prediction: Item
      from: string
      to: string
    } | null
  }[]
}

export class ApiError extends Error {
  constructor(
    readonly status: number,
    message: string,
  ) {
    super(message)
  }
}
export async function api<T>(path: string, method = 'GET', body?: unknown, signal?: AbortSignal): Promise<T> {
  const headers: Record<string, string> = {}
  let payload: BodyInit | undefined
  if (body instanceof FormData || body instanceof URLSearchParams) payload = body
  else if (body !== undefined) {
    headers['Content-Type'] = 'application/json'
    payload = JSON.stringify(body)
  }
  const response = await authenticated(path, { method, body: payload, headers, signal })
  if (!response.ok) {
    const data = await response.json().catch(() => ({}))
    throw new ApiError(
      response.status,
      data.message ||
        data.msg ||
        { 401: '账号或密码不正确', 403: '当前身份无操作权限', 400: '请检查表单填写的内容' }[
          response.status
        ] ||
        '请求未完成，请重试',
    )
  }
  const text = await response.text()
  return (text ? JSON.parse(text) : undefined) as T
}
export const wsPath = (id: string) => '/api/w/' + encodeURIComponent(id)
export const states: Record<string, string> = {
  QUEUED: '待执行',
  RUNNING: '执行中',
  WAITING_INPUT: '待补资料',
  WAITING_REVIEW: '待核对',
  MANUAL: '接管中',
  VERIFYING: '复核中',
  PAUSED: '已暂停',
  CANCELLED: '已停止',
  DELIVERED: '已交付',
  FAILED: '失败',
}
export const kindNames: Record<string, string> = {
  QUOTE: '供应商报价',
  EVIDENCE: '市场证据',
  SALES: '经营报表',
  PAYOUT_BOOK: '平台打款明细',
  BANK_BOOK: '银行到账明细',
  PERFORMANCE: '转化与库存周转报表',
  ORDER_BOOK: 'TikTok 订单核对表',
  SETTLEMENT_BOOK: 'TikTok 卖家结算核对表',
  STOCK_BOOK: 'TikTok 库存核对表',
  OBSERVATION: '库存与买家反馈',
}
export const time = (v: string) =>
  new Date(v).toLocaleString('zh-CN', {
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    hour12: false,
  })
export const money = (v: number | null, c: string) =>
  v === null ? '待补' : new Intl.NumberFormat('zh-CN', { style: 'currency', currency: c }).format(v)
export const today = () => new Date().toISOString().slice(0, 10)
export function shopDay(timeZone: string, offset = 0) {
  const local = new Intl.DateTimeFormat('en-CA', {
    timeZone,
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
  }).format(new Date())
  return new Date(Date.parse(local + 'T00:00:00Z') + offset * 86400000).toISOString().slice(0, 10)
}
