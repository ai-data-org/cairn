<script setup lang="ts">
import { computed, ref } from 'vue'
import type { LineageReport } from '../../api/admin'
import {
  buildInput,
  layout,
  LAYER_LABEL,
  SIZE,
  type GBox,
} from './layout'

/**
 * 血缘图谱：数据集 → 字段 → 指标。
 *
 * ## 三列，不是四列
 *
 * 物理表与数据集在这类模型里是一比一的（一个 dataset 一个 source），
 * 画成两列是同一件事说两遍，白占一列宽度。所以物理表变成数据集节点的
 * 副标题：`sales · fact_sales_line`。
 *
 * ## 为什么这一版画全图（ADR-0023 画的是单指标子图）
 *
 * ADR-0023 的结论「全图画出来查不了」是对的，但它的前提是「把 56 个
 * 字段全画进去」。真做了才发现：**其中 29 个不产生任何血缘**。
 * 把噪声拿掉后，27 字段 + 24 指标 + 7 表这个规模画得下也看得懂，
 * 而它回答的是比「这个指标怎么算」更靠前的问题：
 * 「这个模型的血缘整体长什么样、动哪里风险最大」。
 *
 * 单指标子图没丢 —— 上面选一个指标就是它的来路。
 *
 * ## 手写 SVG，不引图库
 *
 * 三列固定层级、布局是确定性计算。要的是「稳定、可预期、与整站同质感」，
 * 不是力导向与自由拖拽。图库换来的是要覆盖的默认样式和每次升级要重测的 API。
 */
const props = defineProps<{
  report: LineageReport
  /** 聚焦的指标。null = 全模型 */
  focus: string | null
}>()

const emit = defineEmits<{
  (e: 'pickField', field: string): void
  (e: 'pickMetric', metric: string): void
  (e: 'clearFocus'): void
}>()

const hovered = ref<string | null>(null)

const lay = computed(() => layout(buildInput(props.report, props.focus)))

/** 邻接表。悬停时只亮**直接相邻**的边，而不是整条链路 —— 后者看着还是一团。 */
const adjacency = computed(() => {
  const m = new Map<string, Set<string>>()
  const link = (a: string, b: string) => {
    const sa = m.get(a) ?? new Set<string>()
    sa.add(b)
    m.set(a, sa)
  }
  for (const w of lay.value.wires) {
    link(w.from, w.to)
    link(w.to, w.from)
  }
  return m
})

/** 悬停时亮的边：连到悬停节点的那些。 */
const activeWires = computed(() => {
  const s = new Set<string>()
  const h = hovered.value
  if (!h) {
    return s
  }
  for (const w of lay.value.wires) {
    if (w.from === h || w.to === h) {
      s.add(w.id)
    }
  }
  return s
})

const activeNodes = computed(() => {
  const s = new Set<string>()
  const h = hovered.value
  if (!h) {
    return s
  }
  s.add(h)
  for (const n of adjacency.value.get(h) ?? []) {
    s.add(n)
  }
  return s
})

const dimmed = computed(() => hovered.value !== null)

/**
 * 节点绘制顺序：被高亮的排最后。
 *
 * SVG 没有 z-index，后画的压住先画的。不排序的话，悬停节点的描边
 * 会被相邻节点切掉一块，看起来像渲染 bug。
 */
const orderedBoxes = computed(() => {
  const list = lay.value.boxes
  if (!dimmed.value) {
    return list
  }
  const active = activeNodes.value
  return [...list].sort(
    (a, b) => Number(active.has(a.id)) - Number(active.has(b.id)),
  )
})

/** 每个节点有个稳定的 DOM id，聚焦时用来滚动过去（见 `scrollToMetric`）。 */
function domId(id: string): string {
  return `lg-${id.replace(/[^a-zA-Z0-9_-]/g, '_')}`
}

function onNodeClick(b: GBox): void {
  if (b.layer === 'METRIC') {
    emit('pickMetric', b.id.replace(/^metric:/, ''))
    return
  }
  if (b.pickable) {
    emit('pickField', b.id.replace(/^field:/, ''))
  }
}

/**
 * 节点里两段文字的可用宽度分配。
 *
 * 主文字（名字）先拿到它实际需要的宽度，剩下的才给副文字（类型 / 来源）。
 * 早先按固定比例分（60% / 32%），结果是 `fact_inventory_daily` 被截成
 * `fact_…` —— 副文字废掉了，而主文字只用了六个字符的空间。按实际宽度
 * 分配后两边都放得下，只有真的超长才截。
 *
 * 字符宽度按等宽字体估：11px ≈ 6.6px/字符，9.5px ≈ 5.7px/字符。
 */
const PAD_L = 9
const PAD_R = 9
const GAP = 10

function titleWidth(b: GBox): number {
  return b.title.length * (b.layer === 'FIELD' ? 6.6 : 7.2)
}
function subWidth(b: GBox): number {
  return b.sub.length * 5.7
}

/** 主文字最多占多少字符 —— 不挤掉副文字。 */
function titleMax(b: GBox): number {
  const usable = b.w - PAD_L - PAD_R
  const room = Math.max(usable * 0.55, usable - subWidth(b) - GAP)
  return Math.max(3, Math.floor(room / 6.6))
}

/** 副文字最多占多少字符 —— 取决于主文字实际用了多少。 */
function subMax(b: GBox): number {
  const usable = b.w - PAD_L - PAD_R - GAP
  const used = Math.min(titleWidth(b), usable * 0.62)
  return Math.max(2, Math.floor((usable - used) / 5.7))
}

function clip(text: string, n: number): string {
  return text.length > n ? text.slice(0, Math.max(1, n - 1)) + '…' : text
}
</script>

<template>
  <div class="graph-wrap">
    <div class="graph-toolbar">
      <p class="graph-scope">
        <template v-if="focus">
          只看 <b class="mono">{{ focus }}</b> 的来路
        </template>
        <template v-else>
          <b class="mono">{{ lay.usedFields }}</b> 个被用到的字段汇入
          <b class="mono">{{ lay.metrics }}</b> 个指标
        </template>
      </p>
      <button
        v-if="focus"
        type="button"
        class="btn btn-quiet btn-sm"
        @click="emit('clearFocus')"
      >
        看全图
      </button>
    </div>

    <div class="graph-canvas">
      <svg
        class="graph"
        :viewBox="`0 0 ${lay.width} ${lay.height}`"
        :style="{ minWidth: `${lay.width}px` }"
        role="img"
        :aria-label="
          focus
            ? `${focus} 的血缘：数据集 → 字段 → 指标`
            : '模型血缘全图：数据集 → 字段 → 指标'
        "
      >
        <defs>
          <marker
            id="lg-arrow"
            viewBox="0 0 8 8"
            refX="7"
            refY="4"
            markerWidth="5"
            markerHeight="5"
            orient="auto-start-reverse"
          >
            <path d="M 0 0 L 8 4 L 0 8 z" class="arrow-head" />
          </marker>
        </defs>

        <!-- 列标题 -->
        <g>
          <text
            v-for="c in lay.columns"
            :key="c.layer"
            :x="c.x"
            :y="SIZE.padTop - 12"
            class="col-label"
          >
            {{ LAYER_LABEL[c.layer] }}
            <tspan class="col-count" dx="5">
              {{ lay.boxes.filter((b) => b.layer === c.layer).length }}
            </tspan>
          </text>
        </g>

        <!-- 字段簇标题：让「哪些字段属于同一张表」成为视觉分组 -->
        <g>
          <text
            v-for="cl in lay.clusters"
            :key="cl.text"
            :x="cl.x"
            :y="cl.y"
            class="cluster-label"
          >
            {{ cl.text }}
            <tspan class="cluster-meta" dx="6">{{ cl.meta }}</tspan>
          </text>
        </g>

        <!-- 边 -->
        <g>
          <path
            v-for="w in lay.wires"
            :key="w.id"
            :d="w.d"
            class="wire"
            :class="[`wire-${w.kind}`, { 'wire-active': activeWires.has(w.id) }]"
            :style="{ strokeWidth: Math.min(1 + w.weight * 0.22, 2.6) }"
            marker-end="url(#lg-arrow)"
          />
        </g>

        <!-- 节点 -->
        <g>
          <g
            v-for="b in orderedBoxes"
            :id="domId(b.id)"
            :key="b.id"
            class="node"
            :class="[
              `node-${b.layer.toLowerCase()}`,
              {
                'node-clickable': b.pickable || b.layer === 'METRIC',
                'node-relation': b.relationOnly,
                'node-hot': b.weight >= 3 && !b.relationOnly,
                'node-active': activeNodes.has(b.id),
                'node-dim': dimmed && !activeNodes.has(b.id),
              },
            ]"
            :transform="`translate(${b.x} ${b.y})`"
            @mouseenter="hovered = b.id"
            @mouseleave="hovered = null"
            @click="onNodeClick(b)"
          >
            <title>{{ b.title }}{{ b.sub ? ' · ' + b.sub : '' }}</title>
            <rect :width="b.w" :height="b.h" :rx="SIZE.radius" class="node-box" />
            <text x="9" :y="b.h / 2 + 4" class="node-title">
              {{ clip(b.title, titleMax(b)) }}
            </text>
            <text
              :x="b.w - 9"
              :y="b.h / 2 + 4"
              class="node-sub"
              text-anchor="end"
            >
              {{ clip(b.sub, subMax(b)) }}
            </text>
          </g>
        </g>
      </svg>
    </div>

    <p class="graph-legend">
      <span class="lg-item"><i class="lg-swatch lg-dataset" />数据集</span>
      <span class="lg-item"><i class="lg-swatch lg-field" />字段</span>
      <span class="lg-item"><i class="lg-swatch lg-relation" />只被 join 用</span>
      <span class="lg-item"><i class="lg-swatch lg-metric" />指标</span>
      <span class="lg-hint">悬停看邻居 · 点指标看它的来路 · 点字段在下面定位</span>
    </p>
  </div>
</template>

<style scoped>
.graph-wrap {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
}

.graph-toolbar {
  display: flex;
  align-items: center;
  gap: var(--space-3);
  padding-bottom: var(--space-2);
  border-bottom: 1px solid var(--line);
}

.graph-scope {
  margin: 0;
  margin-right: auto;
  font-size: var(--text-sm);
  color: var(--ink-soft);
}

.graph-canvas {
  /* 图本身比容器宽时横向滚；纵向交给页面 —— 图里有自己的列标题，
   * 内部再套一个纵向滚动区会让标题跟着滚走，不知道在看哪一层。 */
  overflow-x: auto;
  padding: var(--space-2) 0 var(--space-1);
}

.graph {
  width: 100%;
  height: auto;
  display: block;
}

/* ── 列与簇标题 ── */
.col-label {
  font-family: var(--font-mono);
  font-size: 10px;
  letter-spacing: var(--track-label);
  text-transform: uppercase;
  fill: var(--ink-faint);
}

.col-count {
  fill: var(--ink-faint);
  opacity: 0.65;
}

.cluster-label {
  font-family: var(--font-mono);
  font-size: 10.5px;
  font-weight: 600;
  fill: var(--ink-soft);
}

.cluster-meta {
  font-weight: 400;
  fill: var(--ink-faint);
}

/* ── 边 ── */
.wire {
  fill: none;
  stroke: var(--line-strong);
  stroke-width: 1.2;
  opacity: 0.5;
  transition:
    stroke var(--duration-fast) var(--ease-out),
    opacity var(--duration-fast) var(--ease-out);
}

/* 数据集→字段是结构边：每个字段一条，不承载「谁读谁」，压低一档 */
.wire-ds2field {
  stroke-dasharray: 3 3;
  opacity: 0.4;
}

/* 字段→指标是主角 */
.wire-field2metric {
  opacity: 0.62;
}

.wire-active {
  stroke: var(--accent);
  opacity: 1;
}

.arrow-head {
  fill: currentColor;
  color: var(--line-strong);
}

/* ── 节点 ── */
.node-box {
  fill: var(--surface);
  stroke: var(--line-strong);
  stroke-width: 1;
  transition:
    stroke var(--duration-fast) var(--ease-out),
    fill var(--duration-fast) var(--ease-out),
    opacity var(--duration-fast) var(--ease-out);
}

.node-title {
  font-family: var(--font-mono);
  font-size: 11px;
  font-weight: 600;
  fill: var(--ink);
}

.node-sub {
  font-family: var(--font-mono);
  font-size: 9.5px;
  fill: var(--ink-faint);
}

.node-clickable {
  cursor: pointer;
}

/* 数据集：承上启下的一层。浅底，与字段区分开 */
.node-dataset .node-box {
  fill: var(--surface-sunk);
  stroke: var(--line-strong);
}

.node-dataset .node-title {
  font-size: 11.5px;
}

/* 字段：被多个指标读的加重描边 —— 这是最该被保护的那种列 */
.node-hot .node-box {
  stroke: var(--ink-soft);
  stroke-width: 1.7;
}

/* 只被 join 用到：改坏了会静默少行，必须与「指标在读」在视觉上分开 */
.node-relation .node-box {
  fill: var(--warn-soft);
  stroke: var(--warn);
}

.node-relation .node-title {
  fill: var(--warn-ink);
}

.node-relation .node-sub {
  fill: var(--warn-ink);
  opacity: 0.8;
}

/* 指标：终点。靛蓝实底，与整站主操作同色 —— 视线自然落在这 */
.node-metric .node-box {
  fill: var(--accent);
  stroke: var(--accent);
}

.node-metric .node-title {
  fill: var(--surface);
}

.node-metric .node-sub {
  fill: var(--paper);
  opacity: 0.7;
}

/* ── 高亮 —— */
.node-active .node-box {
  stroke: var(--ink);
  stroke-width: 2;
}

.node-metric.node-active .node-box {
  stroke: var(--ok);
  stroke-width: 2.5;
}

.node-dim {
  opacity: 0.3;
  will-change: opacity;
}

/* ── 图例 ── */
.graph-legend {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--space-3);
  margin: 0;
  padding-top: var(--space-2);
  border-top: 1px solid var(--line);
  font-size: var(--text-xs);
  color: var(--ink-faint);
}

.lg-item {
  display: inline-flex;
  align-items: center;
  gap: 5px;
}

.lg-swatch {
  width: 10px;
  height: 10px;
  border-radius: 3px;
  border: 1px solid var(--line-strong);
  background: var(--surface);
}

.lg-dataset {
  background: var(--surface-sunk);
}

.lg-field {
  border-color: var(--ink-soft);
  border-width: 1.7px;
}

.lg-relation {
  background: var(--warn-soft);
  border-color: var(--warn);
}

.lg-metric {
  background: var(--accent);
  border-color: var(--accent);
}

.lg-hint {
  margin-left: auto;
}

@media (prefers-reduced-motion: reduce) {
  .wire,
  .node-box {
    transition: none;
  }
}
</style>
