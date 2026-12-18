<script setup lang="ts">
import { computed } from 'vue'
import { useRoute } from 'vue-router'
import { loginUrl } from '../composables/useSession'

const route = useRoute()

/** 回跳地址：仅接受站内路径（防止开放重定向）。 */
const returnTo = computed(() => {
  const r = route.query.returnTo
  return typeof r === 'string' && r.startsWith('/') && !r.startsWith('//') ? r : undefined
})

function goLogin(): void {
  window.location.assign(loginUrl(returnTo.value))
}
</script>

<template>
  <section class="login-page">
    <div class="panel login-card">
      <div class="login-mark" aria-hidden="true">C</div>
      <h1 class="page-title">登录 Cairn 配置台</h1>
      <p class="sub">
        本控制台使用 <strong>iam-platform</strong> 统一账号登录。点击下方按钮将跳转到
        IAM 登录页，登录成功后自动回到这里。
      </p>
      <button class="btn btn-primary login-btn" type="button" @click="goLogin">
        使用 IAM 账号登录
      </button>
      <p class="field-note">
        登录后会建立服务端会话（仅 HttpOnly Cookie），浏览器不保存任何令牌。
      </p>
    </div>
  </section>
</template>

<style scoped>
.login-page {
  min-height: 100dvh;
  display: grid;
  place-items: center;
  padding: var(--space-6);
  background: var(--surface-sunk);
}

.login-card {
  width: min(420px, 100%);
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
  text-align: center;
  align-items: center;
}

.login-mark {
  width: 44px;
  height: 44px;
  border-radius: 12px;
  display: grid;
  place-items: center;
  background: var(--accent);
  color: #fff;
  font-family: var(--font-display);
  font-size: 1.25rem;
  font-weight: 700;
}

.login-btn {
  margin-top: var(--space-2);
  width: 100%;
}
</style>
