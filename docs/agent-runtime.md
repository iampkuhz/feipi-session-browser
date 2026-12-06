# Agent 启动与委派

## 未调用 Mode 的启动路径

| 客户端 | 本仓库的入口 |
| --- | --- |
| Codex | 受信项目配置 [`.codex/config.toml`](../.codex/config.toml) 选用[模型指令](../.codex/model-instructions.md)。Codex 另加载根 [`AGENTS.md`](../AGENTS.md)，本仓库未设置项目 fallback 或子目录覆盖。 |
| Claude Code | 项目 memory 是 [`.claude/CLAUDE.md`](../.claude/CLAUDE.md)。[`.claude/settings.json`](../.claude/settings.json) 选用[主角色](../.claude/agents/qwen-main-default.md)。两者都指向根 [`AGENTS.md`](../AGENTS.md)，由 Agent 读取，不使用 `@` 自动导入。 |

宿主的加载顺序、覆盖和预算见 [Codex AGENTS.md 指南](https://learn.chatgpt.com/docs/agent-configuration/agents-md)
及 [Claude Code memory](https://code.claude.com/docs/en/memory)；角色选择见
[Claude Code subagents](https://code.claude.com/docs/en/sub-agents)。[共享项目 Skills](../harness/skill-registry.yaml)
按任务读取，不要求安装或启用 Feitato Mode。

## Feitato Mode

显式调用 `$feitato-mode` 时，完整读当前 checkout 的项目安装副本 `.agents/skills/feitato-mode/SKILL.md`，
按其「选路」和「执行触发」使用同版 Playbook 或专项 Skill。初始化项目规约走该版
`.agents/skills/feitato-review-instructions/SKILL.md` 的「项目规约初始化」。项目安装副本不在 Git 中。
Codex 的发现和显式调用见 [Codex Skills](https://learn.chatgpt.com/docs/build-skills)；若客户端没有发现该 Skill，
可在收到显式调用后读取上述本地入口，不把其他客户端的 Skill 发现当成本项目的配置。

通用调查、设计、接续、验证和 PR 流程以该入口为准。根规约仍决定项目权限、OpenSpec、产品验收和发布要求。
所需项目副本不可读、缺失或版本不匹配时，停在依赖它的动作前，不换用别处副本；继续获准的仓库原生检查。
如需恢复 Mode，使用 Feipi Agent Kit 提供的 `workbench install feitato <checkout>` 安装或修复项目副本，
再从该目录开启新会话。
未显式调用 Mode 时，不把它的安装状态当成普通开发或交付 Gate 的前置条件。

## 项目运行边界

Session 与 checkout 由客户端管理。普通读写不等待 Hook 或仓库运行状态。非平凡变更按
[根规约](../AGENTS.md) 走 [OpenSpec](../skills/authoring/feipi-openspec-orchestrate-change/SKILL.md)，
但 active change 不是写入授权。提交只作用于当前分支和已验证的精确范围。
协作时按[共享 checkout 的写入边界](development/README.md#共享-checkout-的实际写入边界)核对继承差异和真实写入。
机器契约见 [runtime manifest](../harness/agent-runtime.manifest.yaml)，维护入口见 [Harness](../harness/README.md)。
提交的项目配置使用可移植路径。Claude 的个人覆盖可参考[本地配置样例](../.claude/settings.local.example.json)。

## 原生 subagent 委派

实际准备委派时，读[共享交接契约及简报样例](../skills/authoring/feipi-openspec-orchestrate-change/references/subagent-contract.md)。

先核对 [OpenSpec 创建命令](../scripts/openspec/create_active_change.py) 输出的 `Sentinel:` 路径与任务身份。
未传入或注入 session ID 时，命令写入 `tmp/active_change.json`；有 session ID 时，命令写入
`tmp/agent_logs/` 下的会话或 Agent 专属目录，共享记录由原任务继续使用。handoff 传入本轮实际生成的路径和任务片段，
受派者按共享契约核对 checkout 与身份。绑定缺失或失配时仅暂停依赖它的派工。仅授权设计的子任务不得实施。

启用 Mode 时，通用派工与回接按同版 Mode 的「派工与回接」执行，包括宿主角色能力和任务绑定的核对。
默认路径由项目共享契约和宿主原生角色承接。缺少本轮绑定、必需角色或权限时，暂停依赖它的委派或独立验收，
主线程继续获准的独立工作。普通读写的入口和 [交付验证](#显式验证) 仍按各自条件执行。

静态角色检查由 `agentConfigurationPolicy` 的 [`agent.entrypoints`](../scripts/gates/checks/agent/check_entrypoints.py)
执行。它检查可解析的角色配置、非空指令、登记的共享 Skill 引用和适用的模型及 sandbox 约束。
角色可引用共享交接契约，实际派工再按项目协议核对角色、权限和任务绑定。
文档检查随同一 Gate 验证客户端入口链接及简报和回传字段。运行
`python3 scripts/gates/cli.py explain --gate agentConfigurationPolicy` 可查看实际检查文件和入口。
复验静态策略用 `python3 scripts/gates/cli.py run --mode full --gate agentConfigurationPolicy`。

工程 Qoder 派发已退役，不重启旧 callback 或采信旧 PASS。产品 Qoder session 支持、个人数据和安全保护不在退役范围。
具体边界见 [native-subagent-delegation](../openspec/specs/native-subagent-delegation/spec.md#requirement-工程平台登记与产品支持分离)。

## 显式验证

交付从 [根规约](../AGENTS.md) 进入，检查当前[工作区、产品测试和构建](development/README.md#最终交付验证)。
Gate 的选择、状态和凭证见 [Gate 控制面](gates/gate-control-plane.md)；Gate 通过不等于业务验收。
