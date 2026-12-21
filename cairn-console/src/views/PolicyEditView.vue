<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { api, type PolicyDoc, type PolicyRuleRow, type PolicyStructureInput } from '../api/admin'
import { ApiError, errorMessage } from '../api/http'
import { can, currentIdentity } from '../composables/useSession'
import { P } from '../permissions'
import RolePicker from '../components/RolePicker.vue'

/**
 * 权限策略 · 编辑一条规则（或整个 YAML）。
 *
 * 两种入口，同一个页面：
 *   /policy/rules/new     新增一条规则（追加到末尾）
 *   /policy/rules/{index} 改第 index 条规则
 *   /policy/rules/yaml    直接编辑原文（行级条件、脱敏列、注释）
 *
 * ## 为什么行级与脱敏只在 YAML 里改
 *
 * 它们要填字段名与取值表达式（`$attr.region`）。做成表单的话，
 * 要么得知道模型的字段清单（策略不属于任何模型），要么就是几个自由文本框 ——
 * 那和直接写 YAML 一样容易写错，却更难复制。所以表单只管结构明确的
 * 部分：名字、角色、表/指标、效果、顺序；其余在 YAML 里改。
 *
 * ## 保存路径
 *
 * 表单 → 服务端序列化成 YAML（`/policy/structure`）→ 写回原文 →
 * 用户确认后 `PUT /policy` 落库。和模型/本体一样：**表单不直接落库**，
 * 用户看到原文变了才算数。
 */

const props = defineProps<{ index: string }>()
const router = useRouter()

/** 没有编辑权限时只能查看（后端的 PUT/POST 同样会 403）。 */
const canEdit = computed(() => can(P.ACTION_POLICY_EDIT))
/** 操作人：IAM 登录时用登录用户名（服务端也强制），否则保持 console。 */
const actorName = computed(() => (currentIdentity.value?.username || 'console'))

const isYamlMode = computed(() => props.index === 'yaml')
const isNew = computed(() => props.index === 'new')
/** 路由参数：'new' / 'yaml' / 规则持久化 id。 */
const ruleId = computed(() => (isNew.value || isYamlMode.value ? -1 : Number(props.index)))

const loading = ref(false)
const error = ref('')

const policy = ref<PolicyDoc | null>(null)
/** 全部规则行（带 id/position）。 */
const rules = ref<PolicyRuleRow[]>([])
const fallback = ref<'allow' | 'deny'>('deny')
/** 原始文档。YAML 模式直接编辑它，表单模式写回它。 */
const doc = ref('')
const rev = ref(0)

const saving = ref(false)
const saveError = ref('')
const saveOk = ref('')
const busy = ref(false)

/** 编辑中的那一条。新增时是一条空规则。 */
const rule = ref<PolicyStructureInput['rules'][number]>({
  name: '',
  roles: [],
  effect: 'allow',
  dataset: '',
  metric: '',
})

const selfId = ref(-1)
const selfPosition = ref(0)

/** 表单里的角色列表（RolePicker 双向绑定；保存时直接作为 roles 提交）。 */
const ruleRoles = computed<string[]>({
  get: () => rule.value.roles ?? [],
  set: (v) => { rule.value.roles = v },
})

const isDraftForm = computed(() => !isYamlMode.value)

const currentPosition = computed(() => {
  const idx = rules.value.findIndex((r) => r.id === selfId.value)
  if (idx >= 0) return idx
  return ruleId.value
})

async function load(): Promise<void> {
  loading.value = true
  error.value = ''
  try {
    const p = await api.getPolicy()
    policy.value = p
    doc.value = p.doc || ''
    rev.value = p.rev
    const parsed = p.parsed
    fallback.value = parsed?.default ?? 'deny'
    const rows = p.rules ?? (parsed?.rules ?? []).map((r, i) => ({
      ...r,
      id: -(i + 1),
      position: (i + 1) * 1000,
    }))
    rules.value = rows.map((r) => ({
      ...r,
      roles: [...r.roles],
      metric: r.metric ?? undefined,
      dataset: r.dataset ?? undefined,
      rows: r.rows?.map((x) => ({ ...x })),
      mask: r.mask ? [...r.mask] : undefined,
    }))

    if (isNew.value) {
      rule.value = { name: '', roles: [], effect: 'allow', dataset: '', metric: '' }
    } else if (!isYamlMode.value) {
      const existing = rules.value.find((r) => r.id === ruleId.value)
      if (!existing) {
        error.value = `第 ${props.index} 条规则不存在 —— 可能已被别处删除。`
        return
      }
      // 编辑时用副本：取消/返回不该改动列表
      selfId.value = existing.id
      selfPosition.value = existing.position
      rule.value = {
        name: existing.name,
        roles: [...existing.roles],
        effect: existing.effect,
        metric: existing.metric ?? undefined,
        dataset: existing.dataset ?? undefined,
        rows: existing.rows?.map((x) => ({ ...x })),
        mask: existing.mask ? [...existing.mask] : undefined,
      }
    }
  } catch (e: unknown) {
    error.value = errorMessage(e)
  } finally {
    loading.value = false
  }
}

/**
 * 保存。
 *
 * 表单模式：调单条规则接口（拆表后每条规则独立增删改，不再重写整份 YAML）。
 * YAML 模式：整份文档走 `PUT /policy`（导入/全量替换）。
 */
async function save(): Promise<void> {
  if (!canEdit.value) return
  saveError.value = ''
  saveOk.value = ''
  if (!isYamlMode.value && !rule.value.name.trim()) {
    saveError.value = '规则名不能为空 —— 审计与界面要靠它说明「为什么放行/拒绝」。'
    return
  }
  saving.value = true
  try {
    if (isYamlMode.value) {
      const res = await api.savePolicy(doc.value, rev.value, actorName.value)
      saveOk.value = res.enforced === false
        ? `已保存（第 ${res.rev} 版，${res.ruleCount} 条规则）。服务以 --open 运行，查询侧仍全放行。`
        : `已保存（第 ${res.rev} 版，${res.ruleCount} 条规则）。查询侧已生效。`
      rev.value = res.rev
    } else {
      const payload = {
        name: rule.value.name.trim(),
        roles: [...(rule.value.roles ?? [])],
        effect: rule.value.effect,
        ...(rule.value.metric?.trim() ? { metric: rule.value.metric.trim() } : {}),
        ...(rule.value.dataset?.trim() ? { dataset: rule.value.dataset.trim() } : {}),
        ...(rule.value.rows?.length ? { rows: rule.value.rows } : {}),
        ...(rule.value.mask?.length ? { mask: rule.value.mask } : {}),
        rev: rev.value,
        by: actorName.value,
      }
      const res = isNew.value
        ? await api.createPolicyRule(payload)
        : await api.updatePolicyRule(selfId.value, payload)
      saveOk.value = `已保存（第 ${res.rev} 版，共 ${res.ruleCount} 条规则）。查询侧已生效。`
      rev.value = res.rev
    }
    setTimeout(() => { void router.push('/policy') }, 500)
  } catch (e: unknown) {
    if (e instanceof ApiError && e.isConflict) {
      saveError.value = '有人先保存了别的版本。返回列表刷新后再改。'
    } else {
      saveError.value = errorMessage(e)
    }
  } finally {
    saving.value = false
  }
}

/** 删除这条规则。编辑页里的删除比列表页更明确 —— 用户正看着它。 */
async function remove(): Promise<void> {
  if (!canEdit.value || isNew.value || isYamlMode.value) return
  if (!confirm(`删除规则「${rule.value.name}」？`)) return
  saveError.value = ''
  busy.value = true
  try {
    await api.deletePolicyRule(selfId.value, rev.value, actorName.value)
    void router.push('/policy')
  } catch (e: unknown) {
    saveError.value = errorMessage(e)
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
        <p class="crumb"><RouterLink to="/policy">权限策略</RouterLink> / 编辑</p>
        <h1 class="page-title">
          {{ isYamlMode ? '编辑 YAML' : isNew ? '新增规则' : `编辑规则 ${currentPosition + 1}` }}
        </h1>
        <p class="sub">
          保存后立即对查询侧生效。规则<strong>按顺序</strong>匹配，第一条命中的生效。
        </p>
      </div>
      <div class="head-actions">
        <RouterLink class="btn btn-quiet" to="/policy">返回列表</RouterLink>
        <button v-if="canEdit" class="btn btn-primary" type="button" :disabled="saving" @click="save">
          {{ saving ? '保存中…' : '保存并生效' }}
        </button>
      </div>
    </header>

    <p v-if="error" class="note note-danger" role="alert">{{ error }}</p>
    <div v-else-if="loading" class="note">加载中…</div>

    <template v-else>
      <p v-if="saveError" class="note note-danger" role="alert">{{ saveError }}</p>
      <p v-if="saveOk" class="note note-ok" role="status">{{ saveOk }}</p>

      <!-- 表单 -->
      <div v-if="isDraftForm" class="panel">
        <div class="form">
          <label class="field">
            <span class="label">规则名</span>
            <input v-model="rule.name" class="input" placeholder="华东销售只看本区域"
              aria-label="规则名" :disabled="!canEdit" />
          </label>

          <div class="field">
            <span class="label">角色（留空 = 所有人）</span>
            <RolePicker v-model="ruleRoles" :disabled="!canEdit" />
            <p class="field-note">
              IAM 启用时从 IAM 角色目录选择；目录不可用时回退为逗号分隔的文本输入。
            </p>
          </div>

          <div class="two-col">
            <label class="field">
              <span class="label">表（dataset）</span>
              <input v-model="rule.dataset" class="input mono" placeholder="orders"
                aria-label="表" :disabled="!canEdit" />
            </label>
            <label class="field">
              <span class="label">指标（metric）</span>
              <input v-model="rule.metric" class="input mono" placeholder="revenue"
                aria-label="指标" :disabled="!canEdit" />
            </label>
          </div>
          <p class="field-note">
            表与指标<strong>至少写一个</strong> —— 都不写会匹配所有资源，那是笔误。
          </p>

          <label class="field">
            <span class="label">效果</span>
            <select v-model="rule.effect" class="input" aria-label="效果" :disabled="!canEdit">
              <option value="allow">allow（放行）</option>
              <option value="deny">deny（拒绝）</option>
            </select>
          </label>

          <div v-if="rule.rows?.length || rule.mask?.length" class="readonly-block">
            <p class="field-note"><strong>这条规则还有行级条件或脱敏列</strong>，表单不编辑它们 —— 保存时会原样保留。</p>
            <div v-if="rule.rows?.length" class="rule-meta">
              <span class="rule-k">行级</span>
              <span class="mono">
                {{ rule.rows.map((x) => `${x.field} ${x.operator} ${x.value ?? ''}`).join(' AND ') }}
              </span>
            </div>
            <div v-if="rule.mask?.length" class="rule-meta">
              <span class="rule-k">脱敏</span>
              <span class="mono">{{ rule.mask.join(', ') }}</span>
            </div>
            <RouterLink class="link" :to="`/policy/rules/yaml`">
              去 YAML 里改行级条件 / 脱敏列
            </RouterLink>
          </div>
        </div>

        <div class="form-actions">
          <button v-if="!isNew && canEdit" class="btn btn-quiet danger-text" type="button"
            :disabled="busy" @click="remove">
            {{ busy ? '删除中…' : '删除这条规则' }}
          </button>
          <RouterLink class="btn btn-quiet" to="/policy">取消</RouterLink>
        </div>
      </div>

      <!-- YAML -->
      <div v-else class="panel">
        <textarea
          v-model="doc"
          class="editor"
          spellcheck="false"
          :readonly="!canEdit"
          aria-label="策略文档原文"
          placeholder="default: deny&#10;rules: []"
        />
        <p class="field-note">
          规则按<strong>顺序</strong>匹配，第一条命中的生效。行级条件里的
          <code class="code-inline">$attr.region</code> 从调用方身份里取 ——
          <strong>取不到就拒绝</strong>，不会退化成「看全部」。
          保存前服务端会解析一遍，格式错会指到具体规则名与字段。
        </p>
        <p class="field-note">
          IAM 组织范围：<code class="code-inline">operator: STARTS_WITH</code> 配
          <code class="code-inline">value: $attr.org_code_paths</code>（按前缀匹配，多组织结构路径拆成 OR）；
          或 <code class="code-inline">operator: IN</code> 配
          <code class="code-inline">value: $attr.org_code_paths</code>（按逗号拆成多值列表）。
          属性缺失或为空时整条规则按拒绝处理。
        </p>
      </div>
    </template>
  </section>
</template>

<style scoped>
.form {
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
}

.form-actions {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: var(--space-2);
  margin-top: var(--space-5);
  padding-top: var(--space-4);
  border-top: 1px solid var(--line);
}

.editor {
  width: 100%;
  min-height: 520px;
  padding: var(--space-4);
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: var(--radius-lg);
  font-family: var(--font-mono);
  font-size: 0.8125rem;
  line-height: 1.7;
  tab-size: 2;
  resize: vertical;
}

.editor:focus {
  outline: none;
  border-color: var(--accent);
  box-shadow: var(--focus-ring);
}

.readonly-block {
  padding: var(--space-3);
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--surface-sunk);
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

.danger-text { color: var(--danger-ink); }
.link { color: var(--accent-ink); }
</style>
