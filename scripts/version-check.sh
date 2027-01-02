#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

# 版本一致性校验（ADR-0262 + ADR-0381 + v7.4.0 P0-02）：
# 1. pom revision 必须与文档、控制面、前端、Helm Chart、Operator/K8s 清单及 CI 脚本精确一致（固定字符串 grep -Fq）；
# 2. 对易发生子串假通过的载体执行结构化精确校验（PROJECT_STATE 当前版本行、Chart.yaml 双字段、values.yaml 全部 4 处 tag、mvp1.md shaded JAR）；
# 3. 传入 --expect-tag <vX.Y.Z>、EXPECTED_RELEASE_TAG 或在 GitHub tag 触发下强制校验 tag == v<pom revision>。
EXPECT_TAG="${EXPECTED_RELEASE_TAG:-}"
while [[ $# -gt 0 ]]; do
  case "$1" in
    --expect-tag)
      if [[ $# -lt 2 || -z "${2:-}" ]]; then
        echo "version-check: --expect-tag requires a value" >&2
        exit 1
      fi
      EXPECT_TAG="$2"
      shift 2
      ;;
    --expect-tag=*)
      EXPECT_TAG="${1#--expect-tag=}"
      shift
      ;;
    *)
      echo "version-check: unknown argument: $1" >&2
      exit 1
      ;;
  esac
done

if [[ -z "${EXPECT_TAG}" && "${GITHUB_REF_TYPE:-}" == "tag" && -n "${GITHUB_REF_NAME:-}" ]]; then
  EXPECT_TAG="${GITHUB_REF_NAME}"
fi

REVISION=$(sed -n 's/.*<revision>\(.*\)<\/revision>.*/\1/p' pom.xml \
  | head -n 1)
if [[ -z "$REVISION" ]]; then
  echo "version-check: cannot find <revision> in pom.xml" >&2
  exit 1
fi
MAJOR_MINOR_PATCH="${REVISION%%-*}"

if [[ -n "${EXPECT_TAG}" ]]; then
  if [[ "${EXPECT_TAG}" != "v${REVISION}" ]]; then
    echo "version-check: release tag mismatch (expected v${REVISION}, got ${EXPECT_TAG})" >&2
    exit 1
  fi
fi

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

# 结构化精确校验：杜绝历史段落/未来规划子串或部分 tag 遗漏导致的假通过（P0-02）
if ! grep -E '^\|\s*\*\*当前正式版本\*\*' PROJECT_STATE.md | grep -Fq "v${MAJOR_MINOR_PATCH}"; then
  echo "version-check: PROJECT_STATE.md current release row missing v${MAJOR_MINOR_PATCH}" >&2
  exit 1
fi

if ! grep -Eq "^version:[[:space:]]*${MAJOR_MINOR_PATCH}[[:space:]]*$" deploy/helm/tiering-kv/Chart.yaml; then
  echo "version-check: deploy/helm/tiering-kv/Chart.yaml version != ${MAJOR_MINOR_PATCH}" >&2
  exit 1
fi
if ! grep -Eq "^appVersion:[[:space:]]*\"${MAJOR_MINOR_PATCH}\"[[:space:]]*$" deploy/helm/tiering-kv/Chart.yaml; then
  echo "version-check: deploy/helm/tiering-kv/Chart.yaml appVersion != \"${MAJOR_MINOR_PATCH}\"" >&2
  exit 1
fi

TOTAL_VALUE_TAGS=$(grep -Ec '^[[:space:]]+tag:[[:space:]]+v[0-9]+\.[0-9]+\.[0-9]+' deploy/helm/tiering-kv/values.yaml || true)
MATCHING_VALUE_TAGS=$(grep -Ec "^[[:space:]]+tag:[[:space:]]+v${MAJOR_MINOR_PATCH}[[:space:]]*$" deploy/helm/tiering-kv/values.yaml || true)
if [[ "${TOTAL_VALUE_TAGS}" -lt 4 || "${MATCHING_VALUE_TAGS}" -ne "${TOTAL_VALUE_TAGS}" ]]; then
  echo "version-check: deploy/helm/tiering-kv/values.yaml image tags mismatch (${MATCHING_VALUE_TAGS}/${TOTAL_VALUE_TAGS} match v${MAJOR_MINOR_PATCH})" >&2
  exit 1
fi

if ! grep -Fq "SOURCE_VERSION = \"${MAJOR_MINOR_PATCH}\"" tiering-server/src/main/java/io/tieringkv/ServerVersion.java; then
  echo "version-check: ServerVersion.java SOURCE_VERSION != ${MAJOR_MINOR_PATCH}" >&2
  exit 1
fi

if ! grep -Fq "<version>${MAJOR_MINOR_PATCH}</version>" console-server/pom.xml; then
  echo "version-check: console-server/pom.xml missing <version>${MAJOR_MINOR_PATCH}</version>" >&2
  exit 1
fi

if [[ -f "docs/agent-memory/mvp1.md" ]]; then
  if ! grep -Fq "tiering-agent-memory-${MAJOR_MINOR_PATCH}-shaded.jar" docs/agent-memory/mvp1.md; then
    echo "version-check: docs/agent-memory/mvp1.md missing tiering-agent-memory-${MAJOR_MINOR_PATCH}-shaded.jar" >&2
    exit 1
  fi
fi

echo "version-check: OK (${REVISION}, ${#VERSIONED_FILES[@]} files verified)"
