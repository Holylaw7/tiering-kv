# ADR-0378：Wave 4 K3-3 — S3 零依赖双后端归档、离线 PITR CLI 与控制台向导

- **状态**：Accepted（2026-12-01）
- **关联分支**：`feat/w4-k3-s3-pitr-console`
- **前置基线**：
  - [ADR-0376](ADR-0376-consistent-physical-snapshot.md)（Wave 4 K3-1 真一致物理快照）
  - [ADR-0377](ADR-0377-wal-continuous-archive-and-pitr.md)（Wave 4 K3-2 不可变 WAL 连续归档与内核 PITR 回放引擎）

---

## 1. 背景与目标

Wave 4 K3-1 与 K3-2 已在本地存储内核与本地盘归档上打通「真一致物理快照 → 不可变已封口 WAL 归档 → 隔离目录 PITR 两阶段回放」全链路。但面向生产级异地容灾与可操作运维，仍缺少最后三块收口拼图：

1. **异地对象存储闭环**：将 WAL 与基线物理快照（`snap-*`）同时归档至兼容 S3 协议的对象存储（RustFS / MinIO / AWS S3），在宿主机磁盘全损时仍可仅凭对象存储凭据完成完整 PITR；
2. **安全隔离的运维与恢复入口**：提供数据面 `@admin` 只读观测/Dry-Run 预演命令（`SNAPSHOT.VERIFY` / `PITR.WINDOW` / `PITR.PLAN`）与离线独立 CLI（`PitrRestoreCli`），严禁在运行中实例上原地覆写数据目录；
3. **控制面可观测与审批审计闭环**：通过 Flyway `V14` 持久化 `ADMIN` 二次确认审批计划、同步 OpenAPI/TS 契约，并在 Web 控制台 `BackupsView.vue` 提供可恢复窗口展示、只读 Dry-Run 预演与脱敏离线 CLI 命令生成。

---

## 2. 关键架构决策

### 2.1 `S3ArchiveStore`：纯 JDK 21 `HttpClient` + AWS SigV4（零新增依赖）

不在 `tiering-storage` 中引入 `software.amazon.awssdk:s3`（~40 MB 传递依赖与额外 Trivy CVE 暴露面），直接基于 JDK 21 标准库 `java.net.http.HttpClient` + `Mac(HmacSHA256)` + 禁用 XXE 的 DOM XML 解析实现 `io.tieringkv.storage.archive.S3ArchiveStore implements ArchiveStore`：

- **Path-Style 默认兼容**：`pathStyle = true`（直接适配 RustFS / MinIO / `docker-compose-s3-e2e`），同时支持 `pathStyle = false`（虚拟主机样式 AWS S3）；
- **流式大对象上传（杜绝 OOM）**：在 `ArchiveStore` 扩展默认方法 `putFile(String key, Path file, String expectedSha256)` 与 `putFileSlice(String key, Path file, long length, String expectedSha256)`；`S3ArchiveStore` 对文件直走 `BodyPublishers.ofFile`（或受控流式发布器 + 精确 `Content-Length`），直接复用已知 SHA-256 填充 `x-amz-content-sha256`（大文件绝不整文件读入 `byte[]`），且 `ofFile` 天然支持 429/5xx 指数退避安全重试；
- **跨 S3 后端 Put-Once 语义**：采用「`HEAD` 预检 + `PUT`（携带 `x-amz-content-sha256` 与 `x-amz-meta-tkv-sha256`，兼容 `412 Precondition Failed` / `409 Conflict` 复查）」——同内容幂等返回，异内容抛 `ArchiveConflictException`；
- **密钥隔离红线**：`accessKey` / `secretKey` 支持经环境变量 `TIERING_ARCHIVE_S3_ACCESS_KEY` / `TIERING_ARCHIVE_S3_SECRET_KEY` 注入，绝不落日志、`INFO persistence`、错误消息、恢复报告或控制台生成的 CLI 字符串。

### 2.2 `SnapshotArchiver`：基线快照默认自动入归档（提交哨兵 + 失败隔离）

当 `wal.archive.enabled=true` 时，默认开启 `wal.archive.archive-snapshots: true`（支持显式设为 `false` 关闭）：

```text
<archivePrefix>/
├── wal/
│   └── shard-XX/000001.log + 000001.meta.json
└── snapshots/
    └── snap-<epochMs>-<seq>/
        ├── checkpoint.bin
        ├── META                       # shardCount > 1
        ├── cold/MANIFEST
        ├── cold/000001.sst ...
        ├── vector/<collection>.tvif
        └── snapshot-manifest.json     # 最后上传！作为该基线快照完整提交哨兵
```

- **提交哨兵顺序**：按 `snapshot-manifest.json` 中记录的文件清单逐一以 `putFile` 流式上传全部数据文件，**全部成功后再上传 `snapshot-manifest.json`**；任何中断都不会令 PITR 规划器选中半残远端快照；
- **失败隔离**：严格在本地 `snapshots/snap-*` 完成原子提交与 `LATEST` 更新之后触发归档；若 S3 短时抖动失败，**绝不回滚或删除本地有效快照**，记录失败计数与最近错误信息并在 `INFO persistence` 暴露（`snapshot_archive_enabled` / `snapshot_archive_count` / `snapshot_archive_failed_count` / `snapshot_archive_last_id` / `snapshot_archive_last_error`），且支持通过 `archivePendingSnapshots` 补传追平；
- **宿主机全毁可恢复**：扩展 `PitrRecoveryRequest.fromArchivedSnapshot(...)` 与 `PitrRecoveryCoordinator`，可纯从 `ArchiveStore` 拉取指定/最新已提交基线快照并经 `SnapshotVerifier` 验真后衔接 `WalArchiveChainValidator` 与两阶段回放。

### 2.3 操作安全边界：数据面只读 Dry-Run + 离线隔离 CLI + 控制面 `ADMIN` 二次确认

1. **数据面 `@admin` 只读 RESP 命令**（均归入 `AclPolicy.ADMIN_COMMANDS`，零磁盘写入）：
   - `SNAPSHOT.VERIFY [snapshotId]`：校验本地指定快照（缺省 `LATEST`）全文件 SHA-256/CRC32C 及归档状态；
   - `PITR.WINDOW`：返回脱敏归档后端类型与位置、可用快照列表（合并本地与远端归档）、最早基线时间、最新已归档时间戳与 `vectorScope`；
   - `PITR.PLAN <timestampMs|LATEST> [snapshotId]`：严格只读 Dry-Run，自动匹配最近合法基线快照、校验多片 WAL 链连续性与 SHA-256、估算跨越的 `CLEAR_ALL` 屏障与重放段数/字节数，返回完整 JSON 计划或精确 `gaps[]` 错误，绝不修改磁盘。
2. **离线独立恢复 CLI（`PitrRestoreCli` + `scripts/pitr-restore.sh`）**：
   - 支持 `--archive-type local|s3`、本地或远端 `--snapshot-id <id|LATEST>`、`--target-ts <epochMs|LATEST>`、`--target-dir <isolatedEmptyDir>`、`--dry-run`；
   - S3 凭据仅从环境变量读取；严格拒绝非空或与源/归档目录重叠的目标目录；退出码 `0`（成功）、`2`（参数错误）、`3`（校验/断链/隔离失败）。
3. **控制面与 Web 控制台（`console-server` + `console-web`）**：
   - Flyway 顺号迁移 **`V14__pitr_recovery_plans.sql`**（兼容 MySQL 8 与 H2 `MODE=MySQL`）；
   - `GET /api/v1/pitr/window`（老数据面未知命令时优雅降级 `supported=false`）、`POST /api/v1/pitr/verify-snapshot`（`ADMIN`/`OPS`）、`POST /api/v1/pitr/preview`（`ADMIN`/`OPS`，调用只读 `PITR.PLAN` 生成脱敏离线 CLI 命令）、`POST /api/v1/pitr/plans`（**仅 `ADMIN`**，校验实例名二次确认口令 + 绝对路径防穿越 + 后端二次重跑只读 `PITR.PLAN` 验真后写入 `V14` 审计台账）、`GET /api/v1/pitr/plans`；
   - `BackupsView.vue` 新增 `PitrRecoveryPanel.vue` 与 `PitrPlanDialog.vue`（Precision Light 令牌、`>=12px`、WCAG AA），支持时间点选择、只读 Dry-Run 预演、`ADMIN` 二次确认与脱敏离线 CLI 复制。

---

## 3. 验证策略

- **存储内核异地容灾证伪（`S3ArchiveAndPitrFalsificationTest`）**：内嵌纯 JDK `HttpServer` 实现 AWS SigV4 校验 + 分页 `ListObjectsV2` + `HEAD/PUT/GET/DELETE` 模拟 S3 服务端；全量归档基线快照与多片 WAL 至 S3 后**彻底删除全部本地数据与快照目录**，仅凭 S3 归档经 `PitrRestoreCli` 离线恢复到隔离目录并启动全新存储引擎核验数据 100% 精确一致；额外覆盖大文件流式上传、Put-Once 冲突、5xx/429 重试与未提交半残快照屏蔽。
- **数据面命令与 ACL 测试**：验证 `SNAPSHOT.VERIFY`、`PITR.WINDOW`、`PITR.PLAN` 正常/断链/早于基线/零写入及非 `@admin` 拒绝 `NOPERM`。
- **控制面与前端契约门禁**：H2 Flyway `V1..V14` 迁移校验、`PitrControllerTest`（RBAC / 二次确认 / Dry-Run 失败拒绝落库 / 降级）、`OpenApiSnapshotTest`、`npm run gen:api`、`designTokens.test.ts`、ESLint、`vue-tsc`、`vitest` 覆盖率、JaCoCo 与 5 模块 + `console-server` SpotBugs High 0 告警。
