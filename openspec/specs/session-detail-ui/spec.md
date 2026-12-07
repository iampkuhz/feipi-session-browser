# Session Detail UI Spec

## Requirements

### Requirement: 单页会话工作区

Session Detail 由本地服务提供在线运行分析；下载的 HTML/MHTML 是另行打开的静态离线档案。在线页面自上而下为会话身份与指标、Token 分析、执行过程三段。指标与分析直接显示；唯一执行过程以轮次为行，展开动作、失败和原文。不提供并列的轮次、Token 或原文标签页。

在线界面与离线档案只维护桌面布局，浏览器验收覆盖 1024 CSS px 及以上的桌面窗口，不设小设备专用布局。

#### Scenario: 会话摘要展示

页面必须展示：
- Session 标题。
- 默认保留 Agent、标题、有来源的会话开始时刻，以及有内容时的首问入口；模型标签、project、其他会话时间、session id 与源文件路径放入可键盘展开的会话信息。模型名须在容器内完整换行，保留源文件路径复制入口。
- 页头常显四张原生指标卡，分别呈现 Token 总量、输入端缓存命中率、本地记录工作量和耗时。主值及多个相关子值直接可读。
- Total Tokens 二级指标：Fresh、Cache Read、Cache Write、Output。
- Cache Health 二级指标：Input-side Tokens、Low-cache Rounds、Fresh Spike Rounds。
- Workload 二级指标：Main records、Subagent records、Tool Calls、Subagent Runs；记录数不是可证明的模型调用数。
- 耗时卡以源任务活动为主值，使用明确的任务窗口；墙钟时长、Agent Turn 累计工作量、模型和工具执行是分别有来源的子值，缺测不从差值推算。实测零和未知必须区分。会话开始时刻与耗时卡分开；只在来源明确记录启动时称为启动时间，时刻与时长不得混为一个值。

每个主 KPI 卡最多渲染 4 个二级指标。Hero 区在索引或 parser 已解析 JSONL 源路径时，必须以 `Session file` 行展示本地路径，并提供 `data-action="copy"` 与 `data-copy-text` 复制按钮；没有路径时省略该行。

#### Scenario: Token 组件提取

Token 指标必须只使用 5 个当前组件字段：
- Fresh：互斥的新输入组件，用于展示合计。
- Cache Read：provider 上报的缓存读取输入 token。
- Cache Write：provider 上报的缓存创建/写入输入 token。
- Output：provider 上报的可见输出 token。
- Total：`Fresh + Cache Read + Cache Write + Output`。

当 provider 的 Cache Read 是 input tokens 子集时，例如 OpenAI/Codex `cached_input_tokens`，Fresh 必须按 `input_tokens - cached_input_tokens` 计算，并用于 tokenbar、Total、Fresh spike、round tooltip。Provider Request Input 可在 attribution 摘要或 provider 计量元数据中单独展示，但不得和它的缓存子集并列叠加为 Fresh。Codex 中，带明确响应身份的 `token_usage_record` 形成独立模型调用行；仅有旧版累计计数时，有正向组件增量且能闭合的 `event_msg.token_count` 可作为边界。重复计数或与响应计量互为镜像的快照不得重复生成调用或累计 token。缺少可靠边界的记录保留为逻辑分组，不计作已验证模型调用。

#### Scenario: Analysis cards 展示

Token 分析直接展示 Agents Breakdown 和 Context Budget。桌面布局左为 Agent 候选表、右为关联图表；构成图例简短，顺序及色标与图一致。`main agent` 是首个候选，后面列出 subagent runs。切换候选项时，关联 Token 信息必须同步切换。没有该 Agent 的轮次样点时仍展示可归属的会话总量，不伪造走势。Agent 明细主列仅展示证据确认的模型调用数；没有证据时明示未确认，本地归一化记录独立于模型调用。

#### Scenario: Removed token-driver cards are absent

页面不得把 `Top Token Drivers` 或 `Call Token Footprint Distribution` 渲染为独立诊断卡。Token-driver 明细只能出现在 `Agents Breakdown` 的 tooltip 或候选行 metadata。相关 tooltip 不得展示旧标签 `Call Tokens`、`Call Token Footprint`、`Top Call`、`Top Lane` 或原始 main/subagent split 文案。

#### Scenario: Trace 列表

页面必须展示轮次的纵向列表，五列为轮次标识、摘要、本行 Token、原文入口和时间／耗时。独立展示来源时间点与已观测的对应耗时；缺测明确标记，不以相邻记录时间差或父任务时长代替。异常状态与缺失证据随摘要显示，不设独立信号列或空占位；没有观察到失败不等于会话成功。本地归一化记录数不代表已验证模型调用数。Round token bars 必须使用全宽灰色 track，并按当前 session 中最大 round token total 缩放彩色 token mix。

明确的 round 深链必须定位并展开目标；首次进入执行过程不预取各轮工具原文。

#### Scenario: Trace 控制

页面必须提供 All / Failed 状态过滤，以及 Expand All / Collapse All 按钮。Failed 过滤必须展示 failed rounds 和包含任意 failure signal 的 rounds。过滤状态必须反映到 `trace_status` URL 参数；选中轮次时使用 `round` 定位；不再写入视图切换参数。

#### Scenario: 行内 round detail

round 展开后必须展示：
- User prompt 摘要。
- Assistant response 摘要。
- 源 block 存在时展示 Assistant Thinking 与 Assistant Text 事件行。
- Tool call 行，将动作类别与 status、duration 并列。具体命令、完整参数与结果进入按需证据，不在 Summary 中展开 JS 包装代码。duration 只使用来源观测，使用秒或分秒表达；未知不补零，显式零不回退到时间戳差值；毫秒摘要为零而纳秒正值时仍区分于零和未知。
- 多工具声明只表示同一来源组，不凭同一 block 或相邻 timestamp 宣称 Parallel Tool Group。只有可靠起止区间才可讨论实际重叠。
- Subagent run 行，带局部 expand/collapse-all 控制和每个 subround 的展开/折叠开关。
- Failed tool error 摘要。
- 仅在存在 payload data 时展示 payload 按钮。

Expanded timeline 不渲染独立的 LLM summary card 或 LLM call card。单调用行的 Request/Response 不在展开内容中重复；多记录分组在展开后提供各成员的 Request/Response，正文及归因沿用同一弹框。

Assistant thinking、assistant text 和不可用处理事件行必须使用与 tool call 行一致的紧凑单行高度。Assistant text row payload 只包含 assistant text/thinking 内容；同一 model response 中的 tool_use commands 必须由独立 tool call 行展示，不得在 assistant text row payload 中重复。展开 detail 面板必须和展开 round 行、下一条 round 行保持可见间距。

Codex rollouts 中，同一 assistant 文案如果同时出现在 `event_msg.agent_message` 和 `response_item.message role=assistant`，Session Detail 必须把两者关联为一个 assistant text 事件。存在 `response_item.message` 时它是 canonical payload source；`event_msg.agent_message` 只作为 UI/status mirror 或缺省展示来源，不得生成第二条相同 timeline row。

Codex rollouts 中，父线程通过 `spawn_agent` tool 创建子线程且 child rollout 暴露 `session_meta.source.subagent.thread_spawn.parent_thread_id` 等稳定证据时，Session Detail 必须把 child LLM calls 和 child tools 归属为 `scope="subagent"`，设置稳定 `subagent_id` 和 `parent_tool_call_id`，并用父 `spawn_agent` tool output 填充 `subagent_summary`。父 main agent 的 token、tool 和 attribution totals 不得吞并 child 内部 LLM calls 或 tools；缺少稳定可见证据时不得从隐藏 runtime 推断 subagent。

单调用的 round row 与 subagent call row 分别提供 `Request` 和 `Response`，在同一正文弹框内按需展开对应的输入或输出归因。多记录分组须展开后按调用查看，不把某个成员的归因当作整组归因。每个 subagent round summary row 必须可独立点击并支持键盘展开/折叠。

Trace 按会话内分页顺序统一显示 R 行；该行号不是全局调用序号，模型响应是否有证据另行标明。正文和归因须使用当前行及稳定调用身份定位；兼容接口保留 round-local 索引，不将其显示为全局调用编号。

Expanded round row 状态线必须绘制在该 row 边界内，不得覆盖相邻 row 边框。

#### Scenario: 轮次内的原文与弹框

执行过程以轮次和工具为原文入口；附属折叠索引按 Agent 和本地响应记录提供输入与输出，按需翻页。正文与归因复用同一弹框；不得为了绘制索引预载每条原文。

Request attribution bucket details 必须展示可解释、可检查的重建 request sources。Claude Code 的 `API messages 数组` bucket 必须按当前 LLM call 边界重建：当前 call 之前的 assistant `request_full`、assistant text/tool_use，以及当前 call 的 `request_full`，并在当前 assistant response 前停止，排除未来 rounds。聚合 token 必须汇总每条 item 的完整 `content_token_estimate`，不得用截断 preview 重新估算。bucket 必须说明它代表 Anthropic API `messages` request 字段，并列出 role、content type、可选 tool name、token estimate 和 content preview。本地日志或重建上下文中有原文时，detail item 必须支持二级展开查看完整内容。

`内置系统提示` bucket 捕获到可见 `<system-reminder>` 内容时必须展示脱敏 preview；未捕获可见内容时必须展示明确的不可用/估算说明，不得留空。

Claude Code request attribution 的 `tool_definitions` bucket 必须表示 request 侧发送给模型的工具定义，不得表示 response 侧实际调用过的 tool call。session JSONL 包含 `agent-setting` 事件时，主 agent call 必须先解析 `<cwd>/.claude/agents/{agent}.md`，再解析 `~/.claude/agents/{agent}.md`，并在存在显式 `tools:` frontmatter 时使用该 agent 文件。Subagent call 必须从父 `Agent` tool call metadata 解析具体 subagent type，并使用该 subagent 自己的 agent 文件。没有 custom agent 设置、subagent type、可读定义文件或显式 `tools:` 列表时，必须使用完整 Claude Code builtin tool registry。不得从 `tool_calls_raw` 或 observed tool call names 推断 `tool_definitions`。

Attribution bucket cards 在动态 modal 内必须使用与模板 payload bucket 一致的展开契约。点击 bucket header 必须展开或折叠 detail body，并同步 `hidden`、`is-expanded` 和 `aria-expanded`。

Request attribution coverage metadata 必须折叠进顶部摘要区域。`provider_request_input`、本地重建合计、coverage ratio、residual tokens 不得在底部作为独立 `覆盖率与不确定性` 区重复渲染。泛化 residual 可能来源尾注不得展示，除非有具体结构化来源支撑。

动态 attribution modal 必须使用两级 bucket detail 交互。第一次点击贡献来源 bucket 时展示紧凑子分类卡片；子分类卡片折叠高度必须一致，只展示短摘要和紧凑 metadata。点击子分类卡片后，必须在该卡片内展示所有本地可用的完整内容、raw JSON 或完整说明文本。

当 attribution bucket 没有结构化 `details`，但包含 `summary`、`source`、`count_label` 或 `content_preview` 时，modal 必须把这些字段作为缺省 detail 展示，不得渲染成不可展开或空白。

Request attribution buckets 返回 UI 前必须经过全局 token attribution taxonomy 归一化。每个 request bucket payload 必须包含 `agent_bucket_key`、`canonical_key`、`category_key`、`category_label`、`color_key` 和 `display_order`；`label` 必须使用全局中文 label。Canonical request token categories 包含：`当前用户输入`、`对话消息上下文`、`工具结果上下文`、`工具定义`、`MCP 工具元数据`、`运行上下文片段`、`系统/开发者指令`、`本地指令上下文`、`Agent/Subagent 提示`、`内置系统提示`、`Provider 会话状态`、`推理配置`、`运行时封装开销` 和 `未定位`。不同 agent 的等价 raw 输入键（例如 raw `tool_schemas`）必须归一化为同一 canonical key、label 和 `color_key=tool_definitions`。

没有 raw request body 的 Codex session，request attribution 必须从 rollout 数据重建可见 request sources。`session_meta.base_instructions` 和首个 user 前 role 为 `developer` 或 `system` 的 `response_item` message 必须进入 raw `instructions`，并在 canonical `系统/开发者指令` 分类下展示可见 source text 和结构化 bucket details。`function_call_output` 与 `custom_tool_call_output` 事件必须带入下一次 assistant request 并归入 raw `tool_outputs`，序列化后显示为 canonical `工具结果上下文`，本地可见输出文本可通过 detail expansion 查看。Provider reported `cached_input_tokens` / Cache Read 只在 request summary 中作为 `Cache Read` 和 provider accounting metadata 展示；不得创建 raw `provider_cached_context` bucket，不得参与本地重建 coverage，不得和 conversation messages、tool outputs 或 tool definitions 并列渲染。raw request `tools` 不可用时，Codex request attribution 必须使用 Codex builtin tool catalog 作为当前缺省来源，并补充 observed extra tools；不得只按 observed invoked-tool count 估算工具定义。工具定义 bucket 必须以 canonical key `tool_definitions` 输出，并展示 tool count、每个工具的 token estimate、schema/parameter preview 和本地可见完整 detail。

打开 Trace 正文时按当前调用和方向从后端 attribution API 加载归因，默认折叠在同一弹框内；初始页面不嵌入完整归因。

Qoder session 的 request attribution 可用时必须优先使用 call-scoped `full_messages_array` 重建 Claude-like API messages。该 bucket 必须包含当前 call 边界前 request 侧 user、assistant、tool_use 和 tool_result items，并汇总每个 item 的完整 `content_token_estimate`。Provider reported `cache_read_input_tokens` 只在 request summary 中作为 `Cache Read` 和 provider accounting metadata 展示；不得创建 raw `provider_cached_context` bucket，不得参与本地重建 coverage。`cache_creation_input_tokens` / Cache Write 保留在 usage summary，但不得作为额外 request-source bucket 或 request bucket denominator。Qoder 未持久化完整 available tools schema 时，attribution 必须使用 Claude-Code-like SDK 默认工具定义作为当前缺省来源，并补充 observed Qoder-only tools，而不是只按 invoked tools 估算；工具定义 bucket 必须以 canonical key `tool_definitions` 输出。

页面还必须提供 payload modal：包含 View Request / View Response / View Result 按钮、Rendered / Raw 展示模式切换、多 part 分段展示；tool result payload 的 modal subtitle 和 metadata rail 必须展示 `result tokens` 估算值。该值由 tool result 文本估算，格式为近似 token 数，并作为下一次 LLM call 的 request-pressure metadata，不得标记为 provider reported usage。modal 必须支持 backdrop click、Escape key 和 close button 关闭。

#### Scenario: MHTML 自包含导出

HTML 和 MHTML 离线导出遵循 MHTML Export Spec：保留当前会话已发布的完整记录和原生展开，不复制在线交互界面。

### Requirement: Trace rows 的 ARIA 可访问性

每个 trace row 必须是语义化 `<button type="button">` 元素，并满足：
- `aria-expanded` 反映当前展开状态（`true` 或 `false`）。
- `aria-controls` 指向关联的 trace-detail 元素 ID。
- trace-detail 元素的 `id` 必须匹配 `aria-controls`。

### Requirement: Trace events 的 payload 按钮

Attribution controls、message rows、assistant event rows 和 tool call rows 在存在 payload data 时必须渲染 payload button。按钮必须包含：
- `data-action="open-payload"`。
- 指向 payload source id 的 `data-payload-id`。

### Requirement: Shell residue gate

Session Detail 页面不得渲染：
- Sidebar Round Map（`.round-map` section）。
- Sidebar 中的 Projects / Agents navigation links。
- Topbar shell toggle buttons（sidebar toggle ☰、right panel toggle ☰、focus ●）。
- Map / Inspector / Focus layout mode buttons。
- Density toggle button。
- 可见的 disabled placeholder buttons（search、export、theme）。

### Requirement: No content-modal entry points

页面不得渲染 `content-modal` 元素或任何 `data-content-modal` 按钮。不得定义 `openContentModal` 函数。

### Requirement: Dead button gate

Session Detail 页面每个可见 `<button>` 都必须使用以下受支持的 `data-action` 值：
- `status-all`
- `status-failed`
- `toggle-all`
- `toggle-round`
- `open-payload`
- `open-trace-step`
- `close-modal`
- `close-payload`
- `copy`
- `jump-round`
- `retry-attribution`
- `retry-round`
- `toggle-sub-round`
- `toggle-subagent-rounds`
- `md-toggle`（tool result markdown toggle）

### Requirement: No removed entries

Session Detail 页面不得渲染：
- 单独的 Calls 或 Hotspots 工作区。
- 默认 Session Detail 入口中的常驻 Inspector panel。
- Round Map。
- Map / Inspector / Focus layout mode buttons。
- Density toggle button。
- 可见的 disabled placeholder buttons（search、export、theme）。
- Failed only / High token / Open selected chips。
- Message / Tool / Error type filters。
- Timeline jump input 和 Go button。
- `× Clear filter` button。
- 独立 Calls tab/table。
- 独立 Hotspots tab/cards。
- Token Usage collapsed chart。

### Requirement: Global shell simplification

Session Detail 的全局导航必须保持精简。Inspector panel 不得作为 Session Detail 页面默认第三列渲染。

### Requirement: Codex subagent diagnostics

Session Detail SHALL surface recognized Codex subagent runs through Agents Breakdown and Trace without merging child usage into the main agent.

#### Scenario: Recognized Codex subagent appears in Agents Breakdown

- **Given** a normalized Codex session includes one or more recognized subagent runs
- **When** Session Detail builds the diagnostics view model
- **Then** the `Agents Breakdown` candidate list SHALL contain `main agent` first
- **And** each Codex subagent run SHALL appear after `main agent` with its own LLM calls, footprint tokens, tools, and failures
- **And** selecting the subagent candidate SHALL switch the timeline to subagent rounds without navigating away from the card.

#### Scenario: Recognized Codex subagent appears in Trace

- **Given** a Codex round has a recognized subagent run
- **When** the Trace round is expanded
- **Then** the round SHALL show a `Subagent Run` event row
- **And** each visible subagent round summary row SHALL expose `request` and `response` attribution actions when payload ids are available.


### Requirement: Trace 内容证据与调用身份一致
Session Detail SHALL 从当前轮所引用的 inline/catalog/sequence 可见文本或工具声明生成短摘要与源时间。它 MUST NOT 使用 session 更新时间、耗时或另一轮的文本代替当前轮时间或摘要；缺失来源 SHALL 明确标记。摘要 SHALL 过滤系统上下文、工具结果及长正文并应用默认脱敏。

工具短摘要 SHALL 对契约明确且参数有效的等待读取操作说明动作含义：精确 `write_stdin` 的有效 session ID 与明确空 `chars`、精确 `wait` 的有效 cell ID 且未请求终止。非空输入、终止请求、未知工具或无效参数 SHALL 保留原摘要兜底。原工具名和完整 Input/Result SHALL 可达；摘要转换仍应用原脱敏和长度上限，不合并调用、不推断进程关系、任务完成或耗时。

有可信耗时时，执行过程 SHALL 提供默认收起的「工具耗时证据」：分上下文与计时口径展示工具名、已测累计工作量、覆盖次数及最多三个单次耗时最长的动作；点击可按稳定 ID 定位到轮次，即使动作在首屏之外。计量取同一索引全范围，不随轮次筛选或分页改变，不合并父子工作量；显式零保留，未知不补零。截断说明及累计并非会话墙钟用时的说明放在展开内容内。没有可信计时或失败信号时不显示空诊断卡、零失败结论或通用免责声明；有失败时提供首个失败的定位与已记录的结果。

本地流式内容与独立导入的已物化制品 SHALL 使用相同预览规则，优先本轮可见用户输入，其次工具计数及短操作，最后助手文本。历史用户引用 SHALL 只归属首次出现的轮次；完整 Request 仍可保留历史上下文。

#### Scenario: 纯工具轮及后续结果消费
- **WHEN** R1 声明工具 A，R2 消费 A 的结果并声明同名工具 B
- **THEN** R1 的模型 Response 与 Tool Input/Result SHALL 按 A 的身份关联，R2 SHALL 仅计 B 为新执行；可见摘要 SHALL 区分两个操作。

### Requirement: 展开区域不得重复概览工具操作
纯工具响应概览 SHALL NOT 与对应工具执行并列成为重复 timeline-item。独立助手文本、独立调用和子 Agent SHALL 保持可定位；成员操作 SHALL 绑定稳定 call ID。

#### Scenario: 按需展开与布局
- **WHEN** 用户展开 Round 的工具正文
- **THEN** Tool Input 和 Tool Result SHALL 独立按需加载并在桌面双栏展示；单页全量成员 SHALL 不显示调试式分页文案。

### Requirement: 缺失诊断和索引错误保持真实含义
诊断未提供、未加载、加载失败及测量为空 SHALL 可区分。工具计数 SHALL 解释本地归一化口径。非成功响应缺少 generation header SHALL NOT 单独被判定为换代；成功续页仍 SHALL 验证 generation，真实换代 SHALL 阻断内容合并并给出刷新路径。

#### Scenario: HTTP 错误不是索引换代
- **WHEN** 同一快照的 Round 返回无 generation header 的 HTTP 500
- **THEN** 页面 SHALL 显示可重试加载失败，不伪报 index changed；409 或不同 generation SHALL 显示刷新恢复路径。


### Requirement: Token 展示层级与共享分列

Context Budget SHALL 使用简短图例，保留分类标签、数值、占比、来源邻近。只有明确纳入且有可用 share 的分类参与构成；Partial SHALL 明确为近似非服务商精确统计，未知/未上报 SHALL 不补零。Tool Results SHALL 明确为构成之外的本地估算。缓存比率 SHALL 只用完整的服务商上报输入。

#### Scenario: 桌面共享入口

- **WHEN** 在桌面查看列表、项目 Token Cell、Dashboard Token 趋势、详情 Agent/Round/Trace/call
- **THEN** Token 构成弹框使用共享色标/类型、数量/来源、占比列及 viewport popover，支持 hover/focus/Escape，长标签不截断；每个入口保留自己正确的分母与估算/未知/实测零状态。

### Requirement: 按调用证据展示输入与占比
Request / Response SHALL 绑定所选调用。用户原话与客户端包装、镜像、工具返回分别归属；禁止用轮次中的首条问题回填任意调用。Token 占比 MUST 标明分母与计量来源，无法取得或估算时不补造。
#### Scenario: 同一用户轮在准备调用后才产生用户消息
- **WHEN** 本地记录的第一条调用边界已出现，此后才出现属于该轮的用户原话、第二条响应与边界
- **THEN** 第一条 Request 不显示未来的用户原话；第二条 Request 显示对应文本，响应和结果链接保持正确。
#### Scenario: 显示内容占比
- **WHEN** 读取一条有可分项内容或有可靠当次计量的调用
- **THEN** 展示分项、数量、百分比和分母；不把缓存或推理子项与总计相加，不把估算描述成 API 实测。

#### Scenario: 全宽阅读与可追溯的工具动作

- **WHEN** 阅读当次 Request 或含多个工具项的 Response
- **THEN** 正文逐项全宽，长文可在正文框内直接滚动，不另设展开或收起按钮；块标题右侧区分完整可见字符数与本地估算 Token；客户端与供应商仅在有记录时分开显示。每个工具的名称与参数同项展示，返回值按调用身份关联。单条 JSONL 原始对象不冒充整次响应。
- **AND** 历史技能目录、已载入正文及工具定义与当前安装的参考资料分开；当前文件不参加历史 Token 归因。占比注明分母；只有可对照时才估算未归因部分。

#### Scenario: 在完整详情页比较同次调用的输入和输出

- **WHEN** 从执行过程打开有当次用量的 Request 或 Response
- **THEN** 使用当前方向的上报 Token 总数作为一条构成条的分母；可比时展示可见分类与估算差额，不把缓存或推理重复相加。Tools、Skills 仅纳入可追溯到该次调用的内容，本机定义入口放在历史目录旁。
- **AND** 后续 Request 区分本次新增与同一上下文内可重建的早先输入、工具调用和返回；跨边界的内容不推作已发送。返回链接与本地原始记录入口视觉可区分。

#### Scenario: Side Chat 启动、压缩与首次用户消息分开阅读

- **WHEN** 读取 Side Chat 启动调用及压缩后调用
- **THEN** 只展示已识别的基础指令、启动上下文和真实用户消息；不得把启动标记当用户原话，也不得从压缩后快照倒推压缩前请求或把快照字段的存在计入 Token。

#### Scenario: 执行过程是原始记录的唯一在线索引

- **WHEN** 查看模型调用或展开 Run 内工具动作
- **THEN** 请求、回应、命令和结果从所属的轮次、调用或工具行读取，按稳定身份关联；不重复渲染平行的原文表。展开的工具原文与所属命令在同一组。


#### Scenario: Side Chat 逐响应与任务累计区分

- **WHEN** 侧聊在首条用户消息之前有逐响应计量，且压缩事件和后续助手正文分别出现
- **THEN** 从前一调用的 Response 查看观察到的计量与相邻压缩事实，不以压缩内容或后一调用的助手正文补写当前输出；当次输入、输出、合计和实报累计分别展示，累计不进入按方向的构成条。
- **AND** 只有来源的输入总量和缓存读取均可核对时，来源明细显示一条命中／未命中比例；已录得的独立 Skill 正文与历史 Skills 目录分别展示，本机文件不计量。

#### Scenario: 侧聊任务是轮次，逐响应才是模型调用

- **WHEN** 一个 Side Chat 的显式任务包含压缩响应和助手答复
- **THEN** 归入同一用户轮次但保留各自稳定调用 ID。压缩响应只按确证身份标注，不能充当助手答复；父轮的任务时间／耗时、累计用量不重复填到子调用。单调用轮展开只显示新增证据。
- **AND** 继承历史须以父 ID、原始字节偏移及事件截止序号为界重放，可读文本估算按类型列出，不把密文或未来历史计入。

### Requirement: 单一执行工作区保留可验证的协作与结果引用

#### Scenario: 从协作证据定位执行记录

- **WHEN** 当前索引或隔离导入包含可验证的协作声明、回执和来源引用
- **THEN** 用户可从按需协作说明定位已归属的轮次、调用或工具，并可回到原证据。仅使用来源确认的委派、等待和输入，不把回执推作任务生命周期，不恢复独立执行表。

#### Scenario: 同一工具存在多次实际结果

- **WHEN** 多个结果包括同文但不同来源的记录，部分结果有明确引用它们的后续本地输入
- **THEN** 保留各次结果及其来源顺序；同次结果的镜像只显示一次。有确切关系时从该结果定位到目标 Request，再回到原结果；没有确切关系时不按裸工具 ID 或正文猜测。引用不证明模型实际收到内容。

### Requirement: 调查入口保留调用和来源身份

详情 SHALL 复用调用和工具的稳定身份定位 Request、Response、Result 及现有原文引用。工具和指定调用同时存在时 SHALL 验证声明归属。执行器明确报告退出码时 SHALL 可见。已有单独 `execution` 链接 SHALL 保持现行行为。

#### Scenario: 实际发送证据缺失或仅有本地记录

- **WHEN** 对应调用具有服务商计量或本地重建材料，实际发送记录存在或缺失
- **THEN** 详情 SHALL 分别显示服务商用量、可靠匹配的实际发送项目和本地重建材料。缺实际发送证据 SHALL 明示。历史压缩和前缀 SHALL 继续按既有证据边界处理。
