<script setup lang="ts">
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import {
  api,
  type LineageReport,
  type LineageMetric,
  type LineageField,
} from '../api/admin'
import { errorMessage } from '../api/http'
import LineageGraph from '../components/lineage-graph/LineageGraph.vue'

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

/** 聚焦哪个指标。null = 全模型视图（默认）。 */
const selectedMetric = ref<string | null>(null)
/** 右边：搜哪些字段。按字段名 / 列名 / 描述滤。 */
const fieldKeyword = ref('')

/**
 * 右栏只看「有血缘的」字段。
 *
 * 默认开：这个模型 56 个字段里有 29 个既不被指标读、也不被 join 用，
 * 它们在「改这个会影响谁」这个列表里每一条都只有「没被用到」一个徽章 ——
 * 一行一个地排下来是三千像素，而它们回答不了这一栏的问题。
 * 图里也不画它们（上面已经写明）。需要核对某列确实没人用时再关掉。
 */
const onlyUsed = ref(true)

/**
 * 哪些数据集的字段收起了。
 *
 * 图、左栏（读到哪些列）、右栏（改这个会影响谁）回答的是**同一份字段**。
 * 收起只缩图、不缩列表的话，页面还是几千像素长 —— 用户会以为收起没生效。
 * 所以三处共用这一份状态，由图上的开关写、由这三处读。
 */
const collapsedDatasets = ref<Set<string>>(new Set())

async function load(): Promise<void> {
  loading.value = true
  error.value = ''
  try {
    report.value = await api.lineageVersionByName(props.name)
    // **换模型时必须清掉上一个模型的指标选择**。
    //
    // 早先只在 selectedMetric 为空时才选第一个，于是「订单模型的
    // total_amount」带到「库存模型」里 —— 那个名字在新模型里不存在，
    // currentMetric 算出 null，面板一片空白，也不报错。
    // 站内切换模型（组件复用）时一定会撞上，整页跳转只是掩盖了它。
    //
    // 默认是**全模型视图**（null），不是第一个指标：进这一页的人常常
    // 还不知道该看哪个指标，先给全局形状比先替他选一个更有用。
    if (
      selectedMetric.value !== null &&
      !report.value.metrics.some((m) => m.name === selectedMetric.value)
    ) {
      selectedMetric.value = null
    }
    // 换模型时字段搜索也重置 —— 上一个模型的关键字同样没有意义
    fieldKeyword.value = ''
    // 收起状态同理：新模型里一个同名表还收着，而用户没做过那个动作
    collapsedDatasets.value = new Set()
    onlyUsed.value = true
    flashedField.value = null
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
 * 没被任何指标或关系用到的字段数。
 *
 * 图里只画「被用到的」字段 —— 43 个没用到的画进去只会让图变密，
 * 而它们本来不产生任何血缘。但**不能悄悄不画**：用户会以为渲染漏了。
 * 所以数字摆出来，并说明原因。
 */
const unusedFieldCount = computed(() => {
  const r = report.value
  if (!r) {
    return 0
  }
  let n = 0
  for (const d of r.datasets) {
    for (const c of d.columns) {
      if (c.impact.noImpact) {
        n += 1
      }
    }
  }
  return n
})

/**
 * 追不到任何列的指标数。
 *
 * 这些指标在图上是个孤立节点 —— 表达式里没有引用任何字段（比如常量
 * 或者 `COUNT(*)` 这类）。孤立本身就是信息，但不能让它看起来像渲染漏了，
 * 所以单独说明一句。
 */
const isolatedCount = computed(() => {
  const r = report.value
  if (!r) {
    return 0
  }
  return r.metrics.filter((m) => (m.trace?.columns.length ?? 0) === 0).length
})

/** 下拉改选。空字符串 = 全模型。 */
function onFocusChange(e: Event): void {
  const v = (e.target as HTMLSelectElement).value
  selectedMetric.value = v === '' ? null : v
}

/**
 * 右边的字段列表，按关键字过滤。
 *
 * 搜索同时匹配字段名、物理列名、描述 —— 用户可能记得「订单总额」
 * 而不记得它叫 `amount`。
 */
const filteredFields = computed<LineageField[]>(() => {
  const all = (report.value?.datasets.flatMap((d) => d.columns) ?? []).filter(
    (f) => !onlyUsed.value || !f.impact.noImpact,
  )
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
  // 按名字排，不按出现顺序 —— 收起一组会让它从列表里消失，若顺序由
  // 出现顺序决定，剩下的组会整体上移，用户刚记住的位置就没了。
  return [...byDataset.entries()]
    .sort(([a], [b]) => a.localeCompare(b))
    .map(([dataset, fields]) => ({
      dataset,
    fields,
      used: fields.filter((f) => !f.impact.noImpact).length,
      collapsed: collapsedDatasets.value.has(dataset),
    }))
})

/** 右栏被收起而没画出来的字段数。 */
const hiddenFieldCount = computed(() =>
  groupedFields.value
    .filter((g) => g.collapsed)
    .reduce((n, g) => n + g.fields.length, 0),
)

/** 图上的收起开关 → 页面状态。左栏、右栏都跟着它缩。 */
function onToggleCollapse(names: string[]): void {
  collapsedDatasets.value = new Set(names)
}

/** 右栏自己的分组开关。与图上共用同一份状态，两处总是同步的。 */
function toggleGroup(dataset: string): void {
  const next = new Set(collapsedDatasets.value)
  if (next.has(dataset)) {
    next.delete(dataset)
  } else {
    next.add(dataset)
  }
  collapsedDatasets.value = next
}

/**
 * 左栏「读到哪些列」跟着收起走。
 *
 * 只在这个指标真的读了被收起的那些表时才算 —— 否则用户收起的是一张
 * 跟当前指标无关的表，左栏跟着变空就是莫名其妙。
 */
const visibleTraceColumns = computed(() => {
  const cols = currentMetric.value?.trace?.columns ?? []
  return cols.filter((c) => !collapsedDatasets.value.has(c.dataset))
})
const hiddenTraceCount = computed(
  () => (currentMetric.value?.trace?.columns.length ?? 0) - visibleTraceColumns.value.length,
)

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

/**
 * 刚从图上点过来的字段。用来在上面两栏里闪一下。
 *
 * 点图上的字段节点后，用户要知道「它在下面的哪一行」——
 * 不标出来的话，得自己在二十几行里找。
 */
const flashedField = ref<string | null>(null)
let flashTimer: ReturnType<typeof setTimeout> | null = null

function locateField(fieldRef: string): void {
  flashedField.value = fieldRef
  if (flashTimer) {
    clearTimeout(flashTimer)
  }
  // 清掉闪烁样式，否则下次点到同一个字段不会有视觉反馈
  flashTimer = setTimeout(() => {
    flashedField.value = null
    flashTimer = null
  }, 2200)

  // 提示语说的是「**定位**到它」，只闪一下不够 —— 窄屏或长页面上
  // 那一行可能根本不在视口里。等高亮渲染出来再滚过去。
  void nextTick(() => {
    const el = document.querySelector('.trace-col-flash, .field-item-flash')
    el?.scrollIntoView({ block: 'center', behavior: 'smooth' })
  })
}

function externalKindLabel(k: 'PHYSICAL_TABLE' | 'CONCEPT' | 'FIELD_NAME'): string {
  return k === 'PHYSICAL_TABLE' ? '共享表' : k === 'CONCEPT' ? '共享概念' : '同名字段'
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

      <!--
        血缘图。

        这里以前是「一行行指标胶囊 + 一张四框子图」。真实模型（cstore）
        有 25 个指标，胶囊就摊成五行，把屏幕全占满了，而真正的图缩在
        下面只剩几百像素高 —— 用户看到的就是「密密麻麻」。

        改成：**图占主角，指标改成下拉**。默认看全模型的血缘形状，
        选中某个指标就切到它的来路（ADR-0023 那套信息量没丢）。
      -->
      <section class="panel graph-panel" aria-label="血缘图">
        <div class="graph-head">
          <h2 class="panel-title">
            血缘图谱
            <span class="panel-sub">数据集 → 字段 → 指标</span>
          </h2>

          <label v-if="report.metrics.length > 0" class="focus-picker">
            <span class="focus-label">聚焦指标</span>
            <select
              class="input focus-select mono"
              :value="selectedMetric ?? ''"
              @change="onFocusChange"
            >
              <option value="">全模型</option>
              <option v-for="m in report.metrics" :key="m.name" :value="m.name">
                {{ m.name }}（{{ m.trace?.columns.length ?? 0 }} 列）
              </option>
            </select>
          </label>
        </div>

        <p v-if="report.metrics.length === 0" class="note">
          这个模型还没有指标。先加一个指标，这里才有血缘可看。
        </p>

        <template v-else>
          <LineageGraph
            :report="report"
            :focus="selectedMetric"
            :collapsed="[...collapsedDatasets]"
            @pick-field="locateField"
            @pick-metric="selectedMetric = $event"
            @clear-focus="selectedMetric = null"
            @toggle-collapse="onToggleCollapse"
          />

          <p v-if="selectedMetric && currentMetric" class="graph-expr-line">
            <span class="mono">{{ currentMetric.name }}</span>
            <span class="graph-expr mono">{{ currentMetric.expression }}</span>
          </p>

          <!-- 认不出列的指标在图上是孤立节点。这里是「为什么孤立」的说明，
               否则用户会以为图没画全 -->
          <p
            v-if="!selectedMetric && isolatedCount > 0"
            class="graph-unused"
          >
            其中 <b class="mono">{{ isolatedCount }}</b> 个指标（如
            <code class="mono">line_count</code>）的表达式里认不出列引用，
            在图上没有连线 —— 不是漏画。
          </p>

          <p
            v-if="selectedMetric && currentMetric?.trace?.columns.length === 0"
            class="note note-warn"
          >
            从表达式里认不出任何列。血缘只报「能认出的」——
            不会编一个出来。表达式里引用的列名要和字段名对得上。
          </p>

          <p v-if="unusedFieldCount > 0" class="graph-unused">
            另有 <b class="mono">{{ unusedFieldCount }}</b> 个字段没有被任何指标或
            关系用到，故不在图里 —— 它们不产生血缘。
          </p>
        </template>
      </section>

      <div class="lineage-grid">
        <!-- 左：字段明细 -->
        <section class="panel" aria-label="这个指标读了哪些列">
          <h2 class="panel-title">
            读到哪些列
            <span class="panel-sub">每个列的类型、含义与物理来源</span>
          </h2>

          <p v-if="!currentMetric" class="note">
            上面选一个指标，这里列出它读的每一列以及物理来源。
            现在看的是全模型，这一栏是空的 —— 右栏问的是反方向
            「改一列会影响谁」，它不需要先选指标。
          </p>

          <template v-if="currentMetric?.trace">
            <p v-if="currentMetric.trace.physical.length > 0" class="trace-physical">
              物理表：
              <code
                v-for="(t, i) in currentMetric.trace.physical"
                :key="t"
                class="code-inline"
              >{{ t }}<span v-if="i < currentMetric.trace.physical.length - 1">, </span></code>
            </p>

            <ul v-if="visibleTraceColumns.length > 0" class="trace-cols">
              <li
                v-for="c in visibleTraceColumns"
                :key="c.dataset + '.' + c.field"
                :class="{ 'trace-col-flash': flashedField === c.dataset + '.' + c.field }"
              >
                <div class="trace-col-head">
                  <code class="trace-col mono">{{ c.dataset }}.{{ c.field }}</code>
                  <span class="trace-type">{{ c.datatype }}</span>
                  <span v-if="c.concept" class="trace-concept">{{ c.concept }}</span>
                </div>
                <p v-if="c.description" class="trace-col-desc">{{ c.description }}</p>
                <p class="trace-col-expr mono">物理列：{{ c.expression }}</p>
              </li>
            </ul>

            <!-- 这些列还被哪些别的指标读 -->
            <div v-if="sharedColumns.length > 0" class="shared-block">
              <h4 class="shared-title">这些列还被别的指标读</h4>
              <ul class="shared-list">
                <li v-for="s in sharedColumns" :key="s.field">
                  <code class="mono">{{ s.field }}</code>
                  <span class="shared-by">还被</span>
                  <span
                    v-for="(m, i) in s.others"
                    :key="m"
                    class="shared-metric mono"
                  >{{ m }}<span v-if="i < s.others.length - 1">, </span></span>
                  <span class="shared-by">读</span>
                </li>
              </ul>
            </div>
            <p v-if="hiddenTraceCount > 0" class="note">
              这张表的 {{ hiddenTraceCount }} 列被收起了（所见同上方图）。
              在图上点表名或「展开全部」放回来。
            </p>

            <p v-else-if="currentMetric.trace.columns.length > 0" class="shared-none">
              这个指标读的列没有被其它指标共用 —— 改它们只影响
              <b class="mono">{{ currentMetric.name }}</b>。
            </p>

            <p class="shared-none">
              想看「改某列的后果」用右边：那是反方向的问题。
            </p>
          </template>
        </section>

        <!-- 右：字段 → 谁在读它 -->
        <section class="panel" aria-label="字段的反向影响">
          <h2 class="panel-title">
            改这个会影响谁
            <span class="panel-sub">按字段查它的下游</span>
          </h2>

          <label class="field-filter">
            <input v-model="onlyUsed" type="checkbox" />
            <span>只看有血缘的字段</span>
          </label>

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
            <p v-if="onlyUsed && unusedFieldCount > 0" class="filter-note">
              <b class="mono">{{ unusedFieldCount }}</b> 个字段没被任何指标或关系用到，已略去
              （取消上面的勾选可见）。
            </p>
            <p v-if="hiddenFieldCount > 0" class="filter-note">
              另有 <b class="mono">{{ hiddenFieldCount }}</b> 个字段因收起未显示（点表名展开）。
            </p>

            <div v-for="g in groupedFields" :key="g.dataset" class="field-group">
              <button
                type="button"
                class="field-group-head"
                :aria-expanded="!g.collapsed"
                @click="toggleGroup(g.dataset)"
              >
                <span class="mono">
                  <span class="group-caret">{{ g.collapsed ? '▸' : '▾' }}</span>
                  {{ g.dataset }}
                </span>
                <span class="field-group-count">
                  {{ g.used }} / {{ g.fields.length }} 个字段被用到
                </span>
              </button>
              <ul v-if="!g.collapsed" class="field-list">
                <li
                  v-for="f in g.fields"
                  :key="f.dataset + '.' + f.field"
                  class="field-item"
                  :class="{
                    'field-item-flash': flashedField === f.dataset + '.' + f.field,
                  }"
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

      <!--
        模型之外：这个模型跟别的已发布模型的牵连。

        放在最下面而不是最上面 —— 用户进这一页首先问的是「这个数字
        怎么算出来的」（页内的图与列表）。跨模型的牵连是第二层问题：
        「改这里会不会打到别人」。

        只在已发布版本上有 —— 草稿还没生效，显示它的跨模型关系
        会让人以为改草稿会波及别的模型。
      -->
      <section
        v-if="report.versionStatus === 'PUBLISHED'"
        class="panel external-panel"
        aria-label="与其它模型的牵连"
      >
        <h2 class="panel-title">
          模型之外
          <span class="panel-sub">这个模型跟别的已发布模型有什么牵连</span>
        </h2>

        <p v-if="report.externalLinksError" class="note note-warn">
          {{ report.externalLinksError }}
        </p>

        <template v-else-if="(report.externalLinks?.length ?? 0) > 0">
          <ul class="external-list">
            <li
              v-for="(l, i) in report.externalLinks"
              :key="i"
              class="external-item"
              :class="{ 'external-item-weak': l.weak }"
            >
              <span class="kind-tag" :class="`kind-${l.kind.toLowerCase()}`">
                {{ externalKindLabel(l.kind) }}
              </span>
              <code class="external-key mono">{{ l.key }}</code>
              <span class="external-arrow">也用在</span>
              <RouterLink class="external-model mono" :to="`/models/${l.otherModel}/lineage`">
                {{ l.otherModel }}
              </RouterLink>
              <span v-if="l.weak" class="weak-note">仅同名，不一定是同一列</span>
            </li>
          </ul>
          <p class="external-hint">
            改上面这些共享的东西，会同时影响别的模型 ——
            完整清单见
            <RouterLink to="/lineage">跨模型血缘</RouterLink>。
          </p>
        </template>

        <p v-else class="note">
          这个模型没有跟别的已发布模型共享表、概念或字段名 ——
          改动不会跨模型传导。
        </p>
      </section>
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

/* ── 图面板 ── */
.graph-panel {
  margin-bottom: var(--space-4);
}

.graph-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: var(--space-3);
  flex-wrap: wrap;
  margin-bottom: var(--space-3);
}

.graph-expr {
  margin: 0;
  font-size: var(--text-xs);
  color: var(--ink-faint);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 聚焦指标的下拉。用下拉而不是一行行胶囊：
 * 25 个指标摊成胶囊要占五行，把图挤到屏幕外面去；
 * 下拉恒定占一行，且天然可搜索（原生 select 支持键入）。 */
.focus-picker {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
}

.focus-label {
  font-size: var(--text-xs);
  color: var(--ink-faint);
  white-space: nowrap;
}

.focus-select {
  width: auto;
  min-width: 180px;
  height: 32px;
  font-size: var(--text-sm);
}

/* 选中指标的表达式：显示在图下面，一行，不折 */
.graph-expr-line {
  display: flex;
  align-items: baseline;
  gap: var(--space-2);
  margin: var(--space-3) 0 0;
  padding-top: var(--space-2);
  border-top: 1px solid var(--line);
  font-size: var(--text-xs);
  font-weight: 600;
  color: var(--ink-soft);
}

/* 没被用到的字段数：说明为什么它们不在图里，避免被当成渲染漏了 */
.graph-unused {
  margin: var(--space-2) 0 0;
  font-size: var(--text-xs);
  color: var(--ink-faint);
}

/* ── 左栏：列明细 ── */
.trace-col-head {
  display: flex;
  align-items: baseline;
  gap: var(--space-2);
  flex-wrap: wrap;
}

/* 图上点过来的字段，闪一下背景 —— 否则得自己在列表里找 */
.trace-col-flash,
.field-item-flash {
  animation: flash-bg 2.2s var(--ease-out);
}

@keyframes flash-bg {
  0%,
  30% {
    background: var(--accent-soft);
    box-shadow: inset 2px 0 0 var(--ink);
  }
  100% {
    background: transparent;
    box-shadow: inset 2px 0 0 transparent;
  }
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
.field-filter {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
  margin-bottom: var(--space-2);
  font-size: var(--text-xs);
  color: var(--ink-soft);
  cursor: pointer;
}

.field-filter input {
  margin: 0;
  accent-color: var(--accent);
}

.field-group {
  margin-bottom: var(--space-4);
}

.field-group-head {
  width: 100%;
  background: none;
  border: 0;
  cursor: pointer;
  font-family: inherit;
  color: inherit;
  text-align: left;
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

.field-group-head:hover {
  border-bottom-color: var(--ink-faint);
}

.field-group-head:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
}

.group-caret {
  color: var(--ink-faint);
  font-size: 9px;
  margin-right: 4px;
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

/* ── 模型之外 ── */
.external-panel {
  margin-top: var(--space-4);
}

.external-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
}

.external-item {
  display: flex;
  align-items: baseline;
  gap: var(--space-2);
  flex-wrap: wrap;
  padding: var(--space-2) var(--space-3);
  border: 1px solid var(--line);
  border-radius: var(--radius-sm);
  border-left: 2px solid var(--line-strong);
  font-size: var(--text-sm);
}

.external-item-weak {
  border-left-style: dashed;
  opacity: 0.85;
}

.kind-tag {
  padding: 1px 7px;
  border-radius: var(--radius-pill);
  font-size: var(--text-xs);
  background: var(--surface-sunk);
  color: var(--ink-soft);
}

.kind-physical_table {
  background: var(--accent-soft);
  color: var(--ink);
}

.kind-concept {
  background: var(--ok-soft);
  color: var(--ok-ink);
}

.external-key {
  font-weight: 600;
  color: var(--ink);
  word-break: break-all;
}

.external-arrow {
  color: var(--ink-faint);
  font-size: var(--text-xs);
}

.external-model {
  color: var(--ink);
  text-decoration: none;
  border-bottom: 1px solid var(--line-strong);
}

.external-model:hover {
  border-bottom-color: var(--ink);
}

.weak-note {
  font-size: var(--text-xs);
  color: var(--ink-faint);
}

.external-hint {
  margin: var(--space-3) 0 0;
  font-size: var(--text-xs);
  color: var(--ink-faint);
}

.external-hint a {
  color: var(--ink-soft);
}
</style>
