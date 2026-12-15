/**
 * 配置管理 API 的 fetch 封装。
 *
 * <p>所有错误都归一化成 {@link ApiError}，带上服务端给的结构化信息 ——
 * 尤其是乐观锁冲突（409 + expectedRev/actualRev），
 * 前端要靠它提示「有人先改了」。
 */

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
  const res = await fetch(`/api/v1${path}`, {
    method,
    headers: body === undefined ? {} : { 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body),
  })

  const text = await res.text()
  const data: unknown = text ? JSON.parse(text) : null

  if (!res.ok) {
    const obj = (data ?? {}) as Record<string, unknown>
    throw new ApiError(
      res.status,
      String(obj.code ?? 'unknown'),
      String(obj.message ?? `请求失败（HTTP ${res.status}）`),
      (obj.details as Record<string, unknown>) ?? {},
    )
  }
  // 阶段 1 双通道过渡：已迁移端点返回统一封套 {code:200, message:"success", data}，
  // 还没迁移的（经 AdminController 兜底转给老分派）仍返回裸响应体。
  // 阶段 5 删掉老分派后去掉这个分支，直接 return data as T。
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
