/**
 * 配置管理 API 的 fetch 封装。
 *
 * <p>所有错误都归一化成 {@link ApiError}，带上服务端给的结构化信息 ——
 * 尤其是乐观锁冲突（409 + expectedRev/actualRev），
 * 前端要靠它提示「有人先改了」。
 */

import { csrfToken } from '../composables/useSession'

export class ApiError extends Error {
  readonly status: number
  readonly code: string
  readonly details: Record<string, unknown>

  constructor(status: number, code: string, message: string, details: Record<string, unknown>) {
    super(message)
    this.status = status
    this.code = code
    this.details = details
  }

  /** 乐观锁冲突。 */
  get isConflict(): boolean {
    return this.status === 409 && this.code === 'conflict'
  }
}

async function request<T>(method: string, path: string, body?: unknown): Promise<T> {
  const headers: Record<string, string> = { Accept: 'application/json' }
  if (body !== undefined) {
    headers['Content-Type'] = 'application/json'
  }
  // 会话 Cookie 鉴权必须带 CSRF：把非 HttpOnly 的 XSRF-TOKEN Cookie 回填到请求头
  const csrf = csrfToken()
  if (csrf && method !== 'GET') {
    headers['X-XSRF-TOKEN'] = csrf
  }
  const res = await fetch(`/api/v1${path}`, {
    method,
    credentials: 'same-origin',
    headers,
    body: body === undefined ? undefined : JSON.stringify(body),
  })

  const text = await res.text()
  const data: unknown = text ? JSON.parse(text) : null

  if (res.status === 401 && !path.startsWith('/meta')) {
    // 会话失效：统一送回登录入口，并带上当前页作为 returnTo（登录后回到原处）。
    // IAM 未启用时 /bff/login 404，不干扰旧模式。
    if (typeof window !== 'undefined' && !window.location.pathname.startsWith('/console/login')) {
      const here = window.location.pathname + window.location.search
      const back = here.startsWith('/console/') ? `?returnTo=${encodeURIComponent(here)}` : ''
      window.location.assign(`/bff/login${back}`)
    }
  }

  if (!res.ok) {
    const obj = (data ?? {}) as Record<string, unknown>
    throw new ApiError(
      res.status,
      String(obj.code ?? 'unknown'),
      String(obj.message ?? `请求失败（HTTP ${res.status}）`),
      (obj.details as Record<string, unknown>) ?? {},
    )
  }
  // 所有配置台端点统一返回封套 {code:200, message:"success", data}。
  if (data && typeof data === 'object') {
    const env = data as { code?: unknown; message?: unknown; data?: T }
    if (env.code === 200 && env.message === 'success') {
      return env.data as T
    }
  }
  return data as T
}

export const http = {
  get: <T>(path: string) => request<T>('GET', path),
  post: <T>(path: string, body?: unknown) => request<T>('POST', path, body ?? {}),
  put: <T>(path: string, body: unknown) => request<T>('PUT', path, body),
  delete: <T>(path: string) => request<T>('DELETE', path),
}

/** 把任何异常转成一句能显示的话。 */
export function errorMessage(e: unknown): string {
  if (e instanceof ApiError) return e.message
  if (e instanceof Error) return e.message
  return String(e)
}
