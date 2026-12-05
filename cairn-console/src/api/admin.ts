import { http } from './http'

/** 模型摘要。与 `ModelStore.ModelSummary` 对应。 */
export interface ModelSummary {
  id: number
  name: string
  description: string | null
  published: boolean
  publishedVersion?: number
  publishedVersionId?: number
}

/** 一个模型版本。 */
export interface ModelVersion {
  id: number
  modelId: number
  versionNo: number
  status: 'DRAFT' | 'PUBLISHED' | 'ARCHIVED'
  rev: number
  createdBy: string | null
  updatedBy: string | null
  doc: string
}

/** 体检结果。 */
export interface LintResult {
  ok: boolean
  loadError?: string
  findings: Array<{
    relationship: string
    problem: string
    suggested?: string
  }>
}

/**
 * 预览结果。
 *
 * <p>**只有 SQL，没有数据** —— 草稿不能出数据（ADR-0010）。
 * 类型上没有 rows 字段，是刻意的：前端不可能误用不存在的东西。
 */
export interface PreviewResult {
  draft: true
  note: string
  status: 'compiled' | 'rejected' | 'invalid'
  sql?: string
  reason?: string
  diagnostics?: string[]
  message?: string
}

export const api = {
  listModels: () => http.get<{ models: ModelSummary[] }>('/models'),

  createModel: (name: string, description: string) =>
    http.post<{ id: number; name: string }>('/models', { name, description }),

  listVersions: (modelName: string) =>
    http.get<{ modelId: number; modelName: string; versions: Omit<ModelVersion, 'doc'>[] }>(
      `/models/${encodeURIComponent(modelName)}/versions`,
    ),

  getVersion: (id: number) => http.get<ModelVersion>(`/versions/${id}`),

  createDraft: (modelName: string, doc: string, by: string) =>
    http.post<ModelVersion>(`/models/${encodeURIComponent(modelName)}/versions`, { doc, by }),

  updateDraft: (id: number, doc: string, rev: number, by: string) =>
    http.put<ModelVersion>(`/versions/${id}`, { doc, rev, by }),

  publish: (id: number, by: string, note: string) =>
    http.post<ModelVersion>(`/versions/${id}/publish`, { by, note }),

  lint: (id: number) => http.post<LintResult>(`/versions/${id}/lint`),

  preview: (id: number, metrics: string[], groupBy: string[], dialect: string) =>
    http.post<PreviewResult>(`/versions/${id}/preview`, { metrics, groupBy, dialect }),
}
