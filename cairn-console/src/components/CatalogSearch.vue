<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { api, type CatalogHit } from '../api/admin'
import { errorMessage } from '../api/http'

/**
 * 全局搜索：「这个指标在哪」。
 *
 * ## 为什么放在顶栏而不是单独一页
 *
 * 这个动作发生在**任何页面**上：正在看模型 A，突然想起「财务那个营收叫什么」。
 * 单独一页意味着先离开当前上下文，再走回来 —— 而用户往往只是想确认一下。
 *
 * ## 为什么只搜已发布模型
 *
 * 草稿里的指标对查询端不存在。搜出来会让人以为「有这个指标」，去查拿到
 * FORBIDDEN，然后问运维。搜不到比搜到一个用不了的更诚实。
 *
 * ## 为什么用 ⌘K / Ctrl+K
 *
 * 它是这类界面的通用约定。不写出来就没人知道，所以按钮上标着。
 */

const router = useRouter()

const open = ref(false)
const keyword = ref('')
const hits = ref<CatalogHit[]>([])
const note = ref('')
const loading = ref(false)
const error = ref('')

/** 键盘高亮的那一条。方向键上下移动。 */
const cursor = ref(0)

const inputEl = ref<HTMLInputElement | null>(null)

let timer: ReturnType<typeof setTimeout> | undefined

watch(keyword, () => {
  if (timer) clearTimeout(timer)
  const q = keyword.value.trim()
  if (!q) {
    hits.value = []
    note.value = ''
    return
  }
  timer = setTimeout(() => void run(q), 200)
})

async function run(q: string): Promise<void> {
  loading.value = true
  error.value = ''
  try {
    const r = await api.searchCatalog(q)
    hits.value = r.hits ?? []
    note.value = r.note ?? ''
    cursor.value = 0
  } catch (e: unknown) {
    error.value = errorMessage(e)
    hits.value = []
  } finally {
    loading.value = false
  }
}

const KIND_LABEL: Record<string, string> = {
  METRIC: '指标',
  DATASET: '表',
  FIELD: '字段',
  CONCEPT: '概念',
}

const KIND_TONE: Record<string, string> = {
  METRIC: 'tag-published',
  DATASET: 'tag',
  FIELD: 'tag',
  CONCEPT: 'tag-warn',
}

/**
 * 结果跳到哪。
 *
 * 指标与表跳模型详情页 —— 那里能看到它的定义与版本历史。
 * 字段也一样：搜到 amount 之后要看的是它属于哪个模型。
 */
function go(hit: CatalogHit): void {
  close()
  void router.push(`/models/${hit.model}`)
}

function close(): void {
  open.value = false
  keyword.value = ''
  hits.value = []
  note.value = ''
  cursor.value = 0
}

function toggle(): void {
  if (open.value) {
    close()
  } else {
    open.value = true
    // 下一帧再聚焦 —— 元素刚渲染出来时 focus 会丢
    requestAnimationFrame(() => inputEl.value?.focus())
  }
}

/**
 * 方向键移动、回车跳转、Esc 关闭。
 *
 * 全部挂 window 上：搜索框聚焦时事件会冒泡到 window，
 * 而用户按 Esc 时焦点可能已经跑到别处了。
 */
function onKeydown(e: KeyboardEvent): void {
  // ⌘K / Ctrl+K 打开
  if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 'k') {
    e.preventDefault()
    toggle()
    return
  }
  if (!open.value) {
    return
  }
  if (e.key === 'Escape') {
    e.preventDefault()
    close()
  } else if (e.key === 'ArrowDown') {
    e.preventDefault()
    if (hits.value.length > 0) {
      cursor.value = (cursor.value + 1) % hits.value.length
    }
  } else if (e.key === 'ArrowUp') {
    e.preventDefault()
    if (hits.value.length > 0) {
      cursor.value = (cursor.value - 1 + hits.value.length) % hits.value.length
    }
  } else if (e.key === 'Enter') {
    const hit = hits.value[cursor.value]
    if (hit) {
      e.preventDefault()
      go(hit)
    }
  }
}

onMounted(() => window.addEventListener('keydown', onKeydown))
onBeforeUnmount(() => window.removeEventListener('keydown', onKeydown))

const hasKeyword = computed(() => keyword.value.trim().length > 0)
</script>

<template>
  <div class="search-root">
    <button
      class="search-trigger"
      type="button"
      aria-label="搜索指标、表、字段"
      @click="toggle"
    >
      <svg viewBox="0 0 16 16" width="14" height="14" fill="none" aria-hidden="true">
        <circle cx="7" cy="7" r="4.5" stroke="currentColor" stroke-width="1.5" />
        <path d="m10.5 10.5 3 3" stroke="currentColor" stroke-width="1.5"
          stroke-linecap="round" />
      </svg>
      <span class="trigger-text">搜索</span>
      <kbd class="trigger-kbd">⌘K</kbd>
    </button>

    <!-- 遮罩。点空白处关闭。 -->
    <div v-if="open" class="palette-mask" @click.self="close">
      <div class="palette" role="dialog" aria-modal="true" aria-label="搜索">
        <div class="palette-input">
          <svg viewBox="0 0 16 16" width="16" height="16" fill="none" aria-hidden="true">
            <circle cx="7" cy="7" r="4.5" stroke="currentColor" stroke-width="1.5" />
            <path d="m10.5 10.5 3 3" stroke="currentColor" stroke-width="1.5"
              stroke-linecap="round" />
          </svg>
          <input
            ref="inputEl"
            v-model="keyword"
            type="search"
            placeholder="搜指标、表、字段 —— 名字或业务说明"
            aria-label="搜索关键字"
          />
          <button class="palette-close" type="button" @click="close">Esc</button>
        </div>

        <div class="palette-body">
          <p v-if="error" class="note note-danger">{{ error }}</p>

          <p v-else-if="!hasKeyword" class="palette-hint">
            只搜<strong>已发布</strong>的模型 —— 草稿里的东西查询端用不了，
            搜出来只会误导。
          </p>

          <p v-else-if="loading" class="palette-hint">搜索中…</p>

          <template v-else>
            <p v-if="note" class="palette-note">{{ note }}</p>

            <p v-if="hits.length === 0" class="palette-hint">
              没有匹配「{{ keyword.trim() }}」的指标、表或字段。
            </p>

            <ul v-else class="hit-list">
              <li
                v-for="(h, i) in hits"
                :key="h.kind + h.qualified"
                class="hit"
                :class="{ 'hit-active': i === cursor }"
                @mouseenter="cursor = i"
                @click="go(h)"
              >
                <span class="tag" :class="KIND_TONE[h.kind] || 'tag'">
                  {{ KIND_LABEL[h.kind] || h.kind }}
                </span>
                <span class="hit-main">
                  <span class="hit-name mono">{{ h.qualified }}</span>
                  <span v-if="h.description" class="hit-desc">{{ h.description }}</span>
                </span>
                <span v-if="h.datatype" class="hit-type mono">{{ h.datatype }}</span>
                <span class="hit-model mono">{{ h.model }}</span>
              </li>
            </ul>

            <p v-if="hits.length > 0" class="palette-foot">
              ↑↓ 选择 · Enter 打开 · Esc 关闭
            </p>
          </template>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.search-root {
  display: flex;
}

/* 顶栏里的触发器：看着像输入框，但它是按钮 ——
   真放一个 input 在顶栏里，在手机上会占掉整行。 */
.search-trigger {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  height: 32px;
  padding: 0 10px 0 11px;
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--surface-sunk);
  color: var(--ink-faint);
  font: inherit;
  font-size: 0.8125rem;
  cursor: pointer;
  transition:
    border-color var(--duration-fast) var(--ease-out),
    background-color var(--duration-fast) var(--ease-out);
}

.search-trigger:hover {
  border-color: var(--line-strong);
  background: var(--surface);
  color: var(--ink-soft);
}

.trigger-text {
  min-width: 3em;
  text-align: left;
}

.trigger-kbd {
  padding: 1px 5px;
  border: 1px solid var(--line);
  border-radius: 5px;
  background: var(--surface);
  font-family: var(--font-mono);
  font-size: 0.625rem;
  color: var(--ink-faint);
}

/* ── 命令面板 ── */
.palette-mask {
  position: fixed;
  inset: 0;
  z-index: 80;
  display: flex;
  justify-content: center;
  align-items: flex-start;
  padding: 12vh var(--space-4) var(--space-4);
  background: rgba(15, 23, 42, 0.4);
  backdrop-filter: blur(3px);
}

.palette {
  width: 100%;
  max-width: 640px;
  max-height: 70dvh;
  display: flex;
  flex-direction: column;
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-lg);
  overflow: hidden;
}

.palette-input {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 0 var(--space-4);
  height: 52px;
  border-bottom: 1px solid var(--line);
  color: var(--ink-faint);
}

.palette-input input {
  flex: 1;
  min-width: 0;
  border: none;
  outline: none;
  background: transparent;
  font: inherit;
  font-size: var(--text-base);
  color: var(--ink);
}

.palette-input input::placeholder {
  color: var(--ink-faint);
}

.palette-close {
  flex: none;
  padding: 2px 7px;
  border: 1px solid var(--line);
  border-radius: 5px;
  background: var(--surface-sunk);
  font-family: var(--font-mono);
  font-size: 0.625rem;
  color: var(--ink-faint);
  cursor: pointer;
}

.palette-body {
  overflow-y: auto;
  padding: var(--space-2);
}

.palette-hint,
.palette-note {
  margin: 0;
  padding: var(--space-4);
  font-size: var(--text-sm);
  color: var(--ink-faint);
  line-height: 1.6;
}

.palette-note {
  padding: var(--space-2) var(--space-3);
  font-size: var(--text-xs);
  color: var(--warn-ink);
}

.hit-list {
  display: flex;
  flex-direction: column;
  gap: 1px;
  margin: 0;
  padding: 0;
  list-style: none;
}

.hit {
  display: flex;
  align-items: center;
  gap: var(--space-3);
  padding: 9px var(--space-3);
  border-radius: var(--radius-sm);
  cursor: pointer;
  min-width: 0;
}

.hit-active {
  background: var(--accent-soft);
}

.hit-main {
  display: flex;
  flex-direction: column;
  gap: 1px;
  flex: 1;
  min-width: 0;
}

.hit-name {
  font-size: 0.8125rem;
  font-weight: 500;
  color: var(--ink);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.hit-desc {
  font-size: var(--text-xs);
  color: var(--ink-faint);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.hit-type,
.hit-model {
  flex: none;
  font-size: 0.6875rem;
  color: var(--ink-faint);
}

.hit-model {
  padding: 1px 6px;
  border-radius: 5px;
  background: var(--surface-sunk);
}

.palette-foot {
  margin: var(--space-2) 0 0;
  padding: var(--space-2) var(--space-3);
  border-top: 1px solid var(--line);
  font-size: 0.6875rem;
  color: var(--ink-faint);
}

/* 窄屏：触发器只留图标，⌘K 不显示（手机上没这个键） */
@media (max-width: 640px) {
  .trigger-text,
  .trigger-kbd {
    display: none;
  }

  .search-trigger {
    padding: 0 8px;
  }

  .palette-mask {
    padding: var(--space-3);
    align-items: stretch;
  }

  .palette {
    max-height: none;
  }

  .hit-model {
    display: none;
  }
}
</style>
