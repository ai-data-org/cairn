<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import {
  api,
  type LineageReport,
  type LineageMetric,
  type LineageField,
} from '../api/admin'
import { errorMessage } from '../api/http'

/**
 * 血缘：一个指标从哪来，改一个字段会影响谁。
 *
 * ## 为什么不做成一张图画
 *
 * 四层图（物理表 → dataset → 字段 → 指标）看着漂亮，但**在真实模型上
 * 它是一团乱麻**：五个 dataset、八十个字段、八个指标，边有几百条。
 * 画出来的图没人看得懂，也没法查。
 *
 * 人问血缘只有两种问法：
 *   · 「这个指标是怎么算出来的」      → 左边，指标 → 它读的列
 *   · 「我改这个字段会影响哪些指标」  → 右边，字段 → 谁在读它
 *
 * 两个方向都是**列表**，不是图。列表能搜索、能扫读、能复制。
 * 后端的 `graph` 留给将来的可视化，这一页不用它。
 *
 * ## 为什么要同时显示「列的类型与描述」
 *
 * 只给 `orders.amount` 的话，用户还得回模型里翻这一列是什么。
 * 血缘的用处是「看一眼就知道」，不是「给一个线索再去查」。
 */
const props = defineProps<{ name: string }>()

const report = ref<LineageReport | null>(null)
const loading = ref(false)
const error = ref('')

/** 左边：选中哪个指标。null = 还没选，默认第一个。 */
const selectedMetric = ref<string | null>(null)
/** 右边：搜哪些字段。按字段名 / 列名 / 描述滤。 */
const fieldKeyword = ref('')

async function load(): Promise<void> {
  loading.value = true
  error.value = ''
  try {
    report.value = await api.lineageVersionByName(props.name)
    // 默认选第一个指标 —— 空着的话左栏是空的，用户以为坏了
    if (!selectedMetric.value && report.value.metrics.length > 0) {
      selectedMetric.value = report.value.metrics[0].name
    }
  } catch (e: unknown) {
    error.value = errorMessage(e)
  } finally {
    loading.value = false
  }
}

onMounted(load)
watch(() => props.name, load)

const currentMetric = computed<LineageMetric | null>(() =>
  report.value?.metrics.find((m) => m.name === selectedMetric.value) ?? null,
)

/**
 * 右边的字段列表，按关键字过滤。
 *
 * 搜索同时匹配字段名、物理列名、描述 —— 用户可能记得「订单总额」
 * 而不记得它叫 `amount`。
 */
const filteredFields = computed<LineageField[]>(() => {
  const all = report.value?.datasets.flatMap((d) => d.columns) ?? []
  const k = fieldKeyword.value.trim().toLowerCase()
  if (!k) {
    return all
  }
  return all.filter(
    (f) =>
      f.field.toLowerCase().includes(k) ||
      f.expression.toLowerCase().includes(k) ||
      (f.description ?? '').toLowerCase().includes(k) ||
      f.dataset.toLowerCase().includes(k),
  )
})

/**
 * 右边的字段，按数据集分组。
 *
 * <p>平铺 21 个字段时很难扫 —— 用户脑子里是「orders 这张表」，
 * 不是「第 7 个字段」。分组让列表有结构，也让「这张表有多少列
 * 被用上了」一眼可见。
 */
const groupedFields = computed(() => {
  const byDataset = new Map<string, LineageField[]>()
  for (const f of filteredFields.value) {
    const arr = byDataset.get(f.dataset) ?? []
    arr.push(f)
    byDataset.set(f.dataset, arr)
  }
  return [...byDataset.entries()].map(([dataset, fields]) => ({
    dataset,
    fields,
    used: fields.filter((f) => !f.impact.noImpact).length,
  }))
})

/**
 * 当前指标读的列里，哪些还被**别的指标**读。
 *
 * <p>数据全在 report 里，不用额外请求。
 */
const sharedColumns = computed(() => {
  const cur = currentMetric.value
  if (!cur?.trace) {
    return []
  }
  const others = report.value?.metrics.filter((m) => m.name !== cur.name) ?? []
  const out: Array<{ field: string; others: string[] }> = []
  for (const c of cur.trace.columns) {
    const key = c.dataset + '.' + c.field
    const by = others
      .filter((m) => m.trace?.columns.some((x) => x.dataset + '.' + x.field === key))
      .map((m) => m.name)
    if (by.length > 0) {
      out.push({ field: key, others: by })
    }
  }
  return out
})

/** 这个字段被什么读过。给徽章用。 */
function impactBadges(f: LineageField): Array<{ text: string; kind: 'metric' | 'rel' | 'none' }> {
  const out: Array<{ text: string; kind: 'metric' | 'rel' | 'none' }> = []
  for (const m of f.impact.metrics) {
    out.push({ text: m, kind: 'metric' })
  }
  for (const r of f.impact.relationships) {
    out.push({ text: r, kind: 'rel' })
  }
  if (out.length === 0) {
    out.push({ text: '没被用到', kind: 'none' })
  }
  return out
}
</script>

<template>
  <section>
    <header class="page-head">
      <div>
        <p class="crumb">
          <RouterLink to="/models">模型</RouterLink> /
          <RouterLink :to="`/models/${name}`">{{ name }}</RouterLink> / 血缘
        </p>
        <h1 class="page-title">血缘</h1>
        <p class="sub">
          <strong>指标读了哪些列</strong>，以及<strong>改一个列会影响谁</strong>。
          只看模型本身，不跑查询 —— 与发布影响面（看真实历史查询）互补。
        </p>
      </div>
      <RouterLink class="btn btn-quiet" :to="`/models/${name}`">返回模型</RouterLink>
    </header>

    <p v-if="error" class="note note-danger" role="alert">{{ error }}</p>
    <div v-else-if="loading" class="note">正在算血缘…</div>

    <template v-else-if="report">
      <p class="lineage-meta">
        模型 <b class="mono">{{ report.model }}</b>
        <span class="dot">·</span>
        {{ report.metrics.length }} 个指标
        <span class="dot">·</span>
        {{ report.datasets.length }} 张表
        <span class="dot">·</span>
        {{ report.datasets.reduce((n, d) => n + d.columns.length, 0) }} 个字段
        <span v-if="report.versionStatus !== 'PUBLISHED'" class="draft-hint">
          这是{{ report.versionStatus === 'DRAFT' ? '草稿' : '归档版本' }}，改动尚未生效
        </span>
      </p>

      <div class="lineage-grid">
        <!-- 左：指标 → 它读了什么 -->
        <section class="panel" aria-label="指标的来源">
          <h2 class="panel-title">
            指标从哪来
            <span class="panel-sub">每个指标读了哪些表的哪些列</span>
          </h2>

          <p v-if="report.metrics.length === 0" class="note">
            这个模型还没有指标。先加一个指标，这里才有血缘可看。
          </p>

          <div v-else class="metric-list">
            <button
              v-for="m in report.metrics"
              :key="m.name"
              type="button"
              class="metric-item"
              :class="{ 'metric-item-active': selectedMetric === m.name }"
              @click="selectedMetric = m.name"
            >
              <span class="metric-name mono">{{ m.name }}</span>
              <span class="metric-expr mono">{{ m.expression }}</span>
            </button>
          </div>

          <template v-if="currentMetric?.trace">
            <div class="trace-head">
              <h3 class="trace-title mono">{{ currentMetric.name }}</h3>
              <p v-if="currentMetric.description" class="trace-desc">
                {{ currentMetric.description }}
              </p>
              <p class="trace-expr mono">{{ currentMetric.expression }}</p>
            </div>

            <p v-if="currentMetric.trace.columns.length === 0" class="note note-warn">
              从表达式里认不出任何列。血缘只报「能认出的」——
              不会编一个出来。表达式里引用的列名要和字段名对得上。
            </p>

            <template v-else>
              <p class="trace-physical">
                读到物理表：
                <code v-for="(t, i) in currentMetric.trace.physical" :key="t" class="code-inline">
                  {{ t }}<span v-if="i < currentMetric.trace.physical.length - 1">,</span>
                </code>
              </p>
              <ul class="trace-cols">
                <li v-for="c in currentMetric.trace.columns" :key="c.dataset + '.' + c.field">
                  <code class="trace-col mono">{{ c.dataset }}.{{ c.field }}</code>
                  <span class="trace-type">{{ c.datatype }}</span>
                  <span v-if="c.concept" class="trace-concept">{{ c.concept }}</span>
                  <p v-if="c.description" class="trace-col-desc">{{ c.description }}</p>
                  <p class="trace-col-expr mono">物理列：{{ c.expression }}</p>
                </li>
              </ul>
            </template>

            <!--
              这个指标的列还被谁共享。

              没有这块的话，左栏在多指标模型上会拖出一片空白（右栏有几十个
              字段，左栏只有几行）。更实际的是：**它回答了一个真问题** ——
              「改这一列会不会波及别的指标」。那正是血缘的用处。
            -->
            <div v-if="sharedColumns.length > 0" class="shared-block">
              <h4 class="shared-title">这些列还被别的指标读</h4>
              <ul class="shared-list">
                <li v-for="s in sharedColumns" :key="s.field">
                  <code class="mono">{{ s.field }}</code>
                  <span class="shared-by">还被</span>
                  <span v-for="(m, i) in s.others" :key="m" class="shared-metric mono">
                    {{ m }}<span v-if="i < s.others.length - 1">, </span>
                  </span>
                  <span class="shared-by">读</span>
                </li>
              </ul>
            </div>
            <p v-else-if="currentMetric.trace.columns.length > 0" class="shared-none">
              这个指标读的列没有被其它指标共用 —— 改它们只影响
              <b class="mono">{{ currentMetric.name }}</b>。
            </p>
          </template>
        </section>

        <!-- 右：字段 → 谁在读它 -->
        <section class="panel" aria-label="字段的反向影响">
          <h2 class="panel-title">
            改这个会影响谁
            <span class="panel-sub">按字段查它的下游</span>
          </h2>

          <input
            v-model="fieldKeyword"
            class="input lineage-search"
            type="search"
            placeholder="搜字段名、列名或描述…"
            aria-label="搜字段"
          />

          <p v-if="filteredFields.length === 0" class="note">
            没有匹配的字段。
          </p>

          <template v-else>
            <p v-if="fieldKeyword.trim()" class="filter-note">
              匹配 {{ filteredFields.length }} 个字段。
            </p>

            <div
              v-for="g in groupedFields"
              :key="g.dataset"
              class="field-group"
            >
              <h3 class="field-group-head">
                <span class="mono">{{ g.dataset }}</span>
                <span class="field-group-count">
                  {{ g.used }} / {{ g.fields.length }} 个字段被用到
                </span>
              </h3>
              <ul class="field-list">
                <li
                  v-for="f in g.fields"
                  :key="f.dataset + '.' + f.field"
                  class="field-item"
                >
                  <div class="field-line">
                    <code class="field-name mono">{{ f.field }}</code>
                    <span class="field-type">{{ f.datatype }}</span>
                    <span v-if="f.isTime" class="field-time">时间</span>
                  </div>
                  <p v-if="f.description" class="field-desc">{{ f.description }}</p>
                  <div class="field-badges">
                    <span
                      v-for="(b, i) in impactBadges(f)"
                      :key="i"
                      class="badge"
                      :class="`badge-${b.kind}`"
                    >
                      {{ b.text }}
                    </span>
                  </div>
                </li>
              </ul>
            </div>
          </template>
        </section>
      </div>
    </template>
  </section>
</template>

<style scoped>
.lineage-meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
  font-size: var(--text-sm);
  color: var(--ink-soft);
  margin: 0 0 var(--space-4);
}

.dot {
  color: var(--ink-faint);
}

.draft-hint {
  margin-left: auto;
  padding: 2px 8px;
  border-radius: var(--radius-pill);
  background: var(--warn-soft);
  color: var(--warn-ink);
  font-size: var(--text-xs);
}

/* 两栏：宽屏并排，窄屏堆叠。血缘是两个独立的问题，并排看能互相对照。 */
.lineage-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: var(--space-4);
  align-items: start;
}

@media (max-width: 1024px) {
  .lineage-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}

/* ── 左：指标列表 ── */
.metric-list {
  display: flex;
  flex-direction: column;
  gap: 1px;
  background: var(--line);
  border: 1px solid var(--line);
  border-radius: var(--radius);
  overflow: hidden;
  margin-bottom: var(--space-4);
}

.metric-item {
  display: flex;
  align-items: baseline;
  gap: var(--space-3);
  padding: var(--space-2) var(--space-3);
  background: var(--surface);
  border: 0;
  text-align: left;
  cursor: pointer;
  transition: background var(--duration-fast) var(--ease-out);
}

.metric-item:hover {
  background: var(--surface-sunk);
}

.metric-item-active {
  background: var(--accent-soft);
  box-shadow: inset 2px 0 0 var(--ink);
}

.metric-name {
  font-weight: 600;
  color: var(--ink);
}

.metric-expr {
  font-size: var(--text-xs);
  color: var(--ink-faint);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.trace-head {
  padding-top: var(--space-3);
  border-top: 1px solid var(--line);
}

.trace-title {
  margin: 0;
  font-size: var(--text-lg);
}

.trace-desc {
  margin: var(--space-1) 0 0;
  font-size: var(--text-sm);
  color: var(--ink-soft);
}

.trace-expr {
  margin: var(--space-2) 0 var(--space-3);
  font-size: var(--text-xs);
  color: var(--ink-soft);
  background: var(--surface-sunk);
  padding: var(--space-2);
  border-radius: var(--radius-sm);
  overflow-x: auto;
}

.trace-physical {
  margin: 0 0 var(--space-2);
  font-size: var(--text-sm);
  color: var(--ink-soft);
}

.trace-cols {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
}

.trace-cols > li {
  padding: var(--space-2) var(--space-3);
  background: var(--surface-sunk);
  border-radius: var(--radius-sm);
  border-left: 2px solid var(--line-strong);
}

.trace-col {
  font-weight: 600;
  color: var(--ink);
}

.trace-type {
  margin-left: var(--space-2);
  font-size: var(--text-xs);
  color: var(--ink-faint);
  text-transform: uppercase;
}

.trace-concept {
  margin-left: var(--space-2);
  padding: 1px 6px;
  border-radius: var(--radius-pill);
  background: var(--accent-soft);
  color: var(--ink-soft);
  font-size: var(--text-xs);
}

.trace-col-desc {
  margin: var(--space-1) 0 0;
  font-size: var(--text-sm);
  color: var(--ink-soft);
}

.trace-col-expr {
  margin: var(--space-1) 0 0;
  font-size: var(--text-xs);
  color: var(--ink-faint);
}

/* ── 共享列 ── */
.shared-block {
  margin-top: var(--space-4);
  padding-top: var(--space-3);
  border-top: 1px solid var(--line);
}

.shared-title {
  margin: 0 0 var(--space-2);
  font-size: var(--text-sm);
  font-weight: 650;
  color: var(--ink-soft);
}

.shared-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: var(--space-1);
  font-size: var(--text-sm);
}

.shared-list > li {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: var(--space-1);
  padding: var(--space-1) 0;
}

.shared-by {
  color: var(--ink-faint);
  font-size: var(--text-xs);
}

.shared-metric {
  color: var(--ok-ink);
  font-weight: 600;
}

.shared-none {
  margin: var(--space-3) 0 0;
  padding-top: var(--space-3);
  border-top: 1px solid var(--line);
  font-size: var(--text-sm);
  color: var(--ink-faint);
}

/* ── 右：字段列表 ── */
.lineage-search {
  width: 100%;
  margin-bottom: var(--space-3);
}

.filter-note {
  margin: 0 0 var(--space-2);
  font-size: var(--text-xs);
  color: var(--ink-faint);
}

.field-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  /* 不设 max-height：之前设 640px 时大模型上的字段被裁掉，
   * 而滚动条在这个单色界面里几乎看不见 —— 用户以为列表就这些。
   * 两栏本来就各滚各的，页面整体滚动更符合直觉。 */
}

.field-item {
  padding: var(--space-2) var(--space-3);
  border: 1px solid var(--line);
  border-radius: var(--radius-sm);
}

/* ── 按数据集分组 ── */
.field-group {
  margin-bottom: var(--space-4);
}

.field-group-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: var(--space-2);
  margin: 0 0 var(--space-2);
  padding-bottom: var(--space-1);
  border-bottom: 1px solid var(--line);
  font-size: var(--text-sm);
  font-weight: 650;
  color: var(--ink);
}

.field-group-count {
  font-size: var(--text-xs);
  font-weight: 400;
  color: var(--ink-faint);
}

.field-line {
  display: flex;
  align-items: baseline;
  gap: var(--space-2);
  flex-wrap: wrap;
}

.field-name {
  font-weight: 600;
  color: var(--ink);
}

.field-type {
  font-size: var(--text-xs);
  color: var(--ink-faint);
  text-transform: uppercase;
}

.field-time {
  padding: 1px 6px;
  border-radius: var(--radius-pill);
  background: var(--surface-sunk);
  font-size: var(--text-xs);
  color: var(--ink-soft);
}

.field-desc {
  margin: var(--space-1) 0 0;
  font-size: var(--text-sm);
  color: var(--ink-soft);
}

.field-badges {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-1);
  margin-top: var(--space-2);
}

.badge {
  padding: 1px 7px;
  border-radius: var(--radius-pill);
  font-size: var(--text-xs);
  font-family: var(--font-mono);
}

/* 指标：改它会改数字 */
.badge-metric {
  background: var(--ok-soft);
  color: var(--ok-ink);
}

/* 关系：改它会改 join，**不影响指标值但会让结果少行** —— 必须与上者不同色 */
.badge-rel {
  background: var(--warn-soft);
  color: var(--warn-ink);
}

.badge-none {
  background: var(--off-soft);
  color: var(--ink-faint);
}
</style>
