<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { api, type CrossModelLineage, type CrossModelLink } from '../api/admin'
import { errorMessage } from '../api/http'
import CrossModelGraph from '../components/CrossModelGraph.vue'

/**
 * 跨模型血缘：已发布模型之间靠什么连起来。
 *
 * ## 它答的是单模型血缘答不了的问题
 *
 * 单模型血缘问「这个指标读了什么」。这一页问的是另一个层面：
 * **两个模型之间有没有牵连** —— 改这张表、改这个本体概念，
 * 会不会同时打到两个团队各自维护的模型。
 *
 * 企业里模型不止一个，这条线是真实存在的：销售和财务各自建模，
 * 但都读 `dw.orders`、都挂 `Region` 概念。
 *
 * ## 三类连接，强弱分明
 *
 * - 共享物理表：**可证明**，改表会同时影响
 * - 共享概念：**可证明**，改本体会同时影响
 * - 字段同名：**弱信号** —— 同名不代表同一列
 *
 * 第三类必须单独、低调地显示。把它和物理表混在一起，会让人
 * 为两个其实无关的同名列去做联动回归。
 */
const router = useRouter()

const data = ref<CrossModelLineage | null>(null)
const loading = ref(false)
const error = ref('')

async function load(): Promise<void> {
  loading.value = true
  error.value = ''
  try {
    data.value = await api.crossModelLineage()
  } catch (e: unknown) {
    error.value = errorMessage(e)
  } finally {
    loading.value = false
  }
}

onMounted(load)

/** 强信号连接（物理表 + 概念）。 */
const strongLinks = computed(() => data.value?.links.filter((l) => !l.weak) ?? [])

/** 弱信号连接（仅字段同名）。 */
const weakLinks = computed(() => data.value?.links.filter((l) => l.weak) ?? [])

/** 没有任何连接 —— 每个模型各自独立。 */
const isolated = computed(() => (data.value?.links.length ?? 0) === 0)

/**
 * 按连接点分组。
 *
 * 用户关心的是「这张表被谁用了」，不是「有哪些成对的连接」。
 * 三个模型共享一张表时，两两配对会给出三条边 —— 分组后是
 * 一行「dw.orders ← a, b, c」，一眼就懂。
 */
interface Group {
  kind: CrossModelLink['kind']
  key: string
  models: string[]
  refs: Map<string, string[]>
  weak: boolean
}

const grouped = computed<Group[]>(() => {
  const m = new Map<string, Group>()
  for (const l of data.value?.links ?? []) {
    const id = `${l.kind}\u0000${l.key}`
    const g = m.get(id) ?? {
      kind: l.kind,
      key: l.key,
      models: [],
      refs: new Map<string, string[]>(),
      weak: l.weak,
    }
    if (!g.models.includes(l.aModel)) {
      g.models.push(l.aModel)
    }
    if (!g.models.includes(l.bModel)) {
      g.models.push(l.bModel)
    }
    g.refs.set(l.aModel, [...(g.refs.get(l.aModel) ?? []), ...l.aRefs])
    g.refs.set(l.bModel, [...(g.refs.get(l.bModel) ?? []), ...l.bRefs])
    m.set(id, g)
  }
  return [...m.values()]
})

const strongGroups = computed(() => grouped.value.filter((g) => !g.weak))
const weakGroups = computed(() => grouped.value.filter((g) => g.weak))

function kindLabel(k: CrossModelLink['kind']): string {
  return k === 'PHYSICAL_TABLE' ? '物理表' : k === 'CONCEPT' ? '概念' : '字段名'
}

/** 点图上的模型 → 跳到它的血缘页。 */
function openModel(name: string): void {
  router.push(`/models/${name}/lineage`)
}

/** 这个连接点在某模型里的位置，压成一行。 */
function refsOf(g: Group, model: string): string {
  return (g.refs.get(model) ?? []).join('、')
}
</script>

<template>
  <section>
    <header class="page-head">
      <div>
        <p class="crumb">
          <RouterLink to="/models">模型</RouterLink> / 跨模型血缘
        </p>
        <h1 class="page-title">跨模型血缘</h1>
        <p class="sub">
          已发布模型之间<strong>靠什么连起来</strong>。
          改一张共享表或一个共享概念，会同时打到多个模型 —— 这一页就是那个清单。
        </p>
      </div>
      <button class="btn btn-quiet" type="button" @click="load">刷新</button>
    </header>

    <p v-if="error" class="note note-danger" role="alert">{{ error }}</p>
    <div v-else-if="loading" class="note">正在算跨模型血缘…</div>

    <template v-else-if="data">
      <p v-if="data.note" class="note note-warn">{{ data.note }}</p>

      <template v-else>
        <p class="xmeta">
          {{ data.models.length }} 个已发布模型
          <span class="dot">·</span>
          {{ strongLinks.length }} 条可证明连接
          <span v-if="weakLinks.length > 0">
            <span class="dot">·</span>
            {{ weakLinks.length }} 条弱信号
          </span>
        </p>

        <section class="panel graph-panel" aria-label="跨模型关系图">
          <h2 class="panel-title">
            模型之间
            <span class="panel-sub">点一个模型看它自己的血缘</span>
          </h2>
          <CrossModelGraph :data="data" @pick-model="openModel" />
        </section>

        <p v-if="isolated" class="note">
          这些模型之间没有任何连接 —— 各自读各自的表、挂各自的概念。
          这本身不是问题，只是说明改动不会跨模型传导。
        </p>

        <template v-else>
          <!-- 强信号 -->
          <section v-if="strongGroups.length > 0" class="panel" aria-label="可证明的连接">
            <h2 class="panel-title">
              可证明的连接
              <span class="panel-sub">同名同表、同概念 —— 改了一定会同时影响</span>
            </h2>
            <ul class="link-list">
              <li v-for="g in strongGroups" :key="g.kind + g.key" class="link-item">
                <div class="link-head">
                  <span class="kind-tag" :class="`kind-${g.kind.toLowerCase()}`">
                    {{ kindLabel(g.kind) }}
                  </span>
                  <code class="link-key mono">{{ g.key }}</code>
                </div>
                <ul class="link-models">
                  <li v-for="m in g.models" :key="m">
                    <RouterLink class="model-link mono" :to="`/models/${m}/lineage`">
                      {{ m }}
                    </RouterLink>
                    <span v-if="refsOf(g, m)" class="link-refs mono">{{ refsOf(g, m) }}</span>
                  </li>
                </ul>
              </li>
            </ul>
          </section>

          <!-- 弱信号 -->
          <section v-if="weakGroups.length > 0" class="panel weak-panel" aria-label="弱信号">
            <h2 class="panel-title">
              仅字段同名
              <span class="panel-sub">弱信号 —— 同名不代表同一列，可能是巧合</span>
            </h2>
            <p class="weak-hint">
              这些字段名一样，但不在同一张表、也不挂同一个概念。
              把它们当成同一条血缘，会让人去做无谓的联动回归。
            </p>
            <ul class="link-list">
              <li v-for="g in weakGroups" :key="g.kind + g.key" class="link-item link-item-weak">
                <div class="link-head">
                  <code class="link-key mono">{{ g.key }}</code>
                </div>
                <ul class="link-models">
                  <li v-for="m in g.models" :key="m">
                    <RouterLink class="model-link mono" :to="`/models/${m}/lineage`">
                      {{ m }}
                    </RouterLink>
                  </li>
                </ul>
              </li>
            </ul>
          </section>
        </template>
      </template>
    </template>
  </section>
</template>

<style scoped>
.xmeta {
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

.graph-panel {
  margin-bottom: var(--space-4);
}

/* ── 连接列表 ── */
.link-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
}

.link-item {
  padding: var(--space-3);
  border: 1px solid var(--line);
  border-radius: var(--radius-sm);
  border-left: 2px solid var(--line-strong);
}

.link-item-weak {
  border-left-style: dashed;
  opacity: 0.85;
}

.link-head {
  display: flex;
  align-items: baseline;
  gap: var(--space-2);
  flex-wrap: wrap;
  margin-bottom: var(--space-2);
}

.kind-tag {
  padding: 1px 7px;
  border-radius: var(--radius-pill);
  font-size: var(--text-xs);
  background: var(--surface-sunk);
  color: var(--ink-soft);
}

/* 物理表与概念是可证明的，给它们实心一点的底 */
.kind-physical_table {
  background: var(--accent-soft);
  color: var(--ink);
}

.kind-concept {
  background: var(--ok-soft);
  color: var(--ok-ink);
}

.link-key {
  font-weight: 600;
  color: var(--ink);
  word-break: break-all;
}

.link-models {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: var(--space-1);
}

.link-models > li {
  display: flex;
  align-items: baseline;
  gap: var(--space-2);
  flex-wrap: wrap;
  font-size: var(--text-sm);
}

.model-link {
  color: var(--ink);
  text-decoration: none;
  border-bottom: 1px solid var(--line-strong);
}

.model-link:hover {
  border-bottom-color: var(--ink);
}

.link-refs {
  font-size: var(--text-xs);
  color: var(--ink-faint);
}

.weak-panel {
  margin-top: var(--space-4);
}

.weak-hint {
  margin: 0 0 var(--space-3);
  font-size: var(--text-sm);
  color: var(--ink-soft);
}
</style>
