<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import type {
  K8sTargetCreateRequest,
  K8sTargetUpdateRequest,
  K8sTargetView
} from '@/api/types'

const props = defineProps<{
  modelValue: boolean
  editingTarget: K8sTargetView | null
  saving: boolean
}>()

const emit = defineEmits<{
  (e: 'update:modelValue', visible: boolean): void
  (e: 'create', payload: K8sTargetCreateRequest): void
  (e: 'update', targetKey: string, payload: K8sTargetUpdateRequest): void
}>()

const isEdit = computed(() => props.editingTarget !== null)

const form = ref({
  targetKey: '',
  displayName: '',
  region: '',
  environment: 'prod',
  apiServer: '',
  namespace: 'tiering-kv',
  bearerToken: '',
  caCertPem: '',
  clearCaCert: false,
  enabled: true
})

watch(
  () => [props.modelValue, props.editingTarget] as const,
  ([visible, target]) => {
    if (!visible) return
    if (target) {
      form.value = {
        targetKey: target.targetKey,
        displayName: target.displayName,
        region: target.region || '',
        environment: target.environment || 'prod',
        apiServer: target.apiServer,
        namespace: target.namespace || 'tiering-kv',
        bearerToken: '',
        caCertPem: '',
        clearCaCert: false,
        enabled: target.enabled
      }
    } else {
      form.value = {
        targetKey: '',
        displayName: '',
        region: '',
        environment: 'prod',
        apiServer: '',
        namespace: 'tiering-kv',
        bearerToken: '',
        caCertPem: '',
        clearCaCert: false,
        enabled: true
      }
    }
  },
  { immediate: true }
)

function submit() {
  const displayName = form.value.displayName.trim()
  const apiServer = form.value.apiServer.trim()
  const namespace = form.value.namespace.trim()
  if (!displayName || !apiServer || !namespace) {
    ElMessage.warning('请完整填写展示名称、API Server 地址与命名空间')
    return
  }

  if (isEdit.value && props.editingTarget) {
    emit('update', props.editingTarget.targetKey, {
      displayName,
      region: form.value.region.trim() || undefined,
      environment: form.value.environment.trim() || 'prod',
      apiServer,
      namespace,
      bearerToken: form.value.bearerToken.trim() || undefined,
      caCertPem: form.value.clearCaCert ? undefined : form.value.caCertPem.trim() || undefined,
      clearCaCert: form.value.clearCaCert || undefined,
      enabled: form.value.enabled
    })
    return
  }

  const targetKey = form.value.targetKey.trim().toLowerCase()
  const bearerToken = form.value.bearerToken.trim()
  if (!targetKey) {
    ElMessage.warning('请填写联邦目标唯一标识（如 cn-east-prod）')
    return
  }
  if (targetKey === 'default') {
    ElMessage.warning('targetKey "default" 为保留关键字，请使用其他标识')
    return
  }
  if (!bearerToken) {
    ElMessage.warning('新增目标时必须提供 ServiceAccount Bearer Token')
    return
  }

  emit('create', {
    targetKey,
    displayName,
    region: form.value.region.trim() || undefined,
    environment: form.value.environment.trim() || 'prod',
    apiServer,
    namespace,
    bearerToken,
    caCertPem: form.value.caCertPem.trim() || undefined,
    enabled: form.value.enabled
  })
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    :title="isEdit ? `编辑 K8s 联邦目标：${editingTarget?.targetKey}` : '接入 Kubernetes 联邦目标'"
    width="560px"
    append-to-body
    @update:model-value="emit('update:modelValue', $event)"
  >
    <el-alert
      type="info"
      show-icon
      :closable="false"
      class="security-tip"
      title="安全策略：强制 HTTPS（放行 RFC1918 VPC 私网，硬拦截云元数据与环回）；Bearer Token 经 AES-256-GCM 加密存储且永不回显。"
    />

    <el-form label-width="124px" @submit.prevent>
      <el-form-item label="目标标识 (Key)">
        <el-input
          v-model="form.targetKey"
          :disabled="isEdit"
          placeholder="例如 cn-east-prod（小写字母/数字/连字符）"
        />
      </el-form-item>
      <el-form-item label="展示名称">
        <el-input v-model="form.displayName" placeholder="例如 华东生产集群" />
      </el-form-item>
      <el-form-item label="区域 / 环境">
        <div class="inline-row">
          <el-input v-model="form.region" placeholder="区域（如 cn-east-1）" />
          <el-select v-model="form.environment" class="env-select">
            <el-option label="prod" value="prod" />
            <el-option label="staging" value="staging" />
            <el-option label="dev" value="dev" />
          </el-select>
        </div>
      </el-form-item>
      <el-form-item label="API Server URL">
        <el-input
          v-model="form.apiServer"
          placeholder="https://10.96.0.1:443 或 https://k8s-east.example.com:6443"
        />
      </el-form-item>
      <el-form-item label="Namespace">
        <el-input v-model="form.namespace" placeholder="tiering-kv" />
      </el-form-item>
      <el-form-item label="Bearer Token">
        <el-input
          v-model="form.bearerToken"
          type="password"
          show-password
          :placeholder="isEdit ? '留空则保留现有加密凭据；填写则覆盖并刷新客户端缓存' : '粘贴 Kubernetes ServiceAccount Bearer Token'"
        />
      </el-form-item>
      <el-form-item label="自定义 CA PEM">
        <el-input
          v-model="form.caCertPem"
          type="textarea"
          :rows="3"
          :disabled="form.clearCaCert"
          :placeholder="isEdit ? '可选；留空保留原 CA 证书，填写新 PEM 将立即重建 TLS 信任上下文' : '可选；留空使用 JVM 默认信任库（适合公有云 CA）'"
        />
        <div v-if="isEdit && editingTarget?.hasCustomCa" class="ca-clear-row">
          <el-checkbox v-model="form.clearCaCert">清空自定义 CA，恢复系统默认信任库</el-checkbox>
        </div>
      </el-form-item>
      <el-form-item label="启用状态">
        <el-switch v-model="form.enabled" active-text="参与联邦聚合" inactive-text="已禁用" />
      </el-form-item>
    </el-form>

    <template #footer>
      <el-button @click="emit('update:modelValue', false)">取消</el-button>
      <el-button type="primary" :loading="saving" @click="submit">
        {{ isEdit ? '保存并刷新缓存' : '确认接入' }}
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.security-tip {
  margin-bottom: 14px;
}

.inline-row {
  display: flex;
  gap: 8px;
  width: 100%;
}

.env-select {
  width: 132px;
  flex-shrink: 0;
}

.ca-clear-row {
  margin-top: 6px;
}
</style>
