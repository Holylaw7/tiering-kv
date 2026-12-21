#!/usr/bin/env bash
set -euo pipefail

# Tiering-KV official POSIX launcher (Stage 3 / ADR-0405)
# Automatically exports MALLOC_ARENA_MAX=2 and selects G1GC compact vs ZGC flags
# according to --profile=<standard|compact|performance> or TIERING_PROFILE.

export MALLOC_ARENA_MAX="${MALLOC_ARENA_MAX:-2}"

PROFILE="${TIERING_PROFILE:-standard}"
prev=""
for arg in "$@"; do
  if [[ "$prev" == "--profile" ]]; then
    PROFILE="$arg"
    prev=""
  elif [[ "$arg" == "--profile" ]]; then
    prev="--profile"
  elif [[ "$arg" == --profile=* ]]; then
    PROFILE="${arg#--profile=}"
    prev=""
  else
    prev=""
  fi
done

if [[ -z "${JAVA_OPTS:-}" ]]; then
  case "${PROFILE,,}" in
    compact|low-memory|low_memory)
      JAVA_OPTS="-XX:+UseG1GC -Xms128m -Xmx512m -XX:MaxGCPauseMillis=20 -XX:MinHeapFreeRatio=15 -XX:MaxHeapFreeRatio=30 -Djdk.nio.maxCachedBufferSize=262144 -Dio.netty.allocator.type=pooled -Dio.netty.leakDetection.level=disabled --enable-native-access=ALL-UNNAMED --sun-misc-unsafe-memory-access=allow"
      ;;
    performance|perf)
      JAVA_OPTS="-XX:+UseZGC -Xms512m -Xmx2g -XX:+ZUncommit -XX:ZUncommitDelay=30 -Djdk.nio.maxCachedBufferSize=262144 -Dio.netty.allocator.type=pooled -Dio.netty.leakDetection.level=disabled --enable-native-access=ALL-UNNAMED --sun-misc-unsafe-memory-access=allow"
      ;;
    standard|default)
      JAVA_OPTS="-XX:+UseZGC -Xms256m -Xmx1g -XX:+ZUncommit -XX:ZUncommitDelay=30 -Djdk.nio.maxCachedBufferSize=262144 -Dio.netty.allocator.type=pooled -Dio.netty.leakDetection.level=disabled --enable-native-access=ALL-UNNAMED --sun-misc-unsafe-memory-access=allow"
      ;;
    *)
      echo "ERROR: unsupported --profile '$PROFILE' (expected standard | compact | performance)" >&2
      exit 2
      ;;
  esac
fi

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

JAR_PATH="${TIERING_KV_JAR:-}"
if [[ -z "$JAR_PATH" ]]; then
  for candidate in \
    "${REPO_ROOT}"/tiering-server/target/tiering-server-*-shaded.jar \
    "${REPO_ROOT}"/tiering-cluster/target/tiering-cluster-*-shaded.jar \
    /app/tiering-kv.jar; do
    if [[ -f "$candidate" ]]; then
      JAR_PATH="$candidate"
      break
    fi
  done
fi

if [[ -z "$JAR_PATH" || ! -f "$JAR_PATH" ]]; then
  echo "ERROR: Tiering-KV shaded JAR not found; build with 'mvn -pl tiering-server -am -DskipTests package' or set TIERING_KV_JAR" >&2
  exit 1
fi

# shellcheck disable=SC2086
exec java $JAVA_OPTS -cp "$JAR_PATH" io.tieringkv.Main "$@"
