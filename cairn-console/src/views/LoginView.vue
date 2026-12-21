<script setup lang="ts">
import { computed } from 'vue'
import { useRoute } from 'vue-router'
import { loginUrl } from '../composables/useSession'

const route = useRoute()

/** 回跳地址：仅接受控制台（/console/...）的站内路径（防止开放重定向）。 */
const returnTo = computed(() => {
  const r = route.query.returnTo
  if (typeof r !== 'string' || !r.startsWith('/') || r.startsWith('//')) return undefined
  if (r === '/console' || r.startsWith('/console/')) return r
  // 兼容旧链接：路由守卫曾传不带 base 的路径（如 /policy）
  return '/console' + r
})

function goLogin(): void {
  window.location.assign(loginUrl(returnTo.value))
}
</script>

<template>
  <section class="login-page">
    <div class="login-shell">
      <div class="login-card">
        <span class="login-mark" aria-hidden="true">
          <svg viewBox="0 0 24 24" width="22" height="22" fill="none">
            <path d="M12 4 5 8v8l7 4 7-4V8l-7-4Z" stroke="currentColor"
              stroke-width="1.7" stroke-linejoin="round" />
            <circle cx="12" cy="12" r="2.2" fill="currentColor" />
          </svg>
        </span>
        <p class="login-eyebrow">Cairn · Semantic control plane</p>
        <h1 class="login-title">登录配置台</h1>
        <p class="login-sub">
          使用 <strong>iam-platform</strong> 统一账号登录。点击下方按钮将跳转到
          IAM 登录页，登录成功后自动回到这里。
        </p>
        <button class="btn btn-primary login-btn" type="button" @click="goLogin">
          使用 IAM 账号登录
        </button>
        <p class="login-note">
          登录后会建立服务端会话（仅 HttpOnly Cookie），浏览器不保存任何令牌。
        </p>
      </div>
      <p class="login-foot">Cairn 语义层 · 只输出可证明正确的数字</p>
    </div>
  </section>
</template>

<style scoped>
.login-page {
  position: relative;
  min-height: 100dvh;
  display: grid;
  place-items: center;
  padding: var(--space-6);
  overflow: hidden;
  background:
    radial-gradient(900px 420px at 18% 0%, rgba(99, 102, 241, 0.14), transparent 65%),
    radial-gradient(700px 380px at 90% 100%, rgba(79, 70, 229, 0.10), transparent 65%),
    var(--paper);
}

/* 极淡的点阵纹理：给大片留白一点“纸面”感 */
.login-page::before {
  content: '';
  position: absolute;
  inset: 0;
  background-image: radial-gradient(rgba(15, 23, 42, 0.07) 1px, transparent 1px);
  background-size: 22px 22px;
  mask-image: radial-gradient(ellipse 70% 60% at 50% 45%, #000 30%, transparent 100%);
  pointer-events: none;
}

.login-shell {
  position: relative;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: var(--space-4);
  width: 100%;
}

.login-card {
  width: min(420px, 100%);
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: var(--space-3);
  padding: 2.25rem 2rem 2rem;
  text-align: center;
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: 20px;
  box-shadow:
    0 1px 2px rgba(15, 23, 42, 0.04),
    0 12px 40px rgba(15, 23, 42, 0.08);
}

.login-mark {
  width: 48px;
  height: 48px;
  border-radius: 14px;
  display: grid;
  place-items: center;
  background: linear-gradient(145deg, var(--accent-bright), var(--accent-deep));
  color: #fff;
  box-shadow:
    inset 0 1px 0 rgba(255, 255, 255, 0.22),
    0 6px 16px rgba(67, 56, 202, 0.32);
  margin-bottom: var(--space-1);
}

.login-eyebrow {
  font-size: 0.6875rem;
  font-weight: 600;
  letter-spacing: 0.12em;
  text-transform: uppercase;
  color: var(--ink-faint);
}

.login-title {
  font-family: var(--font-display);
  font-size: 1.625rem;
  font-weight: 650;
  letter-spacing: -0.03em;
  line-height: 1.2;
  color: var(--ink);
}

.login-sub {
  max-width: 34ch;
  font-size: var(--text-sm);
  line-height: 1.65;
  color: var(--ink-soft);
}

.login-btn {
  margin-top: var(--space-2);
  width: 100%;
  height: 42px;
  font-size: var(--text-sm);
}

.login-note {
  max-width: 34ch;
  font-size: var(--text-xs);
  line-height: 1.6;
  color: var(--ink-faint);
}

.login-foot {
  font-size: var(--text-xs);
  color: var(--ink-faint);
  letter-spacing: 0.02em;
}
</style>
