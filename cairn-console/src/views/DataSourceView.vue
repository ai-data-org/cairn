<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { api, type DataSourceEntry } from '../api/admin'
import { ApiError, errorMessage } from '../api/http'
import { can, currentIdentity } from '../composables/useSession'
import { P } from '../permissions'

/**
 * 数据源注册：模型里的 dataset 通过 `source` 前缀引用这里的数据源。
 *
 * ## 密码如何保存
 *
 * 密码在配置台填写，服务端用主密钥（CAIRN_MASTER_KEY）AES-256-GCM 加密后
 * 存进 cairn_datasource.password_enc；页面与接口永远不返回明文或密文，
 * 只返回是否已设置。连接池参数也随数据源一起登记。
 *
 * ## 为什么要有「试连」
 *
 * 「配好了」和「连得上」是两件事。没有试连的话，第一个发现连不上的人
 * 是业务方 —— 他拿到的是一个 FORBIDDEN 或 500，看不出是数据源的问题。
 */

const rows = ref<DataSourceEntry[]>([])
const referenced = ref<Array<{ prefix: string; registered: boolean }>>([])
const wildcardFallback = ref(false)
const activeDatasources = ref<string[]>([])
const activeDialect = ref('')
const registryDriven = ref(false)
const reloadError = ref<string | null>(null)
const canManage = computed(() => can(P.ACTION_DATASOURCE_MANAGE))
const canTest = computed(() => can(P.ACTION_DATASOURCE_TEST))
/** 操作人：IAM 登录时用登录用户名（服务端也强制），否则保持 console。 */
const actorName = computed(() => (currentIdentity.value?.username || 'console'))

const loading = ref(false)
const error = ref('')

const testing = ref<string | null>(null)
const testResult = ref<Record<string, { ok: boolean; message: string; elapsedMs: number }>>({})

async function load(): Promise<void> {
  loading.value = true
  error.value = ''
  try {
    const r = await api.listDataSources()
    rows.value = r.datasources
    referenced.value = r.referenced ?? []
    wildcardFallback.value = r.wildcardFallback === true
    activeDatasources.value = r.activeDatasources ?? []
    activeDialect.value = r.activeDialect ?? ''
    registryDriven.value = r.registryDriven === true
    reloadError.value = r.reloadError ?? null
  } catch (e: unknown) {
    error.value = errorMessage(e)
  } finally {
    loading.value = false
  }
}

async function test(name: string): Promise<void> {
  testing.value = name
  try {
    const r = await api.testDataSource(name)
    testResult.value = {
      ...testResult.value,
      [name]: { ok: r.ok, message: r.message, elapsedMs: r.elapsedMs },
    }
  } catch (e: unknown) {
    testResult.value = {
      ...testResult.value,
      [name]: { ok: false, message: errorMessage(e), elapsedMs: 0 },
    }
  } finally {
    testing.value = null
  }
}

// ── 新建 / 编辑 ──
const showForm = ref(false)
const editing = ref<DataSourceEntry | null>(null)
const emptyForm = () => ({
  name: '',
  jdbcUrl: '',
  username: '',
  dialect: 'mysql',
  description: '',
  password: '',
  clearPassword: false,
  poolMaxSize: '10',
  poolMinIdle: '2',
  poolConnectionTimeoutMs: '10000',
  poolIdleTimeoutMs: '600000',
  poolMaxLifetimeMs: '1800000',
})
const form = ref(emptyForm())
const saving = ref(false)
const formError = ref('')

function openCreate(): void {
  editing.value = null
  form.value = emptyForm()
  formError.value = ''
  showForm.value = true
}

function openEdit(d: DataSourceEntry): void {
  editing.value = d
  form.value = {
    name: d.name,
    jdbcUrl: d.jdbcUrl,
    username: d.username ?? '',
    dialect: d.dialect,
    description: d.description ?? '',
    password: '',
    clearPassword: false,
    poolMaxSize: String(d.pool.maxSize),
    poolMinIdle: String(d.pool.minIdle),
    poolConnectionTimeoutMs: String(d.pool.connectionTimeoutMs),
    poolIdleTimeoutMs: String(d.pool.idleTimeoutMs),
    poolMaxLifetimeMs: String(d.pool.maxLifetimeMs),
  }
  formError.value = ''
  showForm.value = true
}

function num(v: string): number | undefined {
  const t = v.trim()
  if (!t) return undefined
  const n = Number(t)
  return Number.isFinite(n) ? n : undefined
}

async function save(): Promise<void> {
  saving.value = true
  formError.value = ''
  try {
    const pool = {
      poolMaxSize: num(form.value.poolMaxSize),
      poolMinIdle: num(form.value.poolMinIdle),
      poolConnectionTimeoutMs: num(form.value.poolConnectionTimeoutMs),
      poolIdleTimeoutMs: num(form.value.poolIdleTimeoutMs),
      poolMaxLifetimeMs: num(form.value.poolMaxLifetimeMs),
    }
    const base = {
      name: form.value.name,
      jdbcUrl: form.value.jdbcUrl,
      username: form.value.username,
      dialect: form.value.dialect,
      description: form.value.description,
      ...pool,
    }
    if (editing.value) {
      // 密码三态：没动 = 保持原密码（不传）；clearPassword = 清空（传空串）；填了 = 设置新密码
      const password = form.value.clearPassword
        ? ''
        : (form.value.password ? form.value.password : undefined)
      await api.updateDataSource(editing.value.name, {
        ...base,
        password,
        rev: editing.value.rev,
        by: actorName.value,
      })
    } else {
      await api.createDataSource({
        ...base,
        password: form.value.password || undefined,
        by: actorName.value,
      })
    }
    showForm.value = false
    await load()
  } catch (e: unknown) {
    if (e instanceof ApiError && e.isConflict) {
      formError.value = '有人先改了这个数据源。刷新页面看最新内容再改。'
    } else {
      formError.value = errorMessage(e)
    }
  } finally {
    saving.value = false
  }
}

// ── 删除 ──
const pendingDelete = ref<DataSourceEntry | null>(null)
const deleting = ref(false)

async function confirmDelete(): Promise<void> {
  if (!pendingDelete.value) return
  deleting.value = true
  try {
    await api.deleteDataSource(pendingDelete.value.name)
    pendingDelete.value = null
    await load()
  } catch (e: unknown) {
    error.value = errorMessage(e)
  } finally {
    deleting.value = false
  }
}

const missingCount = computed(() => rows.value.filter((r) => !r.passwordSet).length)

/**
 * 模型引用了、但没有登记的前缀。
 *
 * 这是这一页最该先说的一句话：用户填的名字与模型里的前缀对不上时，
 * 查询报的是 `datasource_missing`，而那个错误看起来像模型的问题。
 */
const unregistered = computed(() =>
  wildcardFallback.value ? [] : referenced.value.filter((r) => !r.registered))

onMounted(load)
</script>

<template>
  <section>
    <header class="page-head">
      <div>
        <h1 class="page-title">数据源</h1>
        <p class="sub">
          模型里的 dataset 用 <code class="code-inline">source</code> 前缀引用这里的数据源。
          密码用主密钥加密保存，接口与页面只显示「是否已设置」。
        </p>
      </div>
      <div v-if="canManage" class="head-actions">
        <button class="btn btn-primary" type="button" @click="openCreate">登记数据源</button>
      </div>
    </header>

    <p v-if="error" class="note note-danger" role="alert">{{ error }}</p>

    <!-- 名字对不上：模型引用的前缀没有登记。这是最常见的配错，
         而且报错看起来像模型的问题，所以放在最前面。 -->
    <div v-if="unregistered.length > 0" class="banner banner-danger">
      <strong>有模型引用了没有登记的数据源前缀。</strong>
      这些模型现在查询会报 <code class="code-inline">datasource_missing</code>：
      <ul class="prefix-list">
        <li v-for="r in unregistered" :key="r.prefix" class="mono">{{ r.prefix }}</li>
      </ul>
      名字必须与模型里 <code class="code-inline">source</code> 的<strong>前缀</strong>一致 ——
      例如 <code class="code-inline">source: cairn_retail.orders</code> 的前缀是
      <code class="code-inline">cairn_retail</code>，不是模型名。
    </div>

    <p v-if="reloadError" class="note note-danger" role="alert">
      <strong>数据源热更新失败，服务仍在用之前的连接池：</strong>{{ reloadError }}
    </p>

    <div class="banner banner-info runtime-banner">
      <strong>已生效：</strong>
      <template v-if="activeDatasources.length > 0">
        <span v-for="n in activeDatasources" :key="n" class="tag tag-published mono">{{ n }}</span>
        <span class="field-note">
          {{ registryDriven ? '来自数据源注册表' : '来自环境变量通配数据源' }}，默认方言
          <code class="code-inline">{{ activeDialect }}</code>。
          登记、修改、删除后立即生效，无需重启。
        </span>
      </template>
      <template v-else>
        <span class="field-note">
          当前没有可用的业务数据源，/query 会返回 503。登记后立即生效，无需重启。
        </span>
      </template>
    </div>

    <div v-if="missingCount > 0" class="banner banner-warn">
      <strong>{{ missingCount }} 个数据源还没有保存密码。</strong>
      引用这些数据源的模型查询会失败，请点「编辑」补上密码。
    </div>

    <!-- 模型引用的前缀清单。即使全部登记了也显示 —— 它回答
         「这些名字是从哪来的」。 -->
    <div v-if="!loading && referenced.length > 0" class="refs">
      <span class="refs-label">模型引用的前缀</span>
      <span
        v-for="r in referenced"
        :key="r.prefix"
        class="tag"
        :class="r.registered || wildcardFallback ? 'tag-published' : 'tag-danger'"
      >
        {{ r.prefix }}
      </span>
      <span v-if="wildcardFallback" class="field-note">
        服务在用环境变量里的通配数据源，未登记的前缀也能查。
      </span>
    </div>

    <div v-if="loading" class="note">加载中…</div>

    <div v-else-if="rows.length === 0" class="note list-empty empty-card">
      <p><strong>还没有登记数据源。</strong></p>
      <p>
        服务当前用的是环境变量里的通配数据源（<code class="code-inline">CAIRN_JDBC_URL</code>）。
        登记之后，每个数据源可以有<strong>自己的方言</strong> ——
        一个部署里同时连 MySQL 与 PG 时用得上。
      </p>
      <button v-if="canManage" class="btn btn-quiet btn-sm" type="button" @click="openCreate">
        登记第一个
      </button>
    </div>

    <div v-else class="ds-list">
      <article v-for="d in rows" :key="d.id" class="ds-card">
        <div class="ds-head">
          <div class="ds-title">
            <span class="mono ds-name">{{ d.name }}</span>
            <span class="tag">{{ d.dialect }}</span>
            <span
              class="tag"
              :class="d.passwordSet ? 'tag-published' : 'tag-warn'"
              :title="d.passwordSet
                ? '密码已加密保存'
                : '还没有保存密码，这个数据源现在连不上'"
            >
              {{ d.passwordSet ? '密码已保存' : '未设置密码' }}
            </span>
          </div>
          <div class="ds-actions">
            <button v-if="canTest" class="btn btn-quiet btn-sm" type="button"
              :disabled="testing === d.name" @click="test(d.name)">
              {{ testing === d.name ? '连接中…' : '试连' }}
            </button>
            <button v-if="canManage" class="btn btn-quiet btn-sm" type="button" @click="openEdit(d)">
              编辑
            </button>
            <button v-if="canManage" class="btn btn-quiet btn-sm btn-danger-text" type="button"
              @click="pendingDelete = d">
              删除
            </button>
          </div>
        </div>

        <dl class="ds-meta">
          <dt>JDBC URL</dt>
          <dd class="mono">{{ d.jdbcUrl }}</dd>
          <dt>用户名</dt>
          <dd class="mono">{{ d.username || '—' }}</dd>
          <dt>密码</dt>
          <dd>{{ d.passwordSet ? '已加密保存' : '未设置' }}</dd>
          <dt>连接池</dt>
          <dd class="mono">
            最大 {{ d.pool.maxSize }} / 最小空闲 {{ d.pool.minIdle }} /
            取连接超时 {{ d.pool.connectionTimeoutMs }}ms
          </dd>
          <template v-if="d.description">
            <dt>说明</dt>
            <dd>{{ d.description }}</dd>
          </template>
        </dl>

        <!-- 试连结果。失败时把驱动给的消息原样显示 —— 它比任何
             「连接失败」都有信息量（密码错 / 网络不通 / 库不存在） -->
        <p
          v-if="testResult[d.name]"
          class="note"
          :class="testResult[d.name].ok ? 'note-ok' : 'note-danger'"
          role="status"
        >
          <template v-if="testResult[d.name].ok">
            连接成功（{{ testResult[d.name].elapsedMs }}ms）
          </template>
          <template v-else>
            连不上：{{ testResult[d.name].message }}
          </template>
        </p>
      </article>
    </div>

    <!-- 新建 / 编辑 -->
    <div v-if="showForm" class="modal-mask" @click.self="showForm = false">
      <div class="modal" role="dialog" aria-modal="true" aria-label="数据源">
        <h2 class="modal-title">{{ editing ? '编辑数据源' : '登记数据源' }}</h2>
        <div class="form">
          <label class="field">
            <span class="label">名字</span>
            <!-- 名字**必须可改**：它是模型里的 source 前缀，而用户
                 登记时按直觉填的往往是模型名。禁掉它等于把人锁在错名字里。 -->
            <input v-model="form.name" class="input mono" placeholder="dw"
              autocomplete="off" />
            <span class="field-note">
              模型里 dataset 的 <code class="code-inline">source</code> 前缀用这个名字，
              例如 <code class="code-inline">dw.orders</code>。
              只能以字母开头，含字母、数字、下划线、短横。
              <template v-if="editing && form.name !== editing.name">
                改名不会影响已保存的密码与连接池参数。
              </template>
            </span>
          </label>
          <label class="field">
            <span class="label">JDBC URL</span>
            <input v-model="form.jdbcUrl" class="input mono"
              placeholder="jdbc:mysql://db.internal:3306/warehouse" />
          </label>
          <div class="two-col">
            <label class="field">
              <span class="label">用户名</span>
              <input v-model="form.username" class="input mono" placeholder="cairn_ro" />
            </label>
            <label class="field">
              <span class="label">方言</span>
              <select v-model="form.dialect" class="input">
                <option value="mysql">MySQL</option>
                <option value="postgresql">PostgreSQL</option>
                <option value="doris">Doris</option>
              </select>
            </label>
          </div>
          <label class="field">
            <span class="label">说明</span>
            <input v-model="form.description" class="input" placeholder="生产数仓（只读账号）" />
          </label>

          <label class="field">
            <span class="label">密码</span>
            <input
              v-model="form.password"
              class="input mono"
              type="password"
              autocomplete="new-password"
              :disabled="form.clearPassword"
              :placeholder="editing
                ? (editing.passwordSet ? '留空 = 保持原密码' : '还没有保存密码')
                : '数据库连接密码'"
            />
            <span v-if="editing && editing.passwordSet" class="field-note">
              <label>
                <input v-model="form.clearPassword" type="checkbox" />
                清除已保存的密码
              </label>
            </span>
            <span class="field-note">
              密码由服务端用主密钥（CAIRN_MASTER_KEY）AES-256-GCM 加密后保存；
              页面与接口不会回显明文或密文。
            </span>
          </label>

          <fieldset class="pool-fields">
            <legend class="label">连接池</legend>
            <div class="two-col">
              <label class="field">
                <span class="label">最大连接数</span>
                <input v-model="form.poolMaxSize" class="input mono" inputmode="numeric" />
              </label>
              <label class="field">
                <span class="label">最小空闲</span>
                <input v-model="form.poolMinIdle" class="input mono" inputmode="numeric" />
              </label>
            </div>
            <div class="two-col">
              <label class="field">
                <span class="label">取连接超时（毫秒）</span>
                <input v-model="form.poolConnectionTimeoutMs" class="input mono" inputmode="numeric" />
              </label>
              <label class="field">
                <span class="label">空闲回收（毫秒）</span>
                <input v-model="form.poolIdleTimeoutMs" class="input mono" inputmode="numeric" />
              </label>
            </div>
            <label class="field">
              <span class="label">最大存活（毫秒）</span>
              <input v-model="form.poolMaxLifetimeMs" class="input mono" inputmode="numeric" />
            </label>
          </fieldset>

          <p v-if="formError" class="note note-danger" role="alert">{{ formError }}</p>
        </div>
        <div class="modal-actions">
          <button class="btn btn-quiet" type="button" @click="showForm = false">取消</button>
          <button class="btn btn-primary" type="button" :disabled="saving" @click="save">
            {{ saving ? '保存中…' : '保存' }}
          </button>
        </div>
      </div>
    </div>

    <!-- 删除确认 -->
    <div v-if="pendingDelete" class="modal-mask" @click.self="pendingDelete = null">
      <div class="modal" role="dialog" aria-modal="true" aria-label="删除数据源">
        <h2 class="modal-title">删除数据源「{{ pendingDelete.name }}」？</h2>
        <p>
          引用它（<code class="code-inline">{{ pendingDelete.name }}.*</code>）的模型
          会立刻查询失败。历史审计记录里的名字仍然可回溯 —— 这里是软删除。
        </p>
        <div class="modal-actions">
          <button class="btn btn-quiet" type="button" @click="pendingDelete = null">取消</button>
          <button class="btn btn-danger" type="button" :disabled="deleting"
            @click="confirmDelete">
            {{ deleting ? '删除中…' : '确认删除' }}
          </button>
        </div>
      </div>
    </div>
  </section>
</template>

<style scoped>
.empty-card {
  background: var(--surface);
  padding: var(--space-5) var(--space-5);
  box-shadow: var(--shadow-xs);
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

.banner-info {
  background: var(--accent-soft);
  color: var(--accent-ink);
}
.runtime-banner {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}
.banner-danger {
  border-color: var(--danger-line);
  border-left: 3px solid var(--danger);
  background: var(--danger-soft);
  color: var(--danger-ink);
}

.prefix-list {
  margin: 4px 0;
  padding-left: 1.2em;
}

.refs {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
  margin-bottom: var(--space-3);
  font-size: var(--text-xs);
}

.refs-label {
  color: var(--ink-faint);
}

.ds-list {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}

.ds-card {
  padding: var(--space-4) var(--space-5);
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-xs);
}

.ds-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-3);
  margin-bottom: var(--space-3);
}

.ds-title {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
  min-width: 0;
}

.ds-name {
  font-size: var(--text-base);
  font-weight: 600;
}

.ds-actions {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2);
  margin-left: auto;
}

/* 定义列表：左列窄、右列吃掉剩余宽度。URL 可能很长，必须能断。 */
.ds-meta {
  display: grid;
  grid-template-columns: 110px minmax(0, 1fr);
  gap: 4px var(--space-3);
  margin: 0;
  font-size: var(--text-xs);
}

.ds-meta dt {
  color: var(--ink-faint);
}

.ds-meta dd {
  margin: 0;
  color: var(--ink-soft);
  overflow-wrap: anywhere;
}

.pool-fields {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  margin: 0;
  padding: var(--space-3);
  border: 1px solid var(--line);
  border-radius: var(--radius);
}

.pool-fields legend {
  padding: 0 var(--space-2);
}

@media (max-width: 640px) {
  .ds-actions {
    margin-left: 0;
    width: 100%;
  }

  .ds-meta {
    grid-template-columns: minmax(0, 1fr);
    gap: 2px;
  }

  .ds-meta dt {
    margin-top: var(--space-2);
  }
}
</style>
