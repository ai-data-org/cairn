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

/** 是否拥有某个功能权限码（阶段 3 使用）。identity 为空时一律 false。 */
export function hasPermission(code: string): boolean {
  return identity.value?.permissions.includes(code) ?? false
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
 * 退出：清服务端会话后整页回到登录入口。
 *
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
  window.location.replace(loginUrl())
}
