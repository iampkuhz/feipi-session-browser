# 执行分析脱机采集证据

本页记录 IAMP-47 正反例使用的附加记录协议。这些版本化记录可与合成 Codex JSONL 同流回放（扫描或单文件导入），不是 Codex 默认事件，也不启用任何采集器。现存制品、没有记录的真实会话、以及导入未纳入的子日志继续显示缺证。一个文件仍需有 Codex transcript，附加记录本身不能作为会话导入。

## 资源计时

`feipi_resource_interval_v1` 的顶层 `payload` 明示 `kind`（`skill`、`markdown`、`mcp`）、`operation`（分别为 `activate`、`read`、`execute`）、同流的 `resource_event` 与 `resource_fragment`（从 0 起，归一化认可的实际源事件和目录片段）、`clock` 以及可选的 `started_at`、`completed_at`。只有 `recorded_utc` 和可验证的毫秒端点参与耗时；活动与资源必须在冻结作用域及同一物理流内唯一绑定，标记必须晚于来源事件。单独的目录、公告或未绑定的来源不会产生时长。起止缺失、时钟不可核实和选窗无观察都不是 0。整组分位数来自整个选中组窗，页只裁剪成员。两段比较可跨资源类别，按各端点的冻结作用域及同一半开窗重新验证，不把比较结果混入某一组的总体。

## 出站部件

`feipi_outbound_part_v1` 明示 `capture_id`、同流目标 `request_call_id`、出站位置 `request_part`、`producer_scope`、`result_tool_id`、生产事件 `result_event` 和部件 `result_part`，以及采集记录关联的原生输出项 `result_id`。它记录采集器已声明的发送位置，不推断服务商接收或模型采用。复验时须在当前冻结内容找到唯一目标调用及已确证的生产 occurrence，核对同工具内唯一的原生项 ID、位置、工具及作用域，不比较正文。同流结果须早于目标调用的原生帧及采集事件；不同流不拿局部事件序号互相比大小。同一请求多个不相容采集 ID 或部件位置冲突不出确认边。无采集记录时仍可回读本地包含，但出站状态为未知。

以上正例使用显式合成采集记录。现有 SYN-44 中不带这些记录的副本继续作为缺证反例；不会把原生任务全道的时长或本地 Request 重建拿来补资源执行或出站证据。
