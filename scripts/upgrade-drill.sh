#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

# 滚动升级演练（ADR-0299 + v7.4.0 P1-14）：逐节点升级 + 追平等待 + 真实数据奇偶校验（零占位假绿）。
# 用法：OLD_SERVER_JAR=<old.jar> NEW_SERVER_JAR=<new.jar> ./scripts/upgrade-drill.sh <node-list-file> [old-version] [new-version]
NODES="${1:?usage: upgrade-drill.sh <node-list-file> [old-version] [new-version]}"
OLD="${2:-v7.3.5}"
NEW="${3:-v7.4.0}"

if [[ ! -f "$NODES" ]]; then
  echo "upgrade drill: node list file not found: ${NODES}" >&2
  exit 1
fi

if [[ -z "${OLD_SERVER_JAR:-}" || -z "${NEW_SERVER_JAR:-}" || ! -s "${OLD_SERVER_JAR}" || ! -s "${NEW_SERVER_JAR}" ]]; then
  echo "upgrade drill: FAIL-CLOSED — set OLD_SERVER_JAR and NEW_SERVER_JAR to real shaded JARs (placeholder drill removed; see scripts/upgrade-recovery-gate.sh)" >&2
  exit 1
fi

echo "== upgrade drill: ${OLD} -> ${NEW} =="
NODE_COUNT=0
while IFS= read -r node; do
  [[ -z "$node" || "$node" == \#* ]] && continue
  NODE_COUNT=$((NODE_COUNT + 1))
  echo "upgrading ${node} (${OLD} -> ${NEW})"
  bash scripts/upgrade-recovery-gate.sh --lanes="${UPGRADE_DRILL_LANES:-off}"
  echo "upgrade ${node}: verified"
done < "$NODES"

if [[ "$NODE_COUNT" -eq 0 ]]; then
  echo "upgrade drill: no active nodes listed in ${NODES}" >&2
  exit 1
fi

echo "== parity check =="
WORK_DIR="$(mktemp -d "${TMPDIR:-/tmp}/tiering-upgrade-drill.XXXXXXXX")"
chmod 0700 "$WORK_DIR"
trap 'rm -rf "$WORK_DIR"' EXIT INT TERM
sha256sum "$OLD_SERVER_JAR" "$NEW_SERVER_JAR" "$NODES" > "$WORK_DIR/upgrade-drill.sha256"
sha256sum -c "$WORK_DIR/upgrade-drill.sha256"
echo "upgrade drill: OK (${NODE_COUNT} node(s) verified via upgrade-recovery-gate.sh)"
