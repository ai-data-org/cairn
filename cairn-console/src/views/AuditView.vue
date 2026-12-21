<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { api, type AuditEntry, type AuditPage, type RejectionStats } from '../api/admin'
import { errorMessage } from '../api/http'

/**
 * 审计查询：谁、什么时候、查了什么、结果如何。
 *
 * ## 这一页为什么必须存在
 *
 * 合规的第一问永远是「谁在什么时候查了什么」。此前审计数据**写进去了但没人能读** ——
 * 只有影响面分析会用它。也就是说，出了数据泄露的疑问时，
 * 运维只能去数据库里手写 SQL。
 *
 * ## 为什么不展示参数值
 *
 * 审计表里有 `params`，那是筛选条件的**值**。列表页展示它等于给了
 * 一个「按身份证号反查谁查过这个身份证号」的入口。所以这里只显示
 * 筛选**字段名**，不显示值 —— 后者要按流程单独申请。
 *
 * ## 「查不了」与「没有记录」必须分开说
 *
 * 没接审计库时，列表是空的。如果显示成「没有记录」，合规审计会得出
 * 「这段时间没人查过敏感数据」这种错误结论。所以后端返回 `available`，
 * 这里据此显示完全不同的两段话。
 */

const days = ref(7)
const userId = ref('')
const outcome = ref('')
const keyword = ref('')
const page = ref(1)
const size = 50

const loading = ref(false)
const error = ref('')
const result = ref<AuditPage | null>(null)
const rejectionStats = ref<RejectionStats | null>(null)

const entries = computed<AuditEntry[]>(() => result.value?.entries ?? [])
const available = computed(() => result.value?.available === true)
const total = computed(() => result.value?.total ?? 0)
const pageCount = computed(() => Math.max(1, Math.ceil(total.value / size)))

/**
 * 当前筛选条件说人话。
 *
 * 空态只说「没有记录」会让人忘记自己还开着某个筛选 ——
 * 尤其是「最近 7 天」这个默认值，它是最容易造成误判的一个。
 */
const filterSummary = computed(() => {
  const parts = [`最近 ${days.value} 天`]
  if (userId.value.trim()) parts.push(`用户「${userId.value.trim()}」`)
  if (outcome.value) parts.push(`结论「${outcome.value}」`)
  if (keyword.value.trim()) parts.push(`关键字「${keyword.value.trim()}」`)
  return parts.join(' · ')
})

async function load(): Promise<void> {
  loading.value = true
  error.value = ''
  try {
    const [pageResult, stats] = await Promise.all([
      api.queryAudit({
        days: days.value,
        user: userId.value.trim() || undefined,
        outcome: outcome.value || undefined,
        q: keyword.value.trim() || undefined,
        page: page.value,
        size,
      }),
      api.rejectionStats(days.value).catch(() => null),
    ])
    result.value = pageResult
    rejectionStats.value = stats
  } catch (e: unknown) {
    error.value = errorMessage(e)
    result.value = null
    rejectionStats.value = null
  } finally {
    loading.value = false
  }
}

/**
 * 改筛选条件时回到第一页。
 *
 * 不回的话，用户在「第 5 页」改关键字会看到空列表 ——
 * 因为新条件下只有 2 页。
 */
function applyFilters(): void {
  page.value = 1
  void load()
}

watch([days, outcome], applyFilters)
watch(page, load)

let searchTimer: ReturnType<typeof setTimeout> | undefined
watch([userId, keyword], () => {
  if (searchTimer) clearTimeout(searchTimer)
  searchTimer = setTimeout(applyFilters, 300)
})

function reset(): void {
  days.value = 7
  userId.value = ''
  outcome.value = ''
  keyword.value = ''
  page.value = 1
  void load()
}

/** 时间显示到秒 —— 审计要能对齐到具体一次请求。 */
function fmtTime(iso: string | undefined): string {
  if (!iso) return '—'
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return '—'
  const p = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} `
    + `${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`
}

const OUTCOME_TONE: Record<string, string> = {
  EXECUTED: 'tag-published',
  COMPILED: 'tag',
  REJECTED: 'tag-warn',
  FAILED: 'tag-danger',
}

/**
 * 结论的中文说法。
 *
 * 直接用 EXECUTED / REJECTED 会让非工程背景的合规人员读不懂，
 * 而这一页的读者很可能不是工程师。
 */
const OUTCOME_LABEL: Record<string, string> = {
  EXECUTED: '已执行',
  COMPILED: '只编译',
  REJECTED: '被拒',
  FAILED: '失败',
}

/** 谁来修的标签与说明。未知值不猜，显示原样。 */
const FIXABLE_LABEL: Record<string, string> = {
  AGENT: '调用方可改',
  MODEL_AUTHOR: '改模型',
  ADMIN: '找管理员',
}

const FIXABLE_TONE: Record<string, string> = {
  AGENT: 'tag',
  MODEL_AUTHOR: 'tag-warn',
  ADMIN: 'tag-danger',
}

function fixableLabel(v: string | undefined): string {
  if (!v) return '未知'
  return FIXABLE_LABEL[v] ?? v
}

/** 展开 SQL 的那一行。一次只看一条 —— 同时展开多条会看不出是哪条。 */
const openTrace = ref<string | null>(null)

function toggleSql(traceId: string): void {
  openTrace.value = openTrace.value === traceId ? null : traceId
}

onMounted(load)
</script>

<template>
  <section>
    <header class="page-head">
      <div>
        <h1 class="page-title">审计</h1>
        <p class="sub">
          谁在什么时候查了什么、结果如何。审计只记<strong>意图与事实</strong>，
          不记返回的数据；筛选条件的<strong>字段名</strong>会记，<strong>值不记</strong>。
        </p>
      </div>
      <div class="head-actions">
        <button class="btn btn-quiet" type="button" :disabled="loading" @click="load">
          {{ loading ? '查询中…' : '刷新' }}
        </button>
      </div>
    </header>

    <p v-if="error" class="note note-danger" role="alert">{{ error }}</p>

    <!-- 工具栏 -->
    <div class="toolbar-card">
      <div class="toolbar">
        <label class="search">
          <svg class="search-icon" viewBox="0 0 16 16" fill="none" aria-hidden="true">
            <circle cx="7" cy="7" r="4.5" stroke="currentColor" stroke-width="1.4" />
            <path d="m10.5 10.5 3 3" stroke="currentColor" stroke-width="1.4"
              stroke-linecap="round" />
          </svg>
          <input
            v-model="keyword"
            type="search"
            placeholder="搜索指标、维度或用户…"
            aria-label="搜索审计记录"
          />
        </label>
        <input
          v-model="userId"
          class="input audit-user"
          placeholder="按用户精确筛选"
          aria-label="按用户筛选"
        />
        <select v-model="outcome" class="select" aria-label="按结论筛选">
          <option value="">全部结论</option>
          <option value="EXECUTED">已执行</option>
          <option value="REJECTED">被拒</option>
          <option value="COMPILED">只编译</option>
          <option value="FAILED">失败</option>
        </select>
        <select v-model.number="days" class="range" aria-label="时间范围">
          <option :value="1">最近 1 天</option>
          <option :value="7">最近 7 天</option>
          <option :value="30">最近 30 天</option>
          <option :value="90">最近 90 天</option>
        </select>
        <button class="reset" type="button" @click="reset">清空</button>
      </div>
    </div>

    <!-- 查不了 ≠ 没有记录 -->
    <div v-if="result && !available" class="note note-warn" role="alert">
      <strong>查不到审计记录。</strong>
      {{ result.reason }}
    </div>

    <template v-else-if="result && available">
      <!-- 统计：结论分布 + 高频拒绝原因。后者是策略写错还是策略太松的直接信号 -->
      <div v-if="result.stats" class="audit-stats">
        <div class="audit-stat-card">
          <div class="audit-stat-title">结论分布</div>
          <div class="outcome-bars">
            <div
              v-for="(n, k) in result.stats.byOutcome"
              :key="k"
              class="outcome-bar"
            >
              <span class="tag" :class="OUTCOME_TONE[k] || 'tag'">
                {{ OUTCOME_LABEL[k] || k }}
              </span>
              <b class="mono">{{ n }}</b>
            </div>
            <p v-if="Object.keys(result.stats.byOutcome).length === 0" class="field-note">
              这段时间没有记录。
            </p>
          </div>
        </div>

        <div class="audit-stat-card">
          <div class="audit-stat-title">
            高频拒绝原因
            <span class="panel-sub">策略写错（MISCONFIGURED）与策略没收紧（FORBIDDEN）是两种问题</span>
          </div>
          <ul v-if="result.stats.topReasons.length" class="top-list">
            <li v-for="r in result.stats.topReasons" :key="r.key">
              <span class="mono top-key">{{ r.key }}</span>
              <span class="mono top-count">{{ r.count }}</span>
            </li>
          </ul>
          <p v-else class="field-note">这段时间没有拒绝记录。</p>
        </div>

        <div class="audit-stat-card">
          <div class="audit-stat-title">
            被拒最多的形状
            <span class="panel-sub">谁 + 什么指标 + 为什么。指向一件具体的事</span>
          </div>
          <ul v-if="result.stats.topDeniedShapes?.length" class="top-list">
            <li v-for="d in result.stats.topDeniedShapes" :key="d.key">
              <span class="mono top-key">{{ d.key }}</span>
              <span class="mono top-count">{{ d.count }}</span>
            </li>
          </ul>
          <p v-else class="field-note">这段时间没有被拒的查询。</p>
        </div>

        <div class="audit-stat-card">
          <div class="audit-stat-title">最常被查的指标</div>
          <ul v-if="result.stats.topMetrics.length" class="top-list">
            <li v-for="m in result.stats.topMetrics" :key="m.key">
              <span class="mono top-key">{{ m.key }}</span>
              <span class="mono top-count">{{ m.count }}</span>
            </li>
          </ul>
          <p v-else class="field-note">没有指标查询记录。</p>
        </div>

        <div class="audit-stat-card">
          <div class="audit-stat-title">最活跃的用户</div>
          <ul v-if="result.stats.topUsers.length" class="top-list">
            <li v-for="u in result.stats.topUsers" :key="u.key">
              <span class="mono top-key">{{ u.key }}</span>
              <span class="mono top-count">{{ u.count }}</span>
            </li>
          </ul>
          <p v-else class="field-note">没有用户记录。</p>
        </div>
      </div>

      <!-- 拒绝统计：不只数次数，还给「谁来修 / 怎么修 / 哪条关系受影响」——
           把拒绝变成一份可执行的模型修复清单（路线 L3.3）。 -->
      <div v-if="rejectionStats" class="rejection-panel">
        <div class="rejection-head">
          <h2 class="rejection-title">
            拒绝统计
            <span class="panel-sub">最近 {{ rejectionStats.days ?? days }} 天 · 按原因聚合 · 「拒绝」本身是正常结果，重复出现才说明模型或策略该改了</span>
          </h2>
          <span v-if="rejectionStats.available" class="rejection-total mono">
            共 {{ rejectionStats.totalRejections ?? 0 }} 次被拒
          </span>
        </div>

        <div v-if="!rejectionStats.available" class="note note-warn" role="alert">
          <strong>查不到拒绝统计。</strong>
          {{ rejectionStats.reason }}
        </div>

        <template v-else>
          <div v-if="(rejectionStats.byReason?.length ?? 0) === 0" class="note">
            这段时间没有被拒的查询 —— 没有需要修的拒绝原因。
          </div>

          <template v-else>
            <div v-if="rejectionStats.byFixableBy" class="fixable-bars">
              <span
                v-for="(n, k) in rejectionStats.byFixableBy"
                :key="k"
                class="fixable-chip"
              >
                <span class="tag" :class="FIXABLE_TONE[k] || 'tag'">{{ fixableLabel(k) }}</span>
                <b class="mono">{{ n }}</b>
              </span>
            </div>

            <ul class="rejection-list">
              <li
                v-for="r in rejectionStats.byReason"
                :key="r.reason"
                class="rejection-item"
              >
                <div class="rejection-item-head">
                  <span class="mono rejection-reason">{{ r.reason }}</span>
                  <span class="tag" :class="FIXABLE_TONE[r.fixableBy || ''] || 'tag'">
                    {{ fixableLabel(r.fixableBy) }}
                  </span>
                  <span class="mono rejection-count">{{ r.count }} 次</span>
                </div>
                <p class="rejection-hint">{{ r.hint }}</p>
                <p v-if="r.suggestion" class="rejection-suggestion">
                  <span class="rejection-label">怎么修</span>
                  {{ r.suggestion }}
                </p>
                <p v-if="r.affectedRelationships?.length" class="rejection-relations">
                  <span class="rejection-label">受影响关系</span>
                  <span
                    v-for="rel in r.affectedRelationships"
                    :key="rel"
                    class="mono rejection-rel"
                  >{{ rel }}</span>
                </p>
              </li>
            </ul>
          </template>
        </template>
      </div>

      <!-- 空态：说清是「这个条件没有」而不是「系统没有」 -->
      <div v-if="entries.length === 0" class="note list-empty">
        <p><strong>这个条件下没有审计记录。</strong></p>
        <p>当前条件：{{ filterSummary }}。</p>
        <button class="btn btn-quiet btn-sm" type="button" @click="reset">清空筛选</button>
      </div>

      <template v-else>
        <div class="table-card">
          <table class="data">
            <thead>
              <tr>
                <th>时间</th>
                <th>用户</th>
                <th>结论</th>
                <th>指标</th>
                <th>维度</th>
                <th>筛选字段</th>
                <th class="num">行数</th>
                <th class="num">耗时</th>
                <th class="col-actions">详情</th>
              </tr>
            </thead>
            <tbody>
              <template v-for="e in entries" :key="e.traceId">
                <tr>
                  <td class="time mono" data-label="时间">{{ fmtTime(e.at) }}</td>
                  <td data-label="用户">
                    <span class="mono">{{ e.userId }}</span>
                    <span v-if="e.roles.length" class="role-note mono">
                      {{ e.roles.join(',') }}
                    </span>
                  </td>
                  <td data-label="结论">
                    <span class="tag" :class="OUTCOME_TONE[e.outcome] || 'tag'">
                      {{ OUTCOME_LABEL[e.outcome] || e.outcome }}
                    </span>
                    <span v-if="e.reason" class="reason mono">{{ e.reason }}</span>
                  </td>
                  <td data-label="指标">
                    <span v-if="e.metrics.length" class="mono">{{ e.metrics.join(', ') }}</span>
                    <span v-else class="muted">—</span>
                  </td>
                  <td data-label="维度">
                    <span v-if="e.groupBy.length" class="mono">{{ e.groupBy.join(', ') }}</span>
                    <span v-else class="muted">—</span>
                  </td>
                  <td data-label="筛选字段">
                    <span v-if="e.filterFields.length" class="mono">
                      {{ e.filterFields.join(', ') }}
                    </span>
                    <span v-else class="muted">—</span>
                  </td>
                  <td class="num" data-label="行数">
                    {{ e.rowCount ?? '—' }}<span v-if="e.truncated" class="trunc-mark">*</span>
                  </td>
                  <td class="num" data-label="耗时">
                    {{ e.elapsedMs != null ? `${e.elapsedMs}ms` : '—' }}
                  </td>
                  <td class="col-actions">
                    <button
                      v-if="e.sql || e.errorMsg"
                      class="act"
                      type="button"
                      @click="toggleSql(e.traceId)"
                    >
                      {{ openTrace === e.traceId ? '收起' : 'SQL' }}
                    </button>
                    <span v-else class="muted">—</span>
                  </td>
                </tr>
                <tr v-if="openTrace === e.traceId" class="sql-row">
                  <td colspan="9">
                    <p v-if="e.errorMsg" class="note note-danger">{{ e.errorMsg }}</p>
                    <pre v-if="e.sql" class="code-block">{{ e.sql }}</pre>
                    <p class="field-note">
                      trace <code class="code-inline">{{ e.traceId }}</code>
                      <template v-if="e.truncated"> · 行数因上限被截断</template>
                    </p>
                  </td>
                </tr>
              </template>
            </tbody>
          </table>
        </div>

        <div class="pager">
          <button type="button" :disabled="page <= 1" @click="page--">上一页</button>
          <button type="button" class="pager-current">{{ page }}</button>
          <button type="button" :disabled="page >= pageCount" @click="page++">下一页</button>
          <span class="pager-total">共 {{ total }} 条 · 每页 {{ size }}</span>
        </div>
      </template>
    </template>

    <div v-else-if="loading" class="note">查询中…</div>
  </section>
</template>

<style scoped>
.audit-user {
  width: 170px;
  flex: none;
}

/* ── 统计卡：四列，窄屏两列 ── */
/* 三列。五张卡时是 3 + 2，比 auto-fit 的「4 + 1」好看 ——
   后者会让最后一张孤零零占满整行，看起来像加载失败。
   两张卡时它们会各占一格，留白在右边，也不会拉伸变形。 */
.audit-stats {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 14px;
  margin-bottom: 16px;
}

@media (max-width: 700px) {
  .audit-stats {
    grid-template-columns: minmax(0, 1fr);
  }
}

@media (max-width: 640px) {
  .audit-stats {
    gap: 8px;
  }
}

.audit-stat-card {
  padding: 16px 18px;
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-xs);
  min-width: 0;
}

.audit-stat-title {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 8px;
  margin-bottom: 12px;
  padding-bottom: 8px;
  border-bottom: 1px solid var(--line);
  font-size: var(--text-sm);
  font-weight: 650;
  letter-spacing: -0.01em;
}

.outcome-bars {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.outcome-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-2);
}

.top-list {
  display: flex;
  flex-direction: column;
  gap: 4px;
  margin: 0;
  padding: 0;
  list-style: none;
}

.top-list li {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: var(--space-2);
  font-size: var(--text-xs);
}

.top-list { gap: 2px; }

.top-list li {
  padding: 4px 0;
  border-bottom: 1px dashed var(--line);
}

.top-list li:last-child { border-bottom: none; }

.top-key {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--ink-soft);
}

.top-count {
  flex: none;
  font-weight: 600;
  color: var(--ink);
}

/* ── 拒绝统计面板 ── */
.rejection-panel {
  margin-bottom: 16px;
  padding: 16px 18px;
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-xs);
}

.rejection-head {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  justify-content: space-between;
  gap: 4px 12px;
  margin-bottom: 12px;
  padding-bottom: 8px;
  border-bottom: 1px solid var(--line);
}

.rejection-title {
  margin: 0;
  font-size: var(--text-sm);
  font-weight: 650;
  letter-spacing: -0.01em;
}

.rejection-title .panel-sub {
  display: block;
  margin-top: 2px;
  font-weight: 400;
  font-size: var(--text-xs);
  color: var(--ink-faint);
}

.rejection-total {
  flex: none;
  font-size: var(--text-xs);
  color: var(--ink-soft);
}

.fixable-bars {
  display: flex;
  flex-wrap: wrap;
  gap: 8px 14px;
  margin-bottom: 12px;
}

.fixable-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: var(--text-xs);
}

.rejection-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
  margin: 0;
  padding: 0;
  list-style: none;
}

.rejection-item {
  padding: 10px 12px;
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--surface-sunk);
}

.rejection-item-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px 8px;
  margin-bottom: 4px;
}

.rejection-reason {
  font-size: var(--text-xs);
  font-weight: 650;
  color: var(--ink);
}

.rejection-count {
  margin-left: auto;
  font-size: var(--text-xs);
  font-weight: 600;
  color: var(--ink-soft);
}

.rejection-hint {
  margin: 0 0 4px;
  font-size: var(--text-xs);
  line-height: 1.55;
  color: var(--ink-soft);
}

.rejection-suggestion,
.rejection-relations {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 4px 8px;
  margin: 2px 0 0;
  font-size: var(--text-xs);
  color: var(--ink-soft);
}

.rejection-label {
  flex: none;
  padding: 0 5px;
  border-radius: 4px;
  background: var(--off-soft);
  color: var(--ink-faint);
  font-size: 0.625rem;
  font-weight: 600;
  letter-spacing: 0.02em;
}

.rejection-rel {
  padding: 0 5px;
  border-radius: 4px;
  background: var(--surface);
  border: 1px solid var(--line);
  color: var(--ink);
}

/* ── 表格里的细节 ── */
.role-note {
  display: block;
  font-size: 0.6875rem;
  color: var(--ink-faint);
}

.reason {
  display: block;
  font-size: 0.6875rem;
  color: var(--warn-ink);
}

.muted {
  color: var(--ink-faint);
}

.trunc-mark {
  color: var(--warn-ink);
  font-weight: 700;
}

.sql-row td {
  padding-top: 0;
  background: var(--surface-sunk);
}

.sql-row .code-block {
  max-height: 320px;
  overflow: auto;
}

/* 手机上筛选行改成两列网格。
   原来是 flex 一行塞四个控件：搜索框占满一行后，剩下的用户框、两个下拉、
   清空按钮平分 321px —— 用户框只剩 71px（placeholder 一个字都看不见），
   两个下拉各 89px，「全部结论」被截成「全部结」。
   截断的筛选控件读不出当前选了什么，等于筛选条件不可见。 */
@media (max-width: 640px) {
  .toolbar {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    align-items: center;
  }

  .search,
  .audit-user {
    grid-column: 1 / -1;
  }

  .audit-user {
    width: 100%;
    flex: none;
  }

  .toolbar .select,
  .toolbar .range {
    width: 100%;
    min-width: 0;
    flex: none;
  }

  /* 清空按钮独占一行、靠右 —— 它作用于上面所有筛选条件，
     靠右与「重置」的常规位置一致，也不会和下拉抢宽度。 */
  .reset {
    grid-column: 1 / -1;
    justify-self: end;
    padding: 0 4px;
  }
}
</style>
