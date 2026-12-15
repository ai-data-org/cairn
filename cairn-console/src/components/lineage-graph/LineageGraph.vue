<script setup lang="ts">
import { computed, nextTick, ref } from 'vue'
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
  /**
   * 收起字段的数据集。**由父页面持有**，图是受控的。
   *
   * 收起会同时缩短右下两栏，一处开关动另一处就该跟着动。状态留在组件
   * 里的话，右栏的表名开关就传不到图上 —— 用户会看到「点了表名，
   * 列表开了，图还收着」。
   */
  collapsed: string[]
}>()

const emit = defineEmits<{
  (e: 'pickField', field: string): void
  (e: 'pickMetric', metric: string): void
  (e: 'clearFocus'): void
  /**
   * 收起状态变了。
   *
   * 下面两栏（读到的列 / 改这个会影响谁）跟图回答的是**同一份字段集合**，
   * 收起却只缩短图的话，用户看到的就是「上面收起了，下面还是几千像素」。
   * 页面用这个事件把同一份收起状态套到两栏上。
   */
  (e: 'toggleCollapse', collapsed: string[]): void
}>()

const hovered = ref<string | null>(null)

const collapsedSet = computed(() => new Set(props.collapsed))

/** 有字段的数据集（收起开关只对它们有意义）。 */
const datasets = computed(() => lay.value.datasets)
const allCollapsed = computed(
  () => datasets.value.length > 0 && collapsedSet.value.size >= datasets.value.length,
)

function apply(next: Set<string>): void {
  emit('toggleCollapse', [...next])
}

/**
 * 收起/展开一张表，并把焦点交给新的那颗节点。
 *
 * 收起前后**节点被换掉了**（簇标题 → 汇总节点，或反过来）。不移动焦点
 * 的话，键盘用户按一次 Enter 焦点就落回 body，再按一次 Enter 什么也
 * 不发生 —— 看起来像「开关只能打开不能关」。
 */
function toggleDataset(d: string): void {
  const next = new Set(collapsedSet.value)
  if (next.has(d)) {
    next.delete(d)
  } else {
    next.add(d)
  }
  const toggled = next.has(d)
  apply(next)
  void nextTick(() => {
    // 收起后是汇总节点（role=button），展开后是簇标题
    const sel = toggled ? `[data-dataset="${d}"]` : `g.cluster-head[data-dataset="${d}"]`
    const el = document.querySelector<SVGElement>(sel)
    el?.focus()
  })
}

function toggleAll(): void {
  apply(allCollapsed.value ? new Set() : new Set(datasets.value))
}

const lay = computed(() =>
  layout(buildInput(props.report, props.focus, collapsedSet.value)),
)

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
  if (b.toggleable) {
    toggleDataset(b.layer === 'DATASET' ? b.title : b.id.replace(/^group:/, ''))
    return
  }
  if (b.pickable) {
    emit('pickField', b.id.replace(/^field:/, ''))
  }
}

/** 键盘也能开合 —— 簇标题行与汇总节点都是 button 语义。 */
function onNodeKeydown(e: KeyboardEvent, b: GBox): void {
  if (e.key !== 'Enter' && e.key !== ' ') {
    return
  }
  e.preventDefault()
  onNodeClick(b)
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
          <template v-if="lay.collapsedFields > 0">
            画了 <b class="mono">{{ lay.shownFields }}</b> /
            <b class="mono">{{ lay.usedFields }}</b> 个被用到的字段（收起
            <b class="mono">{{ lay.collapsedDatasets.length }}</b> 张表的
            {{ lay.collapsedFields }} 个），汇入
            <b class="mono">{{ lay.metrics }}</b> 个指标
          </template>
          <template v-else>
            <b class="mono">{{ lay.usedFields }}</b> 个被用到的字段汇入
            <b class="mono">{{ lay.metrics }}</b> 个指标
          </template>
        </template>
      </p>
      <button
        v-if="datasets.length > 0"
        type="button"
        class="btn btn-quiet btn-sm"
        :title="
          allCollapsed
            ? '展开所有字段'
            : '按数据集收起字段 —— 收起后连到指标的关系汇总成一条'
        "
        @click="toggleAll"
      >
        {{ allCollapsed ? '展开全部' : '收起全部' }}
      </button>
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
        :width="lay.width"
        :height="lay.height"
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

        <!-- 字段簇标题：既是分组，也是收起开关（按数据集收） -->
        <g>
          <g
            v-for="cl in lay.clusters"
            :key="cl.dataset"
            class="cluster-head"
            :data-dataset="cl.dataset"
            :class="{ 'cluster-collapsed': cl.collapsed }"
            role="button"
            tabindex="0"
            :aria-expanded="!cl.collapsed"
            :aria-label="`${cl.text} 的 ${cl.count} 个字段，${cl.collapsed ? '已收起' : '已展开'}`"
            @click="toggleDataset(cl.dataset)"
            @keydown.enter.prevent="toggleDataset(cl.dataset)"
            @keydown.space.prevent="toggleDataset(cl.dataset)"
          >
            <title>
              {{ cl.collapsed ? '展开' : '收起' }} {{ cl.text }} 的字段
            </title>
            <rect
              :x="cl.x - 4"
              :y="cl.y - 2"
              :width="cl.w"
              :height="cl.h"
              :rx="SIZE.radius"
              class="cluster-hit"
            />
            <text :x="cl.x" :y="cl.y + 13" class="cluster-label">
              <tspan class="cluster-caret">{{ cl.collapsed ? '▸' : '▾' }}</tspan>
              <tspan dx="5">{{ cl.text }}</tspan>
              <tspan class="cluster-meta" dx="6">{{ cl.meta }}</tspan>
            </text>
          </g>
        </g>

        <!-- 边 -->
        <g>
          <path
            v-for="w in lay.wires"
            :key="w.id"
            :d="w.d"
            class="wire"
            :class="[
              `wire-${w.kind}`,
              { 'wire-active': activeWires.has(w.id) },
            ]"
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
                'node-clickable': b.pickable || b.layer === 'METRIC' || b.toggleable,
                'node-relation': b.relationOnly,
                'node-hot': b.weight >= 3 && !b.relationOnly,
                'node-active': activeNodes.has(b.id),
                'node-dim': dimmed && !activeNodes.has(b.id),
                'node-group': b.group,
                'node-collapsed': b.collapsed && b.layer === 'DATASET',
              },
            ]"
            :transform="`translate(${b.x} ${b.y})`"
            :data-dataset="b.group ? b.id.replace(/^group:/, '') : undefined"
            :role="b.toggleable ? 'button' : undefined"
            :tabindex="b.toggleable ? 0 : undefined"
            @mouseenter="hovered = b.id"
            @mouseleave="hovered = null"
            @click="onNodeClick(b)"
            @keydown="onNodeKeydown($event, b)"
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
      <span class="lg-item"><i class="lg-swatch lg-rollup" />收紧后的汇总边</span>
      <span class="lg-hint">悬停看邻居 · 点表名收起字段 · 点指标看它的来路 · 点字段在下面定位</span>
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
  /* **按设计尺寸 1:1 渲染，不随容器放大**。
   * 之前是 width:100%，容器比图宽时整个 SVG 会按比例放大：
   * 11px 的字变 13.7px，1116px 的设计高度变 1370px —— 图看起来
   * 比设计的大一圈，多出来的全是纵向空白。按 viewBox 尺寸铺开，
   * 容器更宽时留白在右边，容器更窄时横向滚（在 .graph-canvas 上）。 */
  display: block;
  max-width: none;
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

.cluster-head {
  cursor: pointer;
}

.cluster-hit {
  fill: transparent;
  stroke: none;
  transition: fill var(--duration-fast) var(--ease-out);
}

.cluster-head:hover .cluster-hit {
  fill: var(--surface-sunk);
}

.cluster-head:focus-visible {
  outline: none;
}

.cluster-head:focus-visible .cluster-hit {
  fill: var(--accent-soft);
  stroke: var(--accent);
  stroke-width: 1;
}

.cluster-caret {
  fill: var(--ink-faint);
  font-size: 9px;
}

.cluster-label {
  font-family: var(--font-mono);
  font-size: 10.5px;
  font-weight: 600;
  fill: var(--ink-soft);
  pointer-events: none;
}

.cluster-collapsed .cluster-label {
  fill: var(--ink-faint);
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

/* 收起后的汇总边：一条顶多条。实线比结构边显眼，但弱于真血缘 ——
 * 它只说明「这张表喂这个指标」，不说明靠哪一列 */
.wire-rollup {
  opacity: 0.5;
  stroke-dasharray: 7 4;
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

/* 收起的字段簇：一颗矮节点，与数据集同色系但更淡，表明它是「占位」 */
.node-group .node-box {
  fill: var(--surface-sunk);
  stroke: var(--line-strong);
  stroke-dasharray: 4 3;
}

.node-group .node-title {
  fill: var(--ink-soft);
  font-weight: 500;
}

/* 数据集节点在它的簇收起时给个提示：留着 ▸ 的暗示 */
.node-collapsed .node-box {
  stroke-dasharray: 4 3;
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

.lg-rollup {
  border: none;
  background: none;
  border-top: 1.5px dashed var(--line-strong);
  border-radius: 0;
  height: 0;
  width: 14px;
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
