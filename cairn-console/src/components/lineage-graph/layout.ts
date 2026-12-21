import type { LineageReport } from '../../api/admin'

/**
 * 血缘图的布局计算。**纯函数，不碰 DOM** —— 列高、分簇、连线起止点
 * 是这一块最容易错的地方，单独放出来可以脱离渲染推演。
 *
 * ## 三列，不是四列
 *
 * 原始数据是 物理表 → 数据集 → 字段 → 指标 四层。但物理表与数据集在这
 * 类模型里是**一比一**的（一个 dataset 一个 source），画成两列就是同一件事
 * 说两遍，还白占一列宽度。所以物理表降级成数据集节点的副标题：
 * `sales / cairn_cstore.fact_sales_line`。
 *
 * 少一列的直接好处是每列能宽 30px，长名字少截断。
 *
 * ## 为什么只画「被用到的」字段
 *
 * cstore 的 56 个字段里只有 27 个被指标或 join 读到，其余 29 个不产生
 * 任何血缘。把它们画进去，图会从可读变成一团 —— 而它们本来就不回答
 * 任何问题。页面会明说「另有 N 个字段没被用到」，不让人以为渲染漏了。
 *
 * ## 收起是按数据集来的
 *
 * 27 个字段摊成一列，图仍然偏长。收起以**数据集**为单位（不是单个字段）：
 * 血缘的分组本来就是表，按字段收会变成一堆零散的开关。
 *
 * 收起的簇只剩标题行，字段节点与 ds2field 边都不画；**但字段→指标的边
 * 不能就这么消失** —— 那会让人以为这张表不再喂指标。它们汇总成一条
 * 数据集→指标的「汇总边」，权重是它贡献的列数。收起后仍能回答
 * 「哪张表在喂哪个指标」，只是不再回答「靠哪一列」。
 *
 * ## 指标全画，包括认不出列的
 *
 * `line_count` 这种表达式里没有任何列引用的指标，会成为一个孤立的节点。
 * 这比把它藏起来好：孤立本身就是信息 —— 这个指标的血缘追不到。
 */

/** 列的渲染顺序。左 = 上游。 */
export const LAYERS = ['DATASET', 'FIELD', 'METRIC'] as const
export type Layer = (typeof LAYERS)[number]

export const LAYER_LABEL: Record<Layer, string> = {
  DATASET: '数据集',
  FIELD: '字段',
  METRIC: '指标',
}

/**
 * 尺寸。
 *
 * 节点做**单行**（名字在左、次要信息右对齐在同一行），不是两行方块：
 * 27 个字段两行式要 1600px 高，画布滚两屏还看不全；单行 1000px 出头，
 * 一屏半能扫完。
 */
export const SIZE = {
  dsH: 36,
  fieldH: 28,
  metricH: 30,
  /** 簇内字段间距 */
  rowGap: 4,
  /** 数据集之间多留的空隙 */
  clusterGap: 16,
  /** 簇标题行高（"sales · 9 列"）。它同时是折起开关的点击区 */
  clusterHeadH: 20,
  /** 收起后的汇总节点高 */
  groupH: 26,
  colGap: 88,
  padX: 16,
  padTop: 30,
  padBottom: 14,
  // 列宽按「最长的真名字」量出来的：
  //   DATASET 装得下 `fact_inventory_daily`，FIELD 装得下 `waste_amount`，
  //   METRIC 装得下 `gross_margin_rate`。再窄就得截名字，而截名字意味着
  //   用户得悬停才能知道自己在看什么 —— 那是失败的图。
  widths: { DATASET: 236, FIELD: 218, METRIC: 216 } as Record<Layer, number>,
  radius: 5,
} as const

export type WireKind = 'ds2field' | 'field2metric' | 'rollup'

export interface GBox {
  id: string
  layer: Layer
  /** 主文字（左） */
  title: string
  /** 次文字（右对齐，小字） */
  sub: string
  x: number
  y: number
  w: number
  h: number
  /** 被几个下游用 —— 决定视觉权重 */
  weight: number
  /** 字段节点可点：点了在下面的列表里定位 */
  pickable: boolean
  /** 只被 join 用到，不被任何指标读。改坏了会静默少行，必须与前者不同色 */
  relationOnly: boolean
  /** 数据集节点：它的字段簇当前是收起的 */
  collapsed: boolean
  /** 这是「收起的字段簇」本身（FIELD 列里的那颗汇总节点） */
  group: boolean
  /** 点击切换该数据集字段的收起状态 */
  toggleable: boolean
}

export interface GWire {
  id: string
  from: string
  to: string
  kind: WireKind
  d: string
  weight: number
}

/**
 * 字段列的簇标题。让「哪些字段属于同一张表」成为视觉分组，而不是靠猜。
 *
 * 它同时是**收起开关**：点标题行收起/展开这一簇。按数据集收而不是
 * 按单个字段收 —— 人脑子里就是「这张表」，逐字段开合只会变成杂音。
 */
export interface ClusterLabel {
  dataset: string
  text: string
  /** 第二段，淡色 */
  meta: string
  count: number
  collapsed: boolean
  x: number
  /** 行顶部（不是基线） */
  y: number
  w: number
  h: number
}

export interface Layout {
  boxes: GBox[]
  wires: GWire[]
  clusters: ClusterLabel[]
  width: number
  height: number
  columns: Array<{ layer: Layer; x: number; w: number }>
  /** 被用到的字段总数（与是否收起无关） */
  usedFields: number
  /** 当前实际画出来的字段数 */
  shownFields: number
  /** 因收起而没画的字段数 */
  collapsedFields: number
  /** 有字段的数据集，按名字排序 */
  datasets: string[]
  /** 当前收起的数据集 */
  collapsedDatasets: string[]
  /** 汇总边条数（收起后替代 field2metric） */
  rollups: number
  /** 图上的指标数（含追不到血缘的孤立节点） */
  metrics: number
  /** 追不到任何列的指标名 */
  isolatedMetrics: string[]
}

interface Input {
  datasets: string[]
  datasetSource: Map<string, string>
  fields: Array<{ dataset: string; field: string; datatype: string; relationOnly: boolean }>
  metrics: string[]
  metricFields: Map<string, string[]>
  fieldWeight: Map<string, number>
  datasetWeight: Map<string, number>
  /** 收起字段的数据集。空 = 全展开 */
  collapsed: Set<string>
}

/** 字段的 `dataset.field` 引用。 */
export function fieldKey(dataset: string, field: string): string {
  return `${dataset}.${field}`
}

/**
 * 把 report 摊平成布局输入。
 *
 * @param focus     非空时只保留这个指标及其来路（ADR-0023 的单指标子图）
 * @param collapsed 收起字段的数据集。默认全展开
 */
export function buildInput(
  report: LineageReport,
  focus: string | null,
  collapsed: Iterable<string> = [],
): Input {
  const datasetSource = new Map<string, string>()
  for (const d of report.datasets) {
    datasetSource.set(d.name, d.source)
  }

  const metricFields = new Map<string, string[]>()
  const fieldWeight = new Map<string, number>()
  const datasetWeight = new Map<string, number>()

  for (const m of report.metrics) {
    const keys: string[] = []
    for (const c of m.trace?.columns ?? []) {
      const k = fieldKey(c.dataset, c.field)
      keys.push(k)
      fieldWeight.set(k, (fieldWeight.get(k) ?? 0) + 1)
    }
    metricFields.set(m.name, keys)
    // 数据集权重 = 有几个指标读它（去重，同一指标读两列不算两个）
    for (const ds of new Set(keys.map((k) => k.slice(0, k.lastIndexOf('.'))))) {
      datasetWeight.set(ds, (datasetWeight.get(ds) ?? 0) + 1)
    }
  }

  const allFields = report.datasets.flatMap((d) =>
    d.columns.map((c) => ({ ...c, dataset: d.name })),
  )

  let chosen = allFields.filter((c) => !c.impact.noImpact)
  let metricNames = report.metrics.map((m) => m.name)

  if (focus) {
    const keep = new Set(metricFields.get(focus) ?? [])
    chosen = allFields.filter((c) => keep.has(fieldKey(c.dataset, c.field)))
    metricNames = [focus]
  }

  const datasets = [...new Set(chosen.map((c) => c.dataset))].sort()

  return {
    datasets,
    datasetSource,
    fields: chosen.map((c) => ({
      dataset: c.dataset,
      field: c.field,
      datatype: c.datatype,
      relationOnly: c.impact.metrics.length === 0,
    })),
    metrics: metricNames,
    metricFields,
    fieldWeight,
    datasetWeight,
    collapsed: new Set(collapsed),
  }
}

/** 模型里一共多少个字段。页面用它算「另有 N 个没被用到」。 */
export function totalFieldCount(report: LineageReport): number {
  return report.datasets.reduce((n, d) => n + d.columns.length, 0)
}

export function layout(input: Input): Layout {
  const { datasets, datasetSource, fields, metrics, metricFields } = input

  // ── 字段分簇 ──
  const byDataset = new Map<string, typeof fields>()
  for (const f of fields) {
    const arr = byDataset.get(f.dataset) ?? []
    arr.push(f)
    byDataset.set(f.dataset, arr)
  }
  for (const arr of byDataset.values()) {
    arr.sort((a, b) => a.field.localeCompare(b.field))
  }

  // 指标按「读到几列」降序：复合指标在上，单列指标在下。
  // 同数量按名字，保证每次进页面图都一样 —— 空间记忆才有用。
  const sortedMetrics = [...metrics].sort((a, b) => {
    const na = (metricFields.get(a) ?? []).length
    const nb = (metricFields.get(b) ?? []).length
    return nb !== na ? nb - na : a.localeCompare(b)
  })

  // ── 哪些数据集收起了 ──
  //
  // 只收「真的在这里、且有字段」的：搜索会把某些数据集整个滤掉，
  // 收起状态里留着它们的名字不该影响任何计算。
  const dsList = [...byDataset.keys()].sort()
  const collapsedDatasets = dsList.filter((d) => input.collapsed.has(d))
  const isCollapsed = (d: string) => input.collapsed.has(d)

  // ── 列坐标 ──
  const columns: Array<{ layer: Layer; x: number; w: number }> = []
  let cursor = SIZE.padX
  for (const layer of LAYERS) {
    const w = SIZE.widths[layer]
    columns.push({ layer, x: cursor, w })
    cursor += w + SIZE.colGap
  }
  const width = cursor - SIZE.colGap + SIZE.padX
  const col = (l: Layer) => columns.find((c) => c.layer === l)!

  // ── 字段列高度（含簇标题） ──
  let fieldH = 0
  dsList.forEach((d, i) => {
    const n = byDataset.get(d)?.length ?? 0
    // 收起时只占一行：簇标题与「已收起」节点合并成一颗，
    // 两行说的是同一件事，白占纵向空间
    fieldH += isCollapsed(d)
      ? SIZE.groupH
      : SIZE.clusterHeadH + n * SIZE.fieldH + Math.max(0, n - 1) * SIZE.rowGap
    if (i < dsList.length - 1) {
      fieldH += SIZE.clusterGap
    }
  })

  const contentH = Math.max(
    datasets.length * SIZE.dsH + Math.max(0, datasets.length - 1) * SIZE.rowGap,
    fieldH,
    sortedMetrics.length * SIZE.metricH +
      Math.max(0, sortedMetrics.length - 1) * SIZE.rowGap,
    140,
  )
  const height = SIZE.padTop + contentH + SIZE.padBottom

  const boxes: GBox[] = []
  const clusters: ClusterLabel[] = []
  let shownFields = 0

  // ── 数据集 ──
  //
  // **顶对齐而不是垂直居中**：三列高度差很大（7 / 27 / 24），
  // 各自居中的话短列会被推到画布很下面，滚上来先看到空列。
  {
    const c = col('DATASET')
    datasets.forEach((d, i) => {
      boxes.push({
        id: `dataset:${d}`,
        layer: 'DATASET',
        title: d,
        sub: shortSource(datasetSource.get(d) ?? ''),
        x: c.x,
        y: SIZE.padTop + i * (SIZE.dsH + SIZE.rowGap),
        w: c.w,
        h: SIZE.dsH,
        weight: Math.max(1, input.datasetWeight.get(d) ?? 1),
        pickable: false,
        relationOnly: false,
        collapsed: isCollapsed(d),
        group: false,
        toggleable: byDataset.has(d),
      })
    })
  }

  // ── 字段（分簇） ──
  {
    const c = col('FIELD')
    let y = SIZE.padTop
    for (const d of dsList) {
      const arr = byDataset.get(d) ?? []
      const col_ = isCollapsed(d)

      if (col_) {
        // 收起的簇：一颗节点同时当标题与汇总点，接住它所有的
        // 「字段→指标」边。不画汇总边的话，这张表看上去就不再喂任何
        // 指标 —— 那是误读。两行（标题 + 汇总）说的是同一件事，合并。
        boxes.push({
          id: `group:${d}`,
          layer: 'FIELD',
          title: d,
          sub: `${arr.length} 列 · 展开`,
          x: c.x,
          y,
          w: c.w,
          h: SIZE.groupH,
          weight: Math.max(1, input.datasetWeight.get(d) ?? 1),
          pickable: false,
          relationOnly: false,
          collapsed: true,
          group: true,
          toggleable: true,
        })
        y += SIZE.groupH + SIZE.clusterGap
        continue
      }

      clusters.push({
        dataset: d,
        text: d,
        meta: `${arr.length} 列`,
        count: arr.length,
        collapsed: false,
        x: c.x + 2,
        y,
        w: c.w,
        h: SIZE.clusterHeadH,
      })
      y += SIZE.clusterHeadH
      shownFields += arr.length
      {
        arr.forEach((f, i) => {
          const key = fieldKey(d, f.field)
          boxes.push({
            id: `field:${key}`,
            layer: 'FIELD',
            title: f.field,
            sub: f.relationOnly ? 'join' : f.datatype,
            x: c.x,
            y,
            w: c.w,
            h: SIZE.fieldH,
            weight: Math.max(1, input.fieldWeight.get(key) ?? 0),
            pickable: true,
            relationOnly: f.relationOnly,
            collapsed: false,
            group: false,
            toggleable: false,
          })
          y += SIZE.fieldH
          if (i < arr.length - 1) {
            y += SIZE.rowGap
          }
        })
      }
      y += SIZE.clusterGap
    }
  }

  // ── 指标 ──
  const isolatedMetrics: string[] = []
  {
    const c = col('METRIC')
    sortedMetrics.forEach((m, i) => {
      const n = (metricFields.get(m) ?? []).length
      if (n === 0) {
        isolatedMetrics.push(m)
      }
      boxes.push({
        id: `metric:${m}`,
        layer: 'METRIC',
        title: m,
        sub: n === 0 ? '无列' : `${n} 列`,
        x: c.x,
        y: SIZE.padTop + i * (SIZE.metricH + SIZE.rowGap),
        w: c.w,
        h: SIZE.metricH,
        weight: 1,
        pickable: false,
        relationOnly: false,
        collapsed: false,
        group: false,
        toggleable: false,
      })
    })
  }

  const byId = new Map(boxes.map((b) => [b.id, b]))
  const wires: GWire[] = []
  const add = (from: string, to: string, kind: WireKind) => {
    const a = byId.get(from)
    const b = byId.get(to)
    if (!a || !b) {
      return
    }
    wires.push({ id: `${from}>${to}`, from, to, kind, d: bezier(a, b), weight: a.weight })
  }

  // 收起的簇：一个指标一列贡献 → 一条汇总边。同一张表的多个字段喂同一个
  // 指标只算一条，否则 9 条平行线叠在一起还是一条。
  const rollupBy = new Map<string, number>()

  for (const f of fields) {
    const key = fieldKey(f.dataset, f.field)
    if (isCollapsed(f.dataset)) {
      continue
    }
    add(`dataset:${f.dataset}`, `field:${key}`, 'ds2field')
  }
  for (const m of metrics) {
    for (const k of metricFields.get(m) ?? []) {
      const ds = k.slice(0, k.lastIndexOf('.'))
      if (isCollapsed(ds)) {
        rollupBy.set(`${ds}>${m}`, (rollupBy.get(`${ds}>${m}`) ?? 0) + 1)
        continue
      }
      add(`field:${k}`, `metric:${m}`, 'field2metric')
    }
  }
  for (const [pair, n] of rollupBy) {
    const [ds, m] = pair.split('>')
    add(`group:${ds}`, `metric:${m}`, 'rollup')
    // 汇总边的粗细按贡献列数走，但别让它比真边还重
    wires[wires.length - 1].weight = Math.min(n, 4)
  }

  return {
    boxes,
    wires,
    clusters,
    width,
    height,
    columns,
    usedFields: fields.length,
    shownFields,
    collapsedFields: fields.length - shownFields,
    datasets: dsList,
    collapsedDatasets,
    rollups: rollupBy.size,
    metrics: metrics.length,
    isolatedMetrics,
  }
}

/** `cairn_cstore.fact_sales_line` → `fact_sales_line`。库名在界面上是噪声。 */
export function shortSource(source: string): string {
  const dot = source.lastIndexOf('.')
  return dot >= 0 ? source.slice(dot + 1) : source
}

/** 从 a 右中到 b 左中的三次贝塞尔。控制点水平拉开，线不互相压。 */
function bezier(a: GBox, b: GBox): string {
  const x1 = a.x + a.w
  const y1 = a.y + a.h / 2
  const x2 = b.x
  const y2 = b.y + b.h / 2
  const dx = Math.max(26, Math.abs(x2 - x1) * 0.46)
  return `M ${x1} ${y1} C ${x1 + dx} ${y1}, ${x2 - dx} ${y2}, ${x2} ${y2}`
}
