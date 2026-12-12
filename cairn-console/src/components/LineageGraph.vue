<script setup lang="ts">
import { computed, ref } from 'vue'
import type { LineageMetric, LineageDataset } from '../api/admin'

/**
 * 一个指标的来路图：物理表 → dataset → 字段 → 指标。
 *
 * ## 为什么只画一个指标的子图，不画整个模型
 *
 * 全模型的图是几十个节点、几十条边 —— 画出来能看，但查不了。
 * 选中一个指标后，它的子图通常只有 4~6 个节点、4~5 条边，
 * **小到可以一眼看完**，大到足以说清「这个数字从哪来」。
 *
 * 数据流从左到右：物理表（最左）→ dataset → 字段 → 指标（最右）。
 * 这个方向与「从哪来」的阅读方向一致。
 *
 * ## 手写 SVG 而不是引图库
 *
 * 四列固定层级、节点数是个位数、布局是确定性计算 —— 不需要力导向、
 * 缩放、拖拽。引一个 100KB 的图库只为画几条贝塞尔曲线不划算，
 * 而且图库的默认样式会和整站的终端质感打架。
 */
const props = defineProps<{
  metric: LineageMetric
  datasets: LineageDataset[]
}>()

const emit = defineEmits<{ (e: 'pickField', field: string): void }>()

/** 悬停高亮的节点 id。null = 没有悬停。 */
const hovered = ref<string | null>(null)

const NODE_W = 176
const NODE_H = 46
const COL_GAP = 76
const ROW_GAP = 14
const PAD_X = 8
const PAD_TOP = 34 // 给列标题留位置
const PAD_BOTTOM = 12

interface Box {
  id: string
  layer: 'PHYSICAL' | 'DATASET' | 'FIELD' | 'METRIC'
  title: string
  /** 第二行：类型 / 来源 */
  sub: string
  x: number
  y: number
  /** 字段节点可点：点了在右栏定位 */
  pickable: boolean
}

interface Wire {
  id: string
  from: string
  to: string
  /** 路径 */
  d: string
}

const LAYERS = ['PHYSICAL', 'DATASET', 'FIELD', 'METRIC'] as const
const LAYER_LABEL: Record<string, string> = {
  PHYSICAL: '物理表',
  DATASET: '数据集',
  FIELD: '字段',
  METRIC: '指标',
}

/** dataset 名 → 物理表。用于给 dataset 节点标出来源。 */
const sourceOf = computed(() => {
  const m = new Map<string, string>()
  for (const d of props.datasets) {
    m.set(d.name, d.source)
  }
  return m
})

/**
 * 四列的节点。
 *
 * 只取这个指标**真的读到**的那些 —— 不是模型里所有的表。
 */
const columns = computed(() => {
  const t = props.metric.trace
  if (!t) {
    return { PHYSICAL: [], DATASET: [], FIELD: [], METRIC: [] }
  }

  const physical = t.physical.map((p, i) => ({
    id: `table:${p}`,
    title: p,
    sub: '物理表',
    // trace.datasets 与 trace.physical 是并列的两个集合，
    // 不保证一一对应 —— 一张物理表可能服务多个 dataset。
    // 这里只用于展示，不做配对。
    _i: i,
  }))

  const ds = t.datasets.map((d) => ({
    id: `dataset:${d}`,
    title: d,
    sub: sourceOf.value.get(d) ?? 'dataset',
  }))

  const fields = t.columns.map((c) => ({
    id: `field:${c.dataset}.${c.field}`,
    title: `${c.dataset}.${c.field}`,
    sub: c.datatype + (c.concept ? ` · ${c.concept}` : ''),
    pickable: true,
    fieldRef: `${c.dataset}.${c.field}`,
  }))

  const metric = [
    {
      id: `metric:${props.metric.name}`,
      title: props.metric.name,
      sub: props.metric.datatype,
    },
  ]

  return { PHYSICAL: physical, DATASET: ds, FIELD: fields, METRIC: metric }
})

/**
 * 布局：每列垂直居中，列内按顺序堆叠。
 *
 * 高度取**最高那一列**所需的行高，保证所有列共用同一个垂直中线 ——
 * 否则节点少的那列会贴着顶，看起来像漏画了。
 */
const layout = computed(() => {
  const cols = columns.value
  const rows = Math.max(
    1,
    ...LAYERS.map((l) => (cols as Record<string, unknown[]>)[l].length),
  )
  const height = PAD_TOP + rows * NODE_H + (rows - 1) * ROW_GAP + PAD_BOTTOM
  const width = PAD_X * 2 + LAYERS.length * NODE_W + (LAYERS.length - 1) * COL_GAP

  const boxes: Box[] = []
  LAYERS.forEach((layer, ci) => {
    const list = (cols as Record<string, Array<Record<string, unknown>>>)[layer] ?? []
    const totalH = list.length * NODE_H + (list.length - 1) * ROW_GAP
    const startY = PAD_TOP + (height - PAD_TOP - PAD_BOTTOM - totalH) / 2
    list.forEach((n, ri) => {
      boxes.push({
        id: String(n.id),
        layer,
        title: String(n.title),
        sub: String(n.sub),
        x: PAD_X + ci * (NODE_W + COL_GAP),
        y: startY + ri * (NODE_H + ROW_GAP),
        pickable: Boolean(n.pickable),
      })
    })
  })

  return { boxes, width, height }
})

const boxById = computed(() => {
  const m = new Map<string, Box>()
  for (const b of layout.value.boxes) {
    m.set(b.id, b)
  }
  return m
})

/** 这个指标子图里的边。左端在更左的列。 */
const wires = computed<Wire[]>(() => {
  const t = props.metric.trace
  if (!t) {
    return []
  }
  const out: Wire[] = []
  const add = (fromId: string, toId: string) => {
    const a = boxById.value.get(fromId)
    const b = boxById.value.get(toId)
    // 两端都得在子图里才画 —— 否则会出现悬空的线头
    if (!a || !b) {
      return
    }
    out.push({ id: `${fromId}->${toId}`, from: fromId, to: toId, d: bezier(a, b) })
  }

  for (const ds of t.datasets) {
    // 每个 dataset 都由某张物理表来 —— 用 report 里的映射找它的表
    const source = sourceOf.value.get(ds)
    if (source) {
      add(`table:${source}`, `dataset:${ds}`)
    }
    for (const c of t.columns.filter((c) => c.dataset === ds)) {
      add(`dataset:${ds}`, `field:${c.dataset}.${c.field}`)
      add(`field:${c.dataset}.${c.field}`, `metric:${props.metric.name}`)
    }
  }
  return out
})

/** 从 a 的右边中点到 b 的左边中点的三次贝塞尔。 */
function bezier(a: Box, b: Box): string {
  const x1 = a.x + NODE_W
  const y1 = a.y + NODE_H / 2
  const x2 = b.x
  const y2 = b.y + NODE_H / 2
  const mx = (x1 + x2) / 2
  return `M ${x1} ${y1} C ${mx} ${y1}, ${mx} ${y2}, ${x2} ${y2}`
}

/**
 * 高亮哪些边。
 *
 * 悬停一个节点时，只亮**连到它**的边 —— 这是把「这个字段进了哪个指标」
 * 从文字变成视觉关系的关键。没有它，图只是一排方框。
 */
const activeWires = computed(() => {
  if (!hovered.value) {
    return new Set<string>()
  }
  return new Set(
    wires.value
      .filter((w) => w.from === hovered.value || w.to === hovered.value)
      .map((w) => w.id),
  )
})

/** 悬停时，与它相连的节点也稍微提亮，让关系成对出现。 */
const activeNodes = computed(() => {
  if (!hovered.value) {
    return new Set<string>()
  }
  const s = new Set<string>([hovered.value])
  for (const w of wires.value) {
    if (w.from === hovered.value) {
      s.add(w.to)
    }
    if (w.to === hovered.value) {
      s.add(w.from)
    }
  }
  return s
})

function pick(b: Box): void {
  if (!b.pickable) {
    return
  }
  // id 形如 field:orders.amount
  emit('pickField', b.id.replace(/^field:/, ''))
}
</script>

<template>
  <div class="graph-wrap">
    <svg
      class="graph"
      :viewBox="`0 0 ${layout.width} ${layout.height}`"
      :style="{ aspectRatio: `${layout.width} / ${layout.height}` }"
      role="img"
      :aria-label="`${metric.name} 的血缘：物理表 → 数据集 → 字段 → 指标`"
    >
      <defs>
        <marker
          id="arrow"
          viewBox="0 0 8 8"
          refX="7"
          refY="4"
          markerWidth="7"
          markerHeight="7"
          orient="auto-start-reverse"
        >
          <path d="M 0 0 L 8 4 L 0 8 z" class="arrow-head" />
        </marker>
      </defs>

      <!-- 列标题 -->
      <g>
        <text
          v-for="(l, i) in LAYERS"
          :key="l"
          class="col-label"
          :x="8 + i * (NODE_W + COL_GAP)"
          y="18"
        >
          {{ LAYER_LABEL[l] }}
        </text>
      </g>

      <!-- 边 -->
      <g>
        <path
          v-for="w in wires"
          :key="w.id"
          :d="w.d"
          class="wire"
          :class="{ 'wire-active': activeWires.has(w.id) }"
          marker-end="url(#arrow)"
        />
      </g>

      <!-- 节点 -->
      <g
        v-for="b in layout.boxes"
        :key="b.id"
        class="node"
        :class="[
          `node-${b.layer.toLowerCase()}`,
          { 'node-active': activeNodes.has(b.id), 'node-pickable': b.pickable },
        ]"
        :transform="`translate(${b.x} ${b.y})`"
        @mouseenter="hovered = b.id"
        @mouseleave="hovered = null"
        @click="pick(b)"
      >
        <rect :width="NODE_W" :height="NODE_H" rx="4" class="node-box" />
        <text :x="10" y="19" class="node-title">{{ b.title }}</text>
        <text :x="10" y="35" class="node-sub">{{ b.sub }}</text>
      </g>
    </svg>
  </div>
</template>

<style scoped>
.graph-wrap {
  width: 100%;
  overflow-x: auto;
}

.graph {
  width: 100%;
  min-width: 720px;
  display: block;
}

.col-label {
  font-family: var(--font-mono);
  font-size: 10px;
  letter-spacing: var(--track-label);
  text-transform: uppercase;
  fill: var(--ink-faint);
}

.wire {
  fill: none;
  stroke: var(--line-strong);
  stroke-width: 1.25;
  transition: stroke var(--duration-fast) var(--ease-out),
    stroke-width var(--duration-fast) var(--ease-out);
}

.wire-active {
  stroke: var(--ink);
  stroke-width: 2;
}

.arrow-head {
  fill: var(--line-strong);
}

.node-box {
  fill: var(--surface);
  stroke: var(--line-strong);
  stroke-width: 1;
  transition: stroke var(--duration-fast) var(--ease-out),
    fill var(--duration-fast) var(--ease-out);
}

.node-title {
  font-family: var(--font-mono);
  font-size: 12px;
  font-weight: 600;
  fill: var(--ink);
}

.node-sub {
  font-family: var(--font-mono);
  font-size: 10px;
  fill: var(--ink-faint);
}

/* 指标节点是终点，给它一个近黑描边 —— 视线自然落在这 */
.node-metric .node-box {
  fill: var(--accent);
  stroke: var(--accent);
}

.node-metric .node-title {
  fill: var(--surface);
}

.node-metric .node-sub {
  fill: var(--paper);
  opacity: 0.65;
}

.node-pickable {
  cursor: pointer;
}

.node-active .node-box {
  stroke: var(--ink);
  stroke-width: 1.5;
}

/* 指标节点本身已是近黑，再加深描边看不出差别 —— 改用外圈 */
.node-metric.node-active .node-box {
  stroke: var(--ok);
  stroke-width: 2;
}

@media (prefers-reduced-motion: reduce) {
  .wire,
  .node-box {
    transition: none;
  }
}
</style>
