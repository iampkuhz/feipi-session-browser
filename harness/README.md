# Harness 维护入口

本目录的 manifest 和 registry 只定义项目自己的机器约定：

- [`manifest.yaml`](manifest.yaml)：公开命令与仓库级约定。
- [`agent-runtime.manifest.yaml`](agent-runtime.manifest.yaml)：受维护平台与领域 Agent 的入口登记。
- [`agent-policy.manifest.yaml`](agent-policy.manifest.yaml)：Agent 文档字节预算与受保护路径。
- [`skill-registry.yaml`](skill-registry.yaml)：项目共享 Skill registry。

## 按当前动作选入口

| 当前动作 | 查阅位置 |
|---|---|
| 确认客户端实际加载了什么 | [Codex 与 Claude 启动入口](../docs/agent-runtime.md#未调用-mode-的启动路径) |
| 初始化规约或排查 Mode 缺失 | [Feitato Mode 与项目安装副本](../docs/agent-runtime.md#feitato-mode) |
| 做局部修改、选择快速反馈 | [日常小改](../docs/development/README.md#日常小改) |
| 执行交付验收 | [根规约](../AGENTS.md)与[最终交付验证](../docs/development/README.md#最终交付验证) |
| 查看 Gate 为何选中、失败或失效 | [Gate 输入与触发](../docs/gates/gate-control-plane.md#输入与触发规则)和[按凭证定位问题](../docs/gates/gate-control-plane.md#按凭证定位问题) |
| 查某项验收用例及其绑定 | [验收用例总账](../docs/acceptance-cases/README.md) |
| 准备交接简报、核对字段和会话证据 | [共享交接契约与样例](../skills/authoring/feipi-openspec-orchestrate-change/references/subagent-contract.md) |
| 诊断角色配置或查 Gate 实现 | [原生委派入口](../docs/agent-runtime.md#原生-subagent-委派) |
| 操作 Multica 或排查其临时尾块 | [Multica 版本协作](../docs/development/multica.md) |
| 维护 Harness/Gate 的实现或机器约定 | 先查实际消费者，再读 [Gate 架构](../docs/gates/gate-control-plane.md#架构与触发流程)与[脚本维护地图](../scripts/README.md) |

这些入口按任务读取。Harness 体检通过显式 [`health`](../docs/gates/gate-control-plane.md#命令入口) 调用。
