<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { api, type PolicyDoc, type PolicyRuleRow, type PolicyRuleView } from '../api/admin'
import { errorMessage } from '../api/http'
import { can, currentIdentity } from '../composables/useSession'
import { P } from '../permissions'
import Pager from '../components/Pager.vue'
import PolicyMatrix from '../components/PolicyMatrix.vue'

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

/** 编辑策略（新增 / 改 / 排序 / YAML）的按钮显隐；IAM 关闭时恒为 true。 */
const canEdit = computed(() => can(P.ACTION_POLICY_EDIT))
/** 操作人：IAM 登录时用登录用户名（服务端也强制），否则保持 console。 */
const actorName = computed(() => (currentIdentity.value?.username || 'console'))

const loading = ref(false)
const error = ref('')
const policy = ref<PolicyDoc | null>(null)

const tab = ref<'rules' | 'matrix'>('rules')
const search = ref('')
const kind = ref<'all' | 'allow' | 'deny'>('all')
const roleFilter = ref<'all' | string>('all')
const resourceKind = ref<'all' | 'dataset' | 'metric'>('all')
const sortBy = ref<'order' | 'name' | 'effect' | 'role'>('order')
const sortOrder = ref<'asc' | 'desc'>('asc')
const PAGE_SIZE = 10
const page = ref(0)
const busy = ref(false)
const actionError = ref('')

/** 被前面规则完全挡住的规则名。匹配「第一条命中生效」。 */
const shadowed = computed(() => new Set(policy.value?.shadowedRules ?? []))

const allRules = computed<PolicyRuleView[]>(() => policy.value?.parsed?.rules ?? [])

/** 规则行（带持久化 id）；老数据兜底到 parsed.rules。 */
const ruleRows = computed<PolicyRuleRow[]>(() => {
  const rows = policy.value?.rules
  if (rows && rows.length) return rows
  return allRules.value.map((r, i) => ({ ...r, id: -(i + 1), position: (i + 1) * 1000 }))
})

/** 规则里出现过的全部角色（含「所有人」的占位）。 */
const roleOptions = computed(() => {
  const set = new Set<string>()
  for (const r of allRules.value) {
    if (r.roles.length === 0) set.add('__all__')
    else r.roles.forEach((x) => set.add(x))
  }
  return [...set].sort()
})

const matchedRules = computed(() => {
  const k = search.value.trim().toLowerCase()
  const filtered = allRules.value
    .map((r, i) => ({ rule: r, index: i }))
    .filter(({ rule }) => {
      if (kind.value !== 'all' && rule.effect !== kind.value) return false
      if (roleFilter.value !== 'all') {
        if (roleFilter.value === '__all__') {
          if (rule.roles.length !== 0) return false
        } else if (!rule.roles.includes(roleFilter.value)) {
          return false
        }
      }
      if (resourceKind.value === 'dataset' && !rule.dataset) return false
      if (resourceKind.value === 'metric' && !rule.metric) return false
      if (!k) return true
      return [rule.name, rule.dataset, rule.metric, rule.effect, ...rule.roles]
        .filter(Boolean)
        .some((v) => String(v).toLowerCase().includes(k))
    })
  if (sortBy.value === 'order') {
    return sortOrder.value === 'asc' ? filtered : [...filtered].reverse()
  }
  const dir = sortOrder.value === 'asc' ? 1 : -1
  const key = (r: PolicyRuleView): string => {
    if (sortBy.value === 'name') return r.name
    if (sortBy.value === 'effect') return r.effect
    return r.roles.join(',')
  }
  return [...filtered].sort((a, b) => dir * key(a.rule).localeCompare(key(b.rule), 'zh-CN'))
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
  const row = ruleRows.value[index]
  router.push(`/policy/rules/${row ? row.id : index}`)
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

const actionOk = ref('')

function toWritePayload(r: PolicyRuleView, rev: number) {
  return {
    name: r.name,
    roles: [...r.roles],
    effect: r.effect,
    ...(r.metric ? { metric: r.metric } : {}),
    ...(r.dataset ? { dataset: r.dataset } : {}),
    ...(r.rows?.length ? { rows: r.rows } : {}),
    ...(r.mask?.length ? { mask: r.mask } : {}),
    rev,
    by: actorName.value,
  }
}

async function copyRule(index: number): Promise<void> {
  if (!policy.value) return
  const row = ruleRows.value[index]
  if (!row) return
  actionError.value = ''
  actionOk.value = ''
  busy.value = true
  try {
    const copy: PolicyRuleView = JSON.parse(JSON.stringify(row))
    copy.name = `${copy.name}（副本）`
    await api.createPolicyRule(toWritePayload(copy, policy.value.rev))
    await load()
    actionOk.value = `已复制「${row.name}」到列表末尾`
  } catch (e: unknown) {
    actionError.value = errorMessage(e)
  } finally {
    busy.value = false
  }
}

async function moveRule(index: number, delta: -1 | 1): Promise<void> {
  if (!policy.value) return
  const target = index + delta
  if (target < 0 || target >= ruleRows.value.length) return
  const ids = ruleRows.value.map((r) => r.id)
  const tmp = ids[index]
  ids[index] = ids[target]
  ids[target] = tmp
  actionError.value = ''
  actionOk.value = ''
  busy.value = true
  try {
    await api.reorderPolicyRules(ids, policy.value.rev, actorName.value)
    await load()
    actionOk.value = `已${delta < 0 ? '上移' : '下移'}「${ruleRows.value[index].name}」`
  } catch (e: unknown) {
    actionError.value = errorMessage(e)
  } finally {
    busy.value = false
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
      <div v-if="canEdit" class="head-actions">
        <button class="btn btn-primary" type="button" @click="create">
          ＋ 新增规则
        </button>
      </div>
    </header>

    <p v-if="error" class="note note-danger" role="alert">{{ error }}</p>
    <div v-else-if="loading" class="note">加载中…</div>

    <template v-else>
      <div class="tabs" role="tablist" aria-label="权限策略视图">
        <button class="tab" :class="{ 'tab-active': tab === 'rules' }" type="button"
          role="tab" :aria-selected="tab === 'rules'" @click="tab = 'rules'">
          规则列表
        </button>
        <button class="tab" :class="{ 'tab-active': tab === 'matrix' }" type="button"
          role="tab" :aria-selected="tab === 'matrix'" @click="tab = 'matrix'">
          权限矩阵
        </button>
      </div>

      <PolicyMatrix v-if="tab === 'matrix'" />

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

      <p v-if="actionError" class="note note-danger" role="alert">{{ actionError }}</p>
      <p v-if="actionOk" class="note note-ok" role="status">{{ actionOk }}</p>

      <div class="toolbar-card">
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
          <option value="all">全部效果</option>
          <option value="allow">allow</option>
          <option value="deny">deny</option>
        </select>
        <select v-model="roleFilter" class="input kind-select" aria-label="按角色筛选"
          @change="retarget">
          <option value="all">全部角色</option>
          <option value="__all__">所有人（无角色限制）</option>
          <option v-for="r in roleOptions.filter((x) => x !== '__all__')" :key="r" :value="r">
            {{ r }}
          </option>
        </select>
        <select v-model="resourceKind" class="input kind-select" aria-label="按资源类型筛选"
          @change="retarget">
          <option value="all">全部资源</option>
          <option value="dataset">按表</option>
          <option value="metric">按指标</option>
        </select>
        <select v-model="sortBy" class="input kind-select" aria-label="排序依据"
          @change="retarget">
          <option value="order">按生效顺序</option>
          <option value="name">按规则名</option>
          <option value="effect">按效果</option>
          <option value="role">按角色</option>
        </select>
        <button class="btn btn-quiet btn-sm" type="button"
          :aria-label="sortOrder === 'asc' ? '切换为降序' : '切换为升序'"
          @click="sortOrder = sortOrder === 'asc' ? 'desc' : 'asc'">
          {{ sortOrder === 'asc' ? '↑ 升序' : '↓ 降序' }}
        </button>
        <span class="toolbar-count">
          {{ matchedRules.length }} / {{ allRules.length }}
        </span>
        <RouterLink v-if="canEdit" class="btn btn-quiet btn-sm toolbar-yaml" to="/policy/rules/yaml">
          编辑 YAML
        </RouterLink>
      </div>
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
                  <template v-if="canEdit">
                    <button class="btn btn-quiet btn-sm" type="button"
                      :disabled="busy || item.index === 0"
                      title="上移（更早匹配）"
                      @click="moveRule(item.index, -1)">
                      ↑
                    </button>
                    <button class="btn btn-quiet btn-sm" type="button"
                      :disabled="busy || item.index === allRules.length - 1"
                      title="下移（更晚匹配）"
                      @click="moveRule(item.index, 1)">
                      ↓
                    </button>
                    <button class="btn btn-quiet btn-sm" type="button" @click="edit(item.index)">
                      编辑
                    </button>
                    <button class="btn btn-quiet btn-sm" type="button"
                      :disabled="busy" title="复制为一条新规则" @click="copyRule(item.index)">
                      复制
                    </button>
                  </template>
                  <RouterLink v-else class="btn btn-quiet btn-sm" :to="`/policy/rules/${ruleRows[item.index]?.id ?? item.index}`">
                    查看
                  </RouterLink>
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
  margin-bottom: 0;
  border-bottom: none;
  padding: 12px 14px;
}

.toolbar-card {
  margin-bottom: var(--space-3);
}

.search-input { flex: 1 1 220px; min-width: 0; height: 38px; }
.kind-select { flex: none; width: 128px; height: 38px; }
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
.col-actions { width: 12rem; text-align: right; white-space: nowrap; }
.col-actions .btn + .btn { margin-left: 2px; }

.rule-name-cell { font-weight: 600; }
.dim { color: var(--ink-soft); }
.small { font-size: var(--text-xs); }

.rule-name-cell + .tag { margin-left: var(--space-2); }

/* 手机卡片模式：首列是序号 #，不应该被当成卡片标题。隐藏它，
   把规则名那一列当标题（与其它列表页的首列当标题一致）。 */
@media (max-width: 640px) {
  .policy-table td.col-no {
    display: none;
  }

  .policy-table td:nth-child(2) {
    display: block;
    padding: 0.7rem 0.9rem 0.45rem;
    text-align: left;
    font-size: 0.9375rem;
  }

  .policy-table td:nth-child(2)::before {
    display: none;
  }
}
</style>
