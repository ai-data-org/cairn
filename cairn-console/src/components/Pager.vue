<script setup lang="ts">
/**
 * 页码条。
 *
 * 为什么不用第三方分页组件：列表是**客户端筛选后的数组切片**，不是服务端
 * 分页。引入一个组件只为渲染几个数字和两个箭头，不值得。
 *
 * 为什么页码中间要留省略号：模型数超过 100 时全渲染出来会把整行撑满，
 * 手机上折成三行。规则是「首页 + 当前页前后各一页 + 末页」，中间断开。
 */
const props = defineProps<{
  page: number // 0 基
  pageCount: number
  total: number
  pageSize: number
}>()

const emit = defineEmits<{ (e: 'update:page', v: number): void }>()

/**
 * 要渲染的页码。`null` 表示省略号。
 *
 * 边界按 `pageCount` 收窄，不会产生 0 或 pageCount+1 这种不存在的页。
 */
function pages(): Array<number | null> {
  const last = props.pageCount - 1
  const cur = props.page
  const keep = new Set<number>([0, last, cur - 1, cur, cur + 1])

  const valid = [...keep].filter((p) => p >= 0 && p <= last).sort((a, b) => a - b)

  const out: Array<number | null> = []
  let prev = -1
  for (const p of valid) {
    if (prev >= 0 && p - prev > 1) {
      out.push(null)
    }
    out.push(p)
    prev = p
  }
  return out
}

function go(p: number): void {
  if (p === props.page || p < 0 || p >= props.pageCount) {
    return
  }
  emit('update:page', p)
}
</script>

<template>
  <nav class="pager" aria-label="分页">
    <button type="button" :disabled="page <= 0" @click="go(page - 1)">上一页</button>

    <template v-for="(p, i) in pages()" :key="p === null ? `gap-${i}` : p">
      <span v-if="p === null" class="pager-gap" aria-hidden="true">…</span>
      <button
        v-else
        type="button"
        :class="{ 'pager-current': p === page }"
        :aria-current="p === page ? 'page' : undefined"
        @click="go(p)"
      >
        {{ p + 1 }}
      </button>
    </template>

    <button type="button" :disabled="page >= pageCount - 1" @click="go(page + 1)">
      下一页
    </button>

    <span class="pager-total">
      共 {{ total }} 条 · 每页 {{ pageSize }}
    </span>
  </nav>
</template>
