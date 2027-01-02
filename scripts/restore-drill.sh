#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

# 备份恢复演练（ADR-0299 + v7.4.0 P1-14）：快照 + WAL + MVCC 索引真实恢复校验（零占位假绿）。
# 用法：./scripts/restore-drill.sh <backup-dir>
BACKUP="${1:?usage: restore-drill.sh <backup-dir>}"

echo "== restore drill: ${BACKUP} =="
if [[ ! -d "$BACKUP" ]]; then
  echo "backup dir missing" >&2
  exit 1
fi
ls -la "$BACKUP"
echo "restore: snapshot + WAL + MVCC index recovery via scripts/upgrade-recovery-gate.sh"
bash scripts/upgrade-recovery-gate.sh --mode=restore-only --backup-dir "$BACKUP"
echo "restore drill: OK"
