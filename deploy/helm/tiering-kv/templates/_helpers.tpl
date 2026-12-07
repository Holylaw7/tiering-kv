{{/*
Expand the name of the chart.
*/}}
{{- define "tiering-kv.name" -}}
{{- default .Chart.Name .Values.nameOverride | trunc 63 | trimSuffix "-" }}
{{- end }}

{{/*
Create a default fully qualified app name.
*/}}
{{- define "tiering-kv.fullname" -}}
{{- if .Values.fullnameOverride }}
{{- .Values.fullnameOverride | trunc 63 | trimSuffix "-" }}
{{- else }}
{{- $name := default .Chart.Name .Values.nameOverride }}
{{- if contains $name .Release.Name }}
{{- .Release.Name | trunc 63 | trimSuffix "-" }}
{{- else }}
{{- printf "%s-%s" .Release.Name $name | trunc 63 | trimSuffix "-" }}
{{- end }}
{{- end }}
{{- end }}

{{/*
Create chart name and version as used by the chart label.
*/}}
{{- define "tiering-kv.chart" -}}
{{- printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" | trunc 63 | trimSuffix "-" }}
{{- end }}

{{/*
Common labels.
*/}}
{{- define "tiering-kv.labels" -}}
helm.sh/chart: {{ include "tiering-kv.chart" . }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
app.kubernetes.io/part-of: {{ include "tiering-kv.name" . }}
{{- if .Chart.AppVersion }}
app.kubernetes.io/version: {{ .Chart.AppVersion | quote }}
{{- end }}
{{- end }}

{{/*
Component selector labels.
*/}}
{{- define "tiering-kv.selectorLabels" -}}
app.kubernetes.io/name: {{ include "tiering-kv.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end }}

{{/*
Console secret name.
*/}}
{{- define "tiering-kv.consoleSecretName" -}}
{{- if .Values.consoleServer.security.existingSecret }}
{{- .Values.consoleServer.security.existingSecret }}
{{- else }}
{{- printf "%s-console-secret" (include "tiering-kv.fullname" .) }}
{{- end }}
{{- end }}

{{/*
Effective login attempt store: automatically switches to db for HA multi-replica deployments.
*/}}
{{- define "tiering-kv.loginAttemptStore" -}}
{{- if .Values.consoleServer.security.loginAttemptStore }}
{{- .Values.consoleServer.security.loginAttemptStore }}
{{- else if ge (int .Values.consoleServer.replicaCount) 2 }}
{{- "db" }}
{{- else }}
{{- "memory" }}
{{- end }}
{{- end }}

{{/*
Default data-plane bootstrap instance address for console-server.
*/}}
{{- define "tiering-kv.bootstrapInstance" -}}
{{- if .Values.consoleServer.bootstrapInstance }}
{{- .Values.consoleServer.bootstrapInstance }}
{{- else if eq .Values.tieringKv.mode "cluster" }}
{{- printf "cluster-gateway@%s-gateway:%d" (include "tiering-kv.fullname" .) (int .Values.tieringKv.ports.resp) }}
{{- else }}
{{- printf "local-6379@%s-core:%d" (include "tiering-kv.fullname" .) (int .Values.tieringKv.ports.resp) }}
{{- end }}
{{- end }}

{{/*
Effective console MySQL JDBC URL with configurable sslMode and rewriteBatchedStatements=true.
*/}}
{{- define "tiering-kv.consoleDbUrl" -}}
{{- $url := .Values.consoleServer.database.url -}}
{{- if not (or (contains "sslMode=" $url) (contains "useSSL=" $url)) -}}
{{- $sep := "?" -}}
{{- if contains "?" $url -}}{{- $sep = "&" -}}{{- end -}}
{{- $url = printf "%s%ssslMode=%s" $url $sep (default "PREFERRED" .Values.consoleServer.database.sslMode) -}}
{{- end -}}
{{- if not (contains "rewriteBatchedStatements=" $url) -}}
{{- $sep := "?" -}}
{{- if contains "?" $url -}}{{- $sep = "&" -}}{{- end -}}
{{- $url = printf "%s%srewriteBatchedStatements=true" $url $sep -}}
{{- end -}}
{{- $url -}}
{{- end }}

{{/*
Effective data-plane JAVA_OPTS with first-class tieringKv.transport (-Dtieringkv.transport=...).
*/}}
{{- define "tiering-kv.tieringKvJavaOpts" -}}
{{- $opts := trim (default "" .Values.tieringKv.javaOpts) -}}
{{- $transport := trim (default "auto" .Values.tieringKv.transport) -}}
{{- if and $transport (not (contains "-Dtieringkv.transport=" $opts)) -}}
{{- printf "%s -Dtieringkv.transport=%s" $opts $transport | trim -}}
{{- else -}}
{{- $opts -}}
{{- end -}}
{{- end }}

{{/*
Data-plane S3 WAL/Snapshot archive credentials Secret name.
*/}}
{{- define "tiering-kv.archiveSecretName" -}}
{{- if .Values.tieringKv.config.wal.archive.s3.existingSecret -}}
{{- .Values.tieringKv.config.wal.archive.s3.existingSecret -}}
{{- else -}}
{{- printf "%s-archive-secret" (include "tiering-kv.fullname" .) -}}
{{- end -}}
{{- end }}

{{/*
Whether Helm should create a PersistentVolumeClaim for consoleServer local backups.
Strictly false when storageType=s3 (even if persistence.enabled remains default true) to avoid idle PVCs.
*/}}
{{- define "tiering-kv.consoleBackupPvcEnabled" -}}
{{- if and .Values.consoleServer.enabled (eq .Values.consoleServer.backup.storageType "local") .Values.consoleServer.backup.persistence.enabled (not .Values.consoleServer.backup.persistence.existingClaim) -}}
true
{{- end -}}
{{- end }}

{{/*
Whether console-server Deployment should mount a PVC (created or existingClaim) for backups.
*/}}
{{- define "tiering-kv.consoleBackupUsesPvc" -}}
{{- if and .Values.consoleServer.enabled (eq .Values.consoleServer.backup.storageType "local") (or .Values.consoleServer.backup.persistence.enabled (not (empty .Values.consoleServer.backup.persistence.existingClaim))) -}}
true
{{- end -}}
{{- end }}

{{/*
Fail-closed guard: HA multi-replica console-server cannot run local backup storage without a shared existingClaim.
*/}}
{{- define "tiering-kv.validateHaBackup" -}}
{{- if and .Values.consoleServer.enabled (ge (int .Values.consoleServer.replicaCount) 2) (eq .Values.consoleServer.backup.storageType "local") (empty .Values.consoleServer.backup.persistence.existingClaim) -}}
{{- fail "consoleServer.replicaCount >= 2 with backup.storageType=local is forbidden without a shared consoleServer.backup.persistence.existingClaim; configure consoleServer.backup.storageType=s3 (recommended) or provide a ReadWriteMany existingClaim" -}}
{{- end -}}
{{- end }}

{{/*
Data-plane RESP AUTH Secret name.
*/}}
{{- define "tiering-kv.authSecretName" -}}
{{- if .Values.tieringKv.auth.existingSecret -}}
{{- .Values.tieringKv.auth.existingSecret -}}
{{- else -}}
{{- printf "%s-auth-secret" (include "tiering-kv.fullname" .) -}}
{{- end -}}
{{- end }}

{{/*
Fail-closed guards for data-plane TLS and AUTH (ADR-0383):
1) tieringKv.tls.enabled=true requires tieringKv.tls.existingSecret (never auto-generate self-signed certs in templates);
2) tieringKv.tls.requireClientAuth=true requires non-empty tieringKv.tls.caKey;
3) tieringKv.auth.enabled=true requires either existingSecret or non-empty password.
*/}}
{{- define "tiering-kv.validateDataPlaneSecurity" -}}
{{- if .Values.tieringKv.enabled -}}
{{- if and .Values.tieringKv.tls.enabled (empty .Values.tieringKv.tls.existingSecret) -}}
{{- fail "tieringKv.tls.enabled=true requires tieringKv.tls.existingSecret (do not auto-generate self-signed certs in Helm templates)" -}}
{{- end -}}
{{- if and .Values.tieringKv.tls.enabled .Values.tieringKv.tls.requireClientAuth (empty .Values.tieringKv.tls.caKey) -}}
{{- fail "tieringKv.tls.requireClientAuth=true requires non-empty tieringKv.tls.caKey" -}}
{{- end -}}
{{- if and .Values.tieringKv.auth.enabled (empty .Values.tieringKv.auth.existingSecret) (empty .Values.tieringKv.auth.password) -}}
{{- fail "tieringKv.auth.enabled=true requires either tieringKv.auth.existingSecret or a non-empty tieringKv.auth.password" -}}
{{- end -}}
{{- end -}}
{{- end }}

{{/*
Authoritative single-node TSO endpoint for mode=cluster (ADR-0386 / ADR-0388).
Defaults to <fullname>-meta-0.<fullname>-meta so multi-replica metadata StatefulSets never split-brain TSO allocation.
*/}}
{{- define "tiering-kv.clusterTsoNode" -}}
{{- if .Values.tieringKv.cluster.tsoNode -}}
{{- .Values.tieringKv.cluster.tsoNode -}}
{{- else -}}
{{- $full := include "tiering-kv.fullname" . -}}
{{- printf "%s-meta-0.%s-meta" $full $full -}}
{{- end -}}
{{- end }}

{{/*
Cluster PITR logical clusterId (defaults to release fullname).
*/}}
{{- define "tiering-kv.clusterPitrClusterId" -}}
{{- if .Values.tieringKv.cluster.pitr.clusterId -}}
{{- .Values.tieringKv.cluster.pitr.clusterId -}}
{{- else -}}
{{- include "tiering-kv.fullname" . -}}
{{- end -}}
{{- end }}

{{/*
Cluster PITR S3 credentials Secret name.
*/}}
{{- define "tiering-kv.clusterPitrSecretName" -}}
{{- if .Values.tieringKv.cluster.pitr.s3.existingSecret -}}
{{- .Values.tieringKv.cluster.pitr.s3.existingSecret -}}
{{- else -}}
{{- printf "%s-cluster-pitr-secret" (include "tiering-kv.fullname" .) -}}
{{- end -}}
{{- end }}

{{/*
Fail-closed guards for distributed mode=cluster PITR (Wave 7C / ADR-0388):
1) backend=s3 requires endpoint, bucket, and either existingSecret or both accessKey and secretKey;
2) backend=local requires localDir;
3) any other backend fails template rendering.
*/}}
{{- define "tiering-kv.validateClusterPitr" -}}
{{- if and .Values.tieringKv.enabled (eq .Values.tieringKv.mode "cluster") .Values.tieringKv.cluster.pitr.enabled -}}
{{- $pitr := .Values.tieringKv.cluster.pitr -}}
{{- if eq $pitr.backend "s3" -}}
{{- if empty $pitr.s3.endpoint -}}
{{- fail "tieringKv.cluster.pitr.enabled=true with backend=s3 requires non-empty tieringKv.cluster.pitr.s3.endpoint" -}}
{{- end -}}
{{- if empty $pitr.s3.bucket -}}
{{- fail "tieringKv.cluster.pitr.enabled=true with backend=s3 requires non-empty tieringKv.cluster.pitr.s3.bucket" -}}
{{- end -}}
{{- if and (empty $pitr.s3.existingSecret) (or (empty $pitr.s3.accessKey) (empty $pitr.s3.secretKey)) -}}
{{- fail "tieringKv.cluster.pitr.enabled=true with backend=s3 requires either tieringKv.cluster.pitr.s3.existingSecret or both accessKey and secretKey" -}}
{{- end -}}
{{- else if eq $pitr.backend "local" -}}
{{- if empty $pitr.localDir -}}
{{- fail "tieringKv.cluster.pitr.enabled=true with backend=local requires non-empty tieringKv.cluster.pitr.localDir" -}}
{{- end -}}
{{- else -}}
{{- fail (printf "unsupported tieringKv.cluster.pitr.backend: %s (expected s3 or local)" $pitr.backend) -}}
{{- end -}}
{{- end -}}
{{- end }}

{{/*
Shared cluster PITR environment variables injected into meta, storage and gateway containers.
*/}}
{{- define "tiering-kv.clusterPitrEnv" -}}
- name: TIERING_CLUSTER_PITR_ENABLED
  value: "true"
- name: TIERING_CLUSTER_ID
  value: {{ include "tiering-kv.clusterPitrClusterId" . | quote }}
- name: TIERING_CLUSTER_PITR_BACKEND
  value: {{ .Values.tieringKv.cluster.pitr.backend | quote }}
- name: TIERING_CLUSTER_PITR_TIMEOUT_SECONDS
  value: {{ .Values.tieringKv.cluster.pitr.timeoutSeconds | int64 | quote }}
{{- if eq .Values.tieringKv.cluster.pitr.backend "local" }}
- name: TIERING_CLUSTER_PITR_LOCAL_DIR
  value: {{ .Values.tieringKv.cluster.pitr.localDir | quote }}
{{- else if eq .Values.tieringKv.cluster.pitr.backend "s3" }}
- name: TIERING_CLUSTER_PITR_S3_ENDPOINT
  value: {{ .Values.tieringKv.cluster.pitr.s3.endpoint | quote }}
- name: TIERING_CLUSTER_PITR_S3_REGION
  value: {{ .Values.tieringKv.cluster.pitr.s3.region | quote }}
- name: TIERING_CLUSTER_PITR_S3_BUCKET
  value: {{ .Values.tieringKv.cluster.pitr.s3.bucket | quote }}
- name: TIERING_CLUSTER_PITR_S3_PREFIX
  value: {{ .Values.tieringKv.cluster.pitr.s3.prefix | quote }}
- name: TIERING_CLUSTER_PITR_S3_PATH_STYLE
  value: {{ .Values.tieringKv.cluster.pitr.s3.pathStyle | quote }}
- name: TIERING_CLUSTER_PITR_S3_AUTO_CREATE_BUCKET
  value: {{ .Values.tieringKv.cluster.pitr.s3.autoCreateBucket | quote }}
- name: TIERING_CLUSTER_PITR_S3_ACCESS_KEY
  valueFrom:
    secretKeyRef:
      name: {{ include "tiering-kv.clusterPitrSecretName" . }}
      key: access-key
- name: TIERING_CLUSTER_PITR_S3_SECRET_KEY
  valueFrom:
    secretKeyRef:
      name: {{ include "tiering-kv.clusterPitrSecretName" . }}
      key: secret-key
{{- end }}
{{- end }}

{{/*
Console OIDC client secret name (Wave 8C / ADR-0391).
*/}}
{{- define "tiering-kv.consoleOidcSecretName" -}}
{{- if .Values.consoleServer.oidc.existingSecret -}}
{{- .Values.consoleServer.oidc.existingSecret -}}
{{- else -}}
{{- printf "%s-console-oidc-secret" (include "tiering-kv.fullname" .) -}}
{{- end -}}
{{- end }}

{{/*
Fail-closed guards for Console OIDC/OAuth2 PKCE SSO (Wave 8C / ADR-0391):
1) Disabling both OIDC and local password login is forbidden (prevents total lockout);
2) oidc.enabled=true requires non-empty issuerUri, clientId, redirectUri, and either existingSecret or clientSecret;
3) unmappedRolePolicy must be DENY or VIEWER (never ADMIN/OPS);
4) unmappedRolePolicy=DENY requires at least one of adminGroups/opsGroups/viewerGroups.
*/}}
{{- define "tiering-kv.validateConsoleOidc" -}}
{{- if .Values.consoleServer.enabled -}}
{{- $oidc := .Values.consoleServer.oidc -}}
{{- if and (not $oidc.enabled) (not $oidc.localLoginEnabled) -}}
{{- fail "consoleServer.oidc.localLoginEnabled=false is forbidden when consoleServer.oidc.enabled=false (would lock out all console users)" -}}
{{- end -}}
{{- if $oidc.enabled -}}
{{- if empty $oidc.issuerUri -}}
{{- fail "consoleServer.oidc.enabled=true requires non-empty consoleServer.oidc.issuerUri" -}}
{{- end -}}
{{- if empty $oidc.clientId -}}
{{- fail "consoleServer.oidc.enabled=true requires non-empty consoleServer.oidc.clientId" -}}
{{- end -}}
{{- if empty $oidc.redirectUri -}}
{{- fail "consoleServer.oidc.enabled=true requires non-empty consoleServer.oidc.redirectUri" -}}
{{- end -}}
{{- if and (empty $oidc.existingSecret) (empty $oidc.clientSecret) -}}
{{- fail "consoleServer.oidc.enabled=true requires either consoleServer.oidc.existingSecret or a non-empty consoleServer.oidc.clientSecret" -}}
{{- end -}}
{{- $policy := upper (trim (default "DENY" $oidc.unmappedRolePolicy)) -}}
{{- if and (ne $policy "DENY") (ne $policy "VIEWER") -}}
{{- fail (printf "consoleServer.oidc.unmappedRolePolicy must be DENY or VIEWER (got %q; never auto-grant ADMIN/OPS)" $oidc.unmappedRolePolicy) -}}
{{- end -}}
{{- if and (eq $policy "DENY") (empty $oidc.adminGroups) (empty $oidc.opsGroups) (empty $oidc.viewerGroups) -}}
{{- fail "consoleServer.oidc.unmappedRolePolicy=DENY requires at least one of adminGroups, opsGroups, or viewerGroups" -}}
{{- end -}}
{{- end -}}
{{- end -}}
{{- end }}
