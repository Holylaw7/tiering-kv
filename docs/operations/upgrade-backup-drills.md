# Upgrade & Backup Drills

## 跨版本原地升级与恢复门禁（推荐正式入口，`v7.4.0` 起）

`scripts/upgrade-recovery-gate.sh` 在独立隔离目录（`GATE_ROOT`）执行 **G0–G6 双通道真实门禁**（`Lane A: Agent Memory Off`、`Lane B: Agent Memory On`），零占位、零凭据输出：

- **G0（exit 10）**：发布版本身份（`scripts/version-check.sh`、`scripts/module-sync-check.sh`、tag 强一致）与 shaded JAR / SPI 校验；
- **G1（exit 20）**：旧版本写入确定性混合数据集（UTF-8/二进制/Hash/List/Set/ZSet/TTL + 冷层落盘）与物理快照 `BGSAVE` / `SNAPSHOT.VERIFY`；
- **G2（exit 30）**：原地升级至目标版本并逐键 SHA-256 校验；
- **G3（exit 31）**：升级后续写、Lane B K1/Working/Episodic/`consolidate`/`/mcp` 及优雅与 `SIGKILL` 崩溃恢复；
- **G4（exit 40）**：隔离副本只读回滚旧版校验（含 `am:v1:*` 原始字节无损）并切回新版验证记忆恢复；
- **G5（exit 50）**：离线物理快照 / PITR 恢复到洁净目录并启动做全量数据校验；
- **G6（exit 60）**：单字节快照篡改拒绝、非回环 RESP 启用 Agent Memory 拒绝与基础 JAR 缺 provider Fail-Loud 拒绝。

> **重要**：启用 `tiering-agent-memory` 时，备份与灾备恢复请统一使用**物理快照 / PITR**（`BGSAVE` + `SNAPSHOT.VERIFY` + `scripts/pitr-restore.sh`）。

## 滚动升级演练

`OLD_SERVER_JAR=<old.jar> NEW_SERVER_JAR=<new.jar> ./scripts/upgrade-drill.sh <node-list-file>`：

1. 逐节点升级（旧 → 新版本，Fail-Closed，缺真实制品即非零退出）；
2. 追平等待（就绪探针与头扫描收敛归零）；
3. 数据奇偶校验（由 `scripts/upgrade-recovery-gate.sh` 执行逐键 SHA-256 数据校验与制品 `sha256sum` 对比）。

## 备份恢复演练

`./scripts/restore-drill.sh <backup-dir>`：

1. 快照恢复（委托 `scripts/upgrade-recovery-gate.sh --mode=restore-only` 调用真实 `PitrRestoreCli`）；
2. WAL 重放；
3. MVCC 索引重建；
4. 恢复后数据校验（启动洁净实例校验探针与可读性，失败严格 `exit 1`）。
