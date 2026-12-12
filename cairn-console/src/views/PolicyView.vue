<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { api, type PolicyCheckResult, type PolicyDoc } from '../api/admin'
import { ApiError, errorMessage } from '../api/http'

/**
 * 权限策略：读、改、存、试算。
 *
 * ## 为什么这一页必须存在
 *
 * 权限是这个产品最核心的承诺（ADR-0007：默认拒绝）。此前它只能靠
 * 环境变量和手写代码配置 —— 也就是说，**默认拒绝变成了「谁都没配」**，
 * 于是所有人拿到的都是 FORBIDDEN。一个「为了安全而全拒」的系统，
 * 如果没有配置入口，实际结果是一个没人能用的系统。
 *
 * ## 为什么是「原文 + 试算」而不是纯表单
 *
 * 策略是规则集合，天然是嵌套结构。纯表单在「三条规则、两条带行级条件」
 * 这种规模上就要滚很久，而且没法复制粘贴。所以：
 *
 *   · 左边是原文（YAML），可编辑、可复制
 *   · 右边是解析结果（只读），用来确认「我写的到底是什么意思」
 *   · 下面是试算，用来确认「这条规则对这个人到底放不放行」
 *
 * 三块对应三个问题：怎么写的 / 解析成了什么 / 实际效果是什么。
 */

const loading = ref(false)
const loadError = ref('')

const policy = ref<PolicyDoc | null>(null)
const draft = ref('')
const by = ref('console')

const saving = ref(false)
const saveError = ref('')
const saveOk = ref('')

/** 本地解析状态：只用来提前告诉用户「这段现在存不进去」。 */
const dirty = computed(() => policy.value !== null && draft.value !== policy.value.doc)

const rev = computed(() => policy.value?.rev ?? 0)

/** 库里那份坏了。此时**任何查询都被拒** —— 必须显眼地说出来。 */
const broken = computed(() => Boolean(policy.value?.parseError))

/**
 * 服务是不是以 `--open` 跑着。
 *
 * 那种模式下查询侧全放行 —— 策略存了也不生效。界面必须说出来，
 * 否则用户配完策略去查询，发现还是能查全部，会以为策略有 bug。
 */
const notEnforced = computed(() => policy.value?.enforced === false)

/** 从未配置。同样是全拒，但原因不同（没人配 vs 配坏了）。 */
const unconfigured = computed(
  () => policy.value !== null && !policy.value.configured,
)

async function load(): Promise<void> {
  loading.value = true
  loadError.value = ''
  try {
    const p = await api.getPolicy()
    policy.value = p
    // 首次进入时把原文填进编辑器。**不要用 parseError 清空它** ——
    // 原文是修复的唯一线索
    draft.value = p.doc || ''
  } catch (e: unknown) {
    loadError.value = errorMessage(e)
  } finally {
    loading.value = false
  }
}

async function save(): Promise<void> {
  saveError.value = ''
  saveOk.value = ''
  if (!draft.value.trim()) {
    saveError.value = '策略文档不能为空。要「谁都看不到」，请写 default: deny 且不给任何 rules。'
    return
  }
  saving.value = true
  try {
    const res = await api.savePolicy(draft.value, rev.value, by.value.trim() || 'console')
    saveOk.value = res.enforced === false
      ? `已保存（第 ${res.rev} 版，${res.ruleCount} 条规则）。但服务以 --open 运行，查询侧仍全放行。`
      : `已保存（第 ${res.rev} 版，${res.ruleCount} 条规则）。查询侧已生效。`
    await load()
  } catch (e: unknown) {
    if (e instanceof ApiError && e.isConflict) {
      saveError.value = '有人先保存了别的版本。刷新页面看最新内容，再把你的改动合进去。'
    } else if (e instanceof ApiError && e.code === 'bad_policy') {
      // 解析错误的消息已经指到「规则「x」的 y 字段」，原样显示最有价值
      saveError.value = e.message
    } else {
      saveError.value = errorMessage(e)
    }
  } finally {
    saving.value = false
  }
}

/**
 * 空策略的起点。
 *
 * 给一个**能跑**的模板比给一个空编辑器好：用户看到结构就知道怎么写。
 * 但它默认不授权任何东西 —— 粘贴进去不会意外放行。
 */
const TEMPLATE = `# 权限策略。默认拒绝：没被规则放行的，一律看不到。
default: deny

rules:
  # 例：销售只能看本区域，且金额脱敏
  - name: 销售看本区域
    roles: [sales]
    dataset: orders
    effect: allow
    rows:
      - field: orders.region
        operator: EQ
        value: $attr.region
    mask: [orders.amount]

  # 例：财务能看全部
  - name: 财务看全部
    roles: [finance]
    dataset: orders
    effect: allow
`

function useTemplate(): void {
  draft.value = TEMPLATE
}

// ── 试算 ──
//
// 身份与资源都是可填可不填：只填身份能看「这个人有没有任何权限」，
// 填全了能看到行级条件被解析成什么。
const checkUser = ref('alice')
const checkRoles = ref('sales')
const checkAttrs = ref('region=east')
const checkModel = ref('')
const checkMetric = ref('')
const checkDataset = ref('')

const checking = ref(false)
const checkError = ref('')
const checkResult = ref<PolicyCheckResult | null>(null)

/** `k=v` 一行一个。空白行忽略。 */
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

function parseRoles(raw: string): string[] {
  return raw
    .split(/[,，\s]+/)
    .map((s) => s.trim())
    .filter(Boolean)
}

async function runCheck(): Promise<void> {
  checkError.value = ''
  checkResult.value = null
  checking.value = true
  try {
    checkResult.value = await api.checkPolicy({
      user: checkUser.value.trim() || 'anonymous',
      roles: parseRoles(checkRoles.value),
      attrs: parseAttrs(checkAttrs.value),
      model: checkModel.value.trim() || undefined,
      metric: checkMetric.value.trim() || undefined,
      dataset: checkDataset.value.trim() || undefined,
    })
  } catch (e: unknown) {
    checkError.value = errorMessage(e)
  } finally {
    checking.value = false
  }
}

/**
 * 判定结果的措辞。
 *
 * ALLOW 也要看行级作用域 —— 「能查」和「能查全部」是两回事，
 * 只显示一个绿色的 ALLOW 会让人以为这个人能看全部数据。
 */
const verdictTone = computed(() => {
  const r = checkResult.value
  if (!r) return ''
  const scope = r.rowScope?.kind
  if (r.datasetVerdict === 'DENY' || r.metricVerdict === 'DENY' || scope === 'DENIED') {
    return 'deny'
  }
  if (scope === 'RESTRICTED') return 'partial'
  return 'allow'
})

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
        <label class="field actor-inline">
          <span class="label">操作人</span>
          <input v-model="by" class="input" placeholder="你的名字" />
        </label>
        <button
          class="btn btn-primary"
          type="button"
          :disabled="saving || !dirty"
          :title="dirty ? '保存并立即生效' : '没有改动'"
          @click="save"
        >
          {{ saving ? '保存中…' : '保存并生效' }}
        </button>
      </div>
    </header>

    <p v-if="loadError" class="note note-danger" role="alert">{{ loadError }}</p>
    <div v-else-if="loading" class="note">加载中…</div>

    <template v-else>
      <!-- --open：策略存了也不生效。必须最先说，否则下面所有判断都是假的 -->
      <div v-if="notEnforced" class="banner banner-info">
        <strong>服务以 <code class="code-inline">--open</code> 运行，查询侧全放行。</strong>
        这里的策略会保存，但<strong>不会生效</strong>；试算结果也只是「如果生效会怎样」。
        去掉 <code class="code-inline">--open</code> 重启后才会真正拦截。
      </div>

      <!-- 两种「全拒」必须分开说：没配 vs 配坏了。修法完全不同。 -->
      <div v-if="unconfigured" class="banner banner-warn">
        <strong>还没有配置策略。</strong>
        当前<strong>所有查询都会被拒绝</strong>。从下面的模板开始，或在左侧直接写。
      </div>
      <div v-else-if="broken" class="banner banner-danger">
        <strong>库里的策略解析失败，查询侧已回退到「全拒」。</strong>
        原因：<code class="code-inline">{{ policy?.parseError }}</code>。
        原文仍在下面 —— 修好再保存。
      </div>

      <!-- 被挡住的规则：静默越权。放在最显眼的位置，且**不阻止保存** ——
           它已经存进库了，藏起来只会让人继续以为脱敏生效了。 -->
      <div v-if="policy?.shadowedRules?.length" class="banner banner-warn">
        <strong>有 {{ policy.shadowedRules.length }} 条规则永远不会生效。</strong>
        规则按顺序匹配、第一条命中即生效，所以这些规则被前面的规则完全挡住了：
        <ul class="shadow-list">
          <li v-for="n in policy.shadowedRules" :key="n" class="mono">{{ n }}</li>
        </ul>
        把它们的 <code class="code-inline">rows</code> / <code class="code-inline">mask</code>
        合进前一条，或者收紧前一条的角色范围。
      </div>

      <p v-if="saveError" class="note note-danger" role="alert">{{ saveError }}</p>
      <p v-if="saveOk" class="note note-ok" role="status">{{ saveOk }}</p>

      <div class="policy-layout">
        <!-- 左：原文 -->
        <div class="panel editor-panel">
          <div class="panel-head">
            <h2 class="panel-title">策略原文</h2>
            <span class="panel-sub">
              YAML 或 JSON · 第 {{ rev }} 版
              <template v-if="policy?.updatedBy"> · 最后改动 {{ policy.updatedBy }}</template>
            </span>
            <button
              v-if="unconfigured || !draft.trim()"
              class="btn btn-quiet btn-sm"
              type="button"
              @click="useTemplate"
            >
              填入模板
            </button>
          </div>
          <textarea
            v-model="draft"
            class="editor"
            spellcheck="false"
            aria-label="策略文档原文"
            placeholder="default: deny&#10;rules: []"
          />
          <p class="field-note">
            规则按<strong>顺序</strong>匹配，第一条命中的生效。行级条件里的
            <code class="code-inline">$attr.region</code> 从调用方身份里取 ——
            <strong>取不到就拒绝</strong>，不会退化成「看全部」。
          </p>
        </div>

        <!-- 右：解析结果 + 试算 -->
        <div class="side-col">
          <div class="panel">
            <div class="panel-head">
              <h2 class="panel-title">解析结果</h2>
              <span v-if="policy?.parsed" class="tag">
                default: {{ policy.parsed.default }}
              </span>
            </div>

            <p v-if="!policy?.parsed" class="field-note">
              还没有可解析的策略。
            </p>
            <template v-else>
              <p v-if="policy.parsed.rules.length === 0" class="field-note">
                没有任何规则 —— 所有人都会被拒绝。
              </p>
              <ul v-else class="rule-list">
                <li v-for="(r, i) in policy.parsed.rules" :key="r.name" class="rule">
                  <div class="rule-head">
                    <span class="rule-no mono">{{ i + 1 }}</span>
                    <span class="rule-name">{{ r.name }}</span>
                    <span
                      class="tag"
                      :class="r.effect === 'allow' ? 'tag-published' : 'tag-danger'"
                    >
                      {{ r.effect }}
                    </span>
                  </div>
                  <div class="rule-meta">
                    <span class="rule-k">角色</span>
                    <span class="mono">{{ r.roles.length ? r.roles.join(', ') : '所有人' }}</span>
                  </div>
                  <div v-if="r.metric" class="rule-meta">
                    <span class="rule-k">指标</span>
                    <span class="mono">{{ r.metric }}</span>
                  </div>
                  <div v-if="r.dataset" class="rule-meta">
                    <span class="rule-k">表</span>
                    <span class="mono">{{ r.dataset }}</span>
                  </div>
                  <div v-if="r.rows?.length" class="rule-meta">
                    <span class="rule-k">行级</span>
                    <span class="mono">
                      {{ r.rows.map((x) => `${x.field} ${x.operator} ${x.value}`).join(' AND ') }}
                    </span>
                  </div>
                  <div v-if="r.mask?.length" class="rule-meta">
                    <span class="rule-k">脱敏</span>
                    <span class="mono">{{ r.mask.join(', ') }}</span>
                  </div>
                </li>
              </ul>
            </template>
          </div>

          <!-- 试算 -->
          <div class="panel">
            <div class="panel-head">
              <h2 class="panel-title">试算</h2>
              <span class="panel-sub">不执行查询，只跑权限判定</span>
            </div>

            <div class="check-form">
              <label class="field">
                <span class="label">用户</span>
                <input v-model="checkUser" class="input mono" placeholder="alice" />
              </label>
              <label class="field">
                <span class="label">角色（逗号分隔）</span>
                <input v-model="checkRoles" class="input mono" placeholder="sales, analyst" />
              </label>
              <label class="field span-2">
                <span class="label">属性（一行一个 k=v）</span>
                <textarea
                  v-model="checkAttrs"
                  class="input mono"
                  rows="2"
                  spellcheck="false"
                  placeholder="region=east"
                />
              </label>
              <label class="field">
                <span class="label">模型</span>
                <input v-model="checkModel" class="input mono" placeholder="retail" />
              </label>
              <label class="field">
                <span class="label">表</span>
                <input v-model="checkDataset" class="input mono" placeholder="orders" />
              </label>
              <label class="field">
                <span class="label">指标</span>
                <input v-model="checkMetric" class="input mono" placeholder="revenue" />
              </label>
              <div class="check-actions">
                <button class="btn btn-quiet" type="button" :disabled="checking" @click="runCheck">
                  {{ checking ? '试算中…' : '试算' }}
                </button>
              </div>
            </div>

            <p v-if="checkError" class="note note-danger" role="alert">{{ checkError }}</p>

            <div v-if="checkResult" class="check-result" :class="`tone-${verdictTone}`">
              <p v-if="checkResult.enforced === false" class="field-note">
                以下是<strong>假设策略生效</strong>的判定；服务当前以 --open 运行，实际不拦。
              </p>
              <div v-if="checkResult.note" class="note">{{ checkResult.note }}</div>
              <template v-else>
                <div v-if="checkResult.metricVerdict" class="verdict-row">
                  <span class="verdict-k">指标 {{ checkResult.metric }}</span>
                  <span class="verdict-v" :class="checkResult.metricVerdict === 'ALLOW' ? 'ok' : 'no'">
                    {{ checkResult.metricVerdict }}
                  </span>
                  <span class="verdict-why">{{ checkResult.metricExplain }}</span>
                </div>
                <div v-if="checkResult.datasetVerdict" class="verdict-row">
                  <span class="verdict-k">表 {{ checkResult.dataset }}</span>
                  <span class="verdict-v" :class="checkResult.datasetVerdict === 'ALLOW' ? 'ok' : 'no'">
                    {{ checkResult.datasetVerdict }}
                  </span>
                  <span class="verdict-why">{{ checkResult.datasetExplain }}</span>
                </div>

                <div v-if="checkResult.rowScope" class="scope">
                  <span class="rule-k">行级作用域</span>
                  <span
                    class="tag"
                    :class="{
                      'tag-published': checkResult.rowScope.kind === 'UNRESTRICTED',
                      'tag-warn': checkResult.rowScope.kind === 'RESTRICTED',
                      'tag-danger': checkResult.rowScope.kind === 'DENIED',
                    }"
                  >
                    {{ checkResult.rowScope.kind }}
                  </span>
                  <ul v-if="checkResult.rowScope.filters?.length" class="scope-filters">
                    <li v-for="f in checkResult.rowScope.filters" :key="f.field" class="mono">
                      {{ f.field }} {{ f.operator }} {{ f.value }}
                    </li>
                  </ul>
                  <p v-if="checkResult.rowScope.why" class="field-note">
                    {{ checkResult.rowScope.why }}
                  </p>
                </div>

                <!-- 行级条件引用了不存在的字段：真查会 POLICY_MISCONFIGURED -->
                <div v-if="checkResult.badRowFields?.length" class="banner banner-danger">
                  <strong>行级条件引用了模型里不存在的字段。</strong>
                  这样真去查询会报 <code class="code-inline">POLICY_MISCONFIGURED</code>：
                  <ul class="shadow-list">
                    <li v-for="f in checkResult.badRowFields" :key="f" class="mono">{{ f }}</li>
                  </ul>
                </div>

                <!-- 脱敏列。ALLOW 不等于「看到原值」—— 不显示的话，
                     用户会拿一个被遮的金额去对账，然后以为数据错了。 -->
                <div v-if="checkResult.maskedFields" class="scope">
                  <span class="rule-k">脱敏列</span>
                  <span v-if="checkResult.maskedFields.length === 0" class="field-note">
                    无（能看到原值）
                  </span>
                  <template v-else>
                    <span class="tag tag-warn">
                      {{ checkResult.maskedFields.length }} 列
                    </span>
                    <ul class="scope-filters">
                      <li v-for="f in checkResult.maskedFields" :key="f" class="mono">
                        {{ f }}
                      </li>
                    </ul>
                  </template>
                </div>
              </template>
            </div>
          </div>
        </div>
      </div>
    </template>
  </section>
</template>

<style scoped>
.actor-inline {
  width: 150px;
}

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

.banner-warn {
  background: var(--warn-soft);
  color: var(--warn-ink);
}

.banner-danger {
  background: var(--danger-soft);
  color: var(--danger-ink);
}

.shadow-list {
  flex-basis: 100%;
  margin: 4px 0 0;
  padding-left: 1.2em;
  font-size: var(--text-xs);
}

.banner-info {
  background: var(--accent-soft);
  color: var(--accent-ink);
}

.banner code {
  font-family: var(--font-mono);
}

/* 左宽右窄：原文是主工作面，右侧是辅助 */
.policy-layout {
  display: grid;
  grid-template-columns: minmax(0, 1.15fr) minmax(0, 1fr);
  gap: var(--space-4);
  align-items: start;
}

@media (max-width: 1080px) {
  .policy-layout {
    grid-template-columns: minmax(0, 1fr);
  }
}

.side-col {
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
  min-width: 0;
}

.editor-panel {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}

.panel-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
}

.panel-head .panel-title {
  margin: 0;
}

.panel-head .btn {
  margin-left: auto;
}

.editor-panel .editor {
  min-height: 420px;
}

/* ── 规则列表 ── */
.rule-list {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  margin: var(--space-2) 0 0;
  padding: 0;
  list-style: none;
}

.rule {
  padding: var(--space-3);
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--surface-sunk);
}

.rule-head {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  margin-bottom: var(--space-2);
}

.rule-no {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex: none;
  width: 20px;
  height: 20px;
  border-radius: 6px;
  background: var(--surface);
  border: 1px solid var(--line);
  font-size: 0.6875rem;
  color: var(--ink-faint);
}

.rule-name {
  flex: 1;
  min-width: 0;
  font-size: var(--text-sm);
  font-weight: 600;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.rule-meta {
  display: flex;
  gap: var(--space-2);
  font-size: var(--text-xs);
  line-height: 1.7;
}

.rule-k {
  flex: none;
  width: 3.4em;
  color: var(--ink-faint);
}

.rule-meta .mono {
  color: var(--ink-soft);
  word-break: break-word;
}

/* ── 试算表单 ── */
.check-form {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: var(--space-3);
}

.check-form .span-2 {
  grid-column: 1 / -1;
}

.check-actions {
  grid-column: 1 / -1;
  display: flex;
  justify-content: flex-end;
}

.check-form textarea.input {
  min-height: 60px;
  resize: vertical;
}

/* ── 试算结果 ── */
.check-result {
  margin-top: var(--space-3);
  padding: var(--space-3);
  border-radius: var(--radius);
  border: 1px solid var(--line);
  background: var(--surface-sunk);
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
}

.check-result.tone-allow {
  border-color: var(--ok);
}

.check-result.tone-partial {
  border-color: var(--warn);
}

.check-result.tone-deny {
  border-color: var(--danger);
}

.verdict-row {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: var(--space-2);
  font-size: var(--text-sm);
}

.verdict-k {
  font-weight: 600;
}

.verdict-v {
  font-family: var(--font-mono);
  font-size: var(--text-xs);
  font-weight: 600;
  padding: 1px 7px;
  border-radius: 6px;
}

.verdict-v.ok {
  background: var(--ok-soft);
  color: var(--ok-ink);
}

.verdict-v.no {
  background: var(--danger-soft);
  color: var(--danger-ink);
}

.verdict-why {
  flex: 1 1 100%;
  font-size: var(--text-xs);
  color: var(--ink-soft);
}

.scope {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
  font-size: var(--text-sm);
}

.scope-filters {
  flex: 1 1 100%;
  margin: 0;
  padding-left: 1.1em;
  font-size: var(--text-xs);
  color: var(--ink-soft);
}
</style>
