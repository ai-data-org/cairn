<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import CatalogSearch from './components/CatalogSearch.vue'
import {
  can,
  currentIdentity,
  isAuthenticated,
  isIamEnabled,
  logout,
} from './composables/useSession'
import { P } from './permissions'

/**
 * 配置台外壳：左侧固定导航 + 顶部上下文条 + 白色工作区。
 *
 * ## 为什么是侧栏而不是顶栏导航
 *
 * 参考的是 AgentScope Service 的控制台：导航常驻左侧，主区只剩内容。
 * 顶栏导航在只有三项时还行，但配置台的每一项下面还会有子页面
 * （模型 → 版本 → 血缘），侧栏能容纳分组，顶栏不能。
 *
 * ## 为什么没有登录
 *
 * 认证在外层（反向代理）。配置台自己不做登录 —— 见 CairnApplication
 * 的类注释：它必须部署在内网或反向代理认证之后。
 */
const route = useRoute()

/** 登录页是独立壳（没有侧栏/顶栏）。 */
const standalone = computed(() => route.name === 'login')

/** 顶栏用户信息：IAM 模式且已登录时显示。 */
const user = computed(() => currentIdentity.value)
const roleLabel = computed(() => {
  const roles = user.value?.roles ?? []
  return roles.length ? roles.join(' · ') : '无角色'
})

async function onLogout(): Promise<void> {
  await logout()
}

/**
 * 导航分组。分组标题是**小号全大写**——它是结构标记，不是内容，
 * 视觉上必须弱于导航项本身。
 */
const ALL_NAV_GROUPS = [
  {
    label: '语义层',
    items: [
      { path: '/models', label: '模型', icon: 'cube', permission: P.PAGE_MODELS },
      { path: '/ontologies', label: '本体', icon: 'tree', permission: P.PAGE_ONTOLOGIES },
      { path: '/lineage', label: '血缘', icon: 'link', permission: P.PAGE_LINEAGE },
      { path: '/try', label: '试查', icon: 'play', permission: P.PAGE_TRY },
    ],
  },
  {
    label: '治理',
    items: [
      { path: '/policy', label: '权限策略', icon: 'shield', permission: P.PAGE_POLICY },
      { path: '/audit', label: '审计', icon: 'list', permission: P.PAGE_AUDIT },
      { path: '/governance', label: '治理', icon: 'heart', permission: P.PAGE_GOVERNANCE },
      { path: '/datasources', label: '数据源', icon: 'database', permission: P.PAGE_DATASOURCES },
    ],
  },
] as const

/**
 * 按权限过滤后的导航分组（阶段 3）。
 *
 * 与后端上报给 IAM 的 `CairnPermissions.NAV` 同一判据：没有页面权限的入口
 * 不显示，而不是显示后点进去 403。IAM 关闭时 `can()` 恒为 true，全部显示。
 */
const NAV_GROUPS = computed(() =>
  ALL_NAV_GROUPS
    .map((g) => ({
      label: g.label,
      items: g.items.filter((it) => can(it.permission)),
    }))
    .filter((g) => g.items.length > 0),
)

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

/** 顶栏左侧的那句话：当前在哪一节。 */
const sectionLabel = computed(() => {
  for (const g of NAV_GROUPS.value) {
    for (const it of g.items) {
      if (isActive(it.path)) return it.label
    }
  }
  return '配置台'
})

/**
 * 窄屏下的导航抽屉。
 *
 * 侧栏 256px 在 900px 以下会吃掉四分之一屏宽，主区放不下表格。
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
  <RouterView v-if="standalone" />
  <div v-else class="shell" :class="{ 'shell-drawer': menuOpen }">
    <!-- 抽屉打开时的遮罩：点空白处关闭。桌面不显示。 -->
    <div
      v-if="menuOpen"
      class="drawer-mask"
      aria-hidden="true"
      @click="menuOpen = false"
    />

    <aside class="sidebar" aria-label="配置台导航">
      <div class="side-brand">
        <span class="logo" aria-hidden="true">
          <svg viewBox="0 0 24 24" width="18" height="18" fill="none">
            <path d="M12 4 5 8v8l7 4 7-4V8l-7-4Z" stroke="currentColor"
              stroke-width="1.7" stroke-linejoin="round" />
            <circle cx="12" cy="12" r="2.2" fill="currentColor" />
          </svg>
        </span>
        <span class="brand-text">
          <span class="wordmark">Cairn</span>
          <span class="brand-sub">Semantic control plane</span>
        </span>
      </div>

      <nav class="side-nav">
        <div v-for="group in NAV_GROUPS" :key="group.label" class="nav-group">
          <div class="nav-group-label">{{ group.label }}</div>
          <RouterLink
            v-for="item in group.items"
            :key="item.path"
            :to="item.path"
            class="side-link"
            :class="{ 'side-link-active': isActive(item.path) }"
          >
            <svg class="side-icon" viewBox="0 0 24 24" width="16" height="16"
              fill="none" stroke="currentColor" stroke-width="1.7"
              stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
              <template v-if="item.icon === 'cube'">
                <path d="M12 3 4 7.5v9L12 21l8-4.5v-9L12 3Z" />
                <path d="M4 7.5 12 12l8-4.5M12 12v9" />
              </template>
              <template v-else-if="item.icon === 'tree'">
                <circle cx="12" cy="5" r="2.2" />
                <circle cx="6" cy="18" r="2.2" />
                <circle cx="18" cy="18" r="2.2" />
                <path d="M12 7.2v4.3M6 15.8v-2.3h12v2.3" />
              </template>
              <template v-else-if="item.icon === 'link'">
                <path d="M9.5 14.5 14.5 9.5" />
                <path d="M11 6.5 12.8 4.7a3.6 3.6 0 0 1 5.1 5.1L16 11.6" />
                <path d="M13 17.5 11.2 19.3a3.6 3.6 0 0 1-5.1-5.1L8 12.4" />
              </template>
              <template v-else-if="item.icon === 'shield'">
                <path d="M12 3.5 5 6.5v5.2c0 4 2.9 7.5 7 8.8 4.1-1.3 7-4.8 7-8.8V6.5L12 3.5Z" />
                <path d="m9.2 11.8 2 2 3.6-3.8" />
              </template>
              <template v-else-if="item.icon === 'play'">
                <path d="M8 5.5v13l11-6.5-11-6.5Z" />
              </template>
              <template v-else-if="item.icon === 'heart'">
                <path d="M12 19.5s-7-4.4-7-9a4 4 0 0 1 7-2.6A4 4 0 0 1 19 10.5c0 4.6-7 9-7 9Z" />
              </template>
              <template v-else-if="item.icon === 'list'">
                <path d="M8 6.5h11M8 12h11M8 17.5h11" />
                <circle cx="4.5" cy="6.5" r="1.1" fill="currentColor" stroke="none" />
                <circle cx="4.5" cy="12" r="1.1" fill="currentColor" stroke="none" />
                <circle cx="4.5" cy="17.5" r="1.1" fill="currentColor" stroke="none" />
              </template>
              <template v-else>
                <ellipse cx="12" cy="6" rx="7" ry="3" />
                <path d="M5 6v6c0 1.7 3.1 3 7 3s7-1.3 7-3V6" />
                <path d="M5 12v6c0 1.7 3.1 3 7 3s7-1.3 7-3v-6" />
              </template>
            </svg>
            <span>{{ item.label }}</span>
          </RouterLink>
        </div>
      </nav>

      <div class="side-foot">
        <span class="foot-dot" :class="{ 'foot-dot-iam': isIamEnabled && isAuthenticated }"
          aria-hidden="true" />
        <span v-if="isIamEnabled && isAuthenticated">IAM 已登录</span>
        <span v-else-if="isIamEnabled">未登录</span>
        <span v-else>未启用登录 · 部署在内网之后</span>
      </div>
    </aside>

    <div class="main-col">
      <header class="topbar">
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

        <nav class="topbar-crumbs" aria-label="当前位置">
          <span class="topbar-brand">Cairn</span>
          <span class="topbar-sep" aria-hidden="true">/</span>
          <span class="topbar-title">{{ sectionLabel }}</span>
        </nav>

        <div class="topbar-right">
          <CatalogSearch />
          <template v-if="isIamEnabled && isAuthenticated && user">
            <span class="topbar-divider" aria-hidden="true" />
            <span class="user-chip" :title="user.username + ' · ' + roleLabel">
              <span class="avatar" aria-hidden="true">{{ (user.displayName || user.username).slice(0, 1).toUpperCase() }}</span>
              <span class="user-text">
                <span class="user-name">{{ user.displayName || user.username }}</span>
                <span class="user-roles mono">{{ roleLabel }}</span>
              </span>
            </span>
            <button class="btn btn-quiet btn-sm" type="button" @click="onLogout">
              退出
            </button>
          </template>
        </div>
      </header>

      <main class="content">
        <RouterView />
      </main>
    </div>
  </div>
</template>

<style scoped>
/* ── 骨架 ──
 * 侧栏固定宽度，主列吃掉剩余空间。两者都是白底 ——
 * 分层靠那条 1px 的描边，不靠底色差（底色差在投影/夜览下会消失）。 */
.shell {
  min-height: 100dvh;
  display: grid;
  grid-template-columns: var(--sidebar-w) minmax(0, 1fr);
  background: var(--paper);
}

.main-col {
  display: flex;
  flex-direction: column;
  min-width: 0;
  min-height: 100dvh;
  /* 画布底色带一点极淡的径向冷光，避免大片纯灰显得“空” */
  background:
    radial-gradient(1200px 480px at 70% -160px, rgba(99, 102, 241, 0.06), transparent 70%),
    var(--paper);
}

/* ── 侧栏 ── */
.sidebar {
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
  padding: var(--space-4) 14px var(--space-3);
  background: var(--surface);
  border-right: 1px solid var(--line);
  /* 侧栏自身滚动：导航项变多时不该把整页撑高 */
  position: sticky;
  top: 0;
  height: 100dvh;
  overflow-y: auto;
}

.side-brand {
  display: flex;
  align-items: center;
  gap: 11px;
  padding: var(--space-1) 6px var(--space-4);
  border-bottom: 1px solid var(--line);
}

.logo {
  display: flex;
  align-items: center;
  justify-content: center;
  flex: none;
  width: 36px;
  height: 36px;
  border-radius: 11px;
  background: linear-gradient(145deg, var(--accent-bright), var(--accent-deep));
  color: #fff;
  box-shadow:
    inset 0 1px 0 rgba(255, 255, 255, 0.22),
    0 2px 8px rgba(67, 56, 202, 0.32);
}

.brand-text {
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.wordmark {
  font-family: var(--font-display);
  font-size: 1rem;
  font-weight: 700;
  letter-spacing: -0.02em;
  color: var(--ink);
  line-height: 1.2;
}

.brand-sub {
  font-size: 0.6875rem;
  color: var(--ink-faint);
  letter-spacing: 0.01em;
  line-height: 1.4;
}

.side-nav {
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
}

.nav-group {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

/* 分组标题：全大写、极小、极淡。它是结构标记，不是内容。 */
.nav-group-label {
  padding: 0 10px var(--space-2);
  font-size: 0.625rem;
  font-weight: 650;
  letter-spacing: 0.1em;
  text-transform: uppercase;
  color: var(--ink-faint);
}

.side-link {
  position: relative;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 8px 10px;
  border-radius: 10px;
  font-size: 0.875rem;
  font-weight: 500;
  color: var(--ink-soft);
  text-decoration: none;
  transition:
    background-color var(--duration-fast) var(--ease-out),
    color var(--duration-fast) var(--ease-out);
}

.side-link:hover {
  background: var(--surface-hover);
  color: var(--ink);
}

/* 当前项：淡靛蓝底 + 靛蓝字 + 左侧 3px 指示条。与参考站同一套（indigo-50 / indigo-800）。 */
.side-link-active,
.side-link-active:hover {
  background: linear-gradient(90deg, var(--accent-soft), #f5f6ff);
  color: var(--accent-ink);
  font-weight: 600;
  box-shadow: inset 0 0 0 1px var(--accent-line);
}

.side-link-active::before {
  content: '';
  position: absolute;
  left: -1px;
  top: 22%;
  bottom: 22%;
  width: 3px;
  border-radius: 0 3px 3px 0;
  background: var(--accent);
}

.side-icon {
  flex: none;
  color: currentColor;
  opacity: 0.75;
}

.side-link-active .side-icon {
  opacity: 1;
}

.side-foot {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: auto;
  padding: var(--space-3) 8px var(--space-2);
  border-top: 1px solid var(--line);
  font-size: 0.6875rem;
  color: var(--ink-faint);
}

.foot-dot {
  flex: none;
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--ok);
  box-shadow: 0 0 0 3px var(--ok-soft);
}

/* ── 顶栏 ──
 * 半透明白 + 毛玻璃：滚动时内容从下方穿过，不把画布割成硬邦邦的一条。 */
.topbar {
  display: flex;
  align-items: center;
  gap: var(--space-3);
  min-height: var(--topbar-h);
  padding: 0 var(--space-5);
  background: rgba(255, 255, 255, 0.86);
  backdrop-filter: saturate(1.4) blur(10px);
  border-bottom: 1px solid var(--line);
  position: sticky;
  top: 0;
  z-index: 10;
}

.topbar-crumbs {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  font-size: 0.875rem;
}

.topbar-brand {
  font-family: var(--font-display);
  font-weight: 700;
  letter-spacing: -0.02em;
  color: var(--ink);
}

.topbar-sep {
  color: var(--ink-faint);
  font-weight: 400;
}

.topbar-title {
  font-size: 0.875rem;
  font-weight: 600;
  color: var(--ink-soft);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.topbar-right {
  margin-left: auto;
  display: flex;
  align-items: center;
  gap: 10px;
}

.topbar-divider {
  width: 1px;
  height: 22px;
  background: var(--line);
}

/* ── 用户信息（IAM 模式）── */
.user-chip {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  max-width: 280px;
  padding: 3px 12px 3px 4px;
  border: 1px solid var(--line);
  border-radius: var(--radius-pill);
  background: var(--surface);
  box-shadow: var(--shadow-xs);
  font-size: 0.75rem;
  color: var(--ink);
}

.avatar {
  flex: none;
  display: grid;
  place-items: center;
  width: 26px;
  height: 26px;
  border-radius: 50%;
  background: linear-gradient(145deg, var(--accent-bright), var(--accent-deep));
  color: #fff;
  font-family: var(--font-display);
  font-size: 0.6875rem;
  font-weight: 700;
}

.user-text {
  display: flex;
  flex-direction: column;
  min-width: 0;
  line-height: 1.25;
}

.user-chip .user-name {
  font-size: 0.75rem;
  font-weight: 600;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.user-chip .user-roles {
  font-size: 0.625rem;
  color: var(--ink-faint);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.foot-dot-iam {
  background: var(--accent);
  box-shadow: 0 0 0 3px var(--accent-soft);
}

/* ── 内容区 ──
 * 限宽 + 居中。不设上限的话，宽屏上一行文字会拉到 200 字符，
 * 眼睛找不到下一行的开头。 */
.content {
  width: 100%;
  max-width: var(--content-max);
  margin: 0 auto;
  padding: var(--space-6) var(--space-6) var(--space-7);
  min-width: 0;
}

/* ── 菜单按钮：桌面隐藏，窄屏才出现 ── */
.menu-toggle {
  display: none;
  width: 36px;
  height: 36px;
  padding: 0;
  border: 1px solid var(--line);
  border-radius: var(--radius-sm);
  background: var(--surface);
  position: relative;
  flex: none;
}

.menu-bar,
.menu-bar::before,
.menu-bar::after {
  position: absolute;
  left: 50%;
  width: 15px;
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

.menu-bar-open {
  background: transparent;
}

.menu-bar-open::before {
  transform: translateY(5px) rotate(45deg);
}

.menu-bar-open::after {
  transform: translateY(-5px) rotate(-45deg);
}

.drawer-mask {
  display: none;
}

/*
 * 窄屏（<= 900px）：侧栏变成抽屉。
 *
 * 256px 的常驻侧栏在 900px 下吃掉 28% 屏宽，表格会挤成两列可见。
 * 抽屉 + 遮罩是移动端控制台的标准做法。
 */
@media (max-width: 900px) {
  .shell {
    grid-template-columns: minmax(0, 1fr);
  }

  .menu-toggle {
    display: block;
  }

  .sidebar {
    position: fixed;
    inset: 0 auto 0 0;
    z-index: 60;
    width: min(280px, 82vw);
    height: 100dvh;
    border-right: 1px solid var(--line);
    box-shadow: var(--shadow-lg);
    transform: translateX(-102%);
    transition: transform var(--duration) var(--ease-out);
  }

  .shell-drawer .sidebar {
    transform: none;
  }

  .drawer-mask {
    display: block;
    position: fixed;
    inset: 0;
    z-index: 55;
    background: rgba(15, 23, 42, 0.35);
    backdrop-filter: blur(2px);
  }

  .topbar {
    padding: 0 var(--space-4);
  }

  .content {
    padding: var(--space-5) var(--space-4) var(--space-6);
  }
}

@media (max-width: 520px) {
  .content {
    padding: var(--space-4) var(--space-3) var(--space-5);
  }

  .topbar-brand,
  .topbar-sep {
    display: none;
  }

  .user-roles {
    display: none;
  }
}
</style>
