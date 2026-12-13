# Feipi Session Browser — Agent 工程规则

- 仅在显式调用 `$feitato-mode` 时按[项目安装入口](docs/agent-runtime.md#feitato-mode)选路；以下项目护栏始终生效。
- 简体中文沟通；标识符、命令、路径、API 和工具名用英文。先定位再最小读取。每次汇报按 `$feipi-interaction-review-output` 自检。
- 真实 session 等敏感数据不得入仓；授权本机核对按[隐私规则](skills/authoring/feipi-privacy-redaction-dev/references/redaction-policy.md#本机原文核对)。
- 开发、构建、验证与产品运行只支持 Apple Silicon macOS（arm64）；不要保留或新增其他平台的兼容分支、launcher、产物和对应测试。
- 小改按[日常小改](docs/development/README.md#日常小改)直接做，不用 OpenSpec 或委派。非平凡产品、跨模块、agent、harness、Gate 或 Hook 契约变更用 `$feipi-openspec-orchestrate-change`。
- 复杂任务或单次多任务按[原生委派入口](docs/agent-runtime.md#原生-subagent-委派)分责，主线程复核；受宿主限制时不得绕过。
- 按[修复闭环](skills/authoring/feipi-quality-gate-diagnosis/references/repair-loop.md)自验必验项，缺证据不提交待验收。提交或交接前检查 diff，显式运行整个工作区的 `python3 scripts/gates/cli.py run --mode incremental`。局部反馈、旧 receipt 不替代交付；FAIL、BLOCKED、未运行或跳过不得称 PASS，不新增 skip/skipif/fixme。[产品测试与构建检查](docs/development/README.md#最终交付验证)。
- 只在当前 checkout 工作，不回滚他人改动，不 stash/reset/rebase/force。已授权的改动按[Git 交付](docs/development/README.md#git-交付)提交、推送及推进目标主干。不提交 ignored 文件，`openspec/changes/*` 不得 `git add -f`。
- Codex 版本协作按 [Multica](docs/development/multica.md)。涉及索引生命周期、版本切换或正式发布时，先读[发行与索引约束](docs/release/README.md#发行流程)。
