import type { Session, MenuNode } from './api'

// Equivalent of mes-ai's access store / v-access:code. Page grants and action codes are independent.
let permissions = new Set<string>()
export function setAccess(session?: Session) {
  permissions = new Set(session?.permissions || [])
}
export function can(code: string) {
  return permissions.has(code)
}
export type Page = {
  id: number
  path: string
  component: string
  name: string
  group: string
  visible: boolean
}
export function routes(menus: MenuNode[], group = '', shown = true): Page[] {
  return menus.flatMap((m) => {
    const visible = shown && m.visible
    const page = m.component
      ? [{ id: m.id, path: m.path, component: m.component, name: m.name, group, visible }]
      : []
    return [...page, ...routes(m.children, m.name, visible)]
  })
}
export const iamPages = ['users', 'roles', 'depts', 'menus']
export function refreshAccess() {
  window.dispatchEvent(new Event('access-changed'))
}
