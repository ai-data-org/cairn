<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { api, type IamRole, type PolicyMatrix, type PolicyMatrixCell } from '../api/admin'
import { errorMessage } from '../api/http'

/**
 * 权限矩阵：角色 × 资源 → 最终判定。
 *
 * 只读视图 —— 规则仍按顺序匹配、第一条命中生效（ADR-0025）。
 * 矩阵只是把 `canUseDataset` / `canUseMetric` 的结果摊开，省得在几十条
 * 规则里靠脑推「这个角色到底能看到什么」。
 *
 * 行级条件里的 `$attr.xxx` 原样显示：真去查时取不到属性会拒绝，
 * 矩阵不应把它简化成「不限」。
 */

const loading = ref(false)
const error = ref('')
const matrix = ref<PolicyMatrix | null>(null)

/** IAM 角色目录（可选增强）：矩阵列头显示「角色码 · 显示名」。拿不到静默忽略。 */
const iamRoleNames = ref<Record<string, string>>({})

async function loadRoleNames(): Promise<void> {
  try {
    const res = await api.iamRoles()
    if (!res.enabled) return
    const map: Record<string, string> = {}
    for (const r of res.roles as IamRole[]) {
      if (r.name) map[r.code] = r.name
    }
    iamRoleNames.value = map
  } catch {
    // 目录是可选增强，不可用不影响矩阵本身
  }
}

async function load(): Promise<void> {
  loading.value = true
  error.value = ''
  try {
    matrix.value = await api.getPolicyMatrix()
    void loadRoleNames()
  } catch (e: unknown) {
    error.value = errorMessage(e)
  } finally {
    loading.value = false
  }
}

onMounted(load)

const roles = computed(() => matrix.value?.roles ?? [])

function roleLabel(role: string): string {
  if (role === '__anonymous__') return '无角色'
  const n = iamRoleNames.value[role]
  return n ? `${role} · ${n}` : role
}

/** 矩阵列头提示：角色码是规则里引用的值，显示名来自 IAM 目录。 */
function roleTitle(role: string): string {
  if (role === '__anonymous__') return '未匹配任何角色的主体'
  const n = iamRoleNames.value[role]
  return n ? `${role}（IAM：${n}）` : `${role}（IAM 目录中未找到，可能是手工填写的角色码）`
}

function cellOf(cells: Record<string, PolicyMatrixCell>, role: string): PolicyMatrixCell | undefined {
  return cells[role]
}

function filterText(cell: PolicyMatrixCell): string {
  if (!cell.rowScope || cell.rowScope.kind !== 'RESTRICTED') return ''
  return (cell.rowScope.filters ?? [])
    .map((f) => `${f.field} ${f.operator} ${f.value ?? ''}`.trim())
    .join(' AND ')
}
</script>

<template>
  <div>
    <p v-if="error" class="note note-danger" role="alert">{{ error }}</p>
    <div v-else-if="loading" class="note">加载中…</div>

    <template v-else-if="matrix">
      <div v-if="matrix.enforced === false" class="banner banner-info">
        <strong>服务以 <code class="code-inline">--open</code> 运行，查询侧全放行。</strong>
        矩阵反映的是<strong>如果策略生效会怎样</strong>。
      </div>
      <div v-if="matrix.note" class="banner banner-warn">{{ matrix.note }}</div>

      <div v-if="matrix.models.length === 0" class="note">
        还没有已发布的模型 —— 矩阵需要至少一个已发布模型才能计算。
      </div>

      <section v-for="m in matrix.models" :key="m.name" class="matrix-model">
        <h2 class="matrix-model-title">
          模型 <code class="code-inline mono">{{ m.name }}</code>
          <span class="matrix-default">未命中规则时按 default: {{ matrix.default }} 处理</span>
        </h2>

        <div class="table-card">
          <div class="table-wrap">
            <table class="data matrix-table">
              <thead>
                <tr>
                  <th class="col-resource">表</th>
                  <th v-for="r in roles" :key="r" class="col-role" :class="{ 'col-anon': r === '__anonymous__' }"
                    :title="roleTitle(r)">
                    {{ roleLabel(r) }}
                  </th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="d in m.datasets" :key="'d-' + d.name">
                  <td class="resource-cell" data-label="表">
                    <span class="mono">{{ d.name }}</span>
                  </td>
                  <td v-for="r in roles" :key="r" class="cell" data-label="角色">
                    <template v-if="cellOf(d.cells, r)">
                      <span class="tag"
                        :class="cellOf(d.cells, r)!.verdict === 'ALLOW' ? 'tag-published' : 'tag-danger'">
                        {{ cellOf(d.cells, r)!.verdict }}
                      </span>
                      <div v-if="cellOf(d.cells, r)!.rule" class="cell-rule">
                        {{ cellOf(d.cells, r)!.rule }}
                      </div>
                      <div v-if="filterText(cellOf(d.cells, r)!)" class="cell-detail mono">
                        行级：{{ filterText(cellOf(d.cells, r)!) }}
                      </div>
                      <div v-if="cellOf(d.cells, r)!.maskedFields?.length" class="cell-detail mono">
                        脱敏：{{ cellOf(d.cells, r)!.maskedFields!.join(', ') }}
                      </div>
                    </template>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>

        <div v-if="m.metrics.length" class="table-card matrix-metrics">
          <div class="table-wrap">
            <table class="data matrix-table">
              <thead>
                <tr>
                  <th class="col-resource">指标</th>
                  <th v-for="r in roles" :key="r" class="col-role" :class="{ 'col-anon': r === '__anonymous__' }"
                    :title="roleTitle(r)">
                    {{ roleLabel(r) }}
                  </th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="x in m.metrics" :key="'m-' + x.name">
                  <td class="resource-cell" data-label="指标">
                    <span class="mono">{{ x.name }}</span>
                    <span v-if="x.owner" class="metric-owner mono">· {{ x.owner }}</span>
                  </td>
                  <td v-for="r in roles" :key="r" class="cell" data-label="角色">
                    <template v-if="cellOf(x.cells, r)">
                      <span class="tag"
                        :class="cellOf(x.cells, r)!.verdict === 'ALLOW' ? 'tag-published' : 'tag-danger'">
                        {{ cellOf(x.cells, r)!.verdict }}
                      </span>
                      <div v-if="cellOf(x.cells, r)!.rule" class="cell-rule">
                        {{ cellOf(x.cells, r)!.rule }}
                      </div>
                    </template>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>
      </section>

      <p class="field-note">
        指标按「先指标规则、再所属表的规则、最后 default」判定；表只看表级规则。
        默认拒绝（<code class="code-inline">default: deny</code>）时，没有被规则放行的资源显示 DENY。
      </p>
    </template>
  </div>
</template>

<style scoped>
.banner {
  margin-bottom: var(--space-3);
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
.banner-info {
  border-color: var(--accent-line);
  border-left: 3px solid var(--accent);
  background: var(--accent-soft);
  color: var(--accent-ink);
}

.matrix-model { margin-bottom: var(--space-5); }
.matrix-model-title {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: var(--space-2);
  margin-bottom: var(--space-3);
  font-size: var(--text-base);
}
.matrix-default { font-size: var(--text-xs); font-weight: 400; color: var(--ink-faint); }
.matrix-metrics { margin-top: var(--space-3); }

.matrix-table th.col-role { text-align: left; }
.col-resource { min-width: 140px; }
.col-anon { color: var(--ink-faint); }
.resource-cell { vertical-align: top; }
.cell { vertical-align: top; white-space: normal; min-width: 150px; }
.cell-rule {
  margin-top: 4px;
  font-size: var(--text-xs);
  color: var(--ink-soft);
  line-height: 1.5;
}
.cell-detail {
  margin-top: 4px;
  font-size: var(--text-xs);
  color: var(--ink-faint);
  line-height: 1.5;
  word-break: break-word;
}
.metric-owner { margin-left: 4px; color: var(--ink-faint); font-size: var(--text-xs); }
</style>
