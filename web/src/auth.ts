// Ported from mes-ai apps/web/src/config/auth.ts and api/request.ts.
export const authRuntimeConfig = {
  enableRefreshToken: true,
  idleTimeoutMs: 30 * 60 * 1000,
  refreshBeforeExpireMs: 2 * 60 * 1000,
} as const
export function normalizeTenantLoginName(loginName: unknown) {
  return String(loginName || '')
    .trim()
    .toLowerCase()
}
type TokenPair = { accessToken: string; refreshToken: string; userId: number; expiresTime: number }
type LoginSession = TokenPair & { tenantId: string; lastActive: number }
export type TenantInfo = { id: number; name: string; loginName: string }
export const platformEntry = location.pathname.startsWith('/platform')
const storageKey = platformEntry ? 'ecom.platform' : 'ecom.workspace'
const prefix = '/admin-api/system'
let version = 0
let closing = false
let current: LoginSession | undefined
let refreshing: Promise<void> | undefined
try {
  const saved = sessionStorage.getItem(storageKey)
  if (saved) current = JSON.parse(saved)
} catch {
  sessionStorage.removeItem(storageKey)
}

function persist(session: LoginSession) {
  current = session
  sessionStorage.setItem(storageKey, JSON.stringify(session))
}
function clear(message?: string) {
  ++version
  current = undefined
  closing = false
  refreshing = undefined
  sessionStorage.removeItem(storageKey)
  if (message) window.dispatchEvent(new CustomEvent('session-expired', { detail: message }))
}
function check(stamp: number, allowClosing = false) {
  if (stamp !== version || (closing && !allowClosing)) throw new Error('登录会话或企业已切换')
}
function headers(tenantId?: string) {
  const h = new Headers({ 'client-type': '1' })
  if (tenantId) h.set('tenant-id', tenantId)
  return h
}
async function unwrap<T>(response: Response, permissionStamp?: number): Promise<T> {
  const body = await response.json()
  if (
    permissionStamp !== undefined &&
    permissionStamp === version &&
    !closing &&
    [401, 403, 1002000001, 1002000010, 1002015000, 1002015001, 1002015002].includes(body.code)
  ) {
    clear(body.msg || '企业或账号已不可用，请重新登录')
  }
  if (!response.ok || body.code !== 0) throw new Error(body.msg || body.message || '请求失败')
  return body.data
}
export async function lookup<T>(path: string): Promise<T> {
  return unwrap(await fetch(prefix + '/tenant/' + path, { headers: headers(), cache: 'no-store' }))
}
export async function loginApi(
  tenantId: string,
  username: string,
  password: string,
  captchaVerification?: string,
) {
  const stamp = version
  const h = headers(tenantId)
  h.set('Content-Type', 'application/json')
  const auth = await unwrap<TokenPair>(
    await fetch(prefix + '/auth/login', {
      method: 'POST',
      headers: h,
      body: JSON.stringify({ username, password, captchaVerification }),
    }),
  )
  check(stamp)
  ++version
  persist({ ...auth, tenantId, lastActive: Date.now() })
  if (!platformEntry) localStorage.setItem('lastTenantId', tenantId)
}
function refreshToken(stamp: number) {
  check(stamp, true)
  if (refreshing) return refreshing
  const session = current!
  refreshing = (async () => {
    // Same @RequestParam contract as mes-ai. Send it as a form field to avoid credentials in URLs.
    const res = await fetch(prefix + '/auth/refresh-token', {
      method: 'POST',
      headers: headers(session.tenantId),
      body: new URLSearchParams({ refreshToken: session.refreshToken }),
    })
    check(stamp, true)
    if (res.status >= 500) throw new Error('认证服务暂不可用')
    let data: TokenPair
    try {
      data = await unwrap<TokenPair>(res)
    } catch (e) {
      check(stamp, true)
      clear((e as Error).message)
      throw e
    }
    check(stamp, true)
    persist({ ...session, ...data })
  })().finally(() => {
    if (stamp === version) refreshing = undefined
  })
  return refreshing
}
export function hasSession() {
  return Boolean(current) && !closing
}
function idle() {
  return current && Date.now() - current.lastActive >= authRuntimeConfig.idleTimeoutMs
}
export async function authenticated(path: string, init: RequestInit = {}): Promise<Response> {
  const stamp = version
  if (!path.startsWith('/api/') && !path.startsWith(prefix + '/')) throw new Error('不支持的请求地址')
  check(stamp)
  if (idle()) await logoutApi('长时间未操作，请重新登录')
  if (!current) throw new Error('请先登录')
  if (current.expiresTime - Date.now() <= authRuntimeConfig.refreshBeforeExpireMs) await refreshToken(stamp)
  check(stamp)
  const send = async () => {
    const h = new Headers(init.headers)
    h.set('Authorization', 'Bearer ' + current!.accessToken)
    h.set('tenant-id', current!.tenantId)
    h.set('client-type', '1')
    const response = await fetch(path, { ...init, headers: h, redirect: 'error' })
    check(stamp)
    return response
  }
  const sent = current.accessToken
  let result = await send()
  if (result.status === 401 && authRuntimeConfig.enableRefreshToken) {
    // Late 401s reuse the already refreshed token.
    if (sent === current.accessToken) await refreshToken(stamp)
    check(stamp)
    result = await send()
    if (result.status === 401) clear('登录已过期，请重新登录')
  }
  if (result.status === 403) {
    if (path === prefix + '/auth/get-permission-info') clear('企业或账号已不可用，请重新登录')
    else window.dispatchEvent(new Event('access-changed'))
  }
  return result
}
export async function system<T>(path: string, method = 'GET', body?: unknown): Promise<T> {
  const stamp = version
  const data = await unwrap<T>(
    await authenticated(prefix + path, {
      method,
      headers: { 'Content-Type': 'application/json' },
      body: body === undefined ? undefined : JSON.stringify(body),
    }),
    path === '/auth/get-permission-info' ? stamp : undefined,
  )
  check(stamp)
  return data
}
export async function logoutApi(message?: string) {
  if (closing) return
  closing = true
  const stamp = version
  // A sleeping tab may wake with only a refresh token. Revoke the current pair on the server.
  if (current && (refreshing || current.expiresTime <= Date.now())) {
    await refreshToken(stamp).catch(() => {})
    if (stamp !== version) return
  }
  const session = current
  clear(message)
  if (!session) return
  const h = headers(session.tenantId)
  h.set('Authorization', 'Bearer ' + session.accessToken)
  await fetch(prefix + '/auth/logout', { method: 'POST', headers: h, keepalive: true })
}
export function monitorSession() {
  const activity = () => {
    if (!current || closing) return
    if (idle()) {
      void logoutApi('长时间未操作，请重新登录').catch(() => {})
      return
    }
    if (Date.now() - current.lastActive > 1000) {
      current.lastActive = Date.now()
      persist(current)
    }
  }
  const events = ['pointerdown', 'keydown', 'wheel', 'touchstart']
  events.forEach((e) => window.addEventListener(e, activity, { passive: true }))
  const timer = setInterval(() => {
    if (!current || closing) return
    if (idle()) void logoutApi('长时间未操作，请重新登录').catch(() => {})
    else if (current.expiresTime - Date.now() <= authRuntimeConfig.refreshBeforeExpireMs)
      void refreshToken(version).catch(() => {})
  }, 15000)
  return () => {
    clearInterval(timer)
    events.forEach((e) => window.removeEventListener(e, activity))
  }
}

// Native links and EventSource cannot carry bearer headers. Fetch authenticated data without putting tokens in URLs.
export async function downloadFile(event: MouseEvent) {
  const anchor = (event.target as Element).closest<HTMLAnchorElement>('a[href^="/api/w/"]')
  if (!anchor || anchor.origin !== location.origin) return
  event.preventDefault()
  await downloadResource(anchor.pathname + anchor.search)
}
export async function downloadResource(path: string, filename?: string) {
  const stamp = version
  const response = await authenticated(path)
  if (!response.ok) throw new Error('下载失败，请检查文件权限')
  const disposition = response.headers.get('Content-Disposition') || ''
  const encoded = /filename\*=UTF-8''([^;]+)/i.exec(disposition)?.[1]
  const name = encoded ? decodeURIComponent(encoded) : /filename="?([^";]+)/.exec(disposition)?.[1]
  const blob = await response.blob()
  check(stamp)
  const link = document.createElement('a')
  link.href = URL.createObjectURL(blob)
  link.download = filename || name || path.split('?')[0].split('/').pop() || 'download'
  link.click()
  setTimeout(() => URL.revokeObjectURL(link.href), 30000)
}
