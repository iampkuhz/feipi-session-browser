# 开发与仓库结构

安装和日常使用见[首页](../../README.md)。本页只面向修改代码、运行检查的贡献者。

## 开发环境与验证

开发只支持 Apple Silicon macOS 和原生 JDK 25；Gradle Wrapper 和 Gate 自动发现 JDK，错误的显式 `JAVA_HOME` 不回退。排查时运行
`./java/gradlew -p java --version`，确认 Launcher JVM 和 Daemon JVM 均为 25；显式设置时也可运行
`"$JAVA_HOME/bin/java" -version`。完整发现逻辑见 `scripts/harness/java_env.sh`。

```bash
# 首次或锁定环境变化时，从仓库根执行
UV_PROJECT_ENVIRONMENT="$PWD/.local/python/venv" uv sync --project scripts --frozen --extra dev
./scripts/session-browser.sh deps
```

## 日常小改

定位改动和相邻测试后，选一个能证明效果的命令。这里是**反馈**，不扫整个脏工作区、不生成交付 receipt。

| 改动 | 就地反馈（从仓库根运行） |
|---|---|
| 普通 Markdown | `git diff HEAD --check -- <path>`；新文件直接审阅，修改链接时核对目标 |
| 局部 Java | 先按下文选模块静态检查和精确路径规则；通过后用 `./java/gradlew -p java :java:<module>:test --tests '*<TestClass>'` 确认原失败 |
| 页面样式/交互 | `npm --prefix java/tests/playwright test -- <相邻-spec>`；共享样式选受影响的多个 spec。结构修改可选相邻 Web 资源契约测试 |
| 工程脚本 | Shell 用 `bash -n -- <path>`，行为改动跑相邻测试。Python 先按下文检查格式和 lint，再用 `.local/python/venv/bin/python -m pytest -c scripts/pyproject.toml --rootdir . -n 0 <test-path>` 确认原失败；无运行行为时不强制测试 |
| 共享契约 | OpenSpec 和实际消费者的定向测试；不把局部证据当交付 |

### Java 静态反馈

修改 Java 时，按改动范围读 [Java Skill](../../skills/authoring/feipi-java-feature-dev/SKILL.md) 转引的代码规约。
`test --tests` 不承接格式、Checkstyle、PMD、DocLint 或 record component Javadoc；不能把单测试通过当作这些规则通过。
只选改动所属模块，不从整个脏工作区收集路径。修改 main 源码时，先运行既有原生任务（没有产品 `test`）：

```bash
./java/gradlew -p java :java:<module>:spotlessCheck :java:<module>:checkstyleMain :java:<module>:pmdMain :java:<module>:javadoc
```

仅改 test 源码时选 `:java:<module>:spotlessCheck :java:<module>:checkstyleTest`；不额外跑 main 的 PMD/Javadoc。
这些工具最小配置边界是模块/source set，不声称逐文件检查。注释语言、record component 中文 `@param`、PMD suppression 用既有聚合入口和 JavaExec 的原生 `--args`；显式传本次精确 `--paths`，不省略成全仓扫描：

```bash
env -u QUALITY_CHANGED_FILES ./java/gradlew -p java :java:tests:quality-gates:runJavaQualityGates \
  --args="--repo-root '$PWD' --paths 'java/<module>/src/main/java/<changed-file>.java' --rules java-comment-language,record-component-javadocs,no-pmd-suppressions --report-file '$PWD/java/tests/quality-gates/build/reports/java-quality-gates/summary.json'"
```

`--paths` 支持逗号分隔的多个文件或所属目录；仅改 test 时使用对应 test 路径。清除本次命令继承的 `QUALITY_CHANGED_FILES`，避免旧筛选与显式路径相交而漏查。
只设 `QUALITY_CHANGED_FILES` **不能**收窄注释语言规则，它按既有契约检查传入的所有路径；不为局部反馈修改该全量保障。删除文件不作为现存候选，无现存相关输入时不伪称规则已检查；核对摘要中的各 rule 候选数。
格式/静态规则通过后才跑原失败单点，再按消费者扩大回归；纯注释修改不强制无关行为测试。
不使用 root `check` 作为每次编辑反馈，也不把 `spotlessApply` 或自动修复挂入检查。最终交付仍按下文完整 Gate。

### 清理已替代的实现

先区分正式使用方、仅测试使用方和未找到使用方。测试、fixture、质量基线不是产品入口；但测试可能在守护对外 API 或安全契约，不能仅凭「只在测试中命中」删除。

```bash
# 查 Java 方法、文件名、data-action、CSS 类或路由；每次换成实际候选。
symbol=wrapInDiv
git grep -n -w -F "$symbol" -- ':(glob)java/**/src/main/**' ':!java/tests/**'
git grep -n -w -F "$symbol" -- ':(glob)java/**/src/test/**' java/tests
git grep -n -w -F "$symbol" -- docs openspec README.md

# 可选静态审计；版本固定，依赖只安装到忽略目录，不加入产品或 Gate。
tools="$PWD/tmp/session-static-tools"
npm install --prefix "$tools" --no-audit --no-fund eslint@9.39.1 postcss@8.5.6 postcss-selector-parser@7.1.0
node java/tests/playwright/audit-session-static.cjs "$tools"
```

- JS 按模板加载顺序组合经典脚本，由 ESLint 找未使用绑定。还要查其他页面、`window` 导出、字符串回调及事件触发元素；删完根节点再查其依赖。未加载的整份资产用路径搜索确认。
- PostCSS 逐个拆分选择器，`test-only` 表示只找到测试字面量，`no-literal` 表示连测试字面量也没有。先排除动态拼接、条件状态、模板、Java 生成 HTML 与离线导出，再删对应分支；不把报告整批自动删除。
- Java 用模块的 `pmdMain` 找未使用的私有方法、字段和局部变量；对包可见或公开成员用上述分域搜索，并核查路由、序列化、模板注册、反射和对外文档。只有废弃的实现和只覆盖该实现的测试可以一起删；保留对当前行为的验证。
- 删后复测实际消费者。必要时用 Playwright 的 Chromium JS/CSS 覆盖，以及对运行中服务采集的 JaCoCo 跟踪辅助反证；不要把未命中或单元测试覆盖率当作删除结论。

### Python 静态反馈

`ruff check` 不检查格式；修改 Python 后先对精确路径同时检查格式和 lint，失败先修复，不继续重测试。
保留显式配置避免根目录缓存；多文件可列出多个路径，含空格的路径需 shell 引号：

```bash
.local/python/venv/bin/ruff format --check --config scripts/pyproject.toml <path> &&
.local/python/venv/bin/ruff check --config scripts/pyproject.toml <path>
```

## 失败后的修复反馈

按共享[修复闭环](../../skills/authoring/feipi-quality-gate-diagnosis/references/repair-loop.md)选择复现、相关回归和交付检查。
相关回归包含实际消费者。例如修改 Gate check 模块时，除领域用例外，还检查
[`test_shared_cli.py`](../../scripts/tests/checks/test_shared_cli.py) 的公共入口契约。

### 共享 checkout 的实际写入边界

局部修复前用 `pwd`、`git rev-parse --show-toplevel`、`git status --short` 和精确路径 diff 核对任务范围、继承差异及重叠文件；只读必要片段，不展开个人配置或会话。已有差异不能据文件名归为本任务，后续只追加本任务必要 hunk。范围与来源写在现有 tasks/任务评论中即可，不要求用户逐小步登记。

最终验证前停止本轮编辑，核对已知活动写入与交付路径是否重叠。Agent 数量、Run 终态和 active-change 状态只作线索。
有实际冲突或 Gate 报告输入漂移时，才按[输入漂移与写入冲突](../gates/gate-control-plane.md#输入漂移与写入冲突)定位相关进程。
重叠写入未解除时保留证据，先推进不重叠部分。保留其他执行者的内容和运行中的个人服务，目录归属仍以实际证据判断。

### 共同环境迟滞

Git、模拟 Node 子进程和浏览器同时变慢时，按 [Gate 执行环境诊断](../gates/gate-control-plane.md#执行环境诊断)核对共因。单项断言失败沿[修复闭环](#失败后的修复反馈)定位。

## Git 交付

- 先确定本轮交付目标和停点。明确只做本地运行、提交或合并时，记录实际 checkout、分支或产物及适用验证，在约定停点验收。跨 Run 须交接可取回的候选。默认远端主干为 `origin/main`，已授权改动通过[最终交付验证](#最终交付验证)后由交付责任方精确提交和推送。只读角色遵守原有写入边界。
- 交付到远端主干时，创建或复用目标正确的 PR。用 PR 的实际 base、head 和试合并树匹配独立复验，取得适用的 Quality 和审查。变更后先复验受影响范围。默认使用 GitHub Merge commit，核对当前已验 head 后合入。回读远端，确认合入提交在目标主干可达且第二父提交是已验 head。
- 用户指定仅推开发分支或停在 PR 时，按约定留证。门禁阻断时记录候选实际同步位置和缺项。Multica 的版本整合和四席交接按[版本协作](multica.md)。[正式发行](../release/README.md#发行流程)仍须明确授权并通过现有审批。

## 最终交付验证

按 [AGENTS.md](../../AGENTS.md) 运行交付 Gate，不传 `--base` 或 selector。它覆盖 staged、unstaged、untracked 路径的**当前工作树内容**；不证明与工作树不同的部分暂存版本。
未验证的其他差异仍在范围内；输入变化需重跑，历史 receipt 不复用。Gradle 的
`UP-TO-DATE`/`FROM-CACHE` 是由原生输入和工具环境判定的复用，不是测试重跑。
产品测试以本轮 `javaBuildVerification` 根 `check` 的全模块测试与零跳过检查为准。未承接时运行
`./scripts/session-browser.sh test`，不重复执行已承接的测试。改 build 配置另验 `java-build` target。
浏览器最终仍用原生发现完整套件；纯 Web 测试或测试模块构建不启动运行分发。Framework 对已知叶子按实际消费者发现测试，共享或未知输入仍走整套；不要把局部 spec 当全量。更多 Gate 用法见 [Gate CLI](../gates/gate-control-plane.md)。

验证期间输入变化或浏览器出现同源资源故障时，按 [Gate 状态与证据](../gates/gate-control-plane.md#状态进度与证据)识别失效范围。稳定相关输入后再验证。

交付沿用现有任务评论或报告，清楚列出：本 Run 身份及新增 hunk/文件、继承但未由本 Run 修改的差异、局部命令与最终整个工作区 Gate 的各自范围、有效 receipt/输入指纹、未解决问题及下一责任方。最终 Gate 通过也不意味着继承差异是本 Run 所写或已获用户验收。失败/失效的 receipt 和原日志保留；附件脱敏副本附原件 SHA256、原结果/输入指纹和副本清单，不用副本哈希替代原件身份。附件补交不重跑未变输入的产品测试。

`session-browser.sh` 只直接处理 `deps` 和 `test`；`serve` 启动前先执行 `:java:app-cli:installDist` 的 Gradle 增量构建（不运行测试），并由 Java CLI 安全替换同端口且可识别的旧 serve 进程，其他子命令原样转发给 Java CLI。详细工程规则见 [AGENTS.md](../../AGENTS.md)，脚本说明见 [scripts/README.md](../../scripts/README.md)。

源码入口读取 Gradle 的可变分发目录。需要继续开发、跑 Gate 或重新构建时，不要把它作为持续运行的日常实例；并行构建会改写已启动 JVM 正在读取的 JAR。日常使用按[本机安装](../release/README.md#安装与重建索引)在稳定安装目录启动 `bin/run serve`，默认索引与会话源不变。

修改启动链时，用 `scanCommandSmoke` 检查真实启动：它通过公开 `serve --port 0` 消费合成会话源、临时索引与终端返回的地址，不需要手工构建 launcher 或指定固定端口。

Python 项目配置和 pre-commit 配置集中在 `scripts/`；从仓库根安装或运行 hooks 时必须显式指定配置：

```bash
UV_PROJECT_ENVIRONMENT="$PWD/.local/python/venv" uv run --project scripts --frozen --extra dev pre-commit install --config scripts/.pre-commit-config.yaml
UV_PROJECT_ENVIRONMENT="$PWD/.local/python/venv" uv run --project scripts --frozen --extra dev pre-commit run --config scripts/.pre-commit-config.yaml --all-files
```

已有 pre-commit 管理的 hook 需要用新配置重新安装；不要使用强制覆盖参数替换自定义 hook。运行 hooks 可能修改代码格式，执行后检查 diff。

## 目录职责

GitHub 顶层固定为 **10 个目录 + 3 个文件**：`.agents/`、`.claude/`、`.codex/`、`.github/`、`docs/`、`harness/`、`java/`、`openspec/`、`scripts/`、`skills/`，以及 `.gitignore`、`AGENTS.md`、`README.md`。本地 ignored 缓存和运行数据不计入，不为旧入口保留转发文件或软链接。

| 目录 | 职责 |
|---|---|
| `java/` | 产品模块、Java 测试与 Java 质量规则 |
| `java/gradle/` | Wrapper、构建约定、版本目录与根依赖锁 |
| `java/gradle/config/` | Java 架构、Checkstyle、PMD 与 CPD 策略 |
| `java/tests/quality-gates/config/` | Web 质量基线 |
| `scripts/gates/config/` | Python/Java 共用术语表 |
| `docs/examples/` | 用户环境变量示例 |
| `scripts/` | 启动入口、质量检查、发布与工程脚本 |
| `scripts/tests/` | Python 工程工具与脚本测试 |
| `java/tests/` | Java 契约、浏览器测试与共享产品 fixture |
| `docs/` | 使用导航、开发说明、设计与截图资源 |
| `openspec/` | 长期规格与本地变更规划 |
| `harness/`、`skills/` | 共享 agent 策略与工作流程 |
| `.claude/`、`.codex/`、`.agents/` | 各客户端入口 |

Python 工具入口通过显式项目与配置路径发现，不在根目录保留转发配置。根项目依赖锁集中在 `java/gradle/dependency-locks/root.lockfile`；`java/settings-gradle.lockfile` 保留 Gradle 默认位置，子项目依赖锁仍由各模块管理。

## 本地产物与安全清理

- `.local/python/`：venv、工具缓存与 coverage；不是产品数据。
- `.local/gradle/`：根 Gradle 构建目录和项目缓存。
- `java/**/build/`：模块构建输出；删除后需要重新构建 launcher。
- `java/tests/playwright/node_modules/`：浏览器测试依赖。
- `tmp/`：本地任务计划、Gate/Hook/Playwright 运行记录。`FEIPI_AGENT_RUNTIME_ROOT` 未设置时，Playwright fallback 到 `tmp/agent-runtime/`。

`.gitignore` 不是删除白名单：被忽略的 `.env`、IDE 设置、SQLite 索引、工作树和 OpenSpec 变更可能有保留价值。不要直接使用 `git clean -fdX` 清空所有忽略项；先确认归属与运行状态，只删除明确可再生且未被使用的产物。

检查是否存在已跟踪的忽略项：

```bash
git ls-files -ci --exclude-standard
python3 scripts/gates/cli.py run --mode incremental --gate repositoryBoundaryAudit
```

删除本地忽略文件不会改变 GitHub 的目录列表；只有 tracked 文件的结构调整会影响主页。

源码版本的唯一真源是 `java/gradle/VERSION`；发行包内仍为根目录 `VERSION`，CLI 版本和用户命令保持不变。

工程子任务见[原生委派入口](../agent-runtime.md#原生-subagent-委派)。
