<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { api, type IamRole } from '../api/admin'

/**
 * 角色选择器（阶段 4）：IAM 目录可用时为「可搜索的弹出式下拉 + 已选标签」，
 * 不可用（IAM 关闭 / 无权限 / 目录故障）时回退为纯文本输入。
 *
 * 回退是刻意的：IAM 目录只是一个便利，策略编辑器不能因为它挂了就不可用。
 * 但回退时给一句说明，避免用户以为下拉坏了。
 *
 * 交互约定：聚焦/输入时展开下拉，点击选项、回车或按 Esc 关闭；
 * 点击组件外部或失焦也会关闭（用 mousedown 的 preventDefault 保住在选项上的点击）。
 */
const props = defineProps<{ modelValue: string[]; disabled?: boolean }>()
const emit = defineEmits<{ 'update:modelValue': [value: string[]] }>()

type Mode = 'loading' | 'picker' | 'text'
const mode = ref<Mode>('loading')
const roles = ref<IamRole[]>([])
const notes = ref('')
const keyword = ref('')
const manual = ref('')

/** 弹出层是否展开；active 是键盘高亮的选项下标。 */
const open = ref(false)
const active = ref(0)
const root = ref<HTMLElement | null>(null)
const inputEl = ref<HTMLInputElement | null>(null)

const selected = computed(() => props.modelValue ?? [])

const filtered = computed(() => {
  const k = keyword.value.trim().toLowerCase()
  return roles.value.filter((r) => {
    if (selected.value.includes(r.code)) return false
    if (!k) return true
    return `${r.code} ${r.name ?? ''}`.toLowerCase().includes(k)
  })
})

const showList = computed(() => open.value && mode.value === 'picker')

function add(code: string): void {
  const c = code.trim()
  if (!c || selected.value.includes(c)) return
  emit('update:modelValue', [...selected.value, c])
  keyword.value = ''
  active.value = 0
}

function addManual(): void {
  for (const part of manual.value.split(/[,，\s]+/)) {
    add(part)
  }
  manual.value = ''
}

function remove(code: string): void {
  emit('update:modelValue', selected.value.filter((x) => x !== code))
}

function reveal(): void {
  open.value = true
  if (active.value >= filtered.value.length) active.value = 0
}

function onFocus(): void {
  if (mode.value === 'picker') reveal()
}

function onBlur(e: FocusEvent): void {
  // 焦点还在组件内部（比如点 chip 上的 ×）时不关
  const next = e.relatedTarget as Node | null
  if (next && root.value?.contains(next)) return
  open.value = false
}

function pickActive(): void {
  const item = filtered.value[active.value] ?? filtered.value[0]
  if (item) add(item.code)
}

function onKeydown(e: KeyboardEvent): void {
  if (mode.value === 'picker') {
    if (e.key === 'ArrowDown') {
      e.preventDefault()
      if (!open.value) { reveal(); return }
      if (filtered.value.length) active.value = (active.value + 1) % filtered.value.length
      return
    }
    if (e.key === 'ArrowUp') {
      e.preventDefault()
      if (filtered.value.length) {
        active.value = (active.value - 1 + filtered.value.length) % filtered.value.length
      }
      return
    }
    if (e.key === 'Escape') {
      e.preventDefault()
      open.value = false
      return
    }
    if (e.key === 'Enter') {
      e.preventDefault()
      pickActive()
      return
    }
    if (e.key === 'Backspace' && keyword.value === '' && selected.value.length && mode.value === 'picker') {
      // 空输入时退格 = 移除最后一个已选角色
      remove(selected.value[selected.value.length - 1])
      return
    }
    if (e.key === 'Tab') {
      open.value = false
      return
    }
    return
  }
  if (e.key === 'Enter') {
    e.preventDefault()
    addManual()
  }
}

function onInput(): void {
  active.value = 0
  if (mode.value === 'picker') reveal()
}

function onDocMouseDown(e: MouseEvent): void {
  if (open.value && root.value && !root.value.contains(e.target as Node)) {
    open.value = false
  }
}

onMounted(async () => {
  document.addEventListener('mousedown', onDocMouseDown)
  try {
    const res = await api.iamRoles()
    if (!res.enabled) {
      mode.value = 'text'
      return
    }
    roles.value = res.roles.filter((r) => r.enabled)
    mode.value = 'picker'
    notes.value = ''
    await nextTick()
  } catch (e: unknown) {
    mode.value = 'text'
    notes.value = '角色目录不可用，已回退为纯文本输入（逗号分隔）。'
  }
})

onBeforeUnmount(() => document.removeEventListener('mousedown', onDocMouseDown))
</script>

<template>
  <div ref="root" class="picker">
    <div v-if="selected.length" class="chips">
      <span v-for="r in selected" :key="r" class="chip mono">
        {{ r }}
        <button v-if="!disabled" class="chip-x" type="button" :aria-label="`移除角色 ${r}`"
          @click="remove(r)">×</button>
      </span>
    </div>

    <template v-if="mode === 'picker'">
      <div class="combo">
        <input
          ref="inputEl"
          v-model="keyword"
          class="input combo-input mono"
          :disabled="disabled"
          placeholder="搜索并选择角色（留空 = 所有人）"
          aria-label="角色"
          role="combobox"
          aria-autocomplete="list"
          :aria-expanded="showList"
          @focus="onFocus"
          @blur="onBlur"
          @input="onInput"
          @keydown="onKeydown"
        />
        <svg class="combo-chevron" :class="{ 'combo-chevron-open': showList }" viewBox="0 0 16 16"
          width="14" height="14" fill="none" stroke="currentColor" stroke-width="1.6"
          stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
          <path d="m4 6.2 4 4 4-4" />
        </svg>
      </div>

      <div v-if="showList" class="combo-pop" role="listbox" aria-label="可选角色">
        <ul v-if="filtered.length" class="combo-list">
          <li v-for="(r, i) in filtered" :key="r.code">
            <button
              class="combo-option"
              :class="{ 'combo-option-active': i === active }"
              type="button"
              role="option"
              :aria-selected="i === active"
              :disabled="disabled"
              @mouseenter="active = i"
              @mousedown.prevent
              @click="add(r.code)"
            >
              <span class="combo-main mono">{{ r.code }}</span>
              <span class="combo-meta">{{ r.name || '' }}</span>
            </button>
          </li>
        </ul>
        <p v-else class="combo-empty">没有匹配的角色（可继续输入后回车手动添加）</p>
        <p v-if="keyword.trim() && !filtered.some((r) => r.code === keyword.trim())" class="combo-foot">
          回车添加「{{ keyword.trim() }}」—— 或用 ↑↓ 选择一个
        </p>
      </div>
    </template>

    <template v-else-if="mode === 'text'">
      <input
        v-model="manual"
        class="input mono"
        :disabled="disabled"
        placeholder="sales, analyst"
        aria-label="角色"
        @keydown="onKeydown"
      />
      <p v-if="notes" class="field-note">{{ notes }}</p>
    </template>

    <p v-else class="field-note">加载角色目录…</p>
  </div>
</template>

<style scoped>
.picker { display: flex; flex-direction: column; gap: var(--space-2); }
.chips { display: flex; flex-wrap: wrap; gap: 6px; }
.chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 2px 8px;
  border-radius: var(--radius-pill);
  background: var(--accent-soft);
  color: var(--accent-ink);
  border: 1px solid var(--accent-line);
  font-size: var(--text-xs);
  font-weight: 500;
}
.chip-x {
  border: none;
  background: transparent;
  color: inherit;
  cursor: pointer;
  font-size: 0.95em;
  line-height: 1;
  padding: 0 2px;
  border-radius: 4px;
}
.chip-x:hover { background: var(--accent-line); }
</style>
