# macOS arm64 发行与本机安装

开发、构建、验证和运行只支持 **Apple Silicon（macOS arm64）**。发行包内置 Java，未签名、未公证。

## 安装与重建索引

1. 从可信 [GitHub Release](https://github.com/iampkuhz/feipi-session-browser/releases) 下载归档和 `MANIFEST.SHA256`。用 `shasum -a 256 <归档>` 和 `wc -c < <归档>` 对照清单中的摘要和字节数。
2. 停止正在运行的服务，将新归档解压到空目录，从解压后的 `app-cli` 目录运行 `./bin/run serve`，打开终端显示的地址。
3. 每个版本默认使用 `~/Library/Application Support/feipi/session-browser/<VERSION>`。新版从原始会话重建索引，不读取、迁移或删除旧版索引。若用 `--index-dir` 或 `INDEX_DIR`，为新版指定新的空目录。

## 扫描失败排查

先找终端中的 `code=`，不要只看 `errors=`。例如，`SOURCE_ACCESS_DENIED` 指向文件权限，`CODEX_HISTORY_PARENT_CONFLICT` 指向 Codex 继承历史中的父会话标识冲突，`SCAN_JVM_OUT_OF_MEMORY` 表示 JVM 因内存不足中止扫描。按同条日志或摘要中的 `hint` 排查。普通解析诊断有已知行号时才报告行号；JVM 致命错误会额外给出异常类型和有限的代码栈帧。

扫描报告 `quarantined=N source=codex code=INVALID_UTF8` 时，表示本轮发现 N 个无法按 UTF-8 读取的本机 Codex rollout。有效会话可一次性发布，被隔离的文件不会被重写或删除；混合批次成功发布时也不会继续显示已损坏 rollout 的旧索引。能明确归属的附属子 rollout 同样计入隔离数，其活动和用量不会归入仍有效的父会话。若本轮没有任何有效候选，或者出现其他扫描错误，保留之前已发布的数据，不发布本轮结果。修复来源后可用相同索引目录重跑。

如果日志是「Codex 子会话已跳过，父会话继续扫描」，只有父关系校验失败的附属子会话被隔离；不统计该子会话的活动或用量，父会话和其他有效会话仍可发布。日志中的 `event[0]` / `event[1]` 是从零开始的事件序号，不是 JSONL 行号。反馈时提供 Codex 版本、错误码和字段说明即可，无需提供会话正文或字段值。

如需隔离单一来源，先停止占用扫描锁的 `serve`，再用发行包运行例如 `./bin/run scan --agent codex`（源码入口为 `./scripts/session-browser.sh scan --agent codex`）。反馈时附上应用版本、`scanLogId`、`source`、`phase`、`code` 和已有的行号或代码栈帧即可，不必发送原始会话、绝对路径或凭据。初始化阶段尚未建立扫描记录时，`scanLogId` 不可用。

扫描成功但计量不完整时，可以用 `./bin/run scan --full --agent codex --token-audit --index-dir <新索引目录>` 单独核对。终端打印 `TOKEN_AUDIT`、批次号、受影响会话数和报告文件名；在同一索引目录打开 `token-audit-<scanLogId>.tsv` 查看四段计量状态、脱敏会话引用和原因码。`mixed` 表示一段同时包含不同的计量状态；`TOKEN_PROVENANCE_UNRESOLVED` 表示缺口尚未细分，不等于扫描失败。报告默认不生成，只供本机核对；反馈时只分享脱敏摘要。

## 发行流程

每版使用全新索引目录，从原始会话源重建。索引与运行状态不跨版本复用；不实现旧索引迁移、旧版回滚或跨版本兼容。
发布不读取、迁移或删除旧索引，不改变当前会话源解析、安全校验与同版本正常增量扫描。

Sessions 逐调用调查要求第 9 版索引。若源码开发实例仍指向旧索引，请用 `--index-dir` 选一个新的空目录并从原始来源重新扫描。旧目录和会话源保留原状。

`java/gradle/VERSION` 是版本唯一真源。Quality 在同一个 macOS arm64 job 中选择并运行一档 Gate：一般文档和脚本变更走 incremental；Java、发布链变更及手动和 tag 运行走 full。Release 复用 Quality 的 full 路径：根 `check` 通过后只构建 `runtimeDistTar`，再解包启动并封存唯一候选。Java Quality 仅用于人工请求的专项报告。

发行候选的代码按[Git 交付](../development/README.md#git-交付)推进。正式发布须明确授权，先把包含 `VERSION` 的发行提交合入远端 `main`，再从该提交创建并推送 `v<VERSION>` tag。
Release 在构建前和人工审批后各从远端读取 `main`，确认 tag 的精确提交仍在 `main` 历史中。独立分支仍可手动运行 `publish=false` 验证候选，不创建 tag、draft 或 public Release。

Quality 在封存候选的同一个 job 登记 artifact ID 与 SHA/run/attempt，不另排候选登记 runner。Release 审批页按[发布审阅规格](../../openspec/specs/github-release-pipeline/spec.md#requirement-精简发布审阅与统一-ci-运行时)显示候选身份、验收与审批状态，不展示 Gradle 调用表。发布构建成功时只上传候选；失败时保留已有 Gate 回执及可用的合成浏览器诊断。独立 Quality 仍保留 Gradle 摘要和 Gate 回执。三个工作流的 JavaScript Actions 统一使用声明 Node.js 24 的固定提交；Playwright 也显式使用 arm64 Node.js 24，不依赖 runner 默认版本。

受保护的 `github-release` 环境批准后，发布 job 按**唯一 ID**下载并重新验证候选及远端 tag，再创建 draft、上传并回读全部资产核对名称、大小和 SHA-256，最后公开。不复用旧尝试、不重新构建，不覆盖同名 draft/Release，也不删除或移动 tag。已有不完整 draft 必须由有权限的维护者明确处置。已有 tag 和历史运行仍使用其原始工作流；要检查新流程，先在新提交上运行 `publish=false`。

候选与公开资产都是四个文件：

| 文件 | 内容 |
|---|---|
| `app-cli-VERSION-runtime-macos-arm64.tar.gz` | `app-cli/{VERSION,bin/run,runtime/bin/java,app/lib/*.jar}`，内置 Java 与目标 SQLite native |
| `MANIFEST.SHA256` | 单行 `SHA256  SIZE  FILENAME` |
| `<完整归档名>.provenance.json` | 可信源码、运行身份、平台与归档大小/摘要 |
| `<完整归档名>.smoke.json` | 同一身份、真实宿主、版本/帮助、无扫描 `serve` 帮助及 JVM home 隔离证据 |

生产者从 Gradle 输出 `app-cli-runtime-VERSION.tgz` 流式复制到私有暂存并散列实际字节，不重打包。安全解包在写入前拒绝绝对路径、`..`、反斜线、重复或大小写冲突、文件遮蔽目录、链接及特殊文件。只从解包目录执行真实 `bin/run`，禁止外部 Java，且实际验证 `serve --no-scan --help` 所用 JVM home 与独立索引；不读取真实会话源。根 `check` 的运行时用例使用同一打包内容，检查 SQLite JAR 只含目标 native，再验证隔离合成源自动扫描与 Web 启动。凭据不是密码签名，信任边界是受保护 workflow 与可信 artifact ID。

## 工程入口

工具仅使用 Python 标准库，不进入产品运行链。所有候选命令均显式提供可信 `--version VERSION --source-sha SHA --run-id ID --run-attempt ATTEMPT`。

- `python3 scripts/release/release_pipeline_helpers.py prepare --dist-dir <Gradle 输出> --output-dir <新目录> <identity>`：仅在原生 macOS arm64 运行，失败不留下可消费候选。
- `python3 scripts/release/release_pipeline_helpers.py verify-candidate --candidate-dir <目录> <identity>`：复核四文件、身份、字节、安全结构及实际启动凭据。
- `scripts/release/create-release-candidate.sh verify`：只检查本地 VERSION、工作区和 tag，不构建；发布 Gate 在 GitHub 执行。创建或推送正式 annotated tag 与公开发布均遵循上文的发行授权和审批。
