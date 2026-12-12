<script setup lang="ts">
import { computed, ref } from 'vue'
import type { CrossModelLineage } from '../api/admin'

/**
 * 跨模型关系图：模型是节点，连接是边。
 *
 * ## 为什么这里画全图，单模型那边不画
 *
 * 单模型的图有几十个字段节点，画出来查不了（ADR-0023 里权衡过）。
 * 但跨模型的图**节点数就是模型数** —— 企业里通常是个位数到十几个。
 * 这正是图能发挥作用的区间：一眼看出哪几个模型耦合最紧、
 * 哪个模型是孤岛。
 *
 * ## 布局：环形
 *
 * 模型之间没有天然的层级（不像「物理表 → 字段 → 指标」），
 * 所以不用分层布局。环形是这类「对等节点」最省地方也最不容易
 * 让边互相压住的做法。
 *
 * 只有一两个模型时环形退化成一条线，仍然可读。
 */
const props = defineProps<{ data: CrossModelLineage }>()

const emit = defineEmits<{ (e: 'pickModel', name: string): void }>()

const hovered = ref<string | null>(null)

const NODE_R = 34
const PAD = 46

/**
 * 节点坐标。
 *
 * 一个模型时放正中间（环形算出来也是中心，但半径无意义）；
 * 两个时左右并排 —— 上下排会让边穿过节点。
 */
const positions = computed(() => {
  const nodes = props.data.graph.nodes
  const n = nodes.length
  if (n === 0) {
    return { list: [], width: 320, height: 200 }
  }

  if (n === 1) {
    return {
      list: [{ ...nodes[0], x: NODE_R + 40, y: NODE_R + 24 }],
      width: NODE_R * 2 + 80,
      height: NODE_R * 2 + 48,
    }
  }

  if (n === 2) {
    // 两个模型：并排。宽度按名字长度留够，不要给一个 460 的画布
    // 再让它被拉到 1200 宽 —— 那中间会空出一大块。
    const longest = Math.max(...nodes.map((x) => x.name.length))
    const w = Math.max(360, longest * 11 + NODE_R * 4 + 120)
    const h = NODE_R * 2 + 72
    return {
      list: [
        { ...nodes[0], x: NODE_R + 40, y: h / 2 },
        { ...nodes[1], x: w - NODE_R - 40, y: h / 2 },
      ],
      width: w,
      height: h,
    }
  }

  // 三个及以上：环形。半径随节点数增长，保证相邻节点不重叠。
  const R = Math.max(120, (n * (NODE_R * 2 + 34)) / (2 * Math.PI))
  const size = R * 2 + NODE_R * 2 + PAD * 2
  const cx = size / 2
  const cy = size / 2
  return {
    list: nodes.map((node, i) => {
      // 从正上方开始顺时针排 —— 第一个模型在顶部，视线自然从那里起
      const a = -Math.PI / 2 + (i * 2 * Math.PI) / n
      return { ...node, x: cx + R * Math.cos(a), y: cy + R * Math.sin(a) }
    }),
    width: size,
    height: size,
  }
})

const byName = computed(() => {
  const m = new Map<string, { x: number; y: number }>()
  for (const p of positions.value.list) {
    m.set(p.name, p)
  }
  return m
})

/**
 * 边。
 *
 * 直线而不是贝塞尔：环形布局下节点之间本来就是直接连线，
 * 曲线反而会绕开去撞别的节点。
 *
 * 粗细按 weight（两个模型之间有几条连接），弱信号用虚线 ——
 * 「同名字段」不能和「共享物理表」长得一样。
 */
const edges = computed(() =>
  props.data.graph.edges
    .map((e) => {
      // 边的端点是节点 id（model:xxx），取名字查坐标
      const a = byName.value.get(e.from.replace(/^model:/, ''))
      const b = byName.value.get(e.to.replace(/^model:/, ''))
      if (!a || !b) {
        return null
      }
      const dx = b.x - a.x
      const dy = b.y - a.y
      const len = Math.hypot(dx, dy) || 1
      // 两端各让出一个半径，线不压进圆圈里
      const ux = dx / len
      const uy = dy / len
      return {
        id: `${e.from}->${e.to}`,
        x1: a.x + ux * NODE_R,
        y1: a.y + uy * NODE_R,
        x2: b.x - ux * NODE_R,
        y2: b.y - uy * NODE_R,
        weight: e.weight,
        strong: e.strong,
        kinds: e.kinds,
      }
    })
    .filter((e): e is NonNullable<typeof e> => e !== null),
)

/** 悬停一个模型时，只亮连到它的边与对端节点。 */
const activeEdges = computed(() => {
  if (!hovered.value) {
    return new Set<string>()
  }
  const id = `model:${hovered.value}`
  return new Set(
    props.data.graph.edges
      .filter((e) => e.from === id || e.to === id)
      .map((e) => `${e.from}->${e.to}`),
  )
})

const activeNodes = computed(() => {
  if (!hovered.value) {
    return new Set<string>()
  }
  const id = `model:${hovered.value}`
  const s = new Set<string>([hovered.value])
  for (const e of props.data.graph.edges) {
    if (e.from === id) {
      s.add(e.to.replace(/^model:/, ''))
    }
    if (e.to === id) {
      s.add(e.from.replace(/^model:/, ''))
    }
  }
  return s
})

/** 边的描边宽度：连接越多越粗，但不超过 4px（再粗就糊了）。 */
function strokeWidth(w: number): number {
  return Math.min(4, 1.2 + (w - 1) * 0.7)
}

function kindLabel(k: string): string {
  return k === 'PHYSICAL_TABLE' ? '同表' : k === 'CONCEPT' ? '同概念' : '同名'
}
</script>

<template>
  <div class="xgraph-wrap">
    <svg
      class="xgraph"
      :viewBox="`0 0 ${positions.width} ${positions.height}`"
      :style="{ aspectRatio: `${positions.width} / ${positions.height}` }"
      role="img"
      aria-label="跨模型血缘图"
    >
      <!-- 边 -->
      <g>
        <line
          v-for="e in edges"
          :key="e.id"
          :x1="e.x1"
          :y1="e.y1"
          :x2="e.x2"
          :y2="e.y2"
          class="xedge"
          :class="{
            'xedge-active': activeEdges.has(e.id),
            'xedge-weak': !e.strong,
          }"
          :stroke-width="strokeWidth(e.weight)"
        />
      </g>

      <!-- 节点 -->
      <g
        v-for="p in positions.list"
        :key="p.id"
        class="xnode"
        :class="{ 'xnode-active': activeNodes.has(p.name) }"
        :transform="`translate(${p.x} ${p.y})`"
        @mouseenter="hovered = p.name"
        @mouseleave="hovered = null"
        @click="emit('pickModel', p.name)"
      >
        <circle :r="NODE_R" class="xnode-circle" />
        <text y="-2" class="xnode-name">{{ p.name }}</text>
        <text y="14" class="xnode-count">{{ p.linkCount }} 条连接</text>
      </g>
    </svg>

    <!-- 图例：不看这个就分不清实线虚线的区别 -->
    <ul class="xlegend" aria-label="图例">
      <li><span class="swatch swatch-strong" /> 实线 = 可证明（同表 / 同概念）</li>
      <li><span class="swatch swatch-weak" /> 虚线 = 仅字段同名（弱信号）</li>
      <li>线越粗，两个模型之间的连接越多</li>
      <li v-for="k in ['PHYSICAL_TABLE', 'CONCEPT', 'FIELD_NAME']" :key="k" class="legend-kind">
        {{ kindLabel(k) }}
      </li>
    </ul>
  </div>
</template>

<style scoped>
.xgraph-wrap {
  width: 100%;
}

.xgraph {
  width: 100%;
  /* 不能只给 max-height —— 两个模型时 viewBox 是 460×200，
   * 被 width:100% 拉到 1200px 宽就成了 520px 高，中间一片空白。
   * 用 max-width 限制宽度，高度按比例自然来。 */
  max-width: 760px;
  margin: 0 auto;
  display: block;
}

.xedge {
  stroke: var(--line-strong);
  transition: stroke var(--duration-fast) var(--ease-out);
}

.xedge-weak {
  stroke-dasharray: 4 4;
  opacity: 0.7;
}

.xedge-active {
  stroke: var(--ink);
}

.xnode {
  cursor: pointer;
}

.xnode-circle {
  fill: var(--surface);
  stroke: var(--line-strong);
  stroke-width: 1.25;
  transition:
    stroke var(--duration-fast) var(--ease-out),
    fill var(--duration-fast) var(--ease-out);
}

.xnode:hover .xnode-circle {
  stroke: var(--ink);
}

.xnode-active .xnode-circle {
  fill: var(--accent-soft);
  stroke: var(--ink);
  stroke-width: 2;
}

.xnode-name {
  text-anchor: middle;
  font-family: var(--font-mono);
  font-size: 12px;
  font-weight: 650;
  fill: var(--ink);
}

.xnode-count {
  text-anchor: middle;
  font-family: var(--font-mono);
  font-size: 10px;
  fill: var(--ink-faint);
}

.xlegend {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2) var(--space-4);
  margin: var(--space-3) 0 0;
  padding: 0;
  list-style: none;
  font-size: var(--text-xs);
  color: var(--ink-faint);
}

.xlegend li {
  display: flex;
  align-items: center;
  gap: var(--space-2);
}

.swatch {
  display: inline-block;
  width: 22px;
  height: 0;
  border-top: 2px solid var(--line-strong);
}

.swatch-weak {
  border-top-style: dashed;
}

.legend-kind {
  font-family: var(--font-mono);
}

@media (prefers-reduced-motion: reduce) {
  .xedge,
  .xnode-circle {
    transition: none;
  }
}
</style>
