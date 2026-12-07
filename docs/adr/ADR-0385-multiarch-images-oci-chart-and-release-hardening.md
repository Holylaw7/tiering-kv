# ADR-0385: 多架构镜像（amd64/arm64）零 QEMU 编译、OCI Helm Chart 发布与基准门禁加固

- **状态**：已实施（Wave 6C / `v6.7.0`）
- **日期**：2026-12-07
- **关联 ADR**：[ADR-0360](ADR-0360-tag-release-automation.md)、[ADR-0379](ADR-0379-netty-iouring-transport.md)、[ADR-0381](ADR-0381-helm-prod-parity-and-kind-e2e.md)

## 背景与问题

1. **容器镜像仅支持单架构 `amd64`**：ARM64 云主机（AWS Graviton / Apple Silicon / 鲲鹏）拉取 GHCR 镜像需走仿真。若直接在 QEMU 下执行 `mvn` / `npm` 编译，发版流水线耗时将成倍膨胀。
2. **Helm Chart 缺少 OCI 分发**：用户无法直接 `helm install oci://ghcr.io/holylaw7/charts/tiering-kv --version <ver>` 安装，也未在 GitHub Release 附带打包好的 `.tgz` 归档。
3. **`release.yml` 基准门禁偶发 Raft 切主抖动**：`DistributedProductionBenchmarkTest.tcpClusterCommitLatencyAndReplicationLag` 在 `LeaderElection(100, 80)` 紧凑超时下缓存单次 `leader` 执行 2,000 次写入，2-vCPU Runner 瞬时 GC 停顿会偶发 `IllegalStateException: not leader`。

## 决策

1. **全量 4 套 Dockerfile 启用 `--platform=$BUILDPLATFORM`（零 QEMU 编译）**：
   - `deploy/Dockerfile`、`deploy/Dockerfile.operator`、`console-server/Dockerfile` 与 `console-web/Dockerfile` 的 `AS build` 构建阶段全部改为 `FROM --platform=$BUILDPLATFORM ... AS build`。
   - Java 字节码 JAR（已内置 `linux-x86_64` 与 `linux-aarch_64` 两套 Netty 原生 `.so`）与前端静态 `dist/` 在原生 `amd64` 构建机仅编译一次；仅轻量化运行态阶段按目标架构（`linux/amd64`、`linux/arm64`）分层打包。
2. **CI 职责隔离：单架构 Trivy 扫描 + 并行双架构 Buildx 干跑**：
   - 保留 `.github/workflows/test.yml` 的 `container-image-scan`（单架构 `amd64` 加载至本机守护进程供 Trivy 扫描）；
   - 新增独立并行 Job `multiarch-build-check`，基于 `setup-qemu-action` + `setup-buildx-action` 对 4 套 Dockerfile 执行 `--platform linux/amd64,linux/arm64` 干跑构建（不带 `--load`、不推送 GHCR），在合入 `develop` 时即拦截 `arm64` 组装回归（总 CI 24/24）。
3. **发版流水线双架构推送与 OCI Helm Chart 发布（`.github/workflows/release.yml`）**：
   - `Build image` / `Publish image` 升级为 `docker buildx build --platform linux/amd64,linux/arm64`，向 GHCR 推送 4 套真实双架构 Manifest List 镜像；
   - 新增 `Package and publish Helm Chart (OCI)` 步骤，打包 `deploy/helm/tiering-kv` 并推送至 `oci://ghcr.io/holylaw7/charts`，同时将 `target/charts/tiering-kv-*.tgz` 附入 GitHub Release 资产；
   - `Benchmark` 步骤追加 `-Dsurefire.rerunFailingTestsCount=1`。
4. **根治 `DistributedProductionBenchmarkTest` 切主抖动**：
   - 将基准集群选举超时调整为 `LeaderElection(300, 150)`（心跳 50ms，保留 6× 安全余量），并引入 `putWithLeaderRetry` 在瞬时 `not leader` 切主时自动重新获取新 Leader（最多重试 5 次），不掩盖真实性能回归。

## 验证

- 单元测试：`Wave6CMultiArchAndReleaseHardeningTest`、`ReleaseWorkflowTest`、`DistributedProductionBenchmarkTest`；
- 远端 CI：`multiarch-build-check` 实测双架构构建（24/24 全绿），发版 `v6.7.0` 实测 GHCR 双架构 Manifest List + OCI Helm Chart 推送。
