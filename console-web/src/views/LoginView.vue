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
  } catch (err: unknown) {
    const respMsg = (err as { response?: { data?: { message?: string } }; message?: string })?.response?.data?.message
    ElMessage.error(respMsg || '用户名或密码错误')
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="login">
    <main class="login-stage">
      <section class="auth-card">
        <div class="brand-head">
          <span class="mark-box" aria-hidden="true">
            <svg class="mark" viewBox="0 0 24 24" fill="none">
              <path d="M4 7.5 12 3l8 4.5v9L12 21l-8-4.5v-9Z" stroke="currentColor" stroke-width="1.8" />
              <path d="M4 7.5 12 12l8-4.5M12 12v9" stroke="currentColor" stroke-width="1.8" />
            </svg>
          </span>
          <h1 class="brand-title">Tiering-KV</h1>
          <p class="brand-sub">登录控制台 · 分布式冷热分层键值存储</p>
        </div>

        <el-alert
          v-if="oidcErrorMessage"
          :title="oidcErrorMessage"
          type="error"
          show-icon
          :closable="false"
          class="oidc-alert"
        />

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

        <div v-if="oidc.enabled" class="sso-section">
          <div v-if="showLocalForm" class="sso-divider">
            <span>或使用企业单点登录</span>
          </div>
          <el-button
            :type="showLocalForm ? 'default' : 'primary'"
            size="large"
            class="sso-btn"
            data-testid="oidc-login-btn"
            @click="loginWithSso"
          >
            使用 {{ oidc.providerName }} 单点登录
          </el-button>
        </div>

        <div v-if="showLocalForm" class="card-foot">
          <span class="hint">首次登录后请于右上角及时更新默认口令</span>
          <button v-if="demoFillAction" type="button" class="demo-fill" @click="demoFillAction">
            {{ demoFillLabel }}
          </button>
        </div>
      </section>

      <footer class="version-foot">Tiering-KV Console · v7.3.3</footer>
    </main>
  </div>
</template>

<style scoped>
.login {
  min-height: 100vh;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 32px 20px;
  background-color: var(--bg);
  background-image: radial-gradient(circle at 50% 0%, rgba(37, 99, 235, 0.045), transparent 58%);
  color: var(--text-1);
}

.login-stage {
  width: 100%;
  max-width: 424px;
  display: flex;
  flex-direction: column;
  align-items: center;
}

.auth-card {
  width: 100%;
  padding: 36px 34px 30px;
  background: var(--surface);
  border: 1px solid var(--line-card);
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-raised);
}

.brand-head {
  display: flex;
  flex-direction: column;
  align-items: center;
  text-align: center;
  margin-bottom: 28px;
}

.mark-box {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 44px;
  height: 44px;
  border-radius: 12px;
  background: var(--accent);
  color: var(--text-inverse);
  box-shadow: 0 4px 12px rgba(37, 99, 235, 0.24);
  margin-bottom: 14px;
}

.mark {
  width: 24px;
  height: 24px;
}

.brand-title {
  margin: 0;
  font-size: 22px;
  font-weight: 700;
  letter-spacing: -0.02em;
  color: var(--text);
}

.brand-sub {
  margin: 6px 0 0;
  font-size: var(--text-sm);
  color: var(--text-2);
}

.oidc-alert {
  margin-bottom: 18px;
}

.submit {
  width: 100%;
  margin-top: 4px;
  height: 42px;
  font-weight: 600;
}

.sso-section {
  margin-top: 18px;
}

.sso-divider {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 16px;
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

.sso-btn {
  width: 100%;
  height: 42px;
  font-weight: 500;
}

.card-foot {
  margin-top: 22px;
  padding-top: 16px;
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
  padding: 4px 10px;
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

.version-foot {
  margin-top: 20px;
  font-size: var(--text-xs);
  color: var(--text-3);
}

:deep(.el-form-item) {
  margin-bottom: 18px;
}

:deep(.el-form-item__label) {
  padding-bottom: 6px;
  font-size: var(--text-sm);
  font-weight: 500;
  color: var(--text-1);
}

:deep(.el-form-item.is-required:not(.is-no-asterisk) > .el-form-item__label::before) {
  content: '';
  margin: 0;
}

:deep(.el-input__wrapper) {
  height: 42px;
  border-radius: 10px;
}
</style>
