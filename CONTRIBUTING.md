# Contributing

## 1. 环境与动态状态入口

- **工具链**：**JDK 25 LTS** + Maven 3.9+（JDK 21 存量环境请切换维护分支 `release/6.9`）；
- **单一动态状态源**：每次会话或开发前先阅读 [PROJECT_STATE.md](PROJECT_STATE.md)（当前版本、活跃分支、最新 ADR 编号、CI 与浸泡状态，受 `scripts/version-check.sh` 自动校验），历史脉络查阅 [ROADMAP.md](ROADMAP.md)；
- **AI 执行技能**：位于 `.agents/skills/`（`wave-adr-kickoff` 负责只读实勘与 ADR 起草，`wsl-ab-jfr-bench` 负责 3 轮交替 A/B 与 JFR 性能归因；`.codex/` 下的旧上下文文件已归档停用）；
- **本地验证**：`mvn -B -Dsurefire.excludedGroups=benchmark test spotbugs:check`（PowerShell 需对 `-D` 参数加引号）。

## 2. 三层独立审查防线

所有非琐碎变更（尤其是存储引擎、并发锁、分布式事务与网络协议）遵循三层职责分离防线，**严禁实现者自审验收**：

1. **执行层（Execution Agent / 开发者）**：严格按 `.agents/skills/wave-adr-kickoff/SKILL.md` 先做只读代码实勘，起草含 `Non-goals` / `Invariants` / 证伪计划的 ADR，获批后切分支按原子提交落地实现、证伪/差分测试与 JFR 采样；
2. **独立架构审查层（Tech Lead）**：独立审阅 ADR 与权衡项，追加架构红线并做 **Go / No-Go** 拍板；实现完成后独立核验测试、JFR 数据与回归证据，决定是否放行合入或发版；
3. **客观自动化门禁层（Automated Gates）**：以不可篡改的实跑证据兜底——远端 Linux CI **26/26 全绿**（含 `jepsen-e2e`、`block-device-chaos`、`helm-cluster-pitr-kind-e2e`、`spotbugs-high`、`kernel-coverage-gate`、Trivy 零例外 0-CVE）+ 3 轮交替 A/B & JFR + 低配慢盘 Linux VPS 长稳态浸泡（`scripts/vps-soak-test.sh`）。**CI 全绿是合入的必要非充分条件**，不能替代独立架构审查与不变量核验。

### 风险分级（避免轻量改动被重流程反噬）

- **L1（文档 / 注释 / 小脚本）**：轻量提交 + `bash scripts/version-check.sh` 校验（不强制写 ADR）。
- **L2（常规命令 / 兼容修复）**：轻 ADR + 针对性单测 + 静态检查。
- **L3（WAL / 并发锁 / 恢复 / 协议 / 存储格式）**：完整三层防线、ADR（含 `Non-goals`/`Invariants`/差分测试计划）、WSL2 门禁与远端/云门禁。

## 3. 建议权 vs 决策权边界

| 活动 | AI（执行 Agent）权限 | 人工（Tech Lead / Maintainer）权限 |
| :--- | :--- | :--- |
| 需求分析、只读代码实勘、热点定位 | **建议权 + 执行权** | 审阅、补充上下文与约束 |
| ADR 方案设计与权衡对比 | **起草权 + 推荐权** | **最终决策权（Go / No-Go 与红线拍板）** |
| 分支编码、单测/证伪测试/差分测试、A/B 与 JFR 实验 | **执行权**（需先获 ADR Go） | 抽检实现与测试严谨性 |
| 性能提升有效性与回归豁免认定 | **数据汇报权**（严禁自判放行） | **最终认定权** |
| 核心并发/存储/事务代码合入 `develop` | 仅在人工批准后执行 `--no-ff` | **合入批准权** |
| 两步正式发版（`main` 合入、打 `vX.Y.Z` tag、`release.yml`） | 仅在 `develop` 26/26 全绿且获人工确认后执行 | **正式发版放行权** |

## 4. 分支、提交与文档同步

1. 从 `develop` 拉取特性或修复分支（`feat/*`、`fix/*`、`docs/*`），提交遵循 Conventional Commits；
2. 核心模块改动须同步更新受控文档与 ADR；
3. 任何发版前必须保证 `bash scripts/version-check.sh` 一次通过（含 `PROJECT_STATE.md` 在内的全仓受控文件版本精确一致）。

## 5. Engineering Redlines (Always-On)

- **Red → Green**：所有 Bug 修复与不变量变更必须先红后绿；严禁静默修改或削弱既有测试断言，涉及契约变更必须在 ADR 中列明并获批。
- **格式兼容**：SSTable、WAL、`checkpoint.bin`、TKCL/TKML 磁盘格式默认向后兼容，除非 ADR 显式批准版本迁移。
- **质量与安全门禁**：`SpotBugs High = 0`、`JaCoCo 4/4`、`.trivyignore = 0`（零 CVE 例外）、`tiering-storage` 零重依赖。
- **隐私零泄漏**：严禁将服务器 IP、SSH 别名、主机名、密钥或凭据写入仓库代码、脚本、测试或 Markdown 报告。
- **工作区整洁**：提交前清理临时排查脚本，保持原子提交且范围严格对齐 ADR。
