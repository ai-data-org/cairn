<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { api, type IamUser } from '../api/admin'

/**
 * 用户选择器（阶段 4）：IAM 目录可用时为带搜索的弹出式下拉，不可用时回退为纯文本输入。
 *
 * 与 RolePicker 的区别：用户目录可能很多，按关键词向后端搜索（防抖），
 * 不一次拉全量。IAM 关闭 / 无权限 / 目录失败都回退为文本输入。
 *
 * 输入框本身是组合框：显示当前值，聚焦后输入即搜；选中某项才写回 modelValue，
 * 失焦且没选时恢复显示当前值（不会把半截输入当成用户名）。
 */
const props = defineProps<{ modelValue: string; disabled?: boolean; placeholder?: string }>()
const emit = defineEmits<{ 'update:modelValue': [value: string] }>()

type Mode = 'loading' | 'picker' | 'text'
const mode = ref<Mode>('loading')
const users = ref<IamUser[]>([])
const keyword = ref('')
const notes = ref('')
let timer: ReturnType<typeof setTimeout> | null = null

const open = ref(false)
const active = ref(0)
const root = ref<HTMLElement | null>(null)
const inputEl = ref<HTMLInputElement | null>(null)

const current = computed(() => props.modelValue ?? '')
const showList = computed(() => open.value && mode.value === 'picker')

async function search(kw: string): Promise<void> {
  try {
    const res = await api.iamUsers(kw, 20)
    if (!res.enabled) {
      mode.value = 'text'
      return
    }
    users.value = res.users
    mode.value = 'picker'
    if (active.value >= users.value.length) active.value = 0
  } catch (e: unknown) {
    mode.value = 'text'
    notes.value = '用户目录不可用，已回退为纯文本输入。'
  }
}

function onFocus(): void {
  if (mode.value !== 'picker') return
  open.value = true
  keyword.value = ''
  active.value = 0
  inputEl.value?.select()
  void search('')
}

function onInput(e: Event): void {
  keyword.value = (e.target as HTMLInputElement).value
  if (timer) clearTimeout(timer)
  timer = setTimeout(() => { void search(keyword.value) }, 250)
  open.value = true
}

function onBlur(e: FocusEvent): void {
  const next = e.relatedTarget as Node | null
  if (next && root.value?.contains(next)) return
  open.value = false
  // 没选中就恢复原值
  if (inputEl.value) inputEl.value.value = current.value
}

function choose(username: string): void {
  emit('update:modelValue', username)
  keyword.value = ''
  open.value = false
  if (inputEl.value) inputEl.value.value = username
}

function onTextInput(e: Event): void {
  emit('update:modelValue', (e.target as HTMLInputElement).value)
}

function onKeydown(e: KeyboardEvent): void {
  if (mode.value !== 'picker') return
  if (e.key === 'ArrowDown') {
    e.preventDefault()
    if (!open.value) { onFocus(); return }
    if (users.value.length) active.value = (active.value + 1) % users.value.length
  } else if (e.key === 'ArrowUp') {
    e.preventDefault()
    if (users.value.length) active.value = (active.value - 1 + users.value.length) % users.value.length
  } else if (e.key === 'Enter') {
    e.preventDefault()
    const u = users.value[active.value] ?? users.value[0]
    if (u) choose(u.username)
  } else if (e.key === 'Escape') {
    e.preventDefault()
    open.value = false
    if (inputEl.value) inputEl.value.value = current.value
  } else if (e.key === 'Tab') {
    open.value = false
  }
}

function onDocMouseDown(e: MouseEvent): void {
  if (open.value && root.value && !root.value.contains(e.target as Node)) {
    open.value = false
    if (inputEl.value) inputEl.value.value = current.value
  }
}

watch(current, (v) => {
  if (inputEl.value && document.activeElement !== inputEl.value) inputEl.value.value = v
})

onMounted(async () => {
  document.addEventListener('mousedown', onDocMouseDown)
  await search('')
  if (inputEl.value) inputEl.value.value = current.value
})

onBeforeUnmount(() => {
  if (timer) clearTimeout(timer)
  document.removeEventListener('mousedown', onDocMouseDown)
})
</script>

<template>
  <div ref="root" class="picker">
    <!-- IAM 可用：组合框（焦点内输入搜索，选中后回填） -->
    <template v-if="mode === 'picker'">
      <div class="combo">
        <input
          ref="inputEl"
          :value="current"
          class="input combo-input mono"
          :disabled="disabled"
          :placeholder="placeholder || '输入用户名'"
          :aria-label="placeholder || '用户名'"
          role="combobox"
          aria-autocomplete="list"
          :aria-expanded="showList"
          autocomplete="off"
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

      <div v-if="showList" class="combo-pop" role="listbox" aria-label="可选用户">
        <ul v-if="users.length" class="combo-list">
          <li v-for="(u, i) in users" :key="u.username">
            <button
              class="combo-option"
              :class="{ 'combo-option-active': i === active }"
              type="button"
              role="option"
              :aria-selected="i === active"
              :disabled="disabled"
              @mouseenter="active = i"
              @mousedown.prevent
              @click="choose(u.username)"
            >
              <span class="combo-main mono">{{ u.username }}</span>
              <span class="combo-meta">
                {{ u.displayName || '' }}{{ u.status === 'DISABLED' ? ' · 已停用' : '' }}
              </span>
            </button>
          </li>
        </ul>
        <p v-else class="combo-empty">没有匹配的用户</p>
        <p class="combo-foot">↑↓ 选择 · 回车确认 · Esc 关闭</p>
      </div>
    </template>

    <!-- IAM 不可用：纯文本输入 -->
    <template v-else-if="mode === 'text'">
      <input
        :value="current"
        class="input mono"
        :disabled="disabled"
        :placeholder="placeholder || 'alice'"
        :aria-label="placeholder || '用户名'"
        @input="onTextInput"
      />
      <p v-if="notes" class="field-note">{{ notes }}</p>
    </template>

    <template v-else>
      <input
        :value="current"
        class="input mono"
        :disabled="disabled"
        :placeholder="placeholder || 'alice'"
        :aria-label="placeholder || '用户名'"
        @input="onTextInput"
      />
    </template>
  </div>
</template>

<style scoped>
.picker { display: flex; flex-direction: column; gap: var(--space-2); }
</style>
