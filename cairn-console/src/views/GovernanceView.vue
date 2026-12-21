<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  governanceApi,
  type Comment,
  type HealthNotification,
  type HealthOverview,
  type MetricOwner,
  type ModelHealth,
  type OwnerList,
} from '../api/admin'
import { ApiError, errorMessage } from '../api/http'
import { can, currentIdentity, isAuthenticated, isIamEnabled } from '../composables/useSession'
import { P } from '../permissions'
import UserPicker from '../components/UserPicker.vue'

/**
 * 治理：模型健康度、体检通知、指标责任人、协作评论。
 *
 * ## 为什么这四件事在一页
 *
 * 它们回答的是同一个问题：**「这些数还有人管着吗」**。
 * 健康度说「模型本身干不干净」，体检通知说「什么时候变脏的」，
 * 责任人回答「出问题找谁」，评论记录「当时为什么这么定」。
 * 拆成四页的话，人只会打开第一页。
 *
 * ## 分数不是主产品
 *
 * 界面把失败项排在分数前面。78 分不说明任何事 —— 但「三条关系缺基数」
 * 说明该做什么。见 ModelHealth 的类注释。
 */

const health = ref<HealthOverview | null>(null)
const owners = ref<OwnerList | null>(null)
const canRunHealth = computed(() => can(P.ACTION_HEALTH_RUN))
const canEditGovernance = computed(() => can(P.ACTION_GOVERNANCE_EDIT))

const loading = ref(false)
const error = ref('')

const running = ref(false)
const runResult = ref<HealthNotification[] | null>(null)

async function load(): Promise<void> {
  loading.value = true
  error.value = ''
  try {
    const [h, o] = await Promise.all([governanceApi.health(), governanceApi.owners()])
    health.value = h
    owners.value = o
  } catch (e: unknown) {
    error.value = errorMessage(e)
  } finally {
    loading.value = false
  }
}

/**
 * 立即体检。
 *
 * 这里会写快照 —— 所以「立即体检」不是无副作用的查看，
 * 它会成为下一次比较的基线。界面上要说清楚（见下方按钮旁的小字）。
 */
async function runHealth(): Promise<void> {
  running.value = true
  error.value = ''
  try {
    const r = await governanceApi.runHealth()
    runResult.value = r.notifications
    await load()
  } catch (e: unknown) {
    error.value = errorMessage(e)
  } finally {
    running.value = false
  }
}

// ── 责任人 ──

const editingOwner = ref<{ model: string; metric: string } | null>(null)
const ownerForm = ref({
  owner: '', backup: '', sla: '', reviewDays: '' as string, description: '', rev: undefined as number | undefined,
})
const ownerSaving = ref(false)
const ownerError = ref('')

/**
 * 表单是不是一个字段都没填。
 *
 * 允许保存一条全空的记录，会写出「有记录但没人负责」的状态 ——
 * 那会让「责任人 N/M」虚高。后端也拒绝，这里提前禁用按钮，
 * 让用户在点之前就知道差什么。
 */
const ownerFormEmpty = computed(() =>
  !ownerForm.value.owner.trim()
  && !ownerForm.value.backup.trim()
  && !ownerForm.value.sla.trim()
  && ownerForm.value.reviewDays === ''
  && !ownerForm.value.description.trim())

const route = useRoute()
const router = useRouter()

/**
 * 从模型详情页跳过来时带 `?assign=<模型>.<指标>`，直接打开指派表单。
 *
 * 为什么指派入口放在模型详情页：那里才有**真实的指标清单**。
 * 治理页只知道「已发布模型的健康度」，它不知道每个模型里有哪些指标 ——
 * 在这里凭空猜一个清单，用户会对着一个不存在的指标名填责任人。
 */
function applyAssignQuery(): void {
  const raw = route.query.assign
  if (typeof raw !== 'string' || !raw) return

  // 无论成功还是失败，都把它从地址栏去掉。
  // 只清成功的那一支，会让格式错误在每次刷新时重复弹一遍 ——
  // 而用户可能只是从别处带着这个参数过来，并不知道它错了。
  void router.replace({ path: route.path })

  const dot = raw.indexOf('.')
  if (dot <= 0) {
    error.value = `?assign 的格式应为 <模型>.<指标>，收到：${raw}`
    return
  }
  const model = raw.slice(0, dot)
  const metric = raw.slice(dot + 1)

  // 指标存不存在，前端已经知道（health 里带着每个模型的指标清单）。
  // 让用户填完表单再被后端拒绝，是在用一次徒劳的网络往返换一个
  // 本来就能立刻回答的问题。
  const known = health.value?.models
    .find((m) => m.model === model)
    ?.metrics?.some((x) => x.name === metric)
  if (!known) {
    error.value = health.value?.models.some((m) => m.model === model)
      ? `模型「${model}」里没有指标「${metric}」。`
      : `没有已发布的模型「${model}」。责任人只能挂在生效的指标上。`
    return
  }

  const existing = owners.value?.owners.find(
    (o) => o.model === model && o.metric === metric)
  openOwner(model, metric, existing)
}

/**
 * 全部已发布指标 × 责任人。
 *
 * 数据来自 `/api/v1/health` 的 `metrics` 字段 —— 它在健康度里一并返回，
 * 省掉 N 次逐模型请求。
 */
const allMetrics = computed(() => {
  const h = health.value
  if (!h) return []
  const byKey = new Map<string, MetricOwner>()
  for (const e of owners.value?.owners ?? []) byKey.set(`${e.model}.${e.metric}`, e)
  return h.models.flatMap((m) =>
    (m.metrics ?? []).map((metric) => ({
      model: m.model,
      metric: metric.name,
      description: metric.description,
      owner: byKey.get(`${m.model}.${metric.name}`),
    })),
  )
})

function openOwner(model: string, metric: string, existing?: MetricOwner): void {
  editingOwner.value = { model, metric }
  ownerForm.value = {
    owner: existing?.owner ?? '',
    backup: existing?.backup ?? '',
    sla: existing?.sla ?? '',
    reviewDays: existing?.reviewDays != null ? String(existing.reviewDays) : '',
    description: existing?.description ?? '',
    rev: existing?.rev,
  }
  ownerError.value = ''
}

async function saveOwner(): Promise<void> {
  if (!editingOwner.value) return
  ownerSaving.value = true
  ownerError.value = ''
  try {
    await governanceApi.saveOwner({
      model: editingOwner.value.model,
      metric: editingOwner.value.metric,
      owner: ownerForm.value.owner || undefined,
      backup: ownerForm.value.backup || undefined,
      sla: ownerForm.value.sla || undefined,
      reviewDays: ownerForm.value.reviewDays === '' ? null : Number(ownerForm.value.reviewDays),
      description: ownerForm.value.description || undefined,
      rev: ownerForm.value.rev,
      by: actorName.value,
    })
    editingOwner.value = null
    await load()
  } catch (e: unknown) {
    if (e instanceof ApiError && e.isConflict) {
      ownerError.value = '有人先改了这个责任人。刷新页面看最新内容再改。'
    } else {
      ownerError.value = errorMessage(e)
    }
  } finally {
    ownerSaving.value = false
  }
}

/**
 * 删除前的确认。
 *
 * 责任人记录里写着「谁负责这个数」与交接约定 —— 那是从别处补不回来的
 * 信息。误点一下就没有了，而删除本身不可撤销（不像模型能回滚版本）。
 * 数据源页早就有这层确认，这里不该例外。
 */
const pendingDelete = ref<{ model: string; metric: string; owner?: string } | null>(null)
const deleting = ref(false)

async function confirmDeleteOwner(): Promise<void> {
  if (!pendingDelete.value) return
  deleting.value = true
  try {
    await governanceApi.deleteOwner(pendingDelete.value.model, pendingDelete.value.metric)
    pendingDelete.value = null
    await load()
  } catch (e: unknown) {
    error.value = errorMessage(e)
  } finally {
    deleting.value = false
  }
}

// ── 评论 ──

const commentModel = ref('')
const comments = ref<Comment[]>([])
const commentBody = ref('')
const commentAuthor = ref(currentIdentity.value?.username || 'console')
/** IAM 认证时评论作者固定为登录用户（服务端同样强制），不提供自填输入框。 */
const iamCommentAuthor = computed(() =>
  isIamEnabled.value && isAuthenticated.value
    ? (currentIdentity.value?.username ?? commentAuthor.value)
    : null,
)
/** 操作人（责任人保存等）：IAM 登录时用登录用户名（服务端也强制）。 */
const actorName = computed(() => iamCommentAuthor.value || commentAuthor.value || 'console')
const commentPosting = ref(false)
const commentsLoading = ref(false)

async function loadComments(): Promise<void> {
  if (!commentModel.value) {
    comments.value = []
    return
  }
  commentsLoading.value = true
  try {
    const r = await governanceApi.commentsForModel(commentModel.value)
    comments.value = r.comments
  } catch (e: unknown) {
    error.value = errorMessage(e)
  } finally {
    commentsLoading.value = false
  }
}

async function postComment(): Promise<void> {
  if (!commentModel.value || !commentBody.value.trim()) return
  commentPosting.value = true
  try {
    await governanceApi.addComment(
      `model:${commentModel.value}`, commentBody.value.trim(),
      actorName.value || undefined)
    commentBody.value = ''
    await loadComments()
  } catch (e: unknown) {
    error.value = errorMessage(e)
  } finally {
    commentPosting.value = false
  }
}

// ── 展示辅助 ──

function scoreTone(score: number): string {
  if (score >= 90) return 'score-good'
  return score >= 70 ? 'score-watch' : 'score-bad'
}

function fmtTime(iso?: string): string {
  if (!iso) return '—'
  const d = new Date(iso)
  return Number.isNaN(d.getTime()) ? iso : d.toLocaleString('zh-CN', { hour12: false })
}

function failingOf(m: ModelHealth): number {
  return m.checks.filter((c) => !c.pass).length
}

/** 没过的检查项。 */
function failingChecks(m: ModelHealth) {
  return m.checks.filter((c) => !c.pass)
}

/** 过了的检查项。默认收起，见模板里的说明。 */
function passingChecks(m: ModelHealth) {
  return m.checks.filter((c) => c.pass)
}

/** 哪些模型的「通过项」被展开了。默认全收起。 */
const expanded = ref<Record<string, boolean>>({})

function togglePassed(model: string): void {
  expanded.value = { ...expanded.value, [model]: !expanded.value[model] }
}

onMounted(async () => {
  await load()
  applyAssignQuery()
})
</script>

<template>
  <section>
    <header class="page-head">
      <div>
        <h1 class="page-title">治理</h1>
        <p class="sub">
          模型健不健康、什么时候变脏的、这些数谁负责。
          <strong>分数不是重点</strong> —— 重点是要修哪几件事。
        </p>
      </div>
      <div class="head-actions">
        <button class="btn btn-quiet" type="button" :disabled="loading" @click="load">
          {{ loading ? '加载中…' : '刷新' }}
        </button>
        <button v-if="canRunHealth" class="btn btn-primary" type="button" :disabled="running"
          @click="runHealth">
          {{ running ? '体检中…' : '立即体检' }}
        </button>
      </div>
    </header>

    <p v-if="error" class="note note-danger" role="alert">{{ error }}</p>

    <!-- 体检跑完的通知。没有变化时显式说「没有变化」——
         静默返回空列表会让人以为按钮坏了。 -->
    <div v-if="runResult" class="note" :class="runResult.length ? 'note-warn' : 'note-ok'">
      <template v-if="runResult.length === 0">
        <strong>体检完成，结论没有变化。</strong>
        分数或问题集合没跨过播报门槛 —— 这类变化不会通知，以免淹没真正要紧的。
      </template>
      <template v-else>
        <strong>体检完成，有 {{ runResult.length }} 条值得播报的变化：</strong>
        <ul class="notif-list">
          <li v-for="(n, i) in runResult" :key="i">{{ n.message }}</li>
        </ul>
      </template>
    </div>

    <!-- 总览 -->
    <div v-if="health" class="gov-summary">
      <div class="summary-card">
        <b class="mono">{{ health.summary.modelCount }}</b>
        <span>已发布模型</span>
      </div>
      <div class="summary-card" :class="{ 'summary-bad': health.summary.unusable > 0 }">
        <b class="mono">{{ health.summary.unusable }}</b>
        <span>不可用（查询会被拒）</span>
      </div>
      <div class="summary-card">
        <b class="mono">{{ health.summary.averageScore }}</b>
        <span>平均健康度</span>
      </div>
      <div class="summary-card" :class="{ 'summary-bad': health.summary.orphanOwners > 0 }">
        <b class="mono">{{ health.summary.orphanOwners }}</b>
        <span>孤儿责任人</span>
      </div>
    </div>

    <!-- 孤儿责任人：挂在已删指标上的记录。必须显式说出来 ——
         否则会以为那个数还有人在盯。 -->
    <div v-if="(health?.orphans.length ?? 0) > 0" class="banner banner-warn">
      <strong>有 {{ health!.orphans.length }} 条责任人挂在已不存在的指标上。</strong>
      指标改名或被删掉了，但责任人记录还在。去下面的清单里删掉或改挂到新名字上：
      <ul class="orphan-list">
        <li v-for="o in health!.orphans" :key="o.model + o.metric" class="mono">
          {{ o.model }}.{{ o.metric }}
          <span v-if="o.owner" class="muted">（{{ o.owner }}）</span>
        </li>
      </ul>
    </div>

    <div v-if="health && health.models.length === 0" class="note">
      还没有已发布的模型。健康度只对<strong>已发布</strong>的模型算 ——
      草稿对查询端不存在，不构成生产风险。
    </div>

    <!-- 模型健康度 -->
    <div v-if="health && health.models.length > 0" class="gov-list">
      <article v-for="m in health.models" :key="m.model" class="panel health-card">
        <div class="health-head">
          <span class="score" :class="scoreTone(m.score)">{{ m.score }}</span>
          <div class="health-title">
            <h2 class="model-name mono">{{ m.model }}</h2>
            <div class="health-meta">
              <span v-if="m.usable" class="tag tag-published">可用</span>
              <span v-else class="tag tag-danger">不可用 · {{ m.blocking }} 个阻断问题</span>
              <span class="muted">
                {{ failingOf(m) }} 项待修 ·
                责任人 {{ m.metricsWithOwner ?? 0 }}/{{ m.metricCount ?? 0 }}
                <template v-if="(m.ownersOverdue ?? 0) > 0">
                  · <strong class="overdue">{{ m.ownersOverdue }} 个复核到期</strong>
                </template>
              </span>
            </div>
          </div>
          <RouterLink class="btn btn-quiet btn-sm" :to="`/models/${m.model}`">打开模型</RouterLink>
        </div>

        <!--
          检查项：**默认只展开没过的**。

          一个 100 分的模型如果摊开 7 行绿勾，页面就成了「确认清单」，
          而用户打开这一页是为了看「要修什么」。绿勾还会把真实的问题
          挤到需要滚动才能看到的位置 —— 那正好抵消了这一页的价值。
          所以通过项收成一行可展开的摘要。
        -->
        <ul class="check-list">
          <li v-for="c in failingChecks(m)" :key="c.id" class="check">
            <span class="check-mark" aria-hidden="true">✕</span>
            <div class="check-body">
              <div class="check-title">
                {{ c.title }}
                <span class="tag"
                  :class="c.severity === 'BLOCKING' ? 'tag-danger' : 'tag-warn'">
                  {{ c.severity === 'BLOCKING' ? '阻断' : '质量' }}
                </span>
              </div>
              <p class="check-why">{{ c.why }}</p>
              <ul v-if="c.detail.length" class="check-detail">
                <li v-for="d in c.detail" :key="d" class="mono">{{ d }}</li>
              </ul>
            </div>
          </li>

          <li v-if="passingChecks(m).length" class="check-passed">
            <button
              class="check-passed-toggle"
              type="button"
              :aria-expanded="expanded[m.model] === true"
              @click="togglePassed(m.model)"
            >
              <span class="check-mark check-mark-ok" aria-hidden="true">✓</span>
              {{ passingChecks(m).length }} 项检查通过
              <span class="check-passed-hint">
                {{ expanded[m.model] ? '收起' : '展开看是哪几项' }}
              </span>
            </button>
            <ul v-if="expanded[m.model]" class="check-list check-list-passed">
              <li v-for="c in passingChecks(m)" :key="c.id" class="check check-pass">
                <span class="check-mark" aria-hidden="true">✓</span>
                <div class="check-body">
                  <div class="check-title">{{ c.title }}</div>
                </div>
              </li>
            </ul>
          </li>
        </ul>
      </article>
    </div>

    <!-- 指标责任人 -->
    <div class="panel gov-section">
      <h2 class="panel-title">
        指标责任人
        <span class="panel-sub">出问题找谁。与模型版本解耦 —— 换责任人不产生新版本。</span>
      </h2>

      <div v-if="owners" class="owner-grid">
        <div v-for="o in owners.owners" :key="o.model + o.metric" class="owner-row">
          <div class="owner-id mono">{{ o.model }}.{{ o.metric }}</div>
          <div class="owner-fields">
            <span class="owner-name">{{ o.owner || '未指派' }}</span>
            <span v-if="o.backup" class="muted">备用：{{ o.backup }}</span>
            <span v-if="o.sla" class="muted">{{ o.sla }}</span>
            <span v-if="o.overdue" class="overdue">复核到期</span>
          </div>
          <div class="owner-actions">
            <template v-if="canEditGovernance">
              <button class="btn btn-quiet btn-sm" type="button"
                @click="openOwner(o.model, o.metric, o)">编辑</button>
              <button class="btn btn-quiet btn-sm" type="button"
                @click="pendingDelete = { model: o.model, metric: o.metric, owner: o.owner }">
                删除
              </button>
            </template>
          </div>
        </div>

        <p v-if="owners.owners.length === 0" class="field-note">
          还没有指派任何责任人。在下面的「全部指标」里点「指派」。
        </p>
      </div>

      <!--
        全部指标：这是指派责任人的主要入口。
        早先只把它放在模型详情页的表单模式里 —— 而表单只在草稿状态可见，
        于是「看已发布版本」这个最常见的场景根本看不到入口。
        这里列出已发布模型的全部指标，任何时刻都能指派。
      -->
      <details class="all-metrics" :open="(owners?.owners.length ?? 0) === 0">
        <summary class="all-metrics-summary">
          全部指标（{{ allMetrics.length }}）
          <span class="muted">· 点「指派」设责任人</span>
        </summary>
        <div class="all-metrics-body">
          <div v-for="row in allMetrics" :key="row.model + '.' + row.metric" class="metric-row">
            <span class="metric-row-id mono">{{ row.model }}.{{ row.metric }}</span>
            <span class="metric-row-desc">{{ row.description || '（无说明）' }}</span>
            <span class="metric-row-owner">
              <template v-if="row.owner">{{ row.owner.owner || '未填' }}</template>
              <span v-else class="muted">未指派</span>
            </span>
            <button v-if="canEditGovernance" class="btn btn-quiet btn-sm" type="button"
              @click="openOwner(row.model, row.metric, row.owner)">
              {{ row.owner ? '编辑' : '指派' }}
            </button>
          </div>
        </div>
      </details>

      <!-- 指派表单 -->
      <div v-if="editingOwner" class="owner-form">
        <h3 class="owner-form-title mono">
          {{ editingOwner.model }}.{{ editingOwner.metric }}
        </h3>
        <div class="owner-form-grid">
          <div class="field">
            <span class="label">责任人</span>
            <UserPicker v-model="ownerForm.owner" placeholder="alice" />
          </div>
          <div class="field">
            <span class="label">备用责任人</span>
            <UserPicker v-model="ownerForm.backup" placeholder="bob" />
          </div>
          <label class="field">
            <span class="label">SLA</span>
            <input v-model="ownerForm.sla" class="input" placeholder="每日 08:00 前" />
          </label>
          <label class="field">
            <span class="label">复核周期（天）</span>
            <input v-model="ownerForm.reviewDays" class="input mono" type="number" min="0"
              placeholder="留空 = 不复核" />
          </label>
        </div>
        <label class="field">
          <span class="label">备注</span>
          <input v-model="ownerForm.description" class="input"
            placeholder="口径约定、已知问题…" />
        </label>

        <p v-if="ownerError" class="note note-danger" role="alert">{{ ownerError }}</p>

        <div class="owner-form-actions">
          <span v-if="ownerFormEmpty" class="field-note owner-form-hint">
            至少填一项。要撤掉这条记录请点「删除」。
          </span>
          <button class="btn btn-quiet" type="button" @click="editingOwner = null">取消</button>
          <button class="btn btn-primary" type="button"
            :disabled="ownerSaving || ownerFormEmpty"
            :title="ownerFormEmpty ? '至少填一项；要撤掉这条请点删除' : ''"
            @click="saveOwner">
            {{ ownerSaving ? '保存中…' : '保存' }}
          </button>
        </div>
      </div>
    </div>

    <!-- 协作评论 -->
    <div class="panel gov-section">
      <h2 class="panel-title">
        协作评论
        <span class="panel-sub">追加式 —— 能看「当时谁说了什么」，不能改。</span>
      </h2>

      <div class="comment-pick">
        <label class="field">
          <span class="label">评论哪个模型</span>
          <select v-model="commentModel" class="input" @change="loadComments">
            <option value="">选择一个模型…</option>
            <option v-for="m in health?.models ?? []" :key="m.model" :value="m.model">
              {{ m.model }}
            </option>
          </select>
        </label>
      </div>

      <div v-if="commentModel" class="comment-thread">
        <p v-if="commentsLoading" class="field-note">加载中…</p>
        <p v-else-if="comments.length === 0" class="field-note">
          还没有评论。这里适合记录「为什么这么定」—— 比如口径选择、已知的数据问题。
        </p>
        <div v-for="c in comments" :key="c.id" class="comment">
          <div class="comment-head">
            <strong>{{ c.author }}</strong>
            <span class="muted mono">{{ fmtTime(c.at) }}</span>
            <span class="comment-subject mono">{{ c.subject }}</span>
          </div>
          <p class="comment-body">{{ c.body }}</p>
        </div>

        <div v-if="canEditGovernance" class="comment-new">
          <input v-if="!iamCommentAuthor" v-model="commentAuthor" class="input comment-author"
            placeholder="你的名字" />
          <span v-else class="identity-chip comment-author mono">{{ iamCommentAuthor }}</span>
          <textarea v-model="commentBody" class="input comment-input" rows="3"
            placeholder="写下口径约定、为什么这么改、已知的问题…" />
          <div class="comment-actions">
            <span class="field-note">评论发表后不可编辑、不可删除。</span>
            <button class="btn btn-primary" type="button"
              :disabled="commentPosting || !commentBody.trim()" @click="postComment">
              {{ commentPosting ? '发表中…' : '发表' }}
            </button>
          </div>
        </div>
      </div>
    </div>

    <!-- 删除确认 -->
    <div v-if="pendingDelete" class="modal-mask" @click.self="pendingDelete = null">
      <div class="modal" role="dialog" aria-modal="true" aria-label="删除责任人">
        <h2 class="modal-title">
          删除 {{ pendingDelete.model }}.{{ pendingDelete.metric }} 的责任人？
        </h2>
        <p>
          <template v-if="pendingDelete.owner">
            「{{ pendingDelete.owner }}」的指派与交接约定会一起删掉，
            这些内容从别处补不回来。
          </template>
          <template v-else>
            这条记录会被删掉。
          </template>
          指标本身不受影响。
        </p>
        <div class="modal-actions">
          <button class="btn btn-quiet" type="button" @click="pendingDelete = null">取消</button>
          <button class="btn btn-danger" type="button" :disabled="deleting"
            @click="confirmDeleteOwner">
            {{ deleting ? '删除中…' : '确认删除' }}
          </button>
        </div>
      </div>
    </div>
  </section>
</template>

<style scoped>
/* ── 总览：四张卡。数字是「扫一眼」的信息，卡片只做分组 ── */
.gov-summary {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 14px;
  margin-bottom: var(--space-4);
}

.summary-card {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 16px 18px 15px;
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-xs);
}

.summary-card b {
  font-family: var(--font-display);
  font-size: 1.875rem;
  font-weight: 650;
  letter-spacing: -0.03em;
  line-height: 1.15;
}

.summary-card span {
  font-size: var(--text-xs);
  color: var(--ink-soft);
}

/* 有「需要动作」的数时用警示色。不是错误 —— 是「看一眼」。 */
.summary-bad b {
  color: var(--warn-ink);
}

.banner {
  margin-bottom: var(--space-4);
  padding: var(--space-3) var(--space-4);
  border: 1px solid var(--line);
  border-radius: var(--radius);
  font-size: var(--text-sm);
  line-height: 1.6;
}

.banner-warn {
  border-color: var(--warn-line);
  border-left: 3px solid var(--warn);
  background: var(--warn-soft);
  color: var(--warn-ink);
}

.orphan-list,
.notif-list {
  margin: 4px 0 0;
  padding-left: 1.2em;
}

/* ── 健康度卡 ── */
.gov-list {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
  margin-bottom: var(--space-4);
}

.health-card {
  padding: 0;
  overflow: hidden;
}

.health-head {
  display: flex;
  align-items: center;
  gap: var(--space-4);
  padding: var(--space-4);
  border-bottom: 1px solid var(--line);
}

/* 分数是这一页唯一的大数字。它不单独出现 —— 旁边永远有「待修几项」。 */
.score {
  flex: none;
  display: grid;
  place-items: center;
  width: 56px;
  height: 56px;
  border-radius: var(--radius);
  font-family: var(--font-display);
  font-size: 1.5rem;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
}

.score-good {
  background: var(--ok-soft);
  color: var(--ok-ink);
}

.score-watch {
  background: var(--warn-soft);
  color: var(--warn-ink);
}

.score-bad {
  background: var(--danger-soft);
  color: var(--danger-ink);
}

.health-title {
  flex: 1;
  min-width: 0;
}

.model-name {
  font-size: var(--text-base);
  font-weight: 600;
  letter-spacing: -0.01em;
}

.health-meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
  margin-top: 4px;
  font-size: var(--text-xs);
  color: var(--ink-faint);
}

.overdue {
  color: var(--warn-ink);
  font-weight: 600;
}

/* ── 检查项 ── */
.check-list {
  margin: 0;
  padding: 0;
  list-style: none;
}

.check {
  display: flex;
  gap: var(--space-3);
  padding: var(--space-3) var(--space-4);
  border-bottom: 1px solid var(--line);
}

.check:last-child {
  border-bottom: none;
}

.check-mark {
  flex: none;
  width: 1.1em;
  color: var(--danger);
  font-weight: 700;
}

.check-pass .check-mark {
  color: var(--ok);
}

/* 通过项收成一行。它是「已确认没事」，不该和待修的抢注意力，
   也不该占掉首屏。 */
.check-passed {
  border-top: 1px solid var(--line);
}

.check-passed-toggle {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  width: 100%;
  padding: var(--space-2) var(--space-4);
  border: none;
  background: transparent;
  font-size: var(--text-xs);
  color: var(--ink-soft);
  text-align: left;
  cursor: pointer;
}

.check-passed-toggle:hover {
  background: var(--surface-sunk);
}

.check-mark-ok {
  color: var(--ok);
}

.check-passed-hint {
  margin-left: auto;
  color: var(--ink-faint);
}

.check-list-passed .check {
  padding-top: var(--space-2);
  padding-bottom: var(--space-2);
}

.check-pass {
  opacity: 0.55;
}

.check-body {
  flex: 1;
  min-width: 0;
}

.check-title {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
  font-size: var(--text-sm);
  font-weight: 500;
}

.check-why {
  margin-top: 4px;
  font-size: var(--text-xs);
  line-height: 1.6;
  color: var(--ink-soft);
}

.check-detail {
  margin: 6px 0 0;
  padding-left: 1.1em;
  font-size: var(--text-xs);
  line-height: 1.7;
  color: var(--danger-ink);
}

/* ── 责任人 ── */
.gov-section {
  margin-bottom: var(--space-4);
}

.owner-grid {
  display: flex;
  flex-direction: column;
  gap: 0;
}

.owner-row {
  display: flex;
  align-items: center;
  gap: var(--space-3);
  padding: var(--space-3) var(--space-2);
  margin: 0 calc(var(--space-2) * -1);
  border-bottom: 1px solid var(--line);
  border-radius: var(--radius-sm);
  transition: background-color var(--duration-fast) var(--ease-out);
}

.owner-row:hover {
  background: var(--surface-sunk);
}

.owner-row:last-child {
  border-bottom: none;
}

.owner-id {
  flex: none;
  width: 40%;
  font-size: var(--text-sm);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.owner-fields {
  flex: 1;
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2);
  font-size: var(--text-xs);
}

.owner-name {
  font-weight: 500;
}

.owner-actions {
  flex: none;
  display: flex;
  gap: 4px;
}

.all-metrics {
  margin-top: var(--space-4);
  border-top: 1px solid var(--line);
  padding-top: var(--space-3);
}

.all-metrics-summary {
  font-size: var(--text-sm);
  font-weight: 500;
  cursor: pointer;
}

.all-metrics-body {
  margin-top: var(--space-2);
}

.metric-row {
  display: flex;
  align-items: center;
  gap: var(--space-3);
  padding: var(--space-2) 0;
  border-bottom: 1px solid var(--line);
  font-size: var(--text-xs);
}

.metric-row:last-child {
  border-bottom: none;
}

.metric-row-id {
  flex: none;
  width: 30%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.metric-row-desc {
  flex: 1;
  min-width: 0;
  color: var(--ink-soft);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.metric-row-owner {
  flex: none;
  width: 14%;
  text-align: right;
}

.owner-form {
  margin-top: var(--space-4);
  padding: var(--space-4);
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--surface-sunk);
}

.owner-form-title {
  margin-bottom: var(--space-3);
  font-size: var(--text-sm);
  font-weight: 600;
}

.owner-form-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: var(--space-3);
}

.owner-form-hint {
  margin-right: auto;
}

.owner-form-actions {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: var(--space-2);
  margin-top: var(--space-3);
}

/* ── 评论 ── */
.comment-pick {
  max-width: 320px;
  margin-bottom: var(--space-3);
}

.comment-thread {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}

.comment {
  padding: var(--space-3);
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--surface-sunk);
}

.comment-head {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: var(--space-2);
  font-size: var(--text-xs);
}

.comment-subject {
  margin-left: auto;
  font-size: 10.5px;
  color: var(--ink-faint);
}

.comment-body {
  margin-top: 6px;
  font-size: var(--text-sm);
  line-height: 1.65;
  white-space: pre-wrap;
}

.comment-new {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  margin-top: var(--space-2);
}

.comment-author {
  max-width: 240px;
}

.comment-input {
  resize: vertical;
  min-height: 72px;
}

.comment-actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-2);
}

.muted {
  color: var(--ink-faint);
}

/* ── 窄屏 ── */
@media (max-width: 1024px) {
  .gov-summary {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

@media (max-width: 700px) {
  .gov-summary {
    gap: 8px;
  }

  /*
   * 指标行在窄屏改成两行：
   *
   *   第一行：[指标名 ............] [责任人] [按钮]
   *   第二行：[说明，可换行]
   *
   * 原来照搬桌面的三栏比例（名字 30% / 说明 flex / 责任人 14%），
   * 375px 下名字只剩 110px —— 「retail.refund_amount」被截成
   * 「retail.refund_…」，而名字正是用户用来认这一行的那一列。
   *
   * 名字不能给 100% 宽度：flex-wrap 下它会独占一行，把责任人跟按钮
   * 挤到下一行、说明再挤到第三行 —— 变成三行且顺序全乱。
   * 让它 flex:1 吃剩余宽度，其余两个 flex:none 跟在同一行。
   */
  .metric-row {
    flex-wrap: wrap;
    gap: 4px var(--space-2);
    align-items: center;
  }

  .metric-row-id {
    flex: 1 1 auto;
    width: auto;
    min-width: 0;
    overflow: visible;
    white-space: normal;
    word-break: break-all;
  }

  .metric-row-owner {
    flex: none;
    width: auto;
    text-align: right;
  }

  .metric-row > button {
    flex: none;
  }

  /* 说明另起一行，占满整行、允许换行。它是辅助信息，不该抢名字的位置。 */
  .metric-row-desc {
    flex-basis: 100%;
    order: 9;
    overflow: visible;
    white-space: normal;
  }

  .health-head {
    flex-wrap: wrap;
    gap: var(--space-3);
  }

  .owner-form-grid {
    grid-template-columns: minmax(0, 1fr);
  }

  .owner-row {
    flex-wrap: wrap;
  }

  .owner-id {
    width: 100%;
  }

  .owner-actions {
    margin-left: auto;
  }
}
</style>
