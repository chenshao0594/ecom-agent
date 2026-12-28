import { authenticated } from './auth'

export type Entity = 'user' | 'role' | 'dept' | 'menu'
export type RecordRow = {
  id: number
  name: string
  status: number
  sort: number
  username: string
  nickname: string
  deptId: number | null
  deptName: string
  mobile: string
  email: string
  remark: string
  roleIds: number[]
  roleNames: string[]
  code: string
  type: number
  parentId: number
  dataScopeType: number
  permission: string
  path: string
  component: string
  visible: boolean
  keepAlive: boolean
  capability: string
  portal: string
  builtin: boolean
  icon: string
}
export type Resource = { resourceCode: string; resourceName: string; scopes: number[] }
export const scopeNames: Record<number, string> = {
  1: '全部数据',
  3: '本部门',
  4: '本部门及下级',
  5: '仅本人',
}
export const menuTypes: Record<number, string> = { 1: '目录', 2: '菜单', 3: '按钮' }
export const portals: Record<string, string> = { A: '两个入口', W: '企业工作台', P: '平台管理端' }
export const labels: Record<Entity, string> = { user: '用户', role: '角色', dept: '部门', menu: '菜单' }
export function depthFirst(list: RecordRow[], parentId = 0, depth = 0): (RecordRow & { depth: number })[] {
  return list
    .filter((row) => row.parentId === parentId)
    .flatMap((row) => [{ ...row, depth }, ...depthFirst(list, row.id, depth + 1)])
}
export async function downloadSheet(path: string, filename: string) {
  const response = await authenticated('/admin-api/system/' + path)
  if (!response.ok) throw new Error('下载失败，请核对权限')
  const link = document.createElement('a')
  link.href = URL.createObjectURL(await response.blob())
  link.download = filename + '.xlsx'
  link.click()
  setTimeout(() => URL.revokeObjectURL(link.href), 30000)
}
export async function importSheet(file: File) {
  const body = new FormData()
  body.set('file', file)
  const response = await authenticated('/admin-api/system/user/import', { method: 'POST', body })
  const result = await response.json()
  if (!response.ok || result.code !== 0) throw new Error(result.msg || result.message || '导入失败')
  return result.data.createUsernames.length as number
}
