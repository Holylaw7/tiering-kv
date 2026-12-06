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
