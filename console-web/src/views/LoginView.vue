<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRouter, useRoute } from 'vue-router'
import { ElMessage, type FormInstance } from 'element-plus'
import { authApi } from '@/api'
import type { OidcPublicConfig } from '@/api/types'
import { useAuthStore } from '@/stores/auth'

const router = useRouter()
const route = useRoute()
const auth = useAuthStore()
const formRef = ref<FormInstance>()
const loading = ref(false)
const oidc = ref<OidcPublicConfig>({
  enabled: false,
  providerName: 'SSO',
  localLoginEnabled: true
})

const oidcErrorMessage = computed(() => {
  const err = route.query.oidc_error
  if (!err || typeof err !== 'string') return ''
  if (err === 'unmapped_role') {
    return '您的企业单点登录账号未命中任何已授权角色组，访问已被拒绝，请联系管理员分配角色。'
  }
  return '企业单点登录未完成或校验失败，请重新尝试。'
})

const showLocalForm = computed(() => !oidc.value.enabled || oidc.value.localLoginEnabled)

function loginWithSso() {
  const redirect = typeof route.query.redirect === 'string' && route.query.redirect.startsWith('/')
    ? route.query.redirect
    : '/dashboard'
  window.location.assign(`/api/v1/auth/oidc/authorize?redirect=${encodeURIComponent(redirect)}`)
}

onMounted(async () => {
  try {
    oidc.value = await authApi.oidcConfig()
  } catch {
    // 后端未开启或网络异常时保持默认本地登录可见
  }
})
// 生产构建默认完全裁剪演示凭据与按钮文案，避免默认口令残留至 dist 产物
const demoFillAction =
  import.meta.env.VITE_DEMO_MODE === 'true' ||
  (import.meta.env.DEV && import.meta.env.VITE_DEMO_MODE !== 'false')
    ? () => {
        form.username = 'admin'
        form.password = 'admin123'
      }
    : null
const demoFillLabel =
  import.meta.env.VITE_DEMO_MODE === 'true' ||
  (import.meta.env.DEV && import.meta.env.VITE_DEMO_MODE !== 'false')
    ? '填入演示凭据'
    : ''
const form = reactive({
  username:
    import.meta.env.VITE_DEMO_MODE === 'true' ||
    (import.meta.env.DEV && import.meta.env.VITE_DEMO_MODE !== 'false')
      ? 'admin'
      : '',
  password: ''
})

const rules = {
  username: [{ required: true, message: '请输入用户名', trigger: 'blur' }],
  password: [{ required: true, message: '请输入密码', trigger: 'blur' }]
}

async function submit() {
  if (!formRef.value) return
  const valid = await formRef.value.validate().catch(() => false)
  if (!valid) return
  loading.value = true
  try {
    await auth.login(form.username, form.password)
    ElMessage.success('登录成功')
    const redirect = (route.query.redirect as string) || '/dashboard'
    router.push(redirect)
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="login">
    <header class="masthead">
      <div class="brand">
        <span class="mark-box" aria-hidden="true">
          <svg class="mark" viewBox="0 0 24 24" fill="none">
            <path d="M4 7.5 12 3l8 4.5v9L12 21l-8-4.5v-9Z" stroke="currentColor" stroke-width="1.65" />
            <path d="M4 7.5 12 12l8-4.5M12 12v9" stroke="currentColor" stroke-width="1.65" />
          </svg>
        </span>
        <span class="brand-name">Tiering-KV</span>
        <span class="brand-badge">管理系统</span>
      </div>
      <span class="tagline mono">Spring Boot 4 · Vue 3 · RESP Control Plane</span>
    </header>

    <main class="stage">
      <section class="intro">
        <div class="eyebrow">
          <span class="eyebrow-dot" aria-hidden="true"></span>
          <span>控制平面 · 统一纳管平台</span>
        </div>
        <h1>键值存储实例的<br />统一监控、运维与安全治理。</h1>
        <p class="lede">
          基于 RESP 协议无侵入纳管多节点冷热分层存储实例，集成实时指标观测、多模型检索、双端备份恢复与全链路独立审计。
        </p>

        <dl class="facts">
          <div>
            <dt>多实例观测</dt>
            <dd>冷热分层水位 · 指标三态区分 · 慢查询诊断</dd>
          </div>
          <div>
            <dt>安全访问</dt>
            <dd>JWT 即时吊销 · 三级 RBAC · 凭据与 Webhook 脱敏</dd>
          </div>
          <div>
            <dt>备份与快照</dt>
            <dd>本地 / S3 对象存储 · Dry-Run 冲突预览 · BGSAVE Checkpoint</dd>
          </div>
          <div>
            <dt>审计与告警</dt>
            <dd>HA 原子告警静默 · Request-ID 追踪 · RFC 4180 导出</dd>
          </div>
        </dl>
      </section>

      <section class="auth-card">
        <div class="auth-head">
          <h2>登录控制台</h2>
          <p>{{ oidc.enabled ? '支持企业单点登录（OIDC/OAuth2 PKCE）或角色账号接入。' : '请使用管理员分配的角色账号认证接入。' }}</p>
        </div>

        <el-alert
          v-if="oidcErrorMessage"
          :title="oidcErrorMessage"
          type="error"
          show-icon
          :closable="false"
          class="oidc-alert"
        />

        <div v-if="oidc.enabled" class="sso-section">
          <el-button
            :type="showLocalForm ? 'default' : 'primary'"
            size="large"
            class="sso-btn"
            data-testid="oidc-login-btn"
            @click="loginWithSso"
          >
            使用 {{ oidc.providerName }} 单点登录
          </el-button>
          <div v-if="showLocalForm" class="sso-divider">
            <span>或使用本地账号</span>
          </div>
        </div>

        <el-form
          v-if="showLocalForm"
          ref="formRef"
          :model="form"
          :rules="rules"
          label-position="top"
          @keyup.enter="submit"
        >
          <el-form-item prop="username" label="用户名">
            <el-input
              v-model="form.username"
              size="large"
              autocomplete="username"
              data-testid="login-username"
              placeholder="admin"
            />
          </el-form-item>
          <el-form-item prop="password" label="密码">
            <el-input
              v-model="form.password"
              size="large"
              type="password"
              show-password
              autocomplete="current-password"
              data-testid="login-password"
              placeholder="请输入密码"
            />
          </el-form-item>
          <el-button
            type="primary"
            size="large"
            class="submit"
            data-testid="login-submit"
            :loading="loading"
            @click="submit"
          >
            登录
          </el-button>
        </el-form>

        <div v-if="showLocalForm" class="demo-bar">
          <span class="hint">首次登录后请于右上角及时更新默认口令</span>
          <button v-if="demoFillAction" type="button" class="demo-fill" @click="demoFillAction">
            {{ demoFillLabel }}
          </button>
        </div>
      </section>
    </main>

    <footer class="foot">
      <span>Tiering-KV Operations Console</span>
      <span class="mono">Spring Boot 4 · Vue 3 · v7.0.1</span>
    </footer>
  </div>
</template>

<style scoped>
.login {
  display: flex;
  flex-direction: column;
  min-height: 100vh;
  background-color: var(--bg);
  background-image: radial-gradient(var(--line) 1px, transparent 1px);
  background-size: 24px 24px;
  color: var(--text-1);
}

/* ---------- 页眉 ---------- */

.masthead {
  display: flex;
  align-items: center;
  justify-content: space-between;
  height: 56px;
  padding: 0 40px;
  background: var(--surface);
  border-bottom: 1px solid var(--line);
  flex: none;
}

.brand {
  display: flex;
  align-items: center;
  gap: 10px;
}

.mark-box {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 28px;
  height: 28px;
  border-radius: 7px;
  background: var(--ink);
  color: var(--text-inverse);
  box-shadow: var(--shadow-card);
}

.mark {
  width: 16px;
  height: 16px;
}

.brand-name {
  font-size: var(--text-md);
  font-weight: 600;
  letter-spacing: -0.02em;
  color: var(--text);
}

.brand-badge {
  padding: 1px 7px;
  border-radius: var(--radius-pill);
  border: 1px solid var(--accent-line);
  background: var(--accent-soft);
  color: var(--accent);
  font-size: var(--text-xs);
  font-weight: 500;
}

.tagline {
  font-size: var(--text-xs);
  color: var(--text-3);
}

/* ---------- 主体 ---------- */

.stage {
  flex: 1;
  display: grid;
  grid-template-columns: minmax(0, 1.15fr) minmax(360px, 0.85fr);
  align-items: center;
  gap: 64px;
  max-width: 1160px;
  width: 100%;
  margin: 0 auto;
  padding: 44px 40px 60px;
}

.eyebrow {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  margin-bottom: 14px;
  padding: 3px 10px;
  border: 1px solid var(--line);
  border-radius: var(--radius-pill);
  background: var(--surface);
  box-shadow: var(--shadow-card);
  font-size: var(--text-xs);
  font-weight: 500;
  color: var(--text-2);
}

.eyebrow-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--accent);
}

.intro h1 {
  margin: 0;
  font-size: 32px;
  line-height: 1.28;
  font-weight: 600;
  letter-spacing: -0.032em;
  color: var(--text);
}

.lede {
  margin: 14px 0 0;
  max-width: 46ch;
  font-size: var(--text-md);
  line-height: 1.72;
  color: var(--text-2);
}

.facts {
  margin: 30px 0 0;
  display: grid;
  gap: 0;
  max-width: 520px;
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: var(--radius);
  box-shadow: var(--shadow-card);
  overflow: hidden;
}

.facts > div {
  display: grid;
  grid-template-columns: 104px minmax(0, 1fr);
  gap: 14px;
  align-items: baseline;
  padding: 11px 16px;
}

.facts > div + div {
  border-top: 1px solid var(--line-soft);
}

.facts dt {
  font-size: var(--text-xs);
  font-weight: 600;
  letter-spacing: 0.04em;
  color: var(--text-3);
}

.facts dd {
  margin: 0;
  font-size: var(--text-sm);
  color: var(--text-1);
}

/* ---------- 认证卡片 ---------- */

.auth-card {
  position: relative;
  overflow: hidden;
  width: 100%;
  max-width: 396px;
  justify-self: end;
  padding: 28px 30px 24px;
  border: 1px solid var(--line);
  border-radius: var(--radius-lg);
  background: var(--surface);
  box-shadow: var(--shadow-raised);
}

.auth-card::before {
  content: '';
  position: absolute;
  top: 0;
  left: 0;
  right: 0;
  height: 2px;
  background: var(--ink);
}

.auth-head h2 {
  margin: 0;
  font-size: var(--text-xl);
  font-weight: 600;
  letter-spacing: -0.022em;
  color: var(--text);
}

.auth-head p {
  margin: 6px 0 22px;
  font-size: var(--text-sm);
  color: var(--text-2);
}

.submit {
  width: 100%;
  margin-top: 6px;
  height: 38px;
}

.oidc-alert {
  margin-bottom: 16px;
}

.sso-section {
  margin-bottom: 16px;
}

.sso-btn {
  width: 100%;
  height: 40px;
  font-weight: 500;
}

.sso-divider {
  display: flex;
  align-items: center;
  gap: 12px;
  margin: 18px 0 4px;
  font-size: var(--text-xs);
  color: var(--text-3);
}

.sso-divider::before,
.sso-divider::after {
  content: '';
  flex: 1;
  height: 1px;
  background: var(--line-soft);
}

.demo-bar {
  margin-top: 18px;
  padding-top: 14px;
  border-top: 1px solid var(--line-soft);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.hint {
  font-size: var(--text-xs);
  line-height: 1.5;
  color: var(--text-3);
}

.demo-fill {
  flex: none;
  padding: 3px 9px;
  border: 1px solid var(--line);
  border-radius: var(--radius-xs);
  background: var(--surface-2);
  color: var(--text-2);
  font-size: var(--text-xs);
  font-weight: 500;
  cursor: pointer;
  transition: background-color var(--dur) var(--ease), color var(--dur) var(--ease),
    border-color var(--dur) var(--ease);
}

.demo-fill:hover {
  background: var(--accent-soft);
  color: var(--accent);
  border-color: var(--accent-line);
}

:deep(.el-form-item) {
  margin-bottom: 18px;
}

:deep(.el-form-item__label) {
  padding-bottom: 6px;
  font-size: var(--text-sm);
  color: var(--text-2);
}

:deep(.el-form-item.is-required:not(.is-no-asterisk) > .el-form-item__label::before) {
  content: '';
  margin: 0;
}

:deep(.el-input__wrapper) {
  height: 38px;
}

/* ---------- 页脚 ---------- */

.foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  height: 50px;
  padding: 0 40px;
  background: var(--surface);
  border-top: 1px solid var(--line);
  font-size: var(--text-xs);
  color: var(--text-3);
  flex: none;
}

@media (max-width: 960px) {
  .stage {
    grid-template-columns: 1fr;
    gap: 36px;
    padding: 36px 24px 48px;
  }

  .auth-card {
    justify-self: start;
    max-width: 420px;
  }

  .masthead,
  .foot {
    padding: 0 24px;
  }

  .tagline {
    display: none;
  }

  .intro h1 {
    font-size: 26px;
  }
}
</style>
