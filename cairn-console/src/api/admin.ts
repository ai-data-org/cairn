import { http } from './http'

/** 模型摘要。与 `ModelStore.ModelSummary` 对应。 */
export interface ModelSummary {
  id: number
  name: string
  description: string | null
  published: boolean
  publishedVersion?: number
  publishedVersionId?: number
  /** 总版本数（含草稿与已归档） */
  versionCount: number
  /** 草稿数。**大于 0 = 有没发布出去的改动** */
  draftCount: number
  /** 最后一次发布时间。缺失 = 从未发布 */
  lastPublishedAt?: string
  lastUpdatedBy?: string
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

/**
 * 发布影响面。见 ADR-0011。
 *
 * <p>{@code available: false} 表示**做不了分析**（没配审计库、模型加载失败等），
 * 不是「没有影响」。这两种情况前端必须显示不同的话 ——
 * 把「不知道」显示成「没事」是最危险的。
 */
export interface ImpactReport {
  available: boolean
  reason?: string
  days?: number
  samples?: number
  skipped?: number
  unchanged?: number
  regressionQueries?: number
  fixQueries?: number
  /** 首次发布：没有旧版本可对照，影响面只能参考 */
  stale?: boolean
  regressions?: Array<{
    shape: string
    count: number
    reason: string
    detail: string
  }>
  fixes?: Array<{ shape: string; count: number }>
}

/** 概念。编辑器做下拉与层级展示用（ADR-0014）。 */
export interface ConceptInfo {
  concept: string
  type: string
  parents: string[]
  children: string[]
  requires: string[]
  /**
   * 有多少**已发布模型**的字段声明了「属于这个概念」。删除前看它。
   * 缺失时按 0 处理 —— 旧版服务端没有这个字段。
   */
  refCount?: number
  /** 引用它的字段全名，如 `orders.dept`。 */
  refs?: string[]
}

/**
 * 一条悬空引用：某个已发布模型的字段，挂在一个本体里不存在的概念上。
 *
 * 后果不是报错，是**静默不展开** —— 筛父概念时不会带上子类型。
 */
export interface DanglingRef {
  model: string
  dataset: string
  field: string
  /** 它声明的概念名。本体里已经没有它了 */
  concept: string
}

export interface ConceptList {
  ontologyName: string
  /** 空本体 —— 没配本体是合法状态，不是错误 */
  empty: boolean
  concepts: ConceptInfo[]
  /** 悬空引用的条数。缺失时按 0 处理 */
  danglingRefCount?: number
  dangling?: DanglingRef[]
}

/**
 * 本体发布的影响面 —— 这次发布会让哪些已发布模型变成悬空。
 *
 * {@code available: false} 表示**分析不了**（本体未启用、文档解析失败），
 * 不是「没有影响」。这两种情况必须显示不同的话 ——
 * 把「不知道」显示成「没事」是最危险的（与 ImpactReport 同理）。
 */
export interface OntologyImpact {
  available: boolean
  reason?: string
  affectedModels?: Array<{
    model: string
    fields: Array<{ dataset: string; field: string; concept: string }>
  }>
  affectedFieldCount?: number
  warning?: string
}


export interface OntologySummary {
  id: number
  name: string
  description: string | null
  published: boolean
  publishedVersion?: number
  publishedVersionId?: number
  /**
   * **当前生效**的本体 —— 查询编译用的就是它的概念层级。
   *
   * 与 `published` 是两件事：多个本体可以各自有已发布版本，
   * 但只有一个生效（最近发布那个）。
   */
  active?: boolean
  versionCount: number
  draftCount: number
  lastPublishedAt?: string
  lastUpdatedBy?: string
  /** 已发布版本里的概念数。未发布时为 0 */
  conceptCount: number
}

/** 本体列表的响应。`activeOntologyId/Name` 指明哪个在生效。 */
export interface OntologyList {
  ontologies: OntologySummary[]
  activeOntologyId?: number | null
  activeOntologyName?: string | null
}

export interface OntologyVersion {
  id: number
  ontologyId: number
  versionNo: number
  status: 'DRAFT' | 'PUBLISHED' | 'ARCHIVED'
  rev: number
  createdBy: string | null
  updatedBy: string | null
  doc?: string
}

export const api = {
  /**
   * 服务端自身信息。
   *
   * 预览要一个默认方言。**不要在前端写死** —— 数据源是 MySQL 而界面
   * 默认按 PostgreSQL 生成时，预览出来的 SQL 贴到库里是语法错，
   * 用户会以为引擎坏了。
   */
  meta: () => http.get<{ dialect: string }>('/meta'),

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

  impact: (id: number, days = 7, limit = 200) =>
    http.get<ImpactReport>(`/versions/${id}/impact?days=${days}&limit=${limit}`),

  preview: (id: number, metrics: string[], groupBy: string[], dialect: string) =>
    http.post<PreviewResult>(`/versions/${id}/preview`, { metrics, groupBy, dialect }),

  // ── 本体（ADR-0014）──

  /** 当前生效本体里的概念。概念归属字段用它做下拉。 */
  listConcepts: () => http.get<ConceptList>('/concepts'),

  /**
   * 给字段设置/清除概念归属。
   *
   * 只返回改好的 doc 文本，**不保存** —— 用户还要点保存。
   * 自动保存会让「点一下下拉」变成一次版本写入，而他可能只是试试。
   */
  editConcepts: (
    versionId: number,
    changes: Array<{ dataset: string; field: string; concept: string | null }>,
  ) =>
    http.post<{ doc: string; rev: number; note: string }>(
      `/versions/${versionId}/concepts`,
      { changes },
    ),

  listOntologies: () => http.get<OntologyList>('/ontologies'),

  createOntology: (name: string, description: string) =>
    http.post<{ id: number }>('/ontologies', { name, description }),

  listOntologyVersions: (name: string) =>
    http.get<{ ontologyId: number; ontologyName: string; versions: Omit<OntologyVersion, 'doc'>[] }>(
      `/ontologies/${encodeURIComponent(name)}/versions`,
    ),

  getOntologyVersion: (id: number) =>
    http.get<OntologyVersion>(`/ontology-versions/${id}`),

  createOntologyDraft: (name: string, doc: string, by: string) =>
    http.post<OntologyVersion>(`/ontologies/${encodeURIComponent(name)}/versions`, { doc, by }),

  updateOntologyDraft: (id: number, doc: string, rev: number, by: string) =>
    http.put<OntologyVersion>(`/ontology-versions/${id}`, { doc, rev, by }),

  /**
   * 预览：这份本体发布后会让哪些已发布模型变成悬空。**只读**。
   *
   * 先看后果再点确认 —— 只在发布后报告已经太晚了。
   */
  ontologyImpact: (id: number) =>
    http.get<OntologyImpact>(`/ontology-versions/${id}/impact`),

  /**
   * 发布本体。响应里带影响面（`affectedModels` 等）——
   * 发布同样**不拦截**，只报告（ADR-0019）。
   */
  publishOntology: (id: number, by: string) =>
    http.post<OntologyVersion & OntologyImpact>(`/ontology-versions/${id}/publish`, { by }),
}
