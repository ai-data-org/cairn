<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { api, type PolicyDoc, type PolicyRuleView } from '../api/admin'
import { errorMessage } from '../api/http'
import Pager from '../components/Pager.vue'

/**
 * 权限策略 · 规则列表。
 *
 * ## 这一页回答什么
 *
 * 「现在有哪几条规则、按什么顺序生效、哪条被挡住了」。编辑在
 * `/policy/rules/{index}`（新增也是那一页，`index=new`），
 * 与模型/本体的「列表 → 详情 → 编辑」同一个形态。
 *
 * ## 为什么搜索与分页在前端
 *
 * 规则是**同一份文档里的一条条记录**，后端一次性返回全量解析结果
 * （策略文档通常只有几十条规则，最大也就几百条）。做服务端的
 * 分页/搜索要把文档拆成行存库 —— 那会破坏「一份文档是一个版本」
 * 这个前提，而版本是权限可审计的基础（ADR-0025）。
 *
 * 所以这里的搜索分页是**视图层**的：数据全在手里，切片不丢信息。
 * 模型列表那种服务端分页是因为模型是独立的库记录，情况不同。
 */

const router = useRouter()

const loading = ref(false)
const error = ref('')
const policy = ref<PolicyDoc | null>(null)

const search = ref('')
const kind = ref<'all' | 'allow' | 'deny'>('all')
const PAGE_SIZE = 10
const page = ref(0)

/** 被前面规则完全挡住的规则名。匹配「第一条命中生效」。 */
const shadowed = computed(() => new Set(policy.value?.shadowedRules ?? []))

const allRules = computed<PolicyRuleView[]>(() => policy.value?.parsed?.rules ?? [])

const matchedRules = computed(() => {
  const k = search.value.trim().toLowerCase()
  return allRules.value
    .map((r, i) => ({ rule: r, index: i }))
    .filter(({ rule }) => {
      if (kind.value !== 'all' && rule.effect !== kind.value) return false
      if (!k) return true
      return [rule.name, rule.dataset, rule.metric, rule.effect, ...rule.roles]
        .filter(Boolean)
        .some((v) => String(v).toLowerCase().includes(k))
    })
})

const pageCount = computed(() => Math.max(1, Math.ceil(matchedRules.value.length / PAGE_SIZE)))
const visible = computed(() =>
  matchedRules.value.slice(page.value * PAGE_SIZE, (page.value + 1) * PAGE_SIZE),
)

/** 改筛选条件时回到第一页 —— 否则会停在一个已不存在的页上。 */
function retarget(): void {
  page.value = 0
}

function edit(index: number): void {
  router.push(`/policy/rules/${index}`)
}

function create(): void {
  // 新增规则用同一个编辑页：它本来是「在列表末尾追加一条」，
  // 单独做一个弹窗不划算，而且弹窗里没法看YAML原文。
  router.push('/policy/rules/new')
}

async function load(): Promise<void> {
  loading.value = true
  error.value = ''
  try {
    policy.value = await api.getPolicy()
  } catch (e: unknown) {
    error.value = errorMessage(e)
  } finally {
    loading.value = false
  }
}

onMounted(load)
</script>

<template>
  <section>
    <header class="page-head">
      <div>
        <h1 class="page-title">权限策略</h1>
        <p class="sub">
          决定<strong>谁能查什么</strong>。默认拒绝 —— 没有被规则放行的指标与表，
          查询会返回 <code class="code-inline">FORBIDDEN</code>。
          保存后立即对查询侧生效，不需要重启。
        </p>
      </div>
      <div class="head-actions">
        <button class="btn btn-primary" type="button" @click="create">
          ＋ 新增规则
        </button>
      </div>
    </header>

    <p v-if="error" class="note note-danger" role="alert">{{ error }}</p>
    <div v-else-if="loading" class="note">加载中…</div>

    <template v-else>
      <div v-if="policy?.enforced === false" class="banner banner-info">
        <strong>服务以 <code class="code-inline">--open</code> 运行，查询侧全放行。</strong>
        这里的策略会保存，但<strong>不会生效</strong>。
        去掉 <code class="code-inline">--open</code> 重启后才会真正拦截。
      </div>

      <div v-if="!policy?.configured" class="banner banner-warn">
        <strong>还没有配置策略。</strong>
        当前<strong>所有查询都会被拒绝</strong>。点「新增规则」开始。
      </div>
      <div v-else-if="policy?.parseError" class="banner banner-danger">
        <strong>库里的策略解析失败，查询侧已回退到「全拒」。</strong>
        原因：<code class="code-inline">{{ policy.parseError }}</code>。
        <RouterLink to="/policy/rules/yaml">去 YAML 里修</RouterLink>
      </div>

      <div v-if="policy?.shadowedRules?.length" class="banner banner-warn">
        <strong>有 {{ policy.shadowedRules.length }} 条规则永远不会生效。</strong>
        规则按顺序匹配、第一条命中即生效，所以这些被前面的规则完全挡住了：
        <ul class="shadow-list">
          <li v-for="n in policy.shadowedRules" :key="n" class="mono">{{ n }}</li>
        </ul>
        把它们的 <code class="code-inline">rows</code> / <code class="code-inline">mask</code>
        合进前一条，或者收紧前一条的角色范围。
      </div>

      <div class="toolbar">
        <input
          v-model="search"
          class="input search-input"
          type="search"
          placeholder="搜索规则名、表、指标、角色…"
          aria-label="搜索规则"
          @input="retarget"
        />
        <select v-model="kind" class="input kind-select" aria-label="按效果筛选"
          @change="retarget">
          <option value="all">全部</option>
          <option value="allow">allow</option>
          <option value="deny">deny</option>
        </select>
        <span class="toolbar-count">
          {{ matchedRules.length }} / {{ allRules.length }}
        </span>
        <RouterLink class="btn btn-quiet btn-sm toolbar-yaml" to="/policy/rules/yaml">
          编辑 YAML
        </RouterLink>
      </div>

      <p v-if="allRules.length === 0" class="note">
        还没有规则。点「新增规则」，或
        <RouterLink to="/policy/rules/yaml">直接编辑 YAML</RouterLink>。
      </p>
      <p v-else-if="matchedRules.length === 0" class="note">
        没有匹配的规则。
      </p>

      <div v-else class="table-card">
        <div class="table-wrap">
          <!-- 用 .data + data-label：手机（<=640px）会自动把每行变成卡片。
               没用这套时，窄屏会把表头挤成竖排单字。 -->
          <table class="data policy-table">
            <thead>
              <tr>
                <th class="col-no">#</th>
                <th>规则名</th>
                <th>角色</th>
                <th>资源</th>
                <th>效果</th>
                <th>行级 / 脱敏</th>
                <th class="col-actions">操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="item in visible" :key="item.index">
                <td class="mono dim col-no" data-label="#">{{ item.index + 1 }}</td>
                <td data-label="规则名">
                  <span class="rule-name-cell">{{ item.rule.name }}</span>
                  <span v-if="shadowed.has(item.rule.name)" class="tag tag-warn"
                    title="被前面的规则完全挡住，永远不会生效">被挡住</span>
                </td>
                <td class="mono dim" data-label="角色">
                  {{ item.rule.roles.length ? item.rule.roles.join(', ') : '所有人' }}
                </td>
                <td class="mono" data-label="资源">
                  <template v-if="item.rule.dataset">表 {{ item.rule.dataset }}</template>
                  <template v-if="item.rule.dataset && item.rule.metric"> · </template>
                  <template v-if="item.rule.metric">指标 {{ item.rule.metric }}</template>
                </td>
                <td data-label="效果">
                  <span class="tag"
                    :class="item.rule.effect === 'allow' ? 'tag-published' : 'tag-danger'">
                    {{ item.rule.effect }}
                  </span>
                </td>
                <td class="mono dim small" data-label="行级 / 脱敏">
                  <template v-if="item.rule.rows?.length">
                    行级 {{ item.rule.rows.length }} 条
                  </template>
                  <template v-if="item.rule.mask?.length">
                    <template v-if="item.rule.rows?.length"> · </template>
                    脱敏 {{ item.rule.mask.length }} 列
                  </template>
                  <template v-if="!item.rule.rows?.length && !item.rule.mask?.length">—</template>
                </td>
                <td class="col-actions" data-label="操作">
                  <button class="btn btn-quiet btn-sm" type="button"
                    @click="edit(item.index)">
                    编辑
                  </button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <Pager
          :page="page"
          :page-count="pageCount"
          :total="matchedRules.length"
          :page-size="PAGE_SIZE"
          @update:page="page = $event"
        />
      </div>

      <p class="field-note">
        规则按<strong>顺序</strong>匹配，第一条命中的生效。行级条件里的
        <code class="code-inline">$attr.region</code> 从调用方身份里取 ——
        <strong>取不到就拒绝</strong>，不会退化成「看全部」。
      </p>
    </template>
  </section>
</template>

<style scoped>
.banner {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 8px;
  margin-bottom: var(--space-4);
  padding: var(--space-3) var(--space-4);
  border-radius: var(--radius);
  font-size: var(--text-sm);
  line-height: 1.6;
}

.banner-warn { background: var(--warn-soft); color: var(--warn-ink); }
.banner-danger { background: var(--danger-soft); color: var(--danger-ink); }
.banner-info { background: var(--accent-soft); color: var(--accent-ink); }
.banner code { font-family: var(--font-mono); }

.shadow-list {
  flex-basis: 100%;
  margin: 4px 0 0;
  padding-left: 1.2em;
  font-size: var(--text-xs);
}

.toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
  margin-bottom: var(--space-3);
}

.search-input { flex: 1 1 240px; min-width: 0; }
.kind-select { flex: none; width: 120px; }
.toolbar-count {
  flex: none;
  font-size: var(--text-xs);
  color: var(--ink-faint);
}
.toolbar-yaml { flex: none; }

/* 规则名可以长，允许换行并限宽 —— 否则它会把别的列挤没 */
.policy-table td:nth-child(2) {
  white-space: normal;
  min-width: 180px;
  max-width: clamp(220px, 30vw, 420px);
  line-height: 1.5;
}

.col-no { width: 3rem; }
.col-actions { width: 6rem; text-align: right; }

.rule-name-cell { font-weight: 600; }
.dim { color: var(--ink-soft); }
.small { font-size: var(--text-xs); }

.rule-name-cell + .tag { margin-left: var(--space-2); }
</style>
