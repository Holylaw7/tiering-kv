#!/usr/bin/env bash
# Tiering-KV 分布式集群离线 PITR 恢复入口脚本（Wave 7B / ADR-0387）
# 凭据严禁命令行传递，请通过环境变量注入：
#   TIERING_CLUSTER_PITR_S3_ACCESS_KEY / TIERING_CLUSTER_PITR_S3_SECRET_KEY
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"

JAR_PATH="${TIERING_CLUSTER_JAR:-}"
if [ -z "${JAR_PATH}" ]; then
  if [ -f "/app/tiering-kv.jar" ]; then
    JAR_PATH="/app/tiering-kv.jar"
  elif [ -f "/app/app.jar" ]; then
    JAR_PATH="/app/app.jar"
  else
    JAR_PATH="$(find "${ROOT_DIR}/tiering-server/target" "${ROOT_DIR}/tiering-cluster/target" -maxdepth 1 \( -name 'tiering-kv-*.jar' -o -name 'tiering-cluster-*.jar' \) ! -name '*-sources.jar' ! -name '*-javadoc.jar' ! -name 'original-*.jar' 2>/dev/null | head -n 1 || true)"
  fi
fi

if [ -z "${JAR_PATH}" ] || [ ! -f "${JAR_PATH}" ]; then
  echo "ERROR: tiering-cluster executable JAR not found (set TIERING_CLUSTER_JAR or build tiering-cluster first)." >&2
  exit 1
fi

exec java -cp "${JAR_PATH}" io.tieringkv.runtime.ClusterPitrRestoreCli "$@"
