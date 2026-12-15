#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

# 版本一致性校验（ADR-0262 + ADR-0381）：pom revision 必须与文档、
# 控制面、前端、Helm Chart、Operator/K8s 清单及 CI 脚本精确一致（固定字符串 grep -Fq）。
REVISION=$(sed -n 's/.*<revision>\(.*\)<\/revision>.*/\1/p' pom.xml \
  | head -n 1)
if [[ -z "$REVISION" ]]; then
  echo "version-check: cannot find <revision> in pom.xml" >&2
  exit 1
fi
MAJOR_MINOR_PATCH="${REVISION%%-*}"

RELEASE_NOTES="docs/release/v${MAJOR_MINOR_PATCH}-release-notes.md"

# 历史归档：v3.7.0 GA 的发布说明必须保留（frozen release gate，见
# ReleaseV37GATest）。这里只校验存在性，不参与当前版本号比对。
LEGACY_GA_NOTES="docs/release/v3.7.0-ga-release-notes.md"
if [[ ! -f "${LEGACY_GA_NOTES}" ]]; then
  echo "version-check: ${LEGACY_GA_NOTES} missing" >&2
  exit 1
fi

VERSIONED_FILES=(
  "PROJECT_STATE.md"
  "CHANGELOG.md"
  "README.md"
  "ROADMAP.md"
  "${RELEASE_NOTES}"
  "console-server/pom.xml"
  "tiering-server/src/main/java/io/tieringkv/ServerVersion.java"
  "console-web/src/layouts/DefaultLayout.vue"
  "console-web/src/views/LoginView.vue"
  "deploy/helm/tiering-kv/Chart.yaml"
  "deploy/helm/tiering-kv/values.yaml"
  "deploy/operator/deployment.yaml"
  "deploy/operator/kind-cluster-sample.yaml"
  "deploy/operator/sample.yaml"
  "deploy/kubernetes/tiering-kv/Gateway.yaml"
  "deploy/kubernetes/tiering-kv/StatefulSet.yaml"
  "scripts/kind-e2e.sh"
  ".github/workflows/transaction-e2e.yml"
)

for file in "${VERSIONED_FILES[@]}"; do
  if [[ ! -f "${file}" ]]; then
    echo "version-check: ${file} not found" >&2
    exit 1
  fi
  if ! grep -Fq "${MAJOR_MINOR_PATCH}" "${file}"; then
    echo "version-check: ${file} missing ${MAJOR_MINOR_PATCH}" >&2
    exit 1
  fi
done

echo "version-check: OK (${REVISION}, ${#VERSIONED_FILES[@]} files verified)"
