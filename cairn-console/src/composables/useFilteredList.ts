import { computed, ref, watch } from 'vue'

/**
 * 列表页的筛选 + 分页状态。
 *
 * 两个列表页（模型 / 本体）的分页规则完全一样，只有「怎么筛」不同，
 * 所以把共通部分抽出来，各自的筛选函数作为参数传进去。
 *
 * ## 为什么筛选和分页要在同一处
 *
 * 分开写的话必然出现：筛完之后还停在第 5 页，而结果只剩 2 条 ——
 * 表格空白，用户以为没数据。所以**筛选变化必须把页码打回 0**。
 * 把两件事放在同一个 composable 里，这个约束就没法被忘记。
 *
 * @param source 原始列表（响应式）
 * @param predicate 单项是否匹配
 * @param pageSize 每页条数
 */
export function useFilteredList<T>(
  source: () => T[],
  predicate: (item: T) => boolean,
  pageSize = 10,
) {
  const page = ref(0)
  const filtered = computed(() => source().filter(predicate))
  const pageCount = computed(() => Math.max(1, Math.ceil(filtered.value.length / pageSize)))

  const visible = computed(() => {
    const start = page.value * pageSize
    return filtered.value.slice(start, start + pageSize)
  })

  // 筛选条件一变就回到第一页。不加这个的话会停在空白的末页上。
  watch(filtered, () => {
    page.value = 0
  })

  // 数据变少（删了条目）时页码可能越界，收回到最后一页
  watch(pageCount, (n) => {
    if (page.value > n - 1) {
      page.value = n - 1
    }
  })

  return { page, filtered, pageCount, visible, pageSize }
}

/** 大小写不敏感的包含判断。null / undefined 视为空串。 */
export function contains(haystack: string | null | undefined, needle: string): boolean {
  if (!needle) {
    return true
  }
  return (haystack ?? '').toLowerCase().includes(needle.trim().toLowerCase())
}
