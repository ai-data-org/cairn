<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { api, type ConceptList, type OntologyImpact, type OntologyVersion } from '../api/admin'
import { ApiError, errorMessage } from '../api/http'

/**
 * 本体的编辑页。见 ADR-0014。
 *
 * <p>形态与模型详情页一致（版本列表 + 编辑器 + 发布），
 * 但**校验规则不同**：本体不能有环 —— 存草稿时就会拒绝。
 *
 * <p>这里没有「查询预览」：本体的效果体现在模型的查询上，
 * 单独预览一个本体没有意义。要看效果，去模型页按概念筛选。
 *
 * <p>但**发布影响面**要有：删一个被已发布模型引用的概念，那些模型会
 * 变成悬空引用 —— 按它筛选不再展开子类型，而查询不会报错。
 * 所以点发布前先算一遍，把后果摆在确认弹窗里（ADR-0019）。
 */
const props = defineProps<{ name: string }>()

const versions = ref<Omit<OntologyVersion, 'doc'>[]>([])
const current = ref<OntologyVersion | null>(null)
const doc = ref('')
const loading = ref(false)
const error = ref('')

/**
 * 这个本体是不是当前生效的那个。
 *
 * 多个本体可以各自发布，但查询只用最近发布的那一个 ——
 * 不标出来的话，用户在两个「已发布」的本体之间分不清谁在起作用。
 * 未知（拉不到列表）时为 null，不显示标记，而不是误标成「未生效」。
 */
const isActive = ref<boolean | null>(null)
/** 生效的是哪个本体 —— 本页未生效时告诉用户去哪儿看。 */
const activeOntologyName = ref<string | null>(null)

const dirty = computed(() => current.value !== null && doc.value !== current.value.doc)

const saving = ref(false)
const saveError = ref('')
const saveOk = ref('')

const publishing = ref(false)
const publishError = ref('')

const actor = ref(localStorage.getItem('cairn.actor') || 'anonymous')
watch(actor, (v) => localStorage.setItem('cairn.actor', v))

// ── 发布确认弹窗 ──
const showPublish = ref(false)
const publishNote = ref('')
const impact = ref<OntologyImpact | null>(null)
const impactLoading = ref(false)
const impactError = ref('')

/**
 * 打开发布弹窗时**先算影响面**。
 *
 * 只读端点，不会发布。用户先看到「这次发布会破坏哪些模型」，
 * 再决定是确认还是先去改模型 —— 与模型页发布弹窗同一个交互模式。
 */
async function openPublish(): Promise<void> {
  if (!current.value) return
  showPublish.value = true
  publishNote.value = ''
  publishError.value = ''
  impact.value = null
  impactError.value = ''
  impactLoading.value = true
  try {
    impact.value = await api.ontologyImpact(current.value.id)
  } catch (e: unknown) {
    // 分析失败要说出来，不能当作「没有影响」
    impactError.value = errorMessage(e)
  } finally {
    impactLoading.value = false
  }
}

/** 有影响时，确认按钮要明确说出后果，不能只是「确认发布」。 */
const affectedFields = computed(() => impact.value?.affectedFieldCount ?? 0)
const hasImpact = computed(() => affectedFields.value > 0)

async function load(): Promise<void> {
  loading.value = true
  error.value = ''
  try {
    const res = await api.listOntologyVersions(props.name)
    versions.value = res.versions
    const published = res.versions.find((v) => v.status === 'PUBLISHED')
    const draft = res.versions.find((v) => v.status === 'DRAFT')
    const target = published ?? draft ?? res.versions[0]
    if (target) await open(target.id)
  } catch (e: unknown) {
    error.value = errorMessage(e)
  } finally {
    loading.value = false
  }
  await loadActiveState()
}

/**
 * 判断本页是不是生效本体。
 *
 * 拉列表而不是读 `listOntologyVersions` —— 后者只给本体的版本，
 * 拿不到「谁在生效」。失败时置 null（不显示标记），而不是 false：
 * 误标成「未生效」会让用户以为需要重新发布。
 */
async function loadActiveState(): Promise<void> {
  try {
    const res = await api.listOntologies()
    const self = res.ontologies.find((o) => o.name === props.name)
    isActive.value = self ? self.active === true : null
    activeOntologyName.value = res.activeOntologyName ?? null
  } catch {
    isActive.value = null
    activeOntologyName.value = null
  }
}

async function open(id: number): Promise<void> {
  try {
    const v = await api.getOntologyVersion(id)
    current.value = v
    doc.value = v.doc ?? ''
    saveError.value = ''
    saveOk.value = ''
    publishError.value = ''
  } catch (e: unknown) {
    error.value = errorMessage(e)
  }
}

async function save(): Promise<void> {
  if (!current.value) return
  saving.value = true
  saveError.value = ''
  saveOk.value = ''
  try {
    const updated = await api.updateOntologyDraft(
      current.value.id, doc.value, current.value.rev, actor.value)
    current.value = updated
    doc.value = updated.doc ?? ''
    saveOk.value = `已保存（rev ${updated.rev}）`
    const idx = versions.value.findIndex((v) => v.id === updated.id)
    if (idx >= 0) {
      const { doc: _omit, ...meta } = updated
      versions.value[idx] = meta
    }
  } catch (e: unknown) {
    if (e instanceof ApiError && e.isConflict) {
      saveError.value = '有人先改了这个版本。你的改动还在编辑器里 —— 复制出去，刷新后再粘贴。'
    } else {
      // 校验失败（比如带环）走这里 —— 消息里会说清是哪个概念
      saveError.value = errorMessage(e)
    }
  } finally {
    saving.value = false
  }
}

/**
 * 新草稿的起始内容。
 *
 * **空本体时必须给模板，不能给空字符串。**
 * 之前空本体点「新草稿」会发一个空 doc，后端校验「文档不能为空」，
 * 用户看到的是 `缺少字段：doc` —— 那是新用户必然撞上的第一个错误，
 * 而且它没告诉他该写什么。
 *
 * 模板本身也是「能跑通的例子」：两级层级而不是一个孤立概念。
 * 只有父概念时，闭包展开是空操作 —— 用户发布完回模型里筛一次，
 * 什么都不会多出来，他会以为整个功能没生效。
 *
 * `extends` 必须是**数组**（`extends: [Dept]`），写成标量会被解析器拒绝。
 */
function initialDoc(): string {
  if (current.value?.doc) return current.value.doc
  if (doc.value.trim()) return doc.value
  return `name: ${props.name}
ontology:
  # 概念层级。发布后，模型里把字段的归属设成 Dept，
  # 查询时按 Dept 筛选会自动带上 TechDept / RndDept / SalesDept。
  #
  #   extends 必须写成数组：extends: [Type]
  #   不能有环：A extends B 且 B extends A 会被拒绝
  - concept: Dept
    type: EntityType
    description: 部门（父概念）
  - concept: TechDept
    type: EntityType
    extends: [Dept]
    description: 技术线
  - concept: RndDept
    type: EntityType
    extends: [TechDept]
    description: 研发
  - concept: SalesDept
    type: EntityType
    extends: [Dept]
    description: 销售
`
}

async function newDraft(): Promise<void> {
  try {
    await api.createOntologyDraft(props.name, initialDoc(), actor.value)
    await load()
  } catch (e: unknown) {
    error.value = errorMessage(e)
  }
}

/**
 * 确认发布。
 *
 * 发布**不会**因为影响面被拦（ADR-0019）—— 但发布成功后要把影响面
 * 留在页面上，而不是闪一句「已发布」就没了。用户在弹窗里看到的后果
 * 和发布后看到的是同一份数据。
 */
async function publish(): Promise<void> {
  if (!current.value) return
  publishing.value = true
  publishError.value = ''
  try {
    const result = await api.publishOntology(current.value.id, actor.value)
    const broken = result.affectedFieldCount ?? 0
    showPublish.value = false
    // 两个都刷新：load() 换生效版本，loadConceptState() 换成新的悬空/引用状态。
    // 只刷前者的话，「生效状态」面板还显示发布前的数据 ——
    // 而用户刚被告知「有 1 个字段失效」，面板却说一切正常。
    await Promise.all([load(), loadConceptState()])
    if (broken > 0) {
      // 用 warn 而不是 ok —— 发布成功但打破了东西，这两件事要能分开看
      publishWarning.value =
        `已发布，但 ${result.affectedModels?.length ?? 0} 个已发布模型的 `
        + `${broken} 个字段变成了悬空引用。按这些概念筛选将不再展开子类型，`
        + `查询不会报错 —— 请尽快去改对应模型的字段归属，或恢复被删掉的概念。`
    } else {
      saveOk.value = '已发布。所有后续查询将用这个本体的概念闭包。'
    }
  } catch (e: unknown) {
    publishError.value = errorMessage(e)
  } finally {
    publishing.value = false
  }
}

/** 发布成功但有副作用时的提示。与 saveOk 分开：一个是成功，一个是警告。 */
const publishWarning = ref('')

// ── 生效状态：概念引用数 + 悬空引用 ──
/**
 * 已发布模型对当前生效本体的引用情况。
 *
 * 悬空引用是**已经存在**的问题（模型发布后本体删了概念）——
 * 与发布弹窗里的「将会发生什么」是两回事：那是预测，这是现状。
 */
const conceptState = ref<ConceptList | null>(null)

async function loadConceptState(): Promise<void> {
  try {
    conceptState.value = await api.listConcepts()
  } catch {
    // 概念状态拉不到不影响编辑本体 —— 不把它变成页面级错误
    conceptState.value = null
  }
}

/** 悬空引用按模型分组，便于逐模型去看。 */
const danglingByModel = computed(() => {
  const rows = conceptState.value?.dangling ?? []
  const byModel = new Map<string, Array<{ dataset: string; field: string; concept: string }>>()
  for (const d of rows) {
    const list = byModel.get(d.model) ?? []
    list.push({ dataset: d.dataset, field: d.field, concept: d.concept })
    byModel.set(d.model, list)
  }
  return [...byModel.entries()]
})

/** 删除一个概念前该知道的影响面：有多少已发布模型字段在用它。 */
const referencedConcepts = computed(() =>
  (conceptState.value?.concepts ?? []).filter((c) => (c.refCount ?? 0) > 0),
)

function statusTag(s: string): string {
  return s === 'PUBLISHED' ? 'tag-published' : s === 'DRAFT' ? 'tag-draft' : 'tag-archived'
}

function statusLabel(s: string): string {
  return s === 'PUBLISHED' ? '已发布' : s === 'DRAFT' ? '草稿' : '已归档'
}

onMounted(() => {
  void load()
  void loadConceptState()
})
watch(() => props.name, () => {
  void load()
  void loadConceptState()
})
</script>

<template>
  <section>
    <header class="page-head">
      <div>
        <p class="crumb"><RouterLink to="/ontologies">本体</RouterLink> / {{ name }}</p>
        <h1 class="page-title mono">
          {{ name }}
          <span v-if="isActive === true" class="tag tag-active page-tag"
            title="查询编译当前用的就是这个本体的概念层级">生效中</span>
          <span v-else-if="isActive === false" class="tag tag-archived page-tag"
            title="已发布，但查询用的是另一个本体">未生效</span>
        </h1>
      </div>
      <label class="actor field">
        <span class="label">操作人</span>
        <input v-model="actor" class="input" aria-label="操作人" />
      </label>
    </header>

    <p v-if="error" class="note note-danger" role="alert">{{ error }}</p>
    <!-- 未生效时必须说清「生效的是谁」—— 只说「未生效」用户不知道该去哪儿改 -->
    <p v-else-if="isActive === false" class="note note-warn">
      <strong>这个本体已发布，但不是当前生效的那个。</strong>
      查询编译用的是
      <RouterLink v-if="activeOntologyName" :to="`/ontologies/${activeOntologyName}`">
        {{ activeOntologyName }}
      </RouterLink>
      <template v-else>另一个本体</template>
      —— 多个本体可以各自发布，但只有一个生效（最近发布那个）。
      要让这个生效，在这里发布一个版本即可。
    </p>
    <div v-else-if="loading" class="note">加载中…</div>

    <div v-else class="detail-layout">
      <aside class="versions" aria-label="版本列表">
        <div class="versions-head">
          <span class="label">版本</span>
          <button class="btn btn-quiet btn-sm" type="button" @click="newDraft">
            ＋ 新草稿
          </button>
        </div>
        <button
          v-for="v in versions"
          :key="v.id"
          type="button"
          class="version"
          :class="{ active: current?.id === v.id }"
          @click="open(v.id)"
        >
          <span class="version-no mono">v{{ v.versionNo }}</span>
          <span class="tag" :class="statusTag(v.status)">{{ statusLabel(v.status) }}</span>
          <span class="version-by">{{ v.updatedBy || v.createdBy || '—' }}</span>
        </button>
      </aside>

      <div v-if="current" class="editor-area">
        <div class="editor-head">
          <div class="editor-title">
            <span class="mono">v{{ current.versionNo }}</span>
            <span class="tag" :class="statusTag(current.status)">{{ statusLabel(current.status) }}</span>
            <span v-if="dirty" class="tag tag-danger">未保存</span>
          </div>
          <div class="editor-actions">
            <button
              class="btn btn-primary btn-sm"
              type="button"
              :disabled="saving || !dirty || current.status !== 'DRAFT'"
              @click="save"
            >
              {{ saving ? '保存中…' : '保存' }}
            </button>
            <button
              v-if="current.status === 'DRAFT'"
              class="btn btn-publish btn-sm"
              type="button"
              :disabled="publishing || dirty"
              :title="dirty ? '先保存再发布' : '发布后所有查询将用这个概念层级'"
              @click="openPublish"
            >
              {{ publishing ? '发布中…' : '发布' }}
            </button>
          </div>
        </div>

        <p v-if="saveError" class="note note-danger" role="alert">{{ saveError }}</p>
        <p v-if="saveOk" class="note note-ok">{{ saveOk }}</p>
        <p v-if="publishWarning" class="note note-warn" role="alert">
          <strong>警告</strong>{{ publishWarning }}
        </p>
        <p v-if="publishError" class="note note-danger" role="alert">{{ publishError }}</p>
        <p v-if="current.status !== 'DRAFT'" class="note">
          这个版本是{{ statusLabel(current.status) }}状态，<strong>不可修改</strong>。
          要改内容请新建一个草稿。
        </p>

        <textarea
          v-model="doc"
          class="editor mono"
          spellcheck="false"
          :readonly="current.status !== 'DRAFT'"
          aria-label="Ossie 本体文档"
        />

        <div class="panel">
          <h3 class="panel-title">概念层级怎么写</h3>
          <pre class="code-block">ontology:
  - {concept: Dept, type: EntityType}
  - {concept: TechDept, type: EntityType, extends: [Dept]}
  - {concept: RndDept, type: EntityType, extends: [TechDept]}</pre>
          <p class="field-note">
            发布后，模型里声明了「概念归属」的字段可以按父概念筛选 ——
            <code class="code-inline">= 'TechDept'</code> 会编译成
            <code class="code-inline">IN ('TechDept', 'RndDept')</code>。
            <strong>不能有环</strong>，保存时会校验。
          </p>
        </div>

        <!-- 现状：谁是生效的、被谁引用、哪里已经坏了 -->
        <section class="panel" aria-label="生效状态">
          <h3 class="panel-title">
            生效状态
            <span class="panel-sub">已发布模型对当前本体的引用</span>
          </h3>

          <p v-if="!conceptState" class="note">
            拉不到引用信息。这不影响编辑，只是看不到谁在用这些概念。
          </p>

          <template v-else>
            <!-- 悬空：已经坏了。放最上面 —— 需要行动 -->
            <div v-if="danglingByModel.length > 0" class="dangling-box">
              <p class="dangling-head">
                <strong>{{ conceptState.danglingRefCount ?? 0 }} 个字段已失效</strong>
                <span class="dim">
                  这些模型的字段挂在本体里已经不存在的概念上 ——
                  按它们筛选不再展开子类型，但查询不会报错。
                </span>
              </p>
              <ul class="dangling-list">
                <li v-for="[model, fields] in danglingByModel" :key="model">
                  <RouterLink class="mono" :to="`/models/${encodeURIComponent(model)}`">
                    {{ model }}
                  </RouterLink>
                  <span class="impact-count">×{{ fields.length }}</span>
                  <span class="dangling-fields">
                    <template v-for="(f, i) in fields" :key="i">
                      {{ i > 0 ? '、' : '' }}<code class="mono">{{ f.dataset }}.{{ f.field }}</code>（{{ f.concept }}）
                    </template>
                  </span>
                </li>
              </ul>
              <p class="field-note">
                去这些模型的「概念归属」里改掉，或在上面重建被删掉的概念。
              </p>
            </div>

            <!-- 引用数：删概念前的判断依据 -->
            <template v-if="referencedConcepts.length > 0">
              <p class="dangling-head">这些概念正被已发布模型引用，删掉会让对应字段失效：</p>
              <ul class="ref-list">
                <li v-for="c in referencedConcepts" :key="c.concept">
                  <code class="mono">{{ c.concept }}</code>
                  <span class="impact-count">被 {{ c.refCount }} 个字段使用</span>
                  <span class="dangling-fields">
                    {{ (c.refs ?? []).join('、') }}
                  </span>
                </li>
              </ul>
            </template>

            <p v-else-if="danglingByModel.length === 0" class="note note-ok">
              没有已发布模型引用当前本体的概念。删概念不会影响任何模型。
            </p>
          </template>
        </section>
      </div>

      <div v-else class="note empty-state">
        <p><strong>这个本体还没有任何版本。</strong></p>
        <p>
          点和上面的「＋ 新草稿」开始 —— 会给你一份带两级示例的概念层级，
          改完保存、再发布。
        </p>
        <button class="btn btn-primary btn-sm" type="button" @click="newDraft">
          ＋ 新草稿
        </button>
      </div>
    </div>

    <!-- 发布确认：先看影响面，再点确认 -->
    <div v-if="showPublish" class="modal-mask" @click.self="showPublish = false">
      <div class="modal" role="dialog" aria-modal="true" aria-label="发布本体">
        <h2 class="modal-title">发布 v{{ current?.versionNo }}</h2>
        <div class="publish-warning">
          <p><strong>这会让所有后续查询改用这个本体的概念层级。</strong></p>
          <p>
            删掉一个被已发布模型引用的概念，那些模型会变成<strong>悬空引用</strong>：
            按它筛选不再展开子类型，<strong>但查询不会报错</strong>。
          </p>
        </div>

        <section class="impact" aria-label="发布影响面">
          <h3 class="impact-title">影响面</h3>

          <p v-if="impactLoading" class="note">正在检查这次发布会破坏哪些已发布模型…</p>

          <p v-else-if="impactError" class="note note-warn">
            影响面分析失败：{{ impactError }} —— 你是在没有影响面信息的情况下发布的。
          </p>

          <!-- 做不了分析。必须与「无影响」区分：把「不知道」显示成「没事」最危险 -->
          <p v-else-if="impact && !impact.available" class="note note-warn">
            <strong>无法分析影响面。</strong>{{ impact.reason }}
          </p>

          <p v-else-if="impact && !hasImpact" class="note note-ok">
            没有已发布模型会受这次发布影响。
          </p>

          <template v-else-if="impact">
            <div class="impact-block impact-bad">
              <p class="impact-head">
                <strong>{{ affectedFields }} 个字段会变成悬空引用</strong>
                <span class="impact-sub">
                  涉及 {{ impact.affectedModels?.length ?? 0 }} 个已发布模型
                </span>
              </p>
              <ul class="impact-list">
                <li
                  v-for="m in impact.affectedModels ?? []"
                  :key="m.model"
                >
                  <code class="mono">{{ m.model }}</code>
                  <span class="impact-count">×{{ m.fields.length }}</span>
                  <p class="impact-detail">
                    <template v-for="(f, i) in m.fields" :key="i">
                      {{ i > 0 ? '、' : '' }}{{ f.dataset }}.{{ f.field }}（{{ f.concept }}）
                    </template>
                  </p>
                </li>
              </ul>
              <p class="impact-detail">
                发布后请去这些模型里改字段归属，或恢复被删掉的概念。
                <strong>这只是提醒，不会阻止发布。</strong>
              </p>
            </div>
          </template>
        </section>

        <p v-if="publishError" class="note note-danger" role="alert">{{ publishError }}</p>
        <div class="modal-actions">
          <button class="btn btn-quiet" type="button" @click="showPublish = false">取消</button>
          <button
            class="btn btn-publish"
            type="button"
            :disabled="publishing || impactLoading"
            @click="publish"
          >
            {{ publishing ? '发布中…'
              : hasImpact ? `仍然发布（${affectedFields} 个字段会失效）`
              : '确认发布' }}
          </button>
        </div>
      </div>
    </div>
  </section>
</template>

<style scoped>
/* ── 生效状态：悬空引用与引用数 ──
 * 悬空放最上面并标红：那是**已经坏了**的东西，不是提示。
 * 引用数是删除前的判断依据 —— 删一个被 3 个模型引用的概念，
 * 后果不该等到发布后才知道。
 */
.dangling-box {
  margin-top: var(--space-3);
  padding: var(--space-3);
  border: 1px solid var(--danger);
  border-radius: var(--radius);
  background: var(--danger-soft);
}

.dangling-head {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: var(--space-2);
  margin: 0 0 var(--space-2);
}

.dangling-list,
.ref-list {
  margin: 0;
  padding: 0;
  list-style: none;
  display: flex;
  flex-direction: column;
  gap: var(--space-1);
}

.dangling-list li,
.ref-list li {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: var(--space-2);
}

.dangling-fields {
  color: var(--ink-soft);
  font-size: var(--text-sm);
}

.dim { color: var(--ink-faint); }

/* 页标题旁的生效标记。与标题基线对齐，不撑高行高 */
.page-tag {
  margin-left: var(--space-2);
  vertical-align: middle;
  font-size: var(--text-xs);
}

.ref-list {
  margin-top: var(--space-3);
}
</style>
