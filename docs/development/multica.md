# Multica 版本协作

本页用于 [feipi-session-browser 项目](https://multica.ai/iampkuhz/projects/96581b13-b676-4be1-a291-b8b5d6aa5097) 的 Multica 版本开发。需要建卡、查卡或派发时加载 `feipi-multica-manage-tasks`，用官方 CLI 核实工作区和项目。后台沿用注入任务身份，交互式会话用已授权的工作区。讨论或查询保持只读。普通本地开发按 [Agent 运行边界](../agent-runtime.md#项目运行边界)。

## 一版一分支，一个固定开发目录

- 每版创建 `codex/vX.Y.Z-development`。版本汇总卡记录精确分支，并指向项目 Resources 的固定本机目录（`in_place`）。卡片和评论不复制机器路径，也不靠描述变更执行目录。
- 同版所有子 Issue 在该目录和版本分支上串行处理。不为每张卡另开分支或 worktree。需独立验证或并行隔离时，先确认起点、范围、回收目标和清理条件；不自行切分支、覆盖差异或清空缓存。
- 派发前核对项目目录、daemon、Agent 和活动 Run；开工前核对实际 Git 根、分支和继承差异。目录或分支不符时暂停该 Run，报告预期和实际值，保留当前分支。发现重叠写入时按[共享 checkout 边界](README.md#共享-checkout-的实际写入边界)处理冲突路径。Run 终态和依赖放行按[共享修复闭环](../../skills/authoring/feipi-quality-gate-diagnosis/references/repair-loop.md#runissue-与依赖)判断。
- 每个版本第一次提交保留经授权且验证通过的开发基线。后续提交也需明确授权；版本分支不是发布分支，合并、推送、打 tag 和正式发布仍按 [发行流程](../release/README.md)。

## 两种 Issue

| 类型 | 标题与正文 |
| --- | --- |
| 版本汇总卡 | `Feipi Session Browser vX.Y.Z｜研发与交付汇总`。记录开发分支、固定目录资源和一句版本目标；核心改动每项一句，详情按同序补充影响，必要时写发布影响或待决事项。 |
| 子 Issue | 对应一个可独立验收的交付目标，挂到版本汇总卡下。Description 只写长期目标、范围和不做什么；不要把首轮修复的要求写进正文。 |

用户可以直接在 Codex 说问题，无需编号。先在当前版本下查同范围子卡，有则复用，无则创建；只登记时回报卡号与范围，不启动 Agent。相同范围的下一轮开新评论，对其中一轮的补充回复该评论；交付目标变了才新开子卡。不要在父卡直接触发修复。

## 每轮修复：评论登记，明确开工才派发

1. 首轮和后续轮都在子卡评论里写 **现象／复现、期望、验收**。只登记用 `/note`，不提及 Agent；不粘贴真实会话、凭据或运行数据。
2. 用户明确要求开工后，回复该轮需求评论。在 Multica 的 `@` 候选中选择项目工程执行 Agent（本项目当前为 `session-browser-agent`），CLI 用平台核实的 Agent UUID；不粘贴普通文本、不加 `/note`、不重复触发。单轮 Run 不依赖给整卡设置常驻 Assignee。
3. 看触发预览，再以对应评论的 Run 回执确认是否启动；已有冲突 Run 或别的执行者在写时不重复发送。Agent 在触发线程中回填改动、验证和剩余问题，不把 Run 终态当作验收，不自行宣布已发布。
4. 提交待验收前，Agent 按[共享修复闭环的必验项](../../skills/authoring/feipi-quality-gate-diagnosis/references/repair-loop.md#必验项和交付条件)自验并附证据。阻塞时在同一触发线程说明缺项及恢复条件。

## 临时注入与加载预算

仅在完整 Multica 任务环境、合法 UUID 身份及原生标记包裹的单个尾块同时成立时，才按
[policy manifest](../../harness/agent-policy.manifest.yaml) 的 `multica_runtime_bytes` 单独计费。
HEAD 和 index 都不得含尾块。未知、损坏或持久化的标记由 `agent.documentation` 拒绝。
该检查验证格式和环境一致性，不是密码学认证，不能据此把产品缺陷归为平台重试。

[`project_doc_max_bytes`](../../.codex/config.toml) 容纳完整物理指令和安全余量，不放宽
`size_limits` 的源码限制。不把尾块纳入 Git，不读取或打印 token，不改个人配置或原生注入器。
