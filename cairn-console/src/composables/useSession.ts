/**
 * 会话与身份（阶段 2）。
 *
 * ## 前端不持有令牌
 *
 * BFF 模式下登录由 Cairn 本身（oauth2Login + PKCE）与 IAM 完成，浏览器只有
 * `CAIRN_SESSION` 会话 Cookie（HttpOnly）。前端唯一需要知道的是「会话还活着吗」——
 * 用 `/bff/me` 判断。
 *
 * ## IAM 关闭时退回无登录模式
 *
 * `/bff/me` 返回 404（或不可达）说明服务端未启用 IAM，此时 `iamEnabled=false`，
 * 路由守卫不拦截，界面保持旧的内网/反代模式。
 */
import { readonly, ref } from 'vue'
import { CAIRN_WILDCARD, SUPER_ADMIN_ROLE } from '../permissions'

export interface Identity {
  username: string
  displayName: string
  userId?: number
  tenant?: string
  orgId?: number
  orgCode?: string
  orgPath?: string
  orgPaths?: string[]
  orgCodePath?: string
  orgCodePaths?: string[]
  roles: string[]
  permissions: string[]
  scope?: string[]
}

const identity = ref<Identity | null>(null)
const authenticated = ref(false)
const iamEnabled = ref(false)
const checked = ref(false)

/** 当前身份（未登录或 IAM 关闭为 null）。 */
export const currentIdentity = readonly(identity)

/** 是否已登录。 */
export const isAuthenticated = readonly(authenticated)

/** 服务端是否启用了 IAM 认证。 */
export const isIamEnabled = readonly(iamEnabled)

/** 是否已经检查过一次（避免首屏闪一下登录页）。 */
export const sessionChecked = readonly(checked)

/**
 * 检查会话。返回是否已登录。
 *
 * 404 = 服务端未启用 IAM（保持旧模式）；401 = 启用但未登录。
 */
export async function checkSession(): Promise<boolean> {
  try {
    const res = await fetch('/bff/me', {
      credentials: 'same-origin',
      headers: { Accept: 'application/json' },
    })
    if (res.status === 404) {
      iamEnabled.value = false
      authenticated.value = false
      identity.value = null
      return false
    }
    if (res.status === 401) {
      iamEnabled.value = true
      authenticated.value = false
      identity.value = null
      return false
    }
    if (!res.ok) {
      // 网络错误/网关错误：不武断开启 IAM 模式，避免把用户困在登录循环里
      authenticated.value = false
      identity.value = null
      return false
    }
    const body = (await res.json()) as Partial<Identity> & { authenticated?: boolean }
    iamEnabled.value = true
    if (body.authenticated) {
      authenticated.value = true
      identity.value = {
        username: body.username ?? '',
        displayName: body.displayName || body.username || '',
        userId: body.userId,
        tenant: body.tenant,
        orgId: body.orgId,
        orgCode: body.orgCode,
        orgPath: body.orgPath,
        orgPaths: body.orgPaths,
        orgCodePath: body.orgCodePath,
        orgCodePaths: body.orgCodePaths,
        roles: Array.isArray(body.roles) ? body.roles : [],
        permissions: Array.isArray(body.permissions) ? body.permissions : [],
        scope: Array.isArray(body.scope) ? body.scope : [],
      }
      return true
    }
    authenticated.value = false
    identity.value = null
    return false
  } catch {
    authenticated.value = false
    identity.value = null
    return false
  } finally {
    checked.value = true
  }
}

/** 是否拥有某个功能权限码。identity 为空时一律 false。 */
export function hasPermission(code: string): boolean {
  return identity.value?.permissions.includes(code) ?? false
}

/**
 * 界面能否展示/点击某个权限码对应的入口（阶段 3）。
 *
 * - IAM 关闭：全部可见（旧的无登录配置台没有权限体系）。
 * - IAM 开启：与后端 `PermissionChecker` 同一判据——拥有该码，或持有
 *   内置超管角色（`super_admin`），或持有 `cairn.*` 通配权限。
 *   未登录/身份未就绪时 false（fail-closed，藏起按钮而不是显示一个点了会 403 的按钮）。
 */
export function can(code: string): boolean {
  if (!iamEnabled.value) return true
  const me = identity.value
  if (!me) return false
  if (me.roles.includes(SUPER_ADMIN_ROLE)) return true
  if (me.permissions.includes(code)) return true
  return code.startsWith('cairn.') && me.permissions.includes(CAIRN_WILDCARD)
}

/** 任一权限码即可（与被多个页面共用的读接口同一判据）。 */
export function canAny(...codes: string[]): boolean {
  if (!iamEnabled.value) return true
  return codes.some((code) => can(code))
}

/** 登录入口：交给服务端的 /bff/login，它 302 到 /oauth2/authorization/iam。 */
export function loginUrl(returnTo?: string): string {
  return returnTo ? `/bff/login?returnTo=${encodeURIComponent(returnTo)}` : '/bff/login'
}

/** 从 Cookie 读 CSRF token；读不到返回 null。 */
export function csrfToken(): string | null {
  const match = document.cookie.match(/(?:^|;\s*)XSRF-TOKEN=([^;]+)/)
  return match && match[1] ? decodeURIComponent(match[1]) : null
}

/**
 * 当前控制台内的路由路径（带 base），用于登录后回跳（returnTo）。
 * 登录页本身不保留，避免登录后回到登录页。
 */
export function currentConsolePath(): string | undefined {
  if (typeof window === 'undefined') return undefined
  const p = window.location.pathname + window.location.search
  if (!p.startsWith('/console/') || p.startsWith('/console/login')) return undefined
  return p
}

/**
 * 退出：清服务端会话后整页回到登录入口。
 *
 * 服务端 `/bff/logout` 会同时注销 IAM SSO 会话（服务端代转 IAM 登出），
 * 这样回到登录页时不会再被 IAM 静默重新登录。
 * 用整页跳转而不是 fetch + 前端路由：退出要让浏览器丢掉所有会话状态。
 */
export async function logout(): Promise<void> {
  const csrf = csrfToken()
  try {
    await fetch('/bff/logout', {
      method: 'POST',
      credentials: 'same-origin',
      headers: csrf ? { 'X-XSRF-TOKEN': csrf } : {},
    })
  } catch {
    // 网络失败也离开当前页面，避免停在「看似已登录」的状态
  }
  identity.value = null
  authenticated.value = false
  // 落本地登录页而不是 /bff/login：IAM 会话若因故没清掉，/bff/login 会静默重登；
  // 本地登录页让用户看清「已退出」，再手动点登录。
  window.location.replace('/console/login')
}
