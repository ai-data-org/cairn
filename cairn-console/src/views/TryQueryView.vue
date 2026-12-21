<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { api, type ModelSummary, type TryResult } from '../api/admin'
import { errorMessage } from '../api/http'
import { currentIdentity, isIamEnabled } from '../composables/useSession'

/**
 * 试查：用指定身份跑一次真实查询。
 *
 * ## 这一页为什么必须存在
 *
 * 配模型时最常问的两个问题是「这个查询能跑吗」与「销售能不能跑这个」。
 * 此前只能写 curl 打 `/query`，还得自己拼 `X-Cairn-*` 头 ——
 * 而配模型的人往往不是会写 curl 的人。
 *
 * ## 为什么它写审计
 *
 * 它**转发到查询服务**，走真实链路（权限 → 规划 → 执行 → 审计）。
 * 所以试查读的是真数据，也留下了真实的审计痕迹。这是刻意的：
 * 一个能绕开审计的试查入口，就是一个能绕开审计的数据出口。
 *
 * ## 为什么结果原样显示
 *
 * 试查的价值在于它**就是**真实结果。所以 SQL、参数、被拒原因、
 * 返回行都原样给出，不做美化。用户看到什么，业务方就会看到什么。
 */

const route = useRoute()

const models = ref<ModelSummary[]>([])
const loadError = ref('')

// ── 身份 ──
const user = ref('alice')
const roles = ref('sales')
const attrs = ref('region=华东')

/**
 * IAM 模式下身份由服务端会话决定：隐藏手填输入框，只展示当前登录身份，
 * 且请求体里的 user/roles/attrs 会被服务端忽略。
 */
const iamMode = computed(() => isIamEnabled.value)
const sessionUser = computed(() => currentIdentity.value)

// ── 查询 ──
const model = ref('')
const metrics = ref('')
const groupBy = ref('')
const limit = ref<number | ''>('')

/**
 * 筛选条件，一行一条 `field operator value`。
 *
 * 试查页此前没有筛选，而层级筛选（「技术体系下面所有部门」）恰好
 * 是**只有筛选能表达**的东西 —— 没有它，这个能力在界面上根本用不到。
 *
 * 格式与权限页的 `rows` 一致：看的人不用再学一套语法。
 * 层级筛选写成 `costs.dept_id IN_SUBTREE d2 @Dept` —— 末尾的 `@概念名`
 * 是「这是哪棵树的起点」，缺了它就只能筛一个值，那正是要避免的。
 */
const filters = ref('')

const running = ref(false)
const error = ref('')
const result = ref<TryResult | null>(null)

const publishedModels = computed(() => models.value.filter((m) => m.published))

/**
 * 选中模型有哪些指标。
 *
 * 不给的话用户得先去模型页抄名字再回来 —— 而这正是试查要省掉的那一步。
 * 从已发布版本的结构化接口拿（它已经存在，见 modelStructure）。
 */
const modelMetrics = ref<Record<string, string[]>>({})
const selectedMetrics = computed(() => modelMetrics.value[model.value] ?? [])

async function loadModelMetrics(name: string): Promise<void> {
  if (!name || modelMetrics.value[name]) {
    return
  }
  const summary = models.value.find((m) => m.name === name)
  if (!summary?.publishedVersionId) {
    return
  }
  try {
    const s = await api.modelStructure(summary.publishedVersionId)
    // 指标有两层：顶层指标 + 每张表上的指标。**两层都要** ——
    // retail 的 revenue 挂在 orders 表上，只看顶层会漏掉它，
    // 而用户会以为「这个模型没有指标」。
    const names = [
      ...s.metrics.map((m) => m.name),
      ...s.datasets.flatMap((d) => (d.metrics ?? []).map((m) => m.name)),
    ]
    modelMetrics.value = {
      ...modelMetrics.value,
      [name]: [...new Set(names)].sort(),
    }
  } catch {
    // 拿不到就不提示 —— 这是辅助信息，不该让试查页报错
  }
}

watch(model, (name) => void loadModelMetrics(name))

async function loadModels(): Promise<void> {
  try {
    models.value = (await api.listModels()).models
    // 默认选中：URL 里指定的模型，否则第一个已发布的。
    //
    // 从模型详情页跳过来时会带 ?model=xxx —— 用户在那个页面上
    // 想试的显然是那个模型，不是字母序第一个。
    const fromQuery = route.query.model
    if (typeof fromQuery === 'string'
        && publishedModels.value.some((m) => m.name === fromQuery)) {
      model.value = fromQuery
      return
    }
    const first = publishedModels.value[0]
    if (first && !model.value) {
      model.value = first.name
    }
    void loadModelMetrics(model.value)
  } catch (e: unknown) {
    loadError.value = errorMessage(e)
  }
}

/** `k=v` 一行一个。与权限试算同一个格式 —— 两处输入不该有两套规则。 */
function parseAttrs(raw: string): Record<string, string> {
  const out: Record<string, string> = {}
  for (const line of raw.split('\n')) {
    const t = line.trim()
    if (!t) continue
    const i = t.indexOf('=')
    if (i <= 0) continue
    out[t.slice(0, i).trim()] = t.slice(i + 1).trim()
  }
  return out
}

function splitList(raw: string): string[] {
  return raw
    .split(/[,，\s]+/)
    .map((s) => s.trim())
    .filter(Boolean)
}

/**
 * 解析一行筛选。
 *
 * 刻意只支持空格分隔的三段/四段 —— 一个带空格的文本值在试查里很少见，
 * 而为了它引入引号规则会让这行输入变得比 SQL 还难写。
 * 真需要时用 IN + 列表，或者去写正式查询。
 */
function parseFilterLine(line: string): Record<string, unknown> | null {
  const parts = line.trim().split(/\s+/)
  if (parts.length < 3) return null
  const [field, opRaw, value, concept] = parts
  const operator = opRaw.toUpperCase()
  const hierarchy = operator === 'IN_SUBTREE' || operator === 'IN_ANCESTORS'
  const f: Record<string, unknown> = { field, operator, value }
  if (hierarchy) {
    // `@Dept` 里的 @ 只是视觉分隔 —— 传上去的是概念名本身
    f.hierarchyConcept = concept?.replace(/^@/, '')
  }
  return f
}

async function run(): Promise<void> {
  error.value = ''
  if (!model.value) {
    error.value = '先选一个模型。'
    return
  }
  if (splitList(metrics.value).length === 0) {
    error.value = '至少填一个指标 —— 这个接口不接受任意 SQL（ADR-0008）。'
    return
  }

  const query: Record<string, unknown> = {
    model: model.value,
    metrics: splitList(metrics.value),
  }
  const by = splitList(groupBy.value)
  if (by.length > 0) {
    query.groupBy = by
  }
  if (limit.value !== '' && Number(limit.value) > 0) {
    query.limit = Number(limit.value)
  }
  const parsed = filters.value
    .split('\n')
    .map((l) => l.trim())
    .filter(Boolean)
  if (parsed.length > 0) {
    const list: Array<Record<string, unknown>> = []
    for (const line of parsed) {
      const f = parseFilterLine(line)
      if (!f) {
        error.value = `这一行筛选看不懂：${line}。写成「字段 操作符 值」，`
          + `层级筛选再加末尾的 @概念名，如 costs.dept_id IN_SUBTREE d2 @Dept`
        return
      }
      if ((f.operator === 'IN_SUBTREE' || f.operator === 'IN_ANCESTORS')
          && !f.hierarchyConcept) {
        error.value = `层级筛选要说清是哪棵树的起点：${line}。`
          + `末尾补上 @概念名，如 costs.dept_id IN_SUBTREE d2 @Dept`
        return
      }
      list.push(f)
    }
    query.filters = list
  }

  // 到这里输入才算合法。清空上一次的结果要放在这之后 ——
  // 校验没通过就把右边清成占位文案，用户的观感是「刚才那个结果被弄丢了」，
  // 而真正的原因（某一行筛选写错）挤在左侧表单底下，很容易看漏。
  result.value = null
  running.value = true
  try {
    result.value = await api.tryQuery({
      user: iamMode.value
        ? (sessionUser.value?.username ?? '')
        : (user.value.trim() || 'anonymous'),
      roles: iamMode.value
        ? [...(sessionUser.value?.roles ?? [])]
        : splitList(roles.value),
      attrs: iamMode.value ? {} : parseAttrs(attrs.value),
      query,
    })
  } catch (e: unknown) {
    error.value = errorMessage(e)
  } finally {
    running.value = false
  }
}

/**
 * 结果的定性。
 *
 * `executed` 是成功；`rejected` 不是错误，是一个**正确的答案** ——
 * 引擎拒绝了它证明不了的查询。界面不能把两者都涂成红色。
 */
const tone = computed(() => {
  const s = result.value?.result?.status
  if (s === 'executed') return 'ok'
  if (s === 'rejected') return 'warn'
  if (result.value?.status === 'unavailable') return 'muted'
  return 'danger'
})

const sqlOpen = ref(true)
watch(result, () => {
  sqlOpen.value = true
})

/**
 * 「谁来修」的人话。
 *
 * 不认识的取值原样显示 —— 未知枚举不该被静默替换成某个已知标签，
 * 那会让新版本服务端的语义在旧界面里被说错。
 */
function fixableLabel(kind: string): string {
  switch (kind) {
    case 'AGENT':
      return '改查询就能过 —— 换个别名、加个分组列、分开查'
    case 'MODEL_AUTHOR':
      return '要改模型配置 —— 查询怎么改都不会变'
    case 'ADMIN':
      return '要找管理员 —— 权限或数据库能力的问题'
    default:
      return kind
  }
}

/** 单元格渲染。null 显示成 —，数字原样。 */
function cell(v: unknown): string {
  if (v === null || v === undefined) return '—'
  return String(v)
}

onMounted(loadModels)
</script>

<template>
  <section>
    <header class="page-head">
      <div>
        <h1 class="page-title">试查</h1>
        <p class="sub">
          用<strong>指定身份</strong>跑一次真实查询。它转发到查询服务，走完整链路
          （权限 → 规划 → 执行 → 审计）—— 所以你看到的结果就是业务方会看到的，
          这次查询也会<strong>留下审计记录</strong>。
        </p>
      </div>
    </header>

    <p v-if="loadError" class="note note-danger" role="alert">{{ loadError }}</p>

    <div class="try-layout">
      <!-- 左：身份 + 查询 -->
      <div class="panel">
        <h2 class="panel-title">以谁的身份</h2>
        <div v-if="iamMode" class="form">
          <div class="note note-ok" v-if="sessionUser">
            当前登录身份：<strong>{{ sessionUser.displayName || sessionUser.username }}</strong>
            <span class="mono">（{{ sessionUser.username }}）</span>
            <template v-if="sessionUser.roles.length">
              · 角色 <span class="mono">{{ sessionUser.roles.join(', ') }}</span>
            </template>
            <template v-if="sessionUser.orgCodePath">
              · 组织 <span class="mono">{{ sessionUser.orgCodePath }}</span>
            </template>
          </div>
          <p class="field-note">
            IAM 认证已启用：试查强制使用当前登录身份，不能手动填写 user / roles / attrs。
          </p>
        </div>
        <div v-else class="form">
          <div class="two-col">
            <label class="field">
              <span class="label">用户</span>
              <input v-model="user" class="input mono" placeholder="alice" />
            </label>
            <label class="field">
              <span class="label">角色（逗号分隔）</span>
              <input v-model="roles" class="input mono" placeholder="sales, analyst" />
            </label>
          </div>
          <label class="field">
            <span class="label">属性（一行一个 k=v）</span>
            <textarea v-model="attrs" class="input mono" rows="2" spellcheck="false"
              placeholder="region=华东" />
            <span class="field-note">
              行级条件里的 <code class="code-inline">$attr.region</code>
              就是从这里取的。取不到会被拒绝，不会退化成「看全部」。
            </span>
          </label>
        </div>

        <h2 class="panel-title panel-title-gap">查什么</h2>
        <div class="form">
          <label class="field">
            <span class="label">模型</span>
            <select v-model="model" class="input">
              <option v-for="m in publishedModels" :key="m.id" :value="m.name">
                {{ m.name }}（v{{ m.publishedVersion }}）
              </option>
            </select>
            <span v-if="publishedModels.length === 0" class="field-note">
              没有已发布的模型 —— 先去「模型」页发布一个。
            </span>
          </label>
          <label class="field">
            <span class="label">指标（逗号分隔）</span>
            <!-- placeholder 跟着模型走：finance 只有 booked_revenue，
                 写死 "revenue" 会让人照着输入一个不存在的指标。 -->
            <input
              v-model="metrics"
              class="input mono"
              :placeholder="selectedMetrics.includes('revenue')
                ? 'revenue'
                : (selectedMetrics[0] ?? 'revenue')"
            />
            <span v-if="selectedMetrics.length" class="field-note">
              这个模型的指标：{{ selectedMetrics.join('、') }}
            </span>
          </label>
          <label class="field">
            <span class="label">维度（可选，逗号分隔）</span>
            <input v-model="groupBy" class="input mono" placeholder="customers.region" />
          </label>
          <label class="field">
            <span class="label">筛选（可选，一行一条）</span>
            <textarea v-model="filters" class="input mono" rows="2" spellcheck="false"
              placeholder="customers.region EQ 华东" />
            <span class="field-note">
              「字段 操作符 值」。层级筛选用
              <code class="code-inline">IN_SUBTREE</code> /
              <code class="code-inline">IN_ANCESTORS</code>，末尾加
              <code class="code-inline">@概念名</code>：
              <code class="code-inline">costs.dept_id IN_SUBTREE d2 @Dept</code>。
              展开方式是递归查询，还是查预先展开好的闭包表，由模型里那条层级关系
              怎么声明决定 —— 看结果里的「实际执行的 SQL」就知道走的是哪种。</span>
          </label>
          <label class="field limit-field">
            <span class="label">行数上限（可选）</span>
            <input v-model.number="limit" class="input mono" type="number" min="1"
              placeholder="默认" />
          </label>
          <p class="field-note">
            只接受指标 + 维度 + 筛选。<strong>没有任意 SQL 入口</strong> ——
            留一个旁路会让基数判定与行级权限同时失效（ADR-0008）。
          </p>
        </div>

        <p v-if="error" class="note note-danger" role="alert">{{ error }}</p>

        <div class="try-actions">
          <button class="btn btn-primary" type="button" :disabled="running" @click="run">
            {{ running ? '执行中…' : '试查' }}
          </button>
        </div>
      </div>

      <!-- 右：结果 -->
      <div class="result-col">
        <div v-if="!result" class="note result-placeholder">
          执行一次试查，这里会显示：实际 SQL、绑定参数、返回的行，
          或者被拒绝的原因与替代方案。
        </div>

        <template v-else>
          <!-- 配置台没连上查询服务 -->
          <div v-if="result.status === 'unavailable'" class="note note-warn">
            {{ result.message }}
          </div>

          <template v-else>
            <div class="result-head" :class="`tone-${tone}`">
              <span class="tag" :class="{
                'tag-published': tone === 'ok',
                'tag-warn': tone === 'warn',
                'tag-danger': tone === 'danger',
              }">
                {{ result.result?.status || 'unknown' }}
              </span>
              <span class="result-meta mono">
                以 {{ result.asUser }}
                <template v-if="result.asRoles?.length">
                  （{{ result.asRoles.join(',') }}）
                </template>
                的身份 · HTTP {{ result.httpStatus }}
              </span>
            </div>

            <!-- 被拒 -->
            <div v-if="result.result?.status === 'rejected'" class="note note-warn">
              <p>
                <strong>{{ result.result.reason }}</strong>
                <span v-if="result.result.explain" class="reject-explain">
                  —— {{ result.result.explain }}
                </span>
              </p>
              <ul v-if="result.result.diagnostics?.length" class="diag-list">
                <li v-for="d in result.result.diagnostics" :key="d.message">
                  {{ d.message }}
                </li>
              </ul>
              <!--
                谁来修。三种拒绝的下一步完全不同：改查询自己能过、
                要模型作者补配置、要找管理员。不显示这一栏，用户只会
                对着同一个红色反复改查询 —— 而 Nope 这种根本改不出来。
              -->
              <p v-if="result.result.fixableBy" class="reject-owner">
                <span class="reject-owner-k">谁来修</span>
                <span>{{ fixableLabel(result.result.fixableBy) }}</span>
              </p>
              <p class="field-note reject-footnote">
                被拒不是错误 —— 是引擎拒绝了一个它证明不了正确的查询。
                这正是这个系统的承诺。
              </p>
            </div>

            <template v-else-if="result.result?.status === 'executed'">
              <div class="panel">
                <div class="panel-head">
                  <h2 class="panel-title">实际执行的 SQL</h2>
                  <span class="panel-sub mono">{{ result.result.elapsedMs }}ms</span>
                  <button class="btn btn-quiet btn-sm" type="button"
                    @click="sqlOpen = !sqlOpen">
                    {{ sqlOpen ? '收起' : '展开' }}
                  </button>
                </div>
                <pre v-if="sqlOpen" class="code-block">{{ result.result.sql }}</pre>
                <p v-if="result.result.params?.length" class="field-note">
                  绑定参数：<code class="code-inline mono">{{
                    JSON.stringify(result.result.params)
                  }}</code>
                </p>
                <p v-if="result.result.notes?.length" class="field-note">
                  {{ result.result.notes.join(' · ') }}
                </p>
              </div>

              <div class="panel">
                <div class="panel-head">
                  <h2 class="panel-title">返回数据</h2>
                  <span class="panel-sub">
                    {{ result.result.rows?.length ?? 0 }} 行
                    <template v-if="result.result.truncated">
                      · <strong>已截断</strong>
                    </template>
                  </span>
                </div>

                <p v-if="result.result.truncated" class="note note-warn">
                  结果被行数上限截断。<strong>这不是全部数据</strong> ——
                  要全量请调高上限或加筛选条件。
                </p>

                <div v-if="(result.result.rows?.length ?? 0) === 0" class="note">
                  查询成功，但没有匹配的行。
                </div>

                <!--
                  `data-rows` 关掉卡片模式的「首列当标题、末列当操作」规则：
                  这张表的列是查询结果，名字与数量都不固定 —— 没有哪一列
                  天然是标题，也没有操作列。手机上每一格都要带上列名，
                  否则只剩「华东」「1620」两行数字，读不出哪列是哪列。
                -->
                <div v-else class="table-wrap">
                  <table class="data data-rows">
                    <thead>
                      <tr>
                        <th v-for="c in result.result.columns" :key="c" class="mono">{{ c }}</th>
                      </tr>
                    </thead>
                    <tbody>
                      <tr v-for="(row, i) in result.result.rows" :key="i">
                        <td
                          v-for="(v, j) in row"
                          :key="j"
                          class="mono"
                          :data-label="result.result.columns?.[j]"
                        >{{ cell(v) }}</td>
                      </tr>
                    </tbody>
                  </table>
                </div>
              </div>

              <!--
                证据包：这个数字凭什么对（ADR-0031）。
                每条判定都是编译期真跑过的，detail 是它的依据。
                没有这一栏，用户拿到数字只能选择信或不信。
              -->
              <div v-if="result.result.evidence" class="panel">
                <div class="panel-head">
                  <h2 class="panel-title">这个数字凭什么对</h2>
                  <span class="panel-sub mono">
                    {{ result.result.evidence.checks.filter(c => c.ok).length }}
                    / {{ result.result.evidence.checks.length }} 条成立
                  </span>
                </div>

                <!-- 行级收窄必须最先说：用户以为看的是全量，那是最容易误解的一处 -->
                <p
                  v-if="result.result.evidence.rowScopes.some(s => s.limited)"
                  class="note note-warn evidence-scope"
                >
                  <strong>你看到的是子集，不是全量。</strong>
                  这些表被权限收窄过：
                  <span
                    v-for="s in result.result.evidence.rowScopes.filter(x => x.limited)"
                    :key="s.dataset"
                    class="scope-item"
                  >
                    <code class="code-inline mono">{{ s.dataset }}</code>
                    <template v-if="s.filters?.length">
                      （{{ s.filters.join(' 且 ') }}）
                    </template>
                  </span>
                </p>

                <ul class="checks">
                  <li
                    v-for="c in result.result.evidence.checks"
                    :key="c.name"
                    class="check"
                    :class="{ 'check-bad': !c.ok }"
                  >
                    <span class="check-mark" :class="{ bad: !c.ok }" aria-hidden="true">
                      {{ c.ok ? '✓' : '✕' }}
                    </span>
                    <div class="check-body">
                      <div class="check-name mono">{{ c.name }}</div>
                      <div class="check-detail">{{ c.detail }}</div>
                    </div>
                  </li>
                </ul>

                <p
                  v-if="result.result.evidence.path.factDatasets.length"
                  class="field-note evidence-path"
                >
                  事实表：
                  <code
                    v-for="d in result.result.evidence.path.factDatasets"
                    :key="d"
                    class="code-inline mono"
                  >{{ d }}</code>
                  <template v-if="result.result.evidence.aggregation.units > 1">
                    · {{ result.result.evidence.aggregation.units }} 个聚合单元
                    <template v-if="result.result.evidence.aggregation.aggregateLocality">
                      （分治聚合，各自先聚合再合并）
                    </template>
                  </template>
                </p>

                <!--
                  层级展开读了哪张树。这是最容易被忽略的一处：
                  树的内容不完整时查询不报错，只是数字偏小（ADR-0030）。
                  不显示它，用户会以为「只读了上面那几张事实表」。
                -->
                <div
                  v-if="result.result.evidence.hierarchies?.length"
                  class="evidence-hierarchy"
                >
                  <p class="hierarchy-k">这次还按层级展开过，读的是另一张树表：</p>
                  <p
                    v-for="h in result.result.evidence.hierarchies"
                    :key="h.concept + h.seed"
                    class="hierarchy-item"
                  >
                    <code class="code-inline mono">{{ h.concept }}</code>
                    {{ h.direction === 'ANCESTORS' ? '往上找祖先' : '往下找子树' }}
                    从 <code class="code-inline mono">{{ h.seed }}</code>
                    → 读 <code class="code-inline mono">{{ h.source }}</code>
                    <span class="hierarchy-how">
                      &nbsp;{{ h.viaClosure ? '— 闭包表，一次子查询' : '— 递归展开，逐层查这张表' }}
                    </span>
                  </p>
                  <p class="field-note">
                    树的内容不完整时<strong>不会报错</strong>，只会让数字偏小 ——
                    请确认这张树表是按你预期维护的。
                  </p>
                </div>
              </div>
            </template>

            <!-- 其它（500 / 400） -->
            <div v-else class="panel">
              <h2 class="panel-title">结果</h2>
              <pre class="code-block">{{ JSON.stringify(result.result, null, 2) }}</pre>
            </div>
          </template>
        </template>
      </div>
    </div>
  </section>
</template>

<style scoped>
.try-layout {
  display: grid;
  grid-template-columns: minmax(0, 360px) minmax(0, 1fr);
  gap: var(--space-4);
  align-items: start;
}

@media (max-width: 1000px) {
  .try-layout {
    grid-template-columns: minmax(0, 1fr);
  }
}

.panel-title-gap {
  margin-top: var(--space-5);
}

.limit-field {
  max-width: 160px;
}

.try-actions {
  display: flex;
  justify-content: flex-end;
  margin-top: var(--space-4);
  padding-top: var(--space-4);
  border-top: 1px solid var(--line);
}

.result-col {
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
  min-width: 0;
}

.result-placeholder {
  min-height: 140px;
  display: flex;
  align-items: center;
  justify-content: center;
  text-align: center;
  padding: var(--space-5);
  border-style: dashed;
  background: var(--surface);
  color: var(--ink-faint);
}

.result-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
  padding: var(--space-3) var(--space-4);
  border-radius: var(--radius);
  border: 1px solid var(--line);
  border-left-width: 3px;
  background: var(--surface);
  box-shadow: var(--shadow-xs);
}

.result-head.tone-ok {
  border-left-color: var(--ok);
}

.result-head.tone-warn {
  border-left-color: var(--warn);
}

.result-head.tone-danger {
  border-left-color: var(--danger);
}

.result-meta {
  font-size: var(--text-xs);
  color: var(--ink-soft);
}

.panel-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
  margin-bottom: var(--space-3);
}

.panel-head .panel-title {
  margin: 0;
}

.panel-head .btn {
  margin-left: auto;
}

.diag-list {
  margin: var(--space-2) 0;
  padding-left: 1.2em;
  font-size: var(--text-sm);
}

.panel .code-block {
  max-height: 320px;
  overflow: auto;
}

/* 「谁来修」单独一行，带标签 —— 它是这一块里唯一告诉用户「下一步」的东西，
   混在诊断列表里会被当成又一条错误信息。 */
.evidence-scope { margin-bottom: 12px; }
.scope-item { display: inline-block; margin-right: 8px; }

.checks { list-style: none; margin: 0; padding: 0; display: grid; gap: 2px; }
.check {
  display: grid;
  grid-template-columns: 20px minmax(0, 1fr);
  gap: 10px;
  padding: 10px 0;
  border-bottom: 1px solid var(--line);
}
.check:last-child { border-bottom: 0; }
.check-mark {
  font-size: 13px;
  line-height: 1.6;
  color: var(--ok, #1a7f4b);
  text-align: center;
}
.check-mark.bad { color: var(--danger, #b3261e); }
.check-name {
  font-size: 12px;
  letter-spacing: .02em;
  color: var(--ink-2);
}
.check-detail {
  margin-top: 3px;
  font-size: 13px;
  line-height: 1.55;
  color: var(--ink);
  overflow-wrap: anywhere;
}
.check-bad .check-detail { color: var(--danger, #b3261e); }
.evidence-path code { margin-right: 4px; }

.evidence-hierarchy {
  margin-top: 12px;
  padding: 12px 14px;
  border-left: 2px solid var(--warn, #b26a00);
  background: var(--warn-bg, rgba(178, 106, 0, .06));
  border-radius: 0 6px 6px 0;
}
.hierarchy-k { margin: 0 0 6px; font-size: 13px; font-weight: 600; }
.hierarchy-item {
  margin: 0 0 4px;
  font-size: 13px;
  line-height: 1.6;
  overflow-wrap: anywhere;
}
.hierarchy-how { color: var(--ink-2); }
.evidence-hierarchy .field-note { margin: 6px 0 0; }

.reject-owner {
  margin: var(--space-3) 0 var(--space-1);
  display: flex;
  gap: var(--space-2);
  align-items: baseline;
  font-size: var(--text-sm);
}

.reject-owner-k {
  flex: 0 0 auto;
  padding: 0 0.4em;
  border-radius: var(--radius-sm);
  background: var(--surface-sunk);
  color: var(--ink-soft);
}

.reject-explain {
  color: var(--ink-soft);
  font-weight: normal;
}

/* 与「谁来修」之间留一条分隔线：那是两个不同的问题（是什么 / 谁来改） */
.reject-footnote {
  margin-top: var(--space-2);
  padding-top: var(--space-2);
  border-top: 1px solid var(--line);
}
</style>
