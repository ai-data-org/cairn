<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { api, type DataSourceEntry } from '../api/admin'
import { ApiError, errorMessage } from '../api/http'

/**
 * 数据源注册：模型里的 dataset 通过 `source` 前缀引用这里的数据源。
 *
 * ## 密码为什么不在这里填
 *
 * 配置库是一个普通 MySQL 库。把业务库密码明文存进去，等于把
 * 「能读配置库」升级成「能读所有业务库」。所以密码只从进程环境读，
 * 命名约定是 `CAIRN_DS_<NAME>_PASSWORD`（全大写，非字母数字换下划线）。
 *
 * 这一页做的是**登记**与**试连**，不是存密码。界面上把这件事说清楚 ——
 * 否则用户会以为填完就能用，然后查询失败时去查网络。
 *
 * ## 为什么要有「试连」
 *
 * 「配好了」和「连得上」是两件事。没有试连的话，第一个发现连不上的人
 * 是业务方 —— 他拿到的是一个 FORBIDDEN 或 500，看不出是数据源的问题。
 */

const rows = ref<DataSourceEntry[]>([])
const referenced = ref<Array<{ prefix: string; registered: boolean }>>([])
const wildcardFallback = ref(false)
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
const form = ref({ name: '', jdbcUrl: '', username: '', dialect: 'mysql', description: '' })
const saving = ref(false)
const formError = ref('')

function openCreate(): void {
  editing.value = null
  form.value = { name: '', jdbcUrl: '', username: '', dialect: 'mysql', description: '' }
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
  }
  formError.value = ''
  showForm.value = true
}

async function save(): Promise<void> {
  saving.value = true
  formError.value = ''
  try {
    if (editing.value) {
      await api.updateDataSource(editing.value.name, {
        ...form.value,
        rev: editing.value.rev,
        by: 'console',
      })
    } else {
      await api.createDataSource({ ...form.value, by: 'console' })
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

/**
 * 新建时预览密码环境变量名。
 *
 * 与后端 `passwordEnvName()` 同一套规则。让用户在**填名字的当下**
 * 就看到该 export 什么，而不是保存之后才发现。
 */
const previewEnv = computed(() => {
  const n = form.value.name.trim()
  if (!n) return ''
  return 'CAIRN_DS_' + n.toUpperCase().replace(/[^A-Z0-9]/g, '_') + '_PASSWORD'
})

const missingCount = computed(() => rows.value.filter((r) => !r.passwordPresent).length)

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
          <strong>密码不在这里填</strong> —— 它只从服务端环境变量读，见下。
        </p>
      </div>
      <div class="head-actions">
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

    <div v-if="missingCount > 0" class="banner banner-warn">
      <strong>{{ missingCount }} 个数据源的密码环境变量没有设置。</strong>
      服务端启动前要 export 它们，否则引用这些数据源的模型查询会失败。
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

    <div v-else-if="rows.length === 0" class="note list-empty">
      <p><strong>还没有登记数据源。</strong></p>
      <p>
        服务当前用的是环境变量里的通配数据源（<code class="code-inline">CAIRN_JDBC_URL</code>）。
        登记之后，每个数据源可以有<strong>自己的方言</strong> ——
        一个部署里同时连 MySQL 与 PG 时用得上。
      </p>
      <button class="btn btn-quiet btn-sm" type="button" @click="openCreate">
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
              :class="d.passwordPresent ? 'tag-published' : 'tag-warn'"
              :title="d.passwordPresent
                ? '环境变量已设置'
                : '环境变量没有值，这个数据源现在连不上'"
            >
              {{ d.passwordPresent ? '密码已配置' : '密码缺失' }}
            </span>
          </div>
          <div class="ds-actions">
            <button class="btn btn-quiet btn-sm" type="button"
              :disabled="testing === d.name" @click="test(d.name)">
              {{ testing === d.name ? '连接中…' : '试连' }}
            </button>
            <button class="btn btn-quiet btn-sm" type="button" @click="openEdit(d)">
              编辑
            </button>
            <button class="btn btn-quiet btn-sm btn-danger-text" type="button"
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
          <dt>密码环境变量</dt>
          <dd class="mono">{{ d.passwordEnv }}</dd>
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
                <strong>改名会让密码环境变量也跟着变</strong>，记得同步导出。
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

          <!-- 密码的说明。这一段是这一页最重要的一段话。 -->
          <div class="note pwd-note">
            <p>
              <strong>密码不会存在这里。</strong>
              服务端启动前，把这个环境变量 export 成数据源密码：
            </p>
            <pre v-if="previewEnv" class="code-block">{{ previewEnv }}=<你的密码></pre>
            <pre v-else class="code-block">CAIRN_DS_&lt;NAME&gt;_PASSWORD=<你的密码></pre>
            <p class="field-note">
              为什么不存库：配置库是普通 MySQL 库，明文存业务库密码等于
              把「能读配置库」提权成「能读所有业务库」。
            </p>
          </div>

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
.banner {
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
  padding: var(--space-4);
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: var(--radius-lg);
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

.pwd-note {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  background: var(--surface-sunk);
}

.pwd-note .code-block {
  margin: 0;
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
