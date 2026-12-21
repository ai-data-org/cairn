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

/**
 * 发布时表存在性校验的结果。
 *
 * `skipped=true` 表示没验（没有业务库或连不上）——
 * **这跟「验过且通过」是两回事**，前端不能混成一句「已校验」。
 */
export interface PublishCheck {
  tableCheck?: {
    skipped: boolean
    reason?: string
    checkedDatasets?: number
  }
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

/**
 * 表单模式下的一个概念。见 ADR-0021。
 *
 * 只有表单能编辑的字段 —— `identify_by` / `derived_by` 之类原样留在
 * 文档里，由后端保真带出。
 */
export interface ConceptDraft {
  concept: string
  type: string
  description?: string
  /** 父概念。决定「筛父概念自动含子概念」能展开到哪些 */
  extends: string[]
  /** 约束表达式。表单只是展示，编辑请去 YAML */
  requires?: string[]
}

/**
 * GET /ontology-versions/{id}/structure 的响应。
 *
 * `unsupported` 列出表单**不支持编辑**的字段 —— 必须显示出来，
 * 否则用户会以为那些内容丢了（ADR-0021）。
 */
export interface OntologyStructure {
  concepts: ConceptDraft[]
  rev: number
  status: string
  unsupported: string[]
}

/** 表单模式下的一个字段（模型，ADR-0021）。 */
export interface FieldDraft {
  name: string
  /** expression.sql。方言变体表单不编辑，原样保留在文档里 */
  sql: string
  datatype?: string
  isTime: boolean
  description?: string
  /** 概念归属。**只读显示** —— 改它走概念归属端点（ADR-0015） */
  concept?: string
}

/** 表单模式下的一个数据集。 */
export interface DatasetDraft {
  name: string
  source: string
  description?: string
  primaryKey: string[]
  fields: FieldDraft[]
  /** dataset-scoped 指标。这一版表单只读 */
  metrics?: Array<{ name: string; sql: string; datatype?: string; description?: string }>
}

/** 表单模式下的一个关系。 */
export interface RelationshipDraft {
  name: string
  from: string
  to: string
  fromColumns: string[]
  toColumns: string[]
  /** 空表示模型没声明 —— Cairn 会拒绝依赖它的查询（ADR-0003） */
  cardinality?: string
  /**
   * 这条边实现的是哪个概念上的父子层级（如 `Dept`）。空表示普通关系。
   *
   * 填了它，`IN_SUBTREE` / `IN_ANCESTORS` 才能编译成递归查询（ADR-0029）。
   * 只能是自关联：from 是子节点、持有指向父的列。
   */
  hierarchy?: string
  /**
   * 预先展开好的闭包表（如 `dw.dept_closure`）。空表示层级筛选走递归 CTE。
   *
   * 不支持递归的库（实测 Doris）上，这是让层级筛选能跑起来的唯一办法。
   * 表单只编辑表名；列名用默认的 ancestor / descendant。
   */
  closureTable?: string
}

/**
 * GET /versions/{id}/structure 的响应（模型）。
 *
 * `unsupported` 是必须显示的：`ai_context`、`unique_keys`、`unique_keys`…
 * 表单编辑不了但会原样保留。
 */
export interface ModelStructure {
  name: string
  description?: string
  datasets: DatasetDraft[]
  /** 顶层指标。这一版表单不编辑，但读出来展示 */
  metrics: Array<{ name: string; sql: string; datatype?: string; description?: string }>
  relationships: RelationshipDraft[]
  rev: number
  status: string
  unsupported: string[]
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

// ── 血缘（L3.1）──

/**
 * 血缘里的一个列。
 *
 * <p>比裸的 `orders.amount` 多带了类型、描述、概念 —— 界面上不用再
 * 回模型里翻一遍就能说清「这一列是什么」。
 */
export interface LineageColumn {
  dataset: string
  field: string
  expression: string
  datatype: string
  description?: string
  concept?: string
}

/** 一个指标读了什么。 */
export interface MetricTrace {
  metric: string
  datasets: string[]
  /** `dataset.field` 形式的扁平列表 */
  fields: string[]
  /** 对应的物理表 */
  physical: string[]
  /** 与 `fields` 同序的详情 */
  columns: LineageColumn[]
}

/**
 * 一个字段被谁读。
 *
 * <p>`noImpact` 为 true 才是「真没人用」。只被 join 用到的字段
 * `metrics` 为空但 `relationships` 非空 —— 那种**不是**没影响，
 * 改坏了 join 会静默少行。界面必须把两种情况分开显示。
 */
export interface FieldImpact {
  field: string
  metrics: string[]
  relationships: string[]
  noImpact: boolean
}

/** 责任模型里的一个字段，带反向依赖。 */
export interface LineageField extends LineageColumn {
  isTime: boolean
  impact: FieldImpact
}

export interface LineageDataset {
  name: string
  source: string
  columns: LineageField[]
}

export interface LineageMetric {
  name: string
  /** dataset-scoped 时的所属表；model-scoped 为 null */
  owner: string | null
  expression: string
  datatype: string
  description?: string
  trace?: MetricTrace
}

export type LineageLayer = 'PHYSICAL' | 'DATASET' | 'FIELD' | 'METRIC'
export type LineageEdgeKind = 'SOURCED_FROM' | 'BELONGS_TO' | 'READS' | 'AGGREGATES_OVER'

/**
 * GET /versions/{id}/lineage 的响应。
 *
 * <p>一次返回全图，界面点指标或字段都不用再请求 —— 血缘本来就是
 * 「看一眼有哪些关系」，拆成 N 次往返只会让页面一卡一卡的。
 */
export interface LineageReport {
  model: string
  versionStatus: string
  metrics: LineageMetric[]
  datasets: LineageDataset[]
  graph: {
    nodes: Array<{ id: string; layer: LineageLayer; label: string }>
    edges: Array<{ from: string; to: string; kind: LineageEdgeKind }>
  }
  /**
   * 这个模型跟**别的已发布模型**的牵连。
   *
   * 只有已发布版本才有 —— 草稿还没生效，把它算进来会让人以为
   * 改草稿会波及别的模型。缺省表示「没有」或「这个版本不是已发布」。
   */
  externalLinks?: Array<{
    kind: CrossModelLink['kind']
    key: string
    otherModel: string
    myRefs: string[]
    otherRefs: string[]
    weak: boolean
  }>
  /** 跨模型部分算不出来时的原因。单模型血缘仍然可用。 */
  externalLinksError?: string
}

/**
 * 跨模型血缘里的一条连接。
 *
 * `weak=true` 表示**只是字段同名** —— 同名不代表同一列，可能是巧合。
 * 界面必须降低它的视觉权重：把它当强依赖会让人去做无谓的联动回归。
 */
export interface CrossModelLink {
  kind: 'PHYSICAL_TABLE' | 'CONCEPT' | 'FIELD_NAME'
  /** 连接点的名字：物理表全名 / 概念名 / dataset.field */
  key: string
  aModel: string
  aRefs: string[]
  bModel: string
  bRefs: string[]
  weak: boolean
}

/**
 * GET /lineage 的响应 —— 已发布模型之间靠什么连起来。
 *
 * `note` 在「没有已发布模型」或「只有一个」时给出说明 ——
 * 空图看起来像页面坏了，必须说清楚。
 */
export interface CrossModelLineage {
  models: string[]
  links: CrossModelLink[]
  graph: {
    nodes: Array<{ id: string; name: string; linkCount: number }>
    edges: Array<{
      from: string
      to: string
      weight: number
      kinds: CrossModelLink['kind'][]
      strong: boolean
    }>
  }
  note?: string
}

export const api = {
  /**
   * 服务端自身信息。
   *
   * 预览要一个默认方言。**不要在前端写死** —— 数据源是 MySQL 而界面
   * 默认按 PostgreSQL 生成时，预览出来的 SQL 贴到库里是语法错，
   * 用户会以为引擎坏了。
   */
  meta: () => http.get<{ dialect: string; iamEnabled?: boolean }>('/meta'),

  /**
   * 列模型。
   *
   * 不传分页参数时返回全部（兼容「别处要全部模型」的用法）。
   * 传了之后 `total` 是**筛选后**的总数，`totalAll` 是全量 ——
   * 分页条要用前者，统计条要用后者。
   */
  listModels: (q?: {
    keyword?: string
    status?: 'published' | 'unpublished' | 'pending'
    page?: number
    size?: number
  }) => {
    const p = new URLSearchParams()
    if (q?.keyword) p.set('q', q.keyword)
    if (q?.status) p.set('status', q.status)
    if (q?.page) p.set('page', String(q.page))
    if (q?.size) p.set('size', String(q.size))
    const qs = p.toString()
    return http.get<ModelListResult>(`/models${qs ? '?' + qs : ''}`)
  },

  createModel: (name: string, description: string) =>
    http.post<{ id: number; name: string }>('/models', { name, description }),

  /**
   * 废弃一个模型（软删除）。
   *
   * 已发布过的模型删掉后，`/query` 会开始返回 409 —— `wasPublished` 为 true
   * 时前端要把这个后果告诉用户。
   */
  deleteModel: (name: string) =>
    http.delete<{ status: string; name: string; wasPublished: boolean; note?: string }>(
      `/models/${encodeURIComponent(name)}`,
    ),

  listVersions: (modelName: string) =>
    http.get<{ modelId: number; modelName: string; versions: Omit<ModelVersion, 'doc'>[] }>(
      `/models/${encodeURIComponent(modelName)}/versions`,
    ),

  getVersion: (id: number) => http.get<ModelVersion>(`/versions/${id}`),

  createDraft: (modelName: string, doc: string, by: string) =>
    http.post<ModelVersion>(`/models/${encodeURIComponent(modelName)}/versions`, { doc, by }),

  updateDraft: (id: number, doc: string, rev: number, by: string) =>
    http.put<ModelVersion>(`/versions/${id}`, { doc, rev, by }),

  /**
   * 发布。
   *
   * 响应里的 `tableCheck` 说明**发布前有没有真的校验表存在**：
   * 没配业务库时 `skipped=true` —— 那时不能跟用户说「已校验」。
   */
  publish: (id: number, by: string, note: string) =>
    http.post<ModelVersion & PublishCheck>(`/versions/${id}/publish`, { by, note }),

  lint: (id: number) => http.post<LintResult>(`/versions/${id}/lint`),

  impact: (id: number, days = 7, limit = 200) =>
    http.get<ImpactReport>(`/versions/${id}/impact?days=${days}&limit=${limit}`),

  preview: (id: number, metrics: string[], groupBy: string[], dialect: string) =>
    http.post<PreviewResult>(`/versions/${id}/preview`, { metrics, groupBy, dialect }),

  /**
   * 血缘（L3.1）。草稿与已发布版本都能查 ——
   * 「改这个会影响谁」在编辑时最需要，等发布完再问就晚了。
   */
  lineage: (id: number) => http.get<LineageReport>(`/versions/${id}/lineage`),

  /**
   * 跨模型血缘：已发布模型之间靠什么连起来。
   *
   * <p>不需要版本 id —— 生效的只有已发布版本，各模型至多一份。
   * 草稿不参与：它还没生效。
   */
  crossModelLineage: () => http.get<CrossModelLineage>('/lineage'),

  /**
   * 按模型名看血缘：取**已发布**版本（没有已发布就取最新草稿）。
   *
   * <p>为什么不直接让用户选版本：从模型列表点「血缘」时用户问的是
   * 「这个模型现在的血缘是什么」，不是「v3 的血缘是什么」。
   * 要看草稿的血缘，从模型详情页进去。
   */
  lineageVersionByName: async (modelName: string): Promise<LineageReport> => {
    const { versions } = await api.listVersions(modelName)
    if (versions.length === 0) {
      throw new Error(`模型「${modelName}」还没有任何版本`)
    }
    // 优先级与模型详情页一致：已发布 > 草稿 > 最新归档
    const target =
      versions.find((v) => v.status === 'PUBLISHED') ??
      versions.find((v) => v.status === 'DRAFT') ??
      versions.reduce((a, b) => (a.versionNo > b.versionNo ? a : b))
    return api.lineage(target.id)
  },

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

  /**
   * 废弃一个本体（软删除）。
   *
   * **正在生效的本体会被拒（409）** —— 删掉它会让按概念筛选静默不展开。
   */
  deleteOntology: (name: string) =>
    http.delete<{ status: string; name: string }>(
      `/ontologies/${encodeURIComponent(name)}`,
    ),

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
   * 读结构化内容（表单模式，ADR-0021）。
   *
   * 后端解析 YAML —— 前端不碰文本，只发表单意图。
   */
  ontologyStructure: (id: number) =>
    http.get<OntologyStructure>(`/ontology-versions/${id}/structure`),

  /**
   * 用表单内容生成新文档。**不保存** —— 返回改好的 doc，用户还要点保存。
   *
   * 后端以原始文档为基准改，未知字段保真带回。
   *
   * `problem` 非空表示生成成功但**现在还不能保存**（比如父概念还没建、
   * 或者成环）。文档照样返回，让用户看到自己的编辑再修。
   */
  saveOntologyStructure: (id: number, rev: number, concepts: ConceptDraft[]) =>
    http.post<{ doc: string; rev: number; note: string; problem?: string }>(
      `/ontology-versions/${id}/structure`,
      { rev, concepts },
    ),

  /**
   * 读模型的结构化内容（表单模式，ADR-0021）。
   *
   * 后端解析 YAML，未知字段（`ai_context` / `unique_keys`…）会列进
   * `unsupported` 并原样保留在文档里。
   */
  modelStructure: (id: number) =>
    http.get<ModelStructure>(`/versions/${id}/structure`),

  /**
   * 用模型表单生成新文档。**不保存**。
   *
   * `problem` 非空表示生成成功但现在还不能保存（比如关系指向还没建的表）。
   */
  saveModelStructure: (
    id: number,
    rev: number,
    body: {
      name: string
      description?: string
      datasets: DatasetDraft[]
      relationships: RelationshipDraft[]
    },
  ) =>
    http.post<{ doc: string; rev: number; note: string; problem?: string }>(
      `/versions/${id}/structure`,
      { rev, ...body },
    ),

  /**
   * 发布本体。响应里带影响面（`affectedModels` 等）——
   * 发布同样**不拦截**，只报告（ADR-0019）。
   */
  publishOntology: (id: number, by: string) =>
    http.post<OntologyVersion & OntologyImpact>(`/ontology-versions/${id}/publish`, { by }),

  // ── 试查 ──

  /**
   * 用指定身份试查一次。**转发到查询服务**，走真实链路
   * （权限 → 规划 → 执行 → 审计），所以这次查询会进审计。
   *
   * `result.status` 是引擎给的：executed / rejected。
   * `httpStatus` 是那次转发的状态码 —— 别把它和本请求的 200 混淆。
   */
  tryQuery: (body: {
    user: string
    roles?: string[]
    attrs?: Record<string, string>
    query: Record<string, unknown>
  }) => http.post<TryResult>('/try', body),

  // ── 跨模型搜索 ──

  /**
   * 搜已发布模型里的指标 / 表 / 字段。
   *
   * 空关键字返回空 —— 那叫浏览，不叫搜索。
   */
  searchCatalog: (q: string, kind?: string) => {
    const p = new URLSearchParams({ q })
    if (kind) p.set('kind', kind)
    return http.get<CatalogSearchResult>(`/search?${p.toString()}`)
  },

  // ── 数据源注册 ──

  /**
   * 列数据源，并附上**模型实际引用的 source 前缀**。
   *
   * 登记时最容易错的地方是名字对不上：用户按直觉填模型名（`retail`），
   * 而模型里写的是 `source: cairn_retail.orders`，前缀是 `cairn_retail`。
   * 两个名字对不上，查询报 `datasource_missing`，看起来像模型配错了。
   */
  listDataSources: () => http.get<{
    datasources: DataSourceEntry[]
    referenced: Array<{ prefix: string; registered: boolean }>
    /** `true` = 注册表里有名为 `*` 的通配数据源。 */
    wildcardFallback: boolean
    /** 运行中生效的数据源名（配置台保存后即热更新，无需重启）。 */
    activeDatasources?: string[]
    /** 运行时默认方言（注册表只有一个方言时跟随注册表）。 */
    activeDialect?: string
    /** `true` = 当前由数据源注册表驱动；`false` = 环境变量通配或为空。 */
    registryDriven?: boolean
    /** 最近一次按注册表重建连接池失败的原因；正常为 null。 */
    reloadError?: string | null
  }>('/datasources'),

  createDataSource: (body: {
    name: string
    jdbcUrl: string
    username?: string
    dialect?: string
    description?: string
    password?: string
    poolMaxSize?: number
    poolMinIdle?: number
    poolConnectionTimeoutMs?: number
    poolIdleTimeoutMs?: number
    poolMaxLifetimeMs?: number
    by?: string
  }) => http.post<{ id: number; name: string; passwordSet: boolean; pool: DataSourcePool }>(
    '/datasources', body),

  updateDataSource: (name: string, body: {
    name?: string
    jdbcUrl?: string
    username?: string
    dialect?: string
    description?: string
    /** null/省略 = 保持原密码；空串 = 清除密码；非空 = 设置新密码 */
    password?: string
    poolMaxSize?: number
    poolMinIdle?: number
    poolConnectionTimeoutMs?: number
    poolIdleTimeoutMs?: number
    poolMaxLifetimeMs?: number
    rev: number
    by?: string
  }) => http.put<{ rev: number; name: string; passwordSet: boolean; pool: DataSourcePool; note?: string }>(
    `/datasources/${encodeURIComponent(name)}`, body),

  deleteDataSource: (name: string) =>
    http.delete<{ status: string; name: string }>(
      `/datasources/${encodeURIComponent(name)}`),

  /**
   * 试连。**真去连一次**，不走连接池 —— 池里可能有早就断了的连接。
   *
   * 返回 200 且 `ok=false` 也是正常结果（连不上是一种答案），
   * 只有 4xx 才是「请求本身有问题」。
   */
  testDataSource: (name: string) =>
    http.post<{
      ok: boolean
      elapsedMs: number
      product?: string
      message: string
      passwordSet: boolean
    }>(`/datasources/${encodeURIComponent(name)}/test`),

  // ── 审计（ADR-0009）──

  /**
   * 查审计记录。
   *
   * `available=false` 表示**查不了**（没接审计库 / 表不存在），
   * 与「查了但没有记录」是两回事。前者不能说成后者 ——
   * 合规场景下那个区别决定结论对不对。
   */
  queryAudit: (q: AuditQueryParams) => {
    const p = new URLSearchParams()
    if (q.days) p.set('days', String(q.days))
    if (q.user) p.set('user', q.user)
    if (q.outcome) p.set('outcome', q.outcome)
    if (q.q) p.set('q', q.q)
    if (q.page) p.set('page', String(q.page))
    if (q.size) p.set('size', String(q.size))
    const qs = p.toString()
    return http.get<AuditPage>(`/audit${qs ? '?' + qs : ''}`)
  },

  /**
   * 拒绝统计：按拒绝原因聚合最近 N 天的被拒查询，给出谁该修、怎么修、
   * 哪些 relationship 受影响 —— 把拒绝变成一份模型修复清单（路线 L3.3）。
   */
  rejectionStats: (days = 7) =>
    http.get<RejectionStats>(`/audit/rejection-stats?days=${days}`),

  // ── 权限策略（ADR-0007 默认拒绝）──

  /**
   * 读当前策略。
   *
   * <p>`configured=false` 表示**从未配置**，此时全拒 ——
   * 这跟「配置了一份空策略」在界面上的说法必须不同。
   *
   * <p>`parseError` 非空表示**库里那份坏了**。此时 `doc` 照样返回，
   * 让运维看着原文修，而不是去翻数据库。
   */
  getPolicy: () => http.get<PolicyDoc>('/policy'),

  /**
   * 角色权限矩阵：每个角色 × 已发布模型的每张表 / 每个指标 → 最终判定、
   * 行级范围、脱敏列。只读视图，不改变策略存储形态。
   */
  getPolicyMatrix: (model?: string) =>
    http.get<PolicyMatrix>(model ? `/policy/matrix?model=${encodeURIComponent(model)}` : '/policy/matrix'),

  /**
   * 保存策略。`rev` 是读到的版本号，不匹配返回 409。
   *
   * 服务端**先解析再写**，格式错当场 400 并指到具体规则。
   */
  savePolicy: (doc: string, rev: number, by: string) =>
    http.put<{ rev: number; ruleCount: number; status: string; enforced?: boolean; note?: string }>(
      '/policy',
      { doc, rev, by },
    ),

  /**
   * 试算：这个身份能不能查这个资源。
   *
   * 不执行查询，只跑权限判定 —— 运维写完策略要能当场验证，
   * 而不是让业务方真去查一次看报不报错。
   */
  checkPolicy: (req: PolicyCheckRequest) =>
    http.post<PolicyCheckResult>('/policy/check', req),

  /** 规则列表（带持久化 id 与 position）。 */
  listPolicyRules: () => http.get<{ rules: PolicyRuleRow[]; rev: number; default: 'allow' | 'deny' }>('/policy/rules'),

  createPolicyRule: (req: PolicyRuleWriteRequest) =>
    http.post<{ rule: PolicyRuleRow; rev: number; ruleCount: number }>('/policy/rules', req),

  updatePolicyRule: (id: number, req: PolicyRuleWriteRequest) =>
    http.put<{ rule: PolicyRuleRow; rev: number; ruleCount: number }>(`/policy/rules/${id}`, req),

  deletePolicyRule: (id: number, rev: number, by: string) =>
    http.delete<{ rev: number; ruleCount: number }>(`/policy/rules/${id}?rev=${rev}&by=${encodeURIComponent(by)}`),

  reorderPolicyRules: (ids: number[], rev: number, by: string) =>
    http.post<{ rev: number; ruleCount: number }>('/policy/rules/reorder', { ids, rev, by }),

  /**
   * 把表单里的规则列表写成策略文档。**不保存** —— 返回的是改好的原文。
   *
   * 前端不拼 YAML：规则名里一个含冒号或 `#` 的字符就能把文档写坏，
   * 而那种坏法在保存时才暴露，用户还得从头找。序列化交给服务端，
   * 它顺便用真正的解析器验一遍。
   */
  structurePolicy: (parsed: PolicyStructureInput) =>
    http.post<{ doc: string }>('/policy/structure', { parsed }),

  // ── IAM 目录（阶段 4）：策略编辑器的角色 / 用户选择器 ──
  // IAM 未启用时返回 {enabled:false}；前端回退为纯文本输入。

  iamRoles: () => http.get<IamRoleList>('/iam/roles'),

  iamUsers: (keyword = '', limit = 20) =>
    http.get<IamUserList>(
      `/iam/users?keyword=${encodeURIComponent(keyword)}&limit=${limit}`,
    ),
}

/** IAM 角色目录项。`code` 是规则里要填的角色码。 */
export interface IamRole {
  code: string
  name?: string | null
  category?: string | null
  enabled: boolean
}

export interface IamRoleList {
  enabled: boolean
  roles: IamRole[]
}

/** IAM 用户目录项。`username` 是责任人等字段里要填的值。 */
export interface IamUser {
  username: string
  displayName?: string | null
  status?: string | null
}

export interface IamUserList {
  enabled: boolean
  users: IamUser[]
}

/** 角色权限矩阵（只读视图）。 */
export interface PolicyMatrix {
  enforced?: boolean
  configured: boolean
  default: 'allow' | 'deny'
  parseError?: string
  note?: string
  /** 列：`__anonymous__` 表示无角色（匿名）；其余是规则里出现过的角色名。 */
  roles: string[]
  models: PolicyMatrixModel[]
}

export interface PolicyMatrixModel {
  name: string
  datasets: Array<{
    name: string
    cells: Record<string, PolicyMatrixCell>
  }>
  metrics: Array<{
    name: string
    owner?: string
    cells: Record<string, PolicyMatrixCell>
  }>
}

export interface PolicyMatrixCell {
  verdict: 'ALLOW' | 'DENY'
  /** 命中的规则名。空 = 按 default 处理。 */
  rule?: string
  rowScope?: {
    kind: 'UNRESTRICTED' | 'RESTRICTED'
    filters?: Array<{ field: string; operator: string; value?: string }>
  }
  maskedFields?: string[]
}

/** 结构化写策略的输入。形状与 PolicyLoader 的输出对齐。 */
export interface PolicyStructureInput {
  default: 'allow' | 'deny'
  rules: Array<{
    name: string
    roles: string[]
    effect: 'allow' | 'deny'
    metric?: string
    dataset?: string
    rows?: Array<{ field: string; operator: string; value?: string }>
    mask?: string[]
  }>
}

/** 持久化的规则行（带 id/position）。 */
export interface PolicyRuleRow extends PolicyRuleView {
  id: number
  position: number
}

export interface PolicyRuleWriteRequest {
  name: string
  roles: string[]
  effect: 'allow' | 'deny'
  metric?: string
  dataset?: string
  rows?: Array<{ field: string; operator: string; value?: string }>
  mask?: string[]
  rev: number
  by: string
}

/** 策略文档（原文 + 解析结果）。 */
export interface PolicyDoc {
  doc: string
  rev: number
  updatedBy?: string
  updatedAt?: string
  configured: boolean
  /**
   * 查询侧是否真的在按策略拦人。
   *
   * `false` = 服务以 `--open` 跑着，策略存了也不生效。
   * 界面必须把这件事说出来 —— 否则用户会以为自己的策略没起作用。
   */
  enforced?: boolean
  note?: string
  ruleCount?: number
  /** 解析后的结构化视图。`default` + `rules`。 */
  parsed?: {
    default: 'allow' | 'deny'
    rules: PolicyRuleView[]
  }
  /** 规则行（带持久化 id/position，按生效顺序）。 */
  rules?: PolicyRuleRow[]
  /** 库里那份解析不了时的原因。有它就说明现在跑的是全拒。 */
  parseError?: string
  /**
   * 被前面的规则挡住、永远不会生效的规则名。
   *
   * 匹配是「第一条命中生效」，所以「先 allow 整表、再 allow 同表但脱敏」
   * 这种写法里第二条永远不会生效 —— 而写的人以为脱敏了。静默越权。
   */
  shadowedRules?: string[]
}

/** 规则在界面上的样子。与 PolicyLoader 的输出对齐。 */
export interface PolicyRuleView {
  name: string
  roles: string[]
  metric?: string | null
  dataset?: string | null
  effect: 'allow' | 'deny'
  rows?: Array<{ field: string; operator: string; value: string }>
  mask?: string[]
}

export interface PolicyCheckRequest {
  user: string
  roles?: string[]
  attrs?: Record<string, string>
  model?: string
  metric?: string
  dataset?: string
}

/** 只填身份时，命中的规则摘要。 */
export interface PolicyMatchedRule {
  name: string
  effect: 'allow' | 'deny'
  roles: string
  dataset?: string
  metric?: string
}

export interface PolicyCheckResult {
  user: string
  roles: string[]
  /** 查询侧是否真的在拦人。`false` = 结果只是「如果生效会怎样」。 */
  enforced?: boolean
  /**
   * 只填身份、没填资源时的命中规则。
   *
   * 没有它的话，这种试算在界面上会渲染成一个**空框**：用户点了按钮，
   * 什么也看不到，以为是坏了。有它才能回答「这条规则对这个身份生效吗」。
   */
  matchedCount?: number
  matchedRules?: PolicyMatchedRule[]
  metric?: string
  dataset?: string
  metricVerdict?: 'ALLOW' | 'DENY'
  metricExplain?: string
  datasetVerdict?: 'ALLOW' | 'DENY'
  datasetExplain?: string
  rowScope?: {
    kind: 'UNRESTRICTED' | 'RESTRICTED' | 'DENIED'
    why?: string
    filters?: Array<{ field: string; operator: string; value: string }>
  }
  /** 被脱敏的列。空数组 = 不遮任何列。 */
  maskedFields?: string[]
  /**
   * 行级条件里引用了模型里不存在的字段。
   *
   * 有它就意味着真去查会得到 `POLICY_MISCONFIGURED` —— 那看起来像引擎坏了，
   * 其实是策略写错。这里当场指出来。
   */
  badRowFields?: string[]
  note?: string
}


// ── 审计 ──

export interface AuditQueryParams {
  days?: number
  user?: string
  outcome?: string
  q?: string
  page?: number
  size?: number
}

export interface AuditEntry {
  traceId: string
  at?: string
  userId: string
  roles: string[]
  outcome: 'COMPILED' | 'REJECTED' | 'EXECUTED' | 'FAILED' | string
  reason?: string
  metrics: string[]
  groupBy: string[]
  filterFields: string[]
  grain?: string
  rowCount?: number
  truncated?: boolean
  elapsedMs?: number
  errorMsg?: string
  sql?: string
}

export interface AuditCount {
  key: string
  count: number
}

/** 一个拒绝原因的汇总（GET /api/v1/audit/rejection-stats）。 */
export interface RejectionReasonStat {
  reason: string
  count: number
  /** 谁来修：AGENT 自己能改 / MODEL_AUTHOR 改模型 / ADMIN 给权限；未知原因时缺失 */
  fixableBy?: 'AGENT' | 'MODEL_AUTHOR' | 'ADMIN' | string
  recoverable?: boolean
  hint: string
  suggestion?: string
  /** 模型体检里同类的受影响关系名（如缺基数的那条 relationship） */
  affectedRelationships?: string[]
}

/** 拒绝统计（GET /api/v1/audit/rejection-stats）。 */
export interface RejectionStats {
  /** `false` = 查不了（没接审计库 / 表不存在），**不是「没有拒绝」**。 */
  available: boolean
  reason?: string
  period?: string
  days?: number
  totalRejections?: number
  /** 按「谁来修」汇总的次数 */
  byFixableBy?: Record<string, number>
  byReason?: RejectionReasonStat[]
}

export interface AuditPage {
  /** `false` = 查不了（没接审计库 / 表不存在），**不是「没有记录」**。 */
  available: boolean
  reason?: string
  days?: number
  page?: number
  size?: number
  total?: number
  entries?: AuditEntry[]
  stats?: {
    byOutcome: Record<string, number>
    topReasons: AuditCount[]
    topUsers: AuditCount[]
    topMetrics: AuditCount[]
    /**
     * 被拒最多的「用户 · 指标 · 原因」组合。
     *
     * 三个维度合起来才有用：只看 reason 会得到「FORBIDDEN 最多」——
     * 那不是信息，是必然。而「sales 查 revenue 被拒 40 次」指向一件具体的事。
     */
    topDeniedShapes?: AuditCount[]
  }
}


// ── 数据源 ──

export interface DataSourcePool {
  maxSize: number
  minIdle: number
  connectionTimeoutMs: number
  idleTimeoutMs: number
  maxLifetimeMs: number
}

export interface DataSourceEntry {
  id: number
  name: string
  jdbcUrl: string
  username: string | null
  dialect: string
  description: string | null
  rev: number
  updatedBy: string | null
  /** 是否已保存加密密码。**明文与密文都不会返回**。 */
  passwordSet: boolean
  passwordKeyId?: string | null
  passwordUpdatedAt?: string
  /** 该数据源的连接池参数。 */
  pool: DataSourcePool
}


// ── 跨模型搜索 ──

export interface CatalogHit {
  kind: 'METRIC' | 'DATASET' | 'FIELD' | 'CONCEPT' | string
  model: string
  /** 全名。指标是 model.metric，字段是 dataset.field。 */
  qualified: string
  name: string
  owner?: string
  description?: string
  datatype?: string
}

export interface CatalogSearchResult {
  keyword?: string
  hits?: CatalogHit[]
  scannedModels?: number
  totalModels?: number
  truncated?: boolean
  /** 有模型被跳过时的说明（没有已发布版本）。 */
  note?: string
}


// ── 试查 ──

export interface TryResult {
  /** `unavailable` = 配置台没连上查询服务。 */
  status?: 'unavailable' | string
  message?: string
  httpStatus?: number
  /** 查询服务返回的原始响应体。 */
  result?: {
    status?: string
    reason?: string
    /** 谁来修这个拒绝。AGENT / MODEL_AUTHOR / ADMIN —— 三者的下一步完全不同。 */
    fixableBy?: 'AGENT' | 'MODEL_AUTHOR' | 'ADMIN' | string
    /** 改一下查询就能过吗。`false` 表示换个问法也没用。 */
    recoverable?: boolean
    /** 面向用户的一句话原因。比 reason 那个枚举代号可读。 */
    explain?: string
    sql?: string
    params?: unknown[]
    columns?: string[]
    rows?: unknown[][]
    truncated?: boolean
    elapsedMs?: number
    notes?: string[]
    diagnostics?: Array<{
      reason: string
      severity: string
      message: string
      related?: string[]
    }>
    alternatives?: unknown[]
    /**
     * 证据包：这个数字凭什么对（ADR-0031）。
     *
     * 每条 `checks[]` 都是编译期真跑过的一次判定，`detail` 是它的依据。
     * `rowScopes[]` 里 `limited: true` 表示**你看到的是子集**，不是全量 ——
     * 这一点必须显示出来，否则用户会以为数字是全部数据的汇总。
     */
    evidence?: Evidence
  }
  raw?: string
  asUser?: string
  asRoles?: string[]
}

/** 数字的证据包。字段与 `/query` 的响应一一对应，不在这里重新解释。 */
export interface Evidence {
  /** 所有判定都成立吗。false 时仍然有数字，但它带着一条没成立的判定。 */
  allOk: boolean
  path: {
    metrics: string[]
    factDatasets: string[]
    joins: Array<{ from: string; to: string; cardinality?: string }>
  }
  checks: Array<{
    /** 机器可读的判定名，稳定。 */
    name: string
    ok: boolean
    /** CORRECTNESS = 正确性证明；SCOPE = 权限事实 */
    kind: 'CORRECTNESS' | 'SCOPE' | string
    /** 这条凭什么成立 / 为什么不成立。内容是真实判定的产物。 */
    detail: string
  }>
  rowScopes: Array<{
    dataset: string
    limited: boolean
    filters?: string[]
  }>
  aggregation: {
    aggregateLocality: boolean
    grain?: string
    units: number
  }
  /**
   * 层级展开读了哪张树。空表示这次查询没有层级筛选。
   *
   * 必须显示：层级筛选会去读另一张表，而那张表的内容不完整时，
   * 查询不报错、只是数字偏小。用户看到「只读了 costs」时
   * 不会想到背后还有一棵树。
   */
  hierarchies?: Array<{
    concept: string
    direction: 'SUBTREE' | 'ANCESTORS' | string
    seed: string
    source: string
    viaClosure: boolean
  }>
}


export interface ModelListResult {
  models: ModelSummary[]
  /** 筛选后的总数。分页条用它。 */
  total?: number
  /** 全量模型数。统计条用它 —— 筛选后的统计没有意义。 */
  totalAll?: number
  page?: number
  size?: number
  totals?: {
    published: number
    unpublished: number
    pending: number
  }
}

// ── 治理（M8）──

/** 一个健康度检查项。与 `ModelHealth.Check` 对应。 */
export interface HealthCheck {
  id: string
  title: string
  /** 为什么这是个问题。**不是可选** —— 只说「有问题」的报告没人看。 */
  why: string
  pass: boolean
  weight: number
  severity: 'BLOCKING' | 'QUALITY'
  /** 没过时具体是哪些地方。过了就是空数组。 */
  detail: string[]
}

export interface ModelHealth {
  score: number
  /**
   * 现在能不能放心查。
   *
   * **只看阻断项，不看分数** —— 一个 85 分但缺基数的模型不能查；
   * 一个 70 分、阻断项为零的模型可以放心用。
   */
  usable: boolean
  blocking: number
  quality: number
  checks: HealthCheck[]
  metricCount?: number
  metricsWithOwner?: number
  ownersOverdue?: number
  /** 指标清单。治理页指派责任人时直接用它，不必再逐版本取结构。 */
  metrics?: Array<{ name: string; description?: string }>
}

export interface HealthOverview {
  models: Array<ModelHealth & { model: string }>
  summary: {
    modelCount: number
    usable: number
    unusable: number
    averageScore: number
    /** 挂在已删指标上的责任人数。它必须可见 —— 否则会以为那个数还有人在盯。 */
    orphanOwners: number
  }
  orphans: Array<{ model: string; metric: string; owner?: string }>
}

/** 一条体检变化通知。只在结论变化时出现。 */
export interface HealthNotification {
  kind: 'BASELINE' | 'BECAME_USABLE' | 'BECAME_UNUSABLE' | 'REGRESSED' | 'IMPROVED'
  model: string
  previous: number
  current: number
  addedFailing: string[]
  fixedFailing: string[]
  message: string
}

export interface HealthRun {
  takenAt: string
  results: Record<string, ModelHealth>
  notifications: HealthNotification[]
  notified: number
}

export interface HealthPoint {
  at: string
  score: number
  blocking: number
  quality: number
}

/** 指标责任人。与模型版本解耦，不随发布变更。 */
export interface MetricOwner {
  model: string
  metric: string
  owner?: string
  backup?: string
  sla?: string
  reviewDays?: number
  description?: string
  rev: number
  updatedBy?: string
  updatedAt?: string
  /** 复核周期到期。没设周期时恒为 false。 */
  overdue?: boolean
}

export interface OwnerList {
  owners: MetricOwner[]
  /** 挂在已删指标上的记录。 */
  orphans: MetricOwner[]
}

export interface Comment {
  id: number
  subject: string
  body: string
  author: string
  at: string
}

export const governanceApi = {
  health: () => http.get<HealthOverview>('/health'),
  runHealth: () => http.post<HealthRun>('/health/run', {}),
  healthHistory: (model: string, days = 30) =>
    http.get<{ model: string; points: HealthPoint[] }>(
      `/health/history?model=${encodeURIComponent(model)}&days=${days}`,
    ),

  owners: () => http.get<OwnerList>('/owners'),
  saveOwner: (body: {
    model: string
    metric: string
    owner?: string
    backup?: string
    sla?: string
    reviewDays?: number | null
    description?: string
    rev?: number
    by?: string
  }) => http.put<MetricOwner>('/owners', body),
  deleteOwner: (model: string, metric: string) =>
    http.delete<{ status: string }>(
      `/owners/${encodeURIComponent(model)}/${encodeURIComponent(metric)}`,
    ),

  comments: (subject: string) =>
    http.get<{ subject: string; comments: Comment[] }>(
      `/comments?subject=${encodeURIComponent(subject)}`,
    ),
  addComment: (subject: string, body: string, author?: string) =>
    http.post<Comment>('/comments', { subject, body, author }),
  commentsForModel: (model: string) =>
    http.get<{ model: string; comments: Comment[] }>(
      `/comments/for-model?model=${encodeURIComponent(model)}`,
    ),
}
