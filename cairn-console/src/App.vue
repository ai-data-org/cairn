<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'

/**
 * 配置台外壳：顶栏 + 内容区。视觉语言与 chatdata-agent 管理台一致。
 *
 * ## 为什么导航是浮起的药丸，不是下划线
 *
 * 与 chatdata 的管理台同一套语言：当前项是一块浮在浅灰底上的白药丸。
 * 下划线式导航在单色站里几乎看不见区别 —— 都是近黑的细线。
 *
 * ## 为什么没有登录
 *
 * 认证在外层（反向代理）。配置台自己不做登录 —— 见 ModelAdminServer
 * 的类注释：它必须部署在内网或反向代理认证之后。
 */
const route = useRoute()

const NAV = [
  { path: '/models', label: '模型' },
  { path: '/ontologies', label: '本体' },
  { path: '/lineage', label: '血缘' },
]

/**
 * 当前项的判定要做**逐段**前缀匹配，不能只是 startsWith。
 *
 * `/models` 与 `/models/v1` 都该点亮「模型」。但如果将来加
 * `/model-authoring`，裸 `startsWith('/models')` 会把它也点亮。
 * 按「等于，或者后面紧跟的是 /」判断。
 */
function isActive(path: string): boolean {
  return route.path === path || route.path.startsWith(path + '/')
}

/**
 * 窄屏下的导航抽屉。
 *
 * 顶栏在手机上放不下「品牌 + 导航项」，硬挤的结果是每项缩成一两个字。
 */
const menuOpen = ref(false)

watch(() => route.fullPath, () => {
  menuOpen.value = false
})

function onKeydown(e: KeyboardEvent): void {
  if (e.key === 'Escape' && menuOpen.value) {
    menuOpen.value = false
  }
}

onMounted(() => window.addEventListener('keydown', onKeydown))
onBeforeUnmount(() => window.removeEventListener('keydown', onKeydown))
</script>

<template>
  <div class="shell">
    <header class="topbar">
      <div class="brand">
        <span class="logo" aria-hidden="true">
          <svg viewBox="0 0 24 24" width="15" height="15" fill="none">
            <path d="M12 4 5 8v8l7 4 7-4V8l-7-4Z" stroke="currentColor"
              stroke-width="1.6" stroke-linejoin="round" />
            <circle cx="12" cy="12" r="2.2" fill="currentColor" />
          </svg>
        </span>
        <span class="wordmark">Cairn</span>
        <span class="brand-meta mono">CONFIG</span>
      </div>

      <!-- 窄屏才出现：导航收进抽屉 -->
      <button
        class="menu-toggle"
        type="button"
        :aria-expanded="menuOpen"
        aria-controls="console-nav"
        aria-label="导航菜单"
        @click="menuOpen = !menuOpen"
      >
        <span class="menu-bar" :class="{ 'menu-bar-open': menuOpen }" />
      </button>

      <nav
        id="console-nav"
        class="nav"
        :class="{ 'nav-open': menuOpen }"
        aria-label="配置台导航"
      >
        <RouterLink
          v-for="item in NAV"
          :key="item.path"
          :to="item.path"
          class="nav-item"
          :class="{ 'nav-item-active': isActive(item.path) }"
        >
          {{ item.label }}
        </RouterLink>
      </nav>
    </header>

    <main class="content">
      <RouterView />
    </main>
  </div>
</template>

<style scoped>
.shell {
  min-height: 100dvh;
  display: grid;
  grid-template-rows: auto 1fr;
}

.topbar {
  display: flex;
  align-items: center;
  gap: var(--space-4);
  padding: 0 var(--space-5);
  /* 固定高度在窄屏会让换行的内容溢出到内容区，用 min-height */
  min-height: var(--topbar-h);
  flex-wrap: wrap;
  background: color-mix(in srgb, var(--surface) 82%, transparent);
  backdrop-filter: blur(14px);
  border-bottom: 1px solid var(--line);
  /* sticky 本身就是 positioned：抽屉的 `top: 100%` 相对它定位 */
  position: sticky;
  top: 0;
  z-index: 10;
}

.brand {
  display: flex;
  align-items: center;
  gap: 10px;
}

.logo {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 31px;
  height: 31px;
  border-radius: 9px;
  background: var(--gradient-accent);
  color: #fff;
}

.wordmark {
  font-family: var(--font-display);
  font-size: var(--text-base);
  font-weight: 750;
  letter-spacing: 0.04em;
  color: var(--ink);
}

.brand-meta {
  margin-left: var(--space-1);
  font-size: 9px;
  letter-spacing: 0.16em;
  color: var(--ink-faint);
}

/* 导航是一组分段控件，不是页眉下划线——靠"浮起的白药丸"表达当前项 */
.nav {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 2px 4px;
  padding: 4px;
  border-radius: 11px;
  background: var(--surface-sunk);
  min-width: 0;
  /* 桌面贴着品牌靠左。两侧都留白比把导航推到最右边更像工具栏。 */
  margin-right: auto;
}

.nav-item {
  display: inline-flex;
  align-items: center;
  /* 文字不换行、不被 flex 压扁 */
  white-space: nowrap;
  flex: none;
  padding: 6px 11px;
  border: none;
  border-radius: 8px;
  background: transparent;
  font-family: inherit;
  font-size: 12.5px;
  font-weight: 550;
  color: var(--ink-soft);
  text-decoration: none;
  cursor: pointer;
  transition:
    color var(--duration-fast) var(--ease-out),
    background-color var(--duration-fast) var(--ease-out),
    box-shadow var(--duration-fast) var(--ease-out);
}

.nav-item:hover {
  color: var(--ink);
}

.nav-item-active {
  background: var(--surface);
  color: var(--accent-deep);
  font-weight: 650;
  box-shadow: 0 1px 3px rgba(0, 0, 0, 0.08);
}

/* 菜单按钮：桌面隐藏，窄屏才出现 */
.menu-toggle {
  display: none;
  margin-left: auto;
  width: 38px;
  height: 38px;
  padding: 0;
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--surface);
  cursor: pointer;
  position: relative;
}

.menu-bar,
.menu-bar::before,
.menu-bar::after {
  position: absolute;
  left: 50%;
  width: 16px;
  height: 1.5px;
  background: var(--ink);
  border-radius: 1px;
  transform: translateX(-50%);
  transition:
    transform var(--duration-fast) var(--ease-out),
    opacity var(--duration-fast) var(--ease-out);
}

.menu-bar {
  top: 50%;
  margin-top: -0.75px;
}

.menu-bar::before,
.menu-bar::after {
  content: '';
  left: 0;
  transform: none;
}

.menu-bar::before {
  top: -5px;
}

.menu-bar::after {
  top: 5px;
}

/* 展开时变成 X */
.menu-bar-open {
  background: transparent;
}

.menu-bar-open::before {
  transform: translateY(5px) rotate(45deg);
}

.menu-bar-open::after {
  transform: translateY(-5px) rotate(-45deg);
}

/*
 * 内容区。左右内边距是必须的 ——
 * 没有它的话表格与按钮会贴着视口边缘，操作列被切掉。
 */
.content {
  width: 100%;
  max-width: var(--content-max);
  margin: 0 auto;
  padding: 28px 34px 40px;
  min-width: 0;
}

/*
 * 窄屏：导航收进抽屉。
 *
 * 让顶栏 flex-wrap、导航换到第二行在 400px 时会把内容区顶下去一大截。
 * 抽屉更干净。
 */
@media (max-width: 860px) {
  .topbar {
    padding: 0 var(--space-4);
    gap: var(--space-3);
  }

  .menu-toggle {
    display: block;
  }

  .nav {
    position: absolute;
    top: 100%;
    left: 0;
    right: 0;
    flex-direction: column;
    /* 桌面那套 flex-wrap: wrap 在这里必须关掉：
       抽屉是纵向列表，wrap 会让分组并排成两栏 */
    flex-wrap: nowrap;
    align-items: stretch;
    gap: 2px;
    padding: var(--space-2);
    border-radius: 0;
    border-bottom: 1px solid var(--line);
    background: var(--surface);
    box-shadow: 0 12px 24px -12px rgba(0, 0, 0, 0.18);

    /* 默认收起。用 max-height 而不是 display:none 才能有过渡 */
    max-height: 0;
    overflow: hidden;
    opacity: 0;
    pointer-events: none;
    transition:
      max-height var(--duration) var(--ease-out),
      opacity var(--duration-fast) var(--ease-out);
  }

  .nav-open {
    max-height: min(80dvh, 900px);
    overflow-y: auto;
    opacity: 1;
    pointer-events: auto;
  }

  .nav-item {
    padding: 11px 14px;
    border-radius: var(--radius);
    text-align: left;
  }

  .nav-item-active {
    box-shadow: none;
    background: var(--accent-soft);
  }

  .content {
    padding: var(--space-5) var(--space-4) var(--space-6);
  }
}

/* 手机：再收紧一点 */
@media (max-width: 520px) {
  .wordmark {
    font-size: 14px;
  }

  .brand-meta {
    display: none;
  }

  .content {
    padding: var(--space-4) var(--space-3) var(--space-5);
  }
}
</style>
