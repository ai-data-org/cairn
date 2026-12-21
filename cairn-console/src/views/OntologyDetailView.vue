<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import {
  api,
  type ConceptDraft,
  type ConceptList,
  type OntologyImpact,
  type OntologyVersion,
} from '../api/admin'
import { ApiError, errorMessage } from '../api/http'
import { can, currentIdentity, isAuthenticated, isIamEnabled } from '../composables/useSession'
import { P } from '../permissions'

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
 *
 * <h2>表单 / YAML 双模式（ADR-0021）</h2>
 *
 * <p>表单是日常维护的默认方式：概念列表 + 增删改。
 * YAML 模式保留给行间注释、表单不支持的字段。
 *
 * <p>切换方向：**表单 → YAML 是单向的**。表单保存时序列化，
 * 会丢注释，所以切过去之后不能再切回来（否则用户以为注释还在）。
 * 反向（YAML → 表单）随时可以，因为它是解析，不丢东西。
 */
const props = defineProps<{ name: string }>()

/** 编辑本体（新草稿 / 保存 / 发布）。没有权限时页面只读。 */
const canEdit = computed(() => can(P.ACTION_ONTOLOGY_EDIT))

const versions = ref<Omit<OntologyVersion, 'doc'>[]>([])
const current = ref<OntologyVersion | null>(null)
const doc = ref('')
const loading = ref(false)
const error = ref('')

/**
 * 编辑模式。
 *
 * 新建草稿默认表单；打开已有文档时先探一下能不能结构化 ——
 * 文档坏了（比如刚在 YAML 里写错）就留在 YAML，让用户改，
 * 而不是切过去再报错。
 */
const mode = ref<'form' | 'yaml'>('form')
/** 当前版本是否支持表单（后端能解析成结构）。 */
const formAvailable = ref(true)
/**
 * 表单内容。与 `doc` 的同步方向是单向的：表单 → doc。
 *
 * `doc` 是提交给后端的东西，表单只是它的一个视图 —— 但表单**不解析** doc，
 * 它自己持有结构化状态，由后端的 structure 端点填充。
 */
const concepts = ref<ConceptDraft[]>([])
/** 表单不支持编辑的字段，必须显示出来（ADR-0021）。 */
const unsupported = ref<string[]>([])
const formLoading = ref(false)
const formError = ref('')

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

/** 这个本体有没有发布过版本。没有的话不能说「已发布、只是没生效」。 */
const hasPublished = computed(() => versions.value.some((v) => v.status === 'PUBLISHED'))

const dirty = computed(() => current.value !== null && doc.value !== current.value.doc)

const saving = ref(false)
const saveError = ref('')
const saveOk = ref('')
/** 发布成功但有副作用时的提示。与 saveOk 分开：一个是成功，一个是警告。 */
const publishWarning = ref('')

const publishing = ref(false)
const publishError = ref('')

const actor = ref(
  localStorage.getItem('cairn.actor')
    || currentIdentity.value?.username
    || 'anonymous',
)
watch(actor, (v) => localStorage.setItem('cairn.actor', v))
/** IAM 已认证时操作人不可自填，只显示登录身份。 */
const iamActor = computed(() =>
  isIamEnabled.value && isAuthenticated.value
    ? (currentIdentity.value?.username ?? actor.value)
    : null,
)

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
    publishWarning.value = ''
    await loadForm()
  } catch (e: unknown) {
    error.value = errorMessage(e)
  }
}

/**
 * 拉结构化内容，填进表单。
 *
 * 失败时**不报页面级错误** —— 文档解析不了是"这份文档不能用表单"，
 * 不是"页面坏了"。留在 YAML 模式并说明原因，用户仍能编辑。
 */
async function loadForm(): Promise<void> {
  if (!current.value) return
  formLoading.value = true
  formError.value = ''
  try {
    const s = await api.ontologyStructure(current.value.id)
    concepts.value = s.concepts
    unsupported.value = s.unsupported ?? []
    formAvailable.value = true
    // 能用表单时默认表单 —— 那是日常维护的方式
    mode.value = 'form'
  } catch (e: unknown) {
    formAvailable.value = false
    concepts.value = []
    unsupported.value = []
    mode.value = 'yaml'
    formError.value = errorMessage(e)
  } finally {
    formLoading.value = false
  }
}

/** 表单是否有未写回文档的改动。 */
const formDirty = ref(false)

/** 新增一个概念，接在末尾。名字留在空让用户填 —— 用「新概念」会撞名。 */
function addConcept(): void {
  concepts.value = [...concepts.value, {
    concept: '',
    type: 'EntityType',
    extends: [],
    description: '',
  }]
  formDirty.value = true
}

function removeConcept(index: number): void {
  const target = concepts.value[index]
  // 被别的概念 extends 时不能直接删 —— 那会留下悬空的父引用，
  // 本体自己就解析不了。提示用户先改子概念的 extends。
  const children = concepts.value
    .filter((c) => c.extends.includes(target.concept))
    .map((c) => c.concept)
  if (children.length > 0) {
    formError.value = `「${target.concept}」被 ${children.join('、')} 继承，`
      + `请先把它们的 extends 改掉再删除。`
    return
  }
  concepts.value = concepts.value.filter((_, i) => i !== index)
  formDirty.value = true
  formError.value = ''
}

/** 任何字段变更都要标脏 —— 否则用户改了却不提示保存。 */
function touchForm(): void {
  formDirty.value = true
}

/**
 * 父概念用逗号分隔的输入框编辑。
 *
 * 不用多选下拉：概念的父子关系是任意的（可以多父），
 * 而下拉在概念多时很难找。逗号分隔配自动补全更实际。
 */
function setExtends(index: number, raw: string): void {
  const parents = raw.split(',').map((s) => s.trim()).filter((s) => s !== '')
  const next = [...concepts.value]
  next[index] = { ...next[index], extends: parents }
  concepts.value = next
  touchForm()
}

/**
 * 用表单内容生成新文档。
 *
 * **不直接保存** —— 与概念归属编辑同一个原则：返回改好的 doc 填进编辑器，
 * 用户还要点保存。自动保存会让「点一下加一行」变成一次版本写入。
 */
async function applyForm(): Promise<void> {
  if (!current.value) return
  formError.value = ''

  // 表单是**从服务端那份 doc** 解析出来的。如果用户切到表单后又在 YAML
  // 里改过（doc 变了），以旧 doc 为基准生成会把那些改动覆盖掉。
  // 这种情况要求用户先决定留哪一份，而不是替他猜。
  if (doc.value !== (current.value.doc ?? '')) {
    formError.value = '编辑器里的 YAML 已被改过（不是当前版本原文）。'
      + '表单是以版本原文为基准生成的，直接写回会覆盖你刚才在 YAML 里的改动。'
      + '请先保存或撤销 YAML 改动，再切回表单。'
    return
  }

  try {
    const res = await api.saveOntologyStructure(
      current.value.id, current.value.rev, concepts.value)
    doc.value = res.doc
    formDirty.value = false
    if (res.problem) {
      // 生成了，但现在不能保存 —— 让用户看到自己的改动再修，
      // 比直接拒绝、让他重来要好
      formError.value = `已写回编辑器，但现在还不能保存：${res.problem}`
      saveOk.value = ''
    } else {
      formError.value = ''
      saveOk.value = '已把表单改动写进编辑器 —— 检查后点「保存」才会写入版本。'
    }
  } catch (e: unknown) {
    formError.value = errorMessage(e)
  }
}

async function save(): Promise<void> {
  if (!current.value) return
  saving.value = true
  saveError.value = ''
  saveOk.value = ''
  try {
    const updated = await api.updateOntologyDraft(
      current.value.id, doc.value, current.value.rev, iamActor.value || actor.value)
    current.value = updated
    doc.value = updated.doc ?? ''
    saveOk.value = `已保存（rev ${updated.rev}）`
    const idx = versions.value.findIndex((v) => v.id === updated.id)
    if (idx >= 0) {
      const { doc: _omit, ...meta } = updated
      versions.value[idx] = meta
    }
    // 保存后文档被重排了（表单写回时序列化过），表单要与新原文同步 ——
    // 否则下次 applyForm 会用旧 rev 撞 409，或者拿旧结构覆盖新内容。
    formDirty.value = false
    await loadForm()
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
    // 新建的草稿要**立刻打开** —— load() 默认打开已发布版本，
    // 不切过去的话用户会看到左边多了个草稿、右边还是旧内容。
    const created = await api.createOntologyDraft(props.name, initialDoc(), iamActor.value || actor.value)
    await load()
    await open(created.id)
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
    const result = await api.publishOntology(current.value.id, iamActor.value || actor.value)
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
          <span v-else-if="isActive === false && hasPublished"
            class="tag tag-archived page-tag"
            title="已发布，但查询用的是另一个本体">未生效</span>
          <span v-else-if="isActive === false" class="tag tag-archived page-tag"
            title="还没有发布过任何版本">未发布</span>
        </h1>
      </div>
      <label class="actor field">
        <span class="label">操作人</span>
        <input v-if="!iamActor" v-model="actor" class="input" aria-label="操作人" />
        <span v-else class="identity-chip mono" aria-label="操作人">{{ iamActor }}</span>
      </label>
    </header>

    <p v-if="error" class="note note-danger" role="alert">{{ error }}</p>

    <!-- 横幅与编辑区**不是互斥的**：提示存在时编辑器照样要能打开，
         否则「没有版本 → 提示建草稿」的同时用户点不到任何东西。
         早先这几条写在同一个 v-if 链里，横幅一出现就把整个编辑区挤没了。 -->
    <template v-if="!error">
      <!-- 从未发布：不能说「已发布」——那会让用户以为只要没冲突就该生效。 -->
      <p v-if="!loading && !hasPublished" class="note note-warn">
        <template v-if="versions.length === 0">
          <strong>这个本体还没有任何版本。</strong>
          写在版本里的内容才算数 —— 建一个草稿，把概念写进去，再发布。
          <button v-if="canEdit" class="btn btn-primary btn-sm" type="button" @click="newDraft">
            创建第一个草稿
          </button>
        </template>
        <template v-else>
          <strong>这个本体还没有发布过版本，所以查询不会用它。</strong>
          左边有草稿，改完点「发布」才生效。
        </template>
      </p>
      <!-- 已发布但没生效时必须说清「生效的是谁」 -->
      <p v-else-if="!loading && isActive === false" class="note note-warn">
        <strong>这个本体已发布，但不是当前生效的那个。</strong>
        查询编译用的是
        <RouterLink v-if="activeOntologyName" :to="`/ontologies/${activeOntologyName}`">
          {{ activeOntologyName }}
        </RouterLink>
        <template v-else>另一个本体</template>
        —— 多个本体可以各自发布，但只有一个生效（最近发布那个）。
        要让这个生效，在这里发布一个版本即可。
      </p>
    </template>
    <div v-if="loading" class="note">加载中…</div>

    <div v-else-if="!error" class="detail-layout">
      <aside class="versions" aria-label="版本列表">
        <div class="versions-head">
          <span class="label">版本</span>
          <button v-if="canEdit" class="btn btn-quiet btn-sm" type="button" @click="newDraft">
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
              v-if="canEdit"
              class="btn btn-primary btn-sm"
              type="button"
              :disabled="saving || !dirty || current.status !== 'DRAFT'"
              @click="save"
            >
              {{ saving ? '保存中…' : '保存' }}
            </button>
            <button
              v-if="current.status === 'DRAFT' && canEdit"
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

        <!-- 模式切换（ADR-0021）。只在草稿上给切换：
             已发布版本只读，切模式没有意义。 -->
        <div v-if="current.status === 'DRAFT'" class="mode-bar" role="tablist"
          aria-label="编辑模式">
          <button
            type="button"
            role="tab"
            class="mode-btn"
            :class="{ 'mode-active': mode === 'form' }"
            :aria-selected="mode === 'form'"
            :disabled="!formAvailable"
            :title="formAvailable ? '' : '这份文档无法用表单编辑，请用 YAML 修正'"
            @click="mode = 'form'"
          >
            表单
          </button>
          <button
            type="button"
            role="tab"
            class="mode-btn"
            :class="{ 'mode-active': mode === 'yaml' }"
            :aria-selected="mode === 'yaml'"
            @click="mode = 'yaml'"
          >
            YAML
          </button>
          <span v-if="mode === 'yaml'" class="mode-hint">
            行间注释与表单未覆盖的字段在这里编辑。
            <strong>用表单写回会重排格式并丢注释</strong> —— 需要注释就留在 YAML 模式。
          </span>
          <span v-else-if="formDirty" class="mode-hint mode-dirty">
            表单有未写回的改动 —— 点「写回编辑器」。
          </span>
        </div>

        <!-- 表单模式 -->
        <section v-if="mode === 'form' && current.status === 'DRAFT'" class="panel"
          aria-label="概念表单">
          <p v-if="formLoading" class="note">正在解析文档…</p>
          <p v-else-if="formError" class="note note-danger" role="alert">{{ formError }}</p>

          <template v-else>
            <p v-if="unsupported.length > 0" class="note note-warn">
              <strong>这些字段只能去 YAML 模式改：</strong>
              <code v-for="(u, i) in unsupported" :key="u" class="code-inline">
                {{ i > 0 ? ' ' : '' }}{{ u }}
              </code>
              <br />
              它们会原样保留在文档里，表单不会动。
            </p>

            <div class="concept-table">
              <div class="concept-row concept-head">
                <span>概念</span>
                <span>类型</span>
                <span>父概念（逗号分隔）</span>
                <span>说明</span>
                <span />
              </div>
              <div v-for="(c, i) in concepts" :key="i" class="concept-row">
                <input
                  v-model="c.concept"
                  class="input mono"
                  placeholder="Dept"
                  aria-label="概念名"
                  @input="touchForm"
                />
                <select v-model="c.type" class="input" aria-label="类型" @change="touchForm">
                  <option value="EntityType">EntityType</option>
                  <option value="ValueType">ValueType</option>
                </select>
                <input
                  :value="c.extends.join(', ')"
                  class="input mono"
                  placeholder="留空表示根概念"
                  aria-label="父概念"
                  @input="setExtends(i, ($event.target as HTMLInputElement).value)"
                />
                <input
                  v-model="c.description"
                  class="input"
                  placeholder="这个概念的说明"
                  aria-label="说明"
                  @input="touchForm"
                />
                <button class="btn btn-quiet btn-sm" type="button"
                  :title="`删除 ${c.concept || '这个空行'}`" @click="removeConcept(i)">
                  删除
                </button>
              </div>
            </div>

            <div class="form-actions">
              <button class="btn btn-quiet btn-sm" type="button" @click="addConcept">
                ＋ 新增概念
              </button>
              <button class="btn btn-primary btn-sm" type="button"
                :disabled="!formDirty || !canEdit" @click="applyForm">
                写回编辑器
              </button>
            </div>
            <p class="field-note">
              写回只是把表单内容变成 YAML 填进编辑器，<strong>还要点保存</strong>才写入版本。
              保存后格式会重排、注释会丢 —— 需要保留注释请直接用 YAML 模式。
            </p>
          </template>
        </section>

        <!-- YAML 模式 -->
        <textarea
          v-if="mode === 'yaml' || current.status !== 'DRAFT'"
          v-model="doc"
          class="editor mono"
          spellcheck="false"
          :readonly="current.status !== 'DRAFT' || !canEdit"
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
        <button v-if="canEdit" class="btn btn-primary btn-sm" type="button" @click="newDraft">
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
            v-if="canEdit"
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

/* ── 模式切换（ADR-0021）──
 * 分段控件：两个互斥视图，用「选中的那个有底」表达，而不是两个按钮。
 * 与导航的药丸形态一致，用户不用重新学。
 */
.mode-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 2px;
  margin: var(--space-3) 0;
  padding: 4px;
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: var(--radius);
  box-shadow: var(--shadow-xs);
  width: fit-content;
}

.mode-btn {
  border: 0;
  background: transparent;
  color: var(--ink-soft);
  font: inherit;
  font-size: var(--text-sm);
  font-weight: 500;
  padding: 6px 14px;
  border-radius: var(--radius-sm);
  cursor: pointer;
  transition:
    color var(--duration-fast) var(--ease-out),
    background-color var(--duration-fast) var(--ease-out),
    box-shadow var(--duration-fast) var(--ease-out);
}

.mode-btn:hover:not(:disabled) { color: var(--ink); }

.mode-btn:disabled { opacity: 0.45; cursor: not-allowed; }

.mode-active {
  background: var(--accent-soft);
  color: var(--accent-ink);
  font-weight: 600;
  box-shadow: inset 0 0 0 1px var(--accent-line);
}

.mode-hint {
  flex-basis: 100%;
  color: var(--ink-soft);
  font-size: var(--text-sm);
  padding: 0 var(--space-2) var(--space-1);
}

.mode-dirty { color: var(--warn-ink); }

/* ── 概念表单 ── */
.concept-table {
  margin-top: var(--space-3);
  border: 1px solid var(--line);
  border-radius: var(--radius);
  overflow: hidden;
}

.concept-row {
  display: grid;
  grid-template-columns: 1.1fr 0.9fr 1.3fr 1.6fr auto;
  gap: var(--space-2);
  align-items: center;
  padding: var(--space-2);
  border-top: 1px solid var(--line);
}

.concept-row:first-child { border-top: 0; }

.concept-head {
  background: var(--surface-sunk);
  color: var(--ink-soft);
  font-size: var(--text-sm);
}

.form-actions {
  display: flex;
  gap: var(--space-2);
  margin-top: var(--space-3);
}

@media (max-width: 900px) {
  .concept-row {
    grid-template-columns: 1fr;
    gap: var(--space-1);
  }
  .concept-head { display: none; }
}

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
