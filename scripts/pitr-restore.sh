#!/usr/bin/env bash
set -euo pipefail

# Offline isolated PITR restore CLI wrapper (Wave 4 K3-3, ADR-0378).
# S3 credentials MUST be provided via environment variables:
#   TIERING_ARCHIVE_S3_ACCESS_KEY
#   TIERING_ARCHIVE_S3_SECRET_KEY

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

if [[ -n "${TIERING_KV_JAR:-}" && -f "${TIERING_KV_JAR}" ]]; then
  JAR_PATH="${TIERING_KV_JAR}"
else
  # v6.5.1 P0-18：显式优先匹配带全部依赖的 tiering-server-*-shaded.jar，严禁误选薄包或 -tests.jar
  JAR_PATH="$(find "${REPO_ROOT}/tiering-server/target" -maxdepth 1 -name 'tiering-server-*-shaded.jar' ! -name '*-sources.jar' ! -name '*-javadoc.jar' ! -name '*-tests.jar' 2>/dev/null | sort -V | tail -n 1 || true)"
fi

if [[ -z "${JAR_PATH}" || ! -f "${JAR_PATH}" ]]; then
  echo "ERROR: tiering-server fat jar not found. Build first with 'mvn -pl tiering-server -am package -DskipTests' or set TIERING_KV_JAR." >&2
  exit 2
fi

exec java -cp "${JAR_PATH}" io.tieringkv.storage.pitr.PitrRestoreCli "$@"
