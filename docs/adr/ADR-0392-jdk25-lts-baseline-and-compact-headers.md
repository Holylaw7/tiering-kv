# ADR-0392: Tiering-KV `v7.0.0` JDK 25 LTS 运行基线跃迁与 JEP 519（Compact Object Headers）收益评估

- **状态**：已采纳（Wave 9A / `v7.0.0` Phase 1）
- **关联**：[ADR-0382](ADR-0382-disk-io-uring-ffm-poc.md)、[v7.0.0-jdk25-compact-headers-report.md](../benchmark/v7.0.0-jdk25-compact-headers-report.md)
- **维护分支**：JDK 21 存量用户长期维护切点为 `release/6.9`（从 `v6.9.0` `6063354` 切出）

---

## 1. 背景与严格串行边界

`v6.x`（截至 `v6.9.0`）锁定在 JDK 21 LTS。面向 `v7.0.0`，项目需要引入纯标准 Java FFM API（`java.lang.foreign.*`，零 `--enable-preview`）构建跨分片集中式 `O_DIRECT` `io_uring` WAL 引擎（Phase 2），并享受 JDK 25 LTS 的分代 ZGC（JEP 490）与正式转正的 Compact Object Headers（JEP 519）红利。

为避免底座跃迁与底层存储重构交织引入难以归因的回归，本 ADR 严格规定 **Phase 1（Wave 9A）仅做 JDK 25 编译/插件/镜像/CI/JVM 参数升级与 JEP 519 实测，严禁改动任何 `tiering-storage` 存储引擎逻辑**，须先达成全量 26/26 远端 CI + Trivy 0-CVE 全绿后，方可启动 Phase 2。

---

## 2. Classfile v69（Java 25 字节码）工具链升级矩阵

所有插件升级版本均已针对 Maven Central 与阿里云构建镜像（`maven.aliyun.com`）完成可用性核准：

| 组件 | `v6.9.0`（JDK 21） | `v7.0.0`（JDK 25） | 升级依据 |
| :--- | :--- | :--- | :--- |
| `<maven.compiler.release>` / `<java.version>` | `21` | **`25`** | Classfile v69，原生 FFM API 零 preview |
| `jacoco-maven-plugin` | `0.8.12` | **`0.8.15`** | 正式支持 Java 25 Classfile v69（ASM 9.9+） |
| `spotbugs-maven-plugin` | `4.8.6.6` | **`4.9.8.5`** | 内置 SpotBugs `4.9.8` 支持 v69，保持 `spotbugs-high` 零豁免 |
| `maven-shade-plugin` | `3.5.3` | **`3.6.2`** | 内置 ASM 9.9.1+ 根治 v69 `Unsupported class file major version 69` |
| `maven-compiler-plugin` | `3.13.0` | **`3.16.0`** | 与 Spring Boot 4.2.0 统一 |
| `maven-surefire-plugin` | `3.2.5` | **`3.6.1`** | 与 Spring Boot 4.2.0 统一 |
| `maven-dependency-plugin` | `3.7.1` | **`3.10.0`** | 升级 ASM 支持 `dependency:analyze` 解析 v69 |
| `Spring Boot` / `ByteBuddy` | `4.2.0` (`1.18.17`) | 保持 **`4.2.0`** | 已原生支持 Java 25 v69 |
| 容器基础镜像 | `maven:3.9-eclipse-temurin-21`<br>`eclipse-temurin:21-jre` | **`maven:3.9-eclipse-temurin-25`**<br>**`eclipse-temurin:25-jre`** | 双架构（`linux/amd64` + `linux/arm64`）官方镜像，维持 `--platform=$BUILDPLATFORM` 零 QEMU 编译；因 `25-jre` 精简移除了预装 `curl`，在 `deploy/Dockerfile` 与 `console-server/Dockerfile` 显式 `--no-install-recommends` 安装 `curl` 供容器健康检查与运维探测 |

---

## 3. JDK 25 运行时 JVM 参数收敛

1. **移除已废弃的 `-XX:+ZGenerational`（JEP 490）**：JDK 24/25 已彻底移除非分代 ZGC，`-XX:+UseZGC` 本身即为唯一分代模式；继续传递 `-XX:+ZGenerational` 会输出 `Ignoring option ZGenerational; support was removed in 24.0` 告警，全仓 Dockerfile / Docker Compose / Helm `values.yaml` / `helm-kind-e2e.sh` 统一移除。
2. **显式声明 Native / Unsafe 访问许可（JEP 472 / JEP 498）**：Netty 4.1（epoll/io_uring/堆外内存）与后续 FFM `io_uring` 均依赖本地访问与直接内存，运行期与 Surefire 统一显式传递 `--enable-native-access=ALL-UNNAMED --sun-misc-unsafe-memory-access=allow`，`console-server` Surefire 附加 `-XX:+EnableDynamicAgentLoading` 消除 Mockito 告警。
3. **JEP 519（`-XX:+UseCompactObjectHeaders`）数据驱动门禁裁定：保持默认关闭（Opt-in）**：
   - 基于 WSL2 Linux `OpenJDK 25.0.5.1` 3 轮交替 A/B 实测（详见 [v7.0.0-jdk25-compact-headers-report.md](../benchmark/v7.0.0-jdk25-compact-headers-report.md)）：
     - 数据面 630K 键 `MemTable`（`-XX:+UseZGC -Xmx2g`）：活跃堆 `200.00 MB -> 190.00 MB`（`-5.0%`），`VmRSS` `435.66 MB -> 438.28 MB`（`+0.6%`），PUT 吞吐 `+16.6%`（`1.42M -> 1.66M ops/s`），GET 吞吐 `+4.8%` / P99 `-4.6%`；G1GC 交叉校验活跃堆 `138.47 MB -> 130.27 MB`（`-5.9%`）。
     - 控制面 `console-server`（`-XX:+UseG1GC -Xmx512m`）：活跃堆 `50.71 MB -> 46.73 MB`（`-7.8%`），但因默认 CDS 归档不匹配导致非堆增加 `+8.49 MB`、`VmRSS` 仅 `-0.9%` 且冷启动增加 `+223 ms`（`+4.1%`）。
   - 严格遵循预先锁定的“活跃堆/RSS 下降 `>= 10%` 且零回退才默认开启”门禁，`v7.0.0` 默认镜像与 Helm 配置保持 Opt-in 关闭，并文档化适用场景与手动开启方式。
