<script setup lang="ts">
/**
 * 配置台外壳：顶栏 + 内容区。
 *
 * ## 为什么顶栏这么简单
 *
 * 这一页只有「模型」一个入口。加导航切换器是为将来的功能预留，
 * 而一个只有一项的导航就是装饰。
 *
 * ## 为什么没有登录
 *
 * 认证在外层（反向代理）。配置台自己不做登录 —— 见 ModelAdminServer
 * 的类注释：它必须部署在内网或反向代理认证之后。
 */
</script>

<template>
  <div class="shell">
    <header class="topbar">
      <div class="brand">
        <span class="logo" aria-hidden="true">
          <svg viewBox="0 0 24 24" width="16" height="16" fill="none">
            <path d="M12 4 5 8v8l7 4 7-4V8l-7-4Z" stroke="currentColor"
              stroke-width="1.6" stroke-linejoin="round" />
            <circle cx="12" cy="12" r="2.2" fill="currentColor" />
          </svg>
        </span>
        <span class="wordmark">Cairn</span>
        <span class="meta mono">CONFIG</span>
      </div>
      <nav class="links" aria-label="配置台导航">
        <a class="link" href="/console/models">模型</a>
        <a class="link" href="/console/ontologies">本体</a>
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
  gap: var(--space-5);
  min-height: var(--topbar-h);
  padding: 0 var(--space-5);
  background: color-mix(in srgb, var(--surface) 82%, transparent);
  backdrop-filter: blur(14px);
  border-bottom: 1px solid var(--line);
  position: sticky;
  top: 0;
  z-index: 10;
}

.brand {
  display: flex;
  align-items: center;
  gap: 9px;
}

.logo {
  display: grid;
  place-items: center;
  width: 28px;
  height: 28px;
  border-radius: 8px;
  background: var(--ink);
  color: var(--surface);
}

.wordmark {
  font-size: var(--text-base);
  font-weight: 750;
  letter-spacing: 0.04em;
}

.meta {
  font-size: 9px;
  letter-spacing: 0.16em;
  color: var(--ink-faint);
}

.links {
  display: flex;
  gap: var(--space-4);
  margin-left: auto;
}

.link {
  font-size: var(--text-sm);
  color: var(--ink-soft);
  text-decoration: none;
}

.link:hover {
  color: var(--ink);
}

/*
 * 内容区。左右内边距是必须的 ——
 * 没有它的话表格与按钮会贴着视口边缘，操作列被切掉。
 */
.content {
  width: 100%;
  max-width: 1280px;
  margin: 0 auto;
  padding: var(--space-6) var(--space-5) var(--space-7);
  min-width: 0;
}

@media (max-width: 640px) {
  .content {
    padding: var(--space-4) var(--space-3) var(--space-6);
  }

  .topbar {
    padding: 0 var(--space-4);
  }

  .meta {
    display: none;
  }
}
</style>
