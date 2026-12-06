# 子 Agent 契约 — 活跃变更继承

子 agent 只执行 main agent 委派的单个 scoped task。

## 核心规则

1. 先读取 handoff 指定的本轮 active-change 记录与任务片段。父会话将 OpenSpec 创建命令返回的
   `sentinel_path`、对应 change ID 和任务片段放入简报。记录与任务片段须位于同一实际 checkout，并对应本轮工作；
   使用会话或 Agent 专属记录时，额外核对记录内的 `agent_client`、`session_id` 及适用的 `agent_id`。
   只有该任务用共享记录且确认归属时才交 `tmp/active_change.json`。绑定缺失或失配时暂停依赖它的委派，保留其他任务的记录。
2. 只修改 `Allowed files/directories`，不得扩大范围或回滚其他 agent 的编辑。
3. 简报须填写下方样例的 handoff 字段。同一 agent 的不同实例使用唯一 `agent_id`。
4. 有写入的并行任务必须使用不重叠文件范围；subagent 不修改 active change 注册。
5. 按 handoff 原样运行验证。失败只在允许范围内修复；不可修复或必须越界时返回 `FAIL` 或 `BLOCKED`。
6. 按下方 result 字段回传，状态使用 `PASS`、`FAIL` 或 `BLOCKED`，不贴长日志。
7. required validation 出现 failed、warning、skipped、not-run、unavailable 或 excluded 时不得描述为 PASS。

8. main 只能聚合同一 `client/session_id` 的证据；subagent 的 PASS 不替代 main 的独立 required checks；subagent `FAIL`/`BLOCKED` 不得让 main 静默跳过 validation。
9. 复杂或多项工作按职责拆分，独立部分并行，有依赖时串行交接，由 main 复核和集成。
   使用当前 Agent 原生 `spawn_agent`/`followup_task` 和等待/完成事件，不轮询仓库状态，也不新增 CLI、
   调度器、队列、receipt、callback、watchdog、ack 或仓库状态机。
10. 重要实现、复杂分析和独立验证用 `gpt-6.2-sol`，轻量定位用 `gpt-6-luna`；遵守宿主 API 模型/上下文限制，
    模型覆盖要求 `fork_turns="none"` 时显式提供必要上下文。角色默认继承宿主会话模型。保持当前环境权限，
    禁止沿用旧工程 Qoder 的 `bypass_permissions`、失败后升级权限或降低 Gate。受限时如实报告，由 main 接管或调整范围。
11. 旧 Qoder PASS 不可作为原生验收证据；旧 callback 仅识别为已退役，不重新执行旧链。按[产品和本地数据保护边界](../../../../openspec/specs/native-subagent-delegation/spec.md#requirement-工程平台登记与产品支持分离)保留产品 Qoder session 和 ignored 个人数据。
12. 委派本机真实 session 复核时，在 allowed scope 只授予必要的只读范围，提供安全样例引用；证据输出遵守[原文核对规则](../../feipi-privacy-redaction-dev/references/redaction-policy.md#本机原文核对)。

## 简报与回传样例

以本轮任务的数据填写这些字段。下列任务只用于样例，`Task source` 在实际派工时使用创建命令返回的本轮路径。

```yaml handoff
handoff:
  Goal: 核对维护手册的标题
  Task id: DOC-1
  Task source: 本轮 active-change 记录及同一 checkout 的 DOC-1 任务片段
  Allowed files/directories: docs/development/README.md（只读）
  Forbidden files/directories: 其他路径
  Required context files: AGENTS.md
  Expected output: 标题和行号
  Validation command: rg -n '^## 最终交付验证$' docs/development/README.md
  Failure policy: 检查失败时回传 FAIL，超出任务范围时回传 BLOCKED
result:
  Status: PASS
  Changed files: 无
  Validation: 标题查询退出码 0
  Effect checks: 已核对文档标题和行号
  Risks: 无
```
