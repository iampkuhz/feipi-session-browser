# Token Usage Extraction Standard

## 已发现问题

1. `Fresh` 曾对所有 provider 一律使用 `input_tokens`，导致 OpenAI/Codex 这类把 cache hit 计入 input 子集的来源在 Total 中重复计入缓存输入。
2. 同一逻辑 LLM call 的多段 usage 曾直接取最后一段或逐字段取最大值，导致 `Fresh=6` 这类片段值覆盖真实 request input。
3. Codex/OpenAI raw `total_tokens` 曾和 UI component sum 口径冲突；修复后四段 component 必须互斥，且合计与 provider total 对齐。

## 五字段标准

| 字段 | 标准含义 | 标准公式 |
|---|---|---|
| `Fresh` | UI tokenbar 的互斥新输入分段 | 只从 provider input 扣除已包含在其中的缓存分段 |
| `Cache Read` | provider 报告的缓存读取输入 token | provider cache read 字段 |
| `Cache Write` | provider 报告的缓存写入输入 token | provider cache creation/write 字段；未报告为 `0` 或 unavailable |
| `Output` | 按 provider 口径归一的输出用量，不等于可见正文 | 具体看下表。Codex 保留已包含推理的输出；已上报的推理数作为子项，不重复计入 |
| `Total` | 可核实的用量合计 | 优先从完整四段求和。仅有服务商总量时保留原值；部分调用缺测时只累加可核实的调用，单独保留覆盖缺口 |

当 provider 的 cache read 是 input token 子集（OpenAI/Codex）时，`Fresh` 必须扣除 `Cache Read`，避免 Total 重复计入同一批输入。provider raw request input 可在 attribution 摘要单独展示；provider raw `total_tokens` 只作诊断或 total-only fallback。

## Provider 字段映射

| Agent/API | Fresh | Cache Read | Cache Write | Output |
|---|---|---|---|---|
| Claude Code / Anthropic-like | `input_tokens` | `cache_read_input_tokens` | `cache_creation_input_tokens` | `output_tokens` |
| Codex 新版 `token_usage_record` | `input_tokens - cached_input_tokens - cache_write_input_tokens` | `cached_input_tokens` | `cache_write_input_tokens`，未报告时不可用 | `output_tokens`，含服务商已计入的推理 |
| Codex 旧版累计记录 / OpenAI Responses | 输入中已包含缓存读取时使用 `input_tokens - cached_input_tokens` | `cached_input_tokens` 或 `input_tokens_details.cached_tokens` | 只使用来源明确上报的写入用量 | `output_tokens` |
| OpenAI Chat | `prompt_tokens - prompt_tokens_details.cached_tokens` | `prompt_tokens_details.cached_tokens` | unavailable | `completion_tokens - reasoning_tokens` |
| Qoder Anthropic-like | `input_tokens` | `cache_read_input_tokens` | `cache_creation_input_tokens` | `output_tokens` |
| Qoder OpenAI-like / SQLite | 扣除明确包含在输入中的缓存读后计入 Fresh | `cached_tokens` 或 `prompt_tokens_details.cached_tokens` | unavailable | `output_tokens` / `completion_tokens`，可见推理字段属于输出子项 |

## 多片段合并规则

同一逻辑 LLM call 按稳定 call key 合并：优先 `message.id` / response id；没有时才用事件顺序。

1. `Fresh`：先取同一 call 内最大的非零 request input snapshot；若 provider cache read 是该 input 的子集，再扣除同一 accounting snapshot 的 Cache Read。
2. `Cache Read`、`Cache Write`、`Output`：从一个 accounting snapshot 取值，不逐字段拼接。
3. accounting snapshot 选择顺序：`Output > 0`、cache 字段存在、组件合计更大、事件更晚。
4. `Total`：合并后按互斥组件公式重算。

## PlantUML

```plantuml
@startuml
start
:Group raw usage events by logical LLM call key;
:Pick request input = max non-zero input_tokens/prompt_tokens in group;
:Pick accounting snapshot by priority:
1 Output > 0
2 cache fields present
3 larger component sum
4 later event;
:Read Cache Read from accounting snapshot;
:If cache read is input subset, Fresh = request input - Cache Read;
:Otherwise Fresh = request input;
:Read Cache Write from accounting snapshot;
:Read visible Output from accounting snapshot;
if (cache field unavailable?) then (yes)
  :Use 0 for aggregate UI;
  :Mark precision unavailable/not_reported where needed;
else (no)
  :Use provider_reported value, including 0;
endif
:Total = mutually exclusive Fresh + Cache Read + Cache Write + Output;
if (raw total exists and differs?) then (yes)
  :Keep raw total as diagnostic note only;
endif
stop
@enduml
```
