# Gate 控制面：架构与触发流程

本文回答四个问题：**本次检查哪些文件、哪些 Gate 会被选中、实际会启动什么命令、结果保存在哪里**。
唯一公开入口是 `scripts/gates/cli.py`，Gate 规则目录是唯一声明真源。

## 命令入口

常规改动先按[开发手册](../development/README.md#日常小改)做相邻反馈。交付走[根规约](../../AGENTS.md)规定的整个工作区增量运行。
需要解释选择、诊断失败或维护 Gate 时，读本页的对应章节。

| 命令 | 回答的问题 | 是否执行 Gate owner | 是否写运行凭证 |
|---|---|---:|---:|
| `list` | 有哪些 Gate 和人工分组？ | 否 | 否 |
| `explain` | 一个 Gate/分组检查什么、何时触发？ | 否 | 否 |
| `plan` | 这次会选哪些 Gate、启动多少命令？ | 否 | 否 |
| `run` | 执行计划后结果是什么？ | 是 | 是 |
| `inspect` | 某次已记录的运行结论是什么、失败从哪里看？ | 否 | 否 |
| `health` | 规则目录、计划编译、命令适配和 Harness 是否可用？ | 只执行一个 Harness doctor | 否 |

常用入口：

```bash
python3 scripts/gates/cli.py list
python3 scripts/gates/cli.py explain --gate javaBuildVerification
python3 scripts/gates/cli.py explain --target web-interface

python3 scripts/gates/cli.py plan --mode incremental
python3 scripts/gates/cli.py plan --mode incremental --base <commit>

python3 scripts/gates/cli.py run --mode incremental
python3 scripts/gates/cli.py run --mode full
python3 scripts/gates/cli.py run --mode full --gate javaBuildVerification
python3 scripts/gates/cli.py run --mode full --target agent-governance

python3 scripts/gates/cli.py inspect
python3 scripts/gates/cli.py inspect <run-id> --gate javaBuildVerification

python3 scripts/gates/cli.py health
python3 scripts/gates/cli.py health --format json
```

## 输入与触发规则

### 输入从哪里来

| 调用方式 | 冻结的输入 |
|---|---|
| `--mode incremental` | 当前 Git staged、working、untracked 文件 |
| `--mode incremental --base <commit>` | `<commit>...HEAD` 的 changed files |
| `--mode full` | 全部 Gate；记录 HEAD，不携带 changed-files 列表 |

`plan` 输出中的 `snapshot.source`、`snapshot.files` 和
`contentFingerprint` 共同证明计划使用了哪一份输入。

### Gate 怎么被选中

1. `full` 且没有 selector：选择全部验证能力；根 `check` 已承接的 Web Java 测试不另起进程。
2. 指定 `--gate`：只选择该 Gate；指定 `--target`：按规则目录展开该人工分组。
3. 普通 `incremental`：根据 changed file 与 Trigger pattern 匹配 Gate。
4. 每条命中保存为 `file → pattern → Gate`；未选中的 Gate 记录具体原因，例如
   `no-trigger-pattern-matched` 或 `excluded-by-selector`。
5. 没有变更时，普通 incremental `plan` 可以返回空计划，普通 incremental `run` 则记录
   `FAIL reason=input-empty`，没有执行检查。在干净工作区需要执行指定检查时，用
   `run --mode full --gate <id>` 或 `run --mode full --target <preset>`，不用 incremental selector。

同一计划同时选中 `webResourceContracts` 和 `javaBuildVerification` 时，前者记为
`covered-by-javaBuildVerification`，不是一个独立的 PASS；结果取决于本轮根 `check`。
没有根 `check` 时，Web 资源契约执行 `:java:web:webResourceContractTest`；
静态资源不启动详情页 SSR 测试，模板或未限定范围的专项仍运行它。浏览器触发规则不变。

启动重步骤前，所选 Java 构建校验 JDK 25 的 `jmods/java.base.jmod`；
所选浏览器验证锁定的 headless Chromium 能启动，且临时目录可写并有至少 2 GiB 可用。
项目 Python 未就绪时，Gate 在终态前显示候选来源、就绪状态和锁定依赖的安装命令，使用命令后重跑原检查。
前置失败不代表任何已选测试通过，不自动重跑断言或清理既有产物。

## 状态、进度与证据

| 状态 | 含义 |
|---|---|
| `PASS` | required 检查完整执行且全部通过 |
| `BLOCKED` | 检查完整执行并发现源码、规则或测试问题，通常是 `reason=verification-failed` |
| `FAIL` | 输入、依赖、运行时、停滞、中断或结果不可判定，导致检查未能有效完成 |

合并规则：任一 Gate 为 FAIL，则整次运行 FAIL；否则任一 Gate 为 BLOCKED，则整次运行 BLOCKED；全部
`StepResult` 和 `GateResult` 为 PASS，整次运行才是 PASS。`NOT_TRIGGERED` 只说明没有执行，不参与状态合并。

运行期间 stderr 事件固定为 `PLAN / START / HEARTBEAT / STALL / RESULT / DONE`。长步骤每 30 秒输出 heartbeat；
日志 120 秒没有增长时报告 STALL，并记录不可清除的停滞事实。即使后续日志恢复、进程以 0 退出或 owner
报告 PASS，该命令仍归为 `FAIL reason=process-stalled`，并向步骤、Gate、整次运行及凭证传播；CLI 返回 2。
显式中断、信号终止或启动失败保留其更具体的运行失败原因。STALL 不自动终止进程，也不自动重试；显式中断
会清理受管进程组。HEARTBEAT 只表示仍在等待，本身不改变执行状态。

`run` 将输入快照、触发原因、HEAD/base、内容指纹、系统命令、类型化结果、日志和 canonical rerun 保存到新的
`tmp/quality/runs/<run-id>/`。run-id 目录不可覆盖，`latest.json` 只用于导航。

新运行写入 v6 凭证：

- `summary.json` 保存输入标识、执行结果、输入漂移、重跑命令和日志入口，不再复制计划的路径、触发和环境。
- `plan.json` 保存完整文件清单 `snapshot.files` 和规则表 `matchRules`。`matches` 按原顺序保存
  `[文件下标, 规则下标]`；不能逐字匹配文件清单的路径保留字面值。调用的 `environmentFromPlan` 引用
  运行粒度和变更文件环境，其他值原样保存（仍按原有规则脱敏）。
- 两份文件通过 `planFingerprint` 关联；v6 指纹是紧凑计划正文（不含指纹字段）的规范 JSON SHA-256。
  需要展开记录的调用环境和匹配时，可用 `scripts.gates.evidence.receipt_reader.read_run_plan`：
  它先核对指纹与输入标识，再还原为逐条记录，不执行任何命令。已生成的 v5 凭证不改写，`inspect` 继续支持两版。

### 按凭证定位问题

1. 先运行 `inspect <run-id>`，看回执记录的结论、输入校验和失败位置。省略 ID 时通过 `latest.json` 定位，
   不重新检查当前工作区。输入漂移时按[下节](#输入漂移与写入冲突)处理，不把原步骤结果当本轮验证证据。
2. 输入有效时，定位首个相关失败的 Gate、步骤和调用日志。对 `BLOCKED` 重现日志中的具体违规；对 `FAIL`
   先恢复相关输入或执行条件。例：`agentConfigurationPolicy` 下的 `agentEntrypoints` 是静态角色检查，
   不代表已经派工，见[原生委派入口](../agent-runtime.md#原生-subagent-委派)。
3. 按[共享修复闭环](../../skills/authoring/feipi-quality-gate-diagnosis/references/repair-loop.md#选择与流转)
   做单点复验、相关回归和完整交付检查。其他获准且不受影响的工作可以继续。

`inspect --gate <name>` 展开指定 Gate 的步骤、调用、日志位置和原有重跑命令；未触发时显示原因。
默认只预览输入问题路径和失败层级各最多 5 项，更多信息仍在 `summary.json`，触发规则和命令环境仍在 `plan.json`。
路径相对于运行命令的 checkout。成功读取返回 0，即使回执记录的是 `BLOCKED` 或 `FAIL`；
读取失败（含无效回执或未知 Gate）返回 2。此命令不读日志正文、不运行 Gate、不写回执或最新指针。

### 输入漂移与写入冲突

- 输入在验证期间变化时，凭证保留 `inputValidation` 为 `FAIL`、前后指纹与 `changedPaths`。重采样无法读取时
  查 `unavailablePaths`，此时 `afterFingerprint=null`。Git 等故障没有具体路径时按空清单处理。
  原步骤结果仅供诊断，稳定输入后再跑交付 Gate。快照是前后观测，覆盖不到中途还原的内容及 ignored 产物。
- 有重叠写入证据时，先定位涉及的路径。必要时用 `ps -axo pid,ppid,comm` 看进程元数据，再用
  `lsof -a -p <PID> -d cwd -Fn` 核对目录。只查看相关可写 FD 元数据，避开命令行、环境和会话正文。
  无可写 FD 不能证明期间无人写入。
  按[共享 checkout 边界](../development/README.md#共享-checkout-的实际写入边界)保护其他工作的差异。

### 执行环境诊断

- 浏览器 fixture 将构建后的发行产物复制到临时目录，声明 ready 前检查页面同源 JS/CSS 的状态、MIME 和内容；
  复制完成后的替换得到隔离，构建和复制期间仍须核对共享产物。如果多个交互失败共用 HTTP 500、错误 MIME 或
  缺失资源，先用已有 readiness 合成用例和相邻消费者确认共因，再运行相关回归。各断言及其要求保持有效。
- Git、模拟 Node 子进程和浏览器一起变慢时，核对负载、压缩及换页增量，再看宿主传递的 macOS QoS。
  已占用的 swap 容量不能判断当前是否在换页，CPU 时间和墙钟等待分别观察。
  后台可能使用 `BACKGROUND`（主线程 `qos_class_self()` 为 `0x9`）。可对本次自启的同步测试，用
  `taskpolicy -a <原命令>` 与原命令作对照，固定 JDK、fixture、workers、断言与 trace，排除缓存预热。
  交付若使用该条件，记录实际前缀和环境；其他进程和系统设置不参与对照。

### Owner 运行约定

- Python 依赖审计沿用调用进程配置的代理、代理绕过列表和 TLS 证书；网络不可达或证书错误返回
  `FAIL reason=network-unavailable`，没有完成审计就不能判定依赖安全。Gate 不修改系统网络配置。
- Java 重复审计保持全源精确匹配与逐文件归一化匹配两种范围；一次任务复用隔离的 PMD CLI 加载，
  逐次分析使用独立参数与报告，结束后恢复运行上下文。重复发现为 BLOCKED，解析或工具故障为 FAIL。

## 术语

下表先用业务含义解释术语；括号中的英文是代码类型或公开名称，用于后续查代码和读 JSON。

| 术语 | 含义 | 例子 |
|---|---|---|
| 运行范围（`incremental` / `full`） | 决定根据变更文件选 Gate，还是检查整个仓库 | 提交前通常用 `incremental`，人工全量检查用 `full` |
| Gate | 用户可见的一道逻辑质量门，负责回答一个质量问题 | `javaBuildVerification` 回答 Java build 是否完整通过 |
| 触发条件（`Trigger`） | 路径匹配规则，说明某个变更为什么需要某个 Gate | 修改 `java/web/**` 会选中 Web 相关 Gate |
| 人工分组（`TargetPreset`） | 方便人工一次选择一组 Gate；只表示分组，不表示执行强度或耗时 | `web-interface` |
| Gate 检查步骤（`RecipeStep`） | 一个 Gate 内由某类工具负责的一项检查动作 | 运行 Ruff、一个 Python Check、一组 Playwright 测试或 Gradle task |
| 系统命令（`CommandInvocation`） | Gate 实际启动的一个 OS 进程 | scan smoke 只启动 smoke 命令，由公开 launcher 自行准备运行所需产物 |
| 执行计划（`GatePlan`） | 本次运行唯一的冻结清单，包含输入、选择原因、Gate、检查步骤和系统命令 | `plan --format json` 的主体 |
| 步骤结果（`StepResult`） | 一个 Gate 检查步骤的综合结果 | Python Check 完成后得到 PASS/BLOCKED/FAIL |
| Gate 结果（`GateResult`） | 一个 Gate 下全部步骤合并后的结果 | 任一步 FAIL，则该 Gate FAIL |
| 运行凭证（`RunReceipt`） | 一次 `run` 的不可覆盖证据，保存输入、命令、日志、结果和精确重跑命令 | `tmp/quality/runs/<run-id>/summary.json` |
| Python 规则（`Check`） | 仅指 `scripts/gates/checks/` 中的 Python 领域规则，是一种检查步骤 owner | `privacy.credential-leak` |
| `NOT_TRIGGERED` | Gate 没被选入本次计划的选择状态，不是执行结果 | 没有路径命中某个 Gate 的 Trigger |

## 架构与触发流程

图中的步骤展示运行顺序，图内右侧表格同时说明**阶段职责和代码归属**。主流程分为 `plan` 与 `run`；
`health` 是快速体检旁路，不会执行完整 Gate，也不会读取或生成运行凭证。

```plantuml
@startuml
title Gate 控制面：规则、触发、执行与证据
skinparam shadowing false
skinparam nodesep 28
skinparam ranksep 38
skinparam activity {
  BackgroundColor #F8FAFC
  BorderColor #475569
  FontColor #0F172A
  DiamondBackgroundColor #FFF7D6
  DiamondBorderColor #B7791F
}
start
:S1 选择命令与运行范围;
if (选择哪个命令？) then (health)
  :S2 校验 Gate 规则目录;
  :S3 编译全量静态计划;
  :S4 运行 Harness 体检;
  :S5 输出体检结果;
  stop
else (plan / run)
  :S6 读取 Gate 规则目录;
  :S7 冻结并匹配输入范围;
  :S8 生成唯一执行计划;
  if (执行 Gate？) then (run)
    :S9 执行并判定检查;
    :S10 保存并展示运行凭证;
    stop
  else (plan)
    stop
  endif
endif

legend right
  |= 步骤 |= 阶段职责 |= 代码归属 |
  | S1 | 互斥选择 health、plan 或 run | cli.py |
  | S2 | 校验 Gate 规则目录 | catalog/ + maintenance/ |
  | S3 | 编译计划并检查命令适配 | planning/ + execution/ + maintenance/ |
  | S4 | 监管唯一 Harness doctor 进程 | execution/ + maintenance/ |
  | S5 | 展示体检结果 | presentation/ |
  | S6 | 声明 Gate、Trigger、分组与检查步骤 | catalog/ |
  | S7-S8 | 冻结输入、解释触发并生成计划 | planning/ + execution/ |
  | S9 | 监管进程并分类 owner 结果；checks/ 提供 Python owner | execution/ + checks/ |
  | S10 | 保存凭证并展示摘要 | evidence/ + presentation/ |
endlegend
@enduml
```

依赖只能沿图中主干向下：规则目录 → 计划 → 执行 → 证据/展示。`maintenance/` 只走图中的 health 旁路；
禁止用跨目录 `support.py`、`utils.py` 或同名 helper 绕过边界。

## 代码导航：排查某一步时看哪里

这些函数不是命令参数，而是上图各步骤的实现入口：

| 排查场景 | 实现入口 | 接收什么 | 产出什么 |
|---|---|---|---|
| S7 的输入文件不符合预期 | `capture_change_snapshot` | repo、mode、可选 base | 冻结的 `ChangeSnapshot` |
| S7 某个 Gate 触发原因不对 | `match_trigger` | changed files、规则目录中的 Gate | `TriggerMatch` 因果记录 |
| S8 选中的 Gate 或进程数不对 | `compile_gate_plan` | 输入快照、mode、selector、命令适配器 | 唯一 `GatePlan` |
| S8 某个检查步骤生成了错误命令 | `adapt_recipe_step` | Gate、检查步骤、mode、changed files | 当前目录每个步骤对应一个 `CommandInvocation` |
| S9 进程启动、heartbeat 或清理异常 | `supervise_process` | 一个系统命令、工作目录、日志路径 | `ProcessObservation` |
| S9 PASS/BLOCKED/FAIL 分类异常 | `classify_owner_outcome` | 系统命令及进程观察结果 | `InvocationResult` |
| S9 Gate 内步骤合并异常 | `orchestrate_gate_run` | 冻结执行计划 | `StepResult` 与 `GateResult` |
| S10 凭证、日志或重跑命令异常 | `store_run_receipt` | 执行计划与 Gate 结果 | schema v6 `RunReceipt` |
| S2–S5 health 结果异常 | `audit_gate_health` | 当前 repo 与事件输出入口 | `GateHealthAudit` |
