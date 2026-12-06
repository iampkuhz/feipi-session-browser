# 验收用例 ID 命名规则

## 总则

每个验收用例必须有唯一 ID，格式为：

```text
{前缀}-{模块缩写}-{序号}
```

- 前缀：表示测试分层或系统域。
- 模块缩写：功能域标识。
- 序号：三位数字，从 001 开始递增。

示例：`DATA-SOURCE-001`、`DATA-PRESENTER-006`、`UI-SD-001`。

## 前缀列表

| 前缀 | 分层 | 说明 |
|---|---|---|
| `DATA` | data | 数据契约：数据源解析、索引、presenter 数据建模 |
| `UI` | visual / interaction | 视觉与交互契约：页面渲染、DOM 结构、交互行为 |
| `ROUTE` | data | 路由与 API 契约：HTTP 端点、模板渲染 |
| `HOOK` | data | Hook/Harness 契约：质量门禁、hook 策略 |

## 模块缩写

| 模块缩写 | 完整模块名 | 归属文件 |
|---|---|---|
| `SOURCE` | 数据源解析 | [用例表](features/DATA_SOURCES.md#验收用例) |
| `INDEX` | 索引器 | [验证范围](features/DATA_INDEX.md) |
| `PRESENTER` | Presenter 层 | [用例表](features/DATA_PRESENTERS.md#验收用例) |
| `DASHBOARD` | Dashboard 页面 | [用例表](features/UI_DASHBOARD.md#验收用例) |
| `SESSIONS` | 会话列表页 | [用例表](features/UI_SESSIONS_LIST.md#验收用例) |
| `SD` | 会话详情页 | [用例表](features/UI_SESSION_DETAIL.md#验收用例) |
| `PROJECTS` | 项目页 | [用例表](features/UI_PROJECTS.md#验收用例) |
| `GLOSSARY` | 术语表页 | [用例表](features/UI_GLOSSARY.md#验收用例) |
| `VISUAL` | 全局视觉契约 | [用例表](features/UI_GLOBAL_VISUAL.md#验收用例) |
| `INTERACTION` | 跨页面交互 | [用例表](features/UI_INTERACTIONS.md#验收用例) |
| `HARNESS` | Hook/Harness | [用例表](features/HOOK_HARNESS.md#验收用例) |
| `API` | 路由与 API | [用例表](features/ROUTES_AND_API.md#验收用例) |

## 绑定方式

先用用例表里的代码位置找到当前测试。追踪检查在仓库的 `scripts/tests/` 和 `java/` 源文件中查找同一个 ID，
再核对活跃自动化用例所声明的文件存在。运行测试按对应的原生检查入口，由
[验收总账](README.md#与-gate-的关系)连接交付 Gate。

### pytest marker

pytest 测试函数使用 `contract_case` marker：

```python
@pytest.mark.contract_case("DATA-PRESENTER-006")
def test_round_signal():
    ...
```

如果测试覆盖多个用例 ID，可以传入多个参数：

```python
@pytest.mark.contract_case("DATA-PRESENTER-007", "UI-INTERACTION-004")
def test_pagination():
    ...
```

### Playwright 标题

Playwright 测试标题可以包含契约 ID：

```js
test('UI-SD-003: Trace tab can expand a round', async () => { ... });
```

### JUnit 源码

在实际测试类或测试方法的说明中写入对应 ID。例如
[`SessionApiHandlerTest.java`](../../java/web/src/test/java/com/feipi/session/browser/web/api/SessionApiHandlerTest.java)
记录了 `ROUTE-API-012` 和 `UI-INTERACTION-003`。

## 硬规则

1. ID 不可重复：每个用例 ID 只能出现在一个验收用例行中。
2. ID 不可复用：删除用例后，其 ID 不再用于新含义。
3. 优先级必填：每个用例必须标注 P0/P1/P2。
4. 分层必填：每个用例必须标注 data/visual/interaction。
5. 代码位置必填：必须标注关联的测试文件或实现文件路径。
6. 测试代码中绑定的 ID 必须能在 `docs/acceptance-cases/features/*.md` 中找到。
7. 用例表格行与测试绑定必须同步存在并使用同一 ID。
8. 验收用例 ID 总账不是 Gate Target；`acceptanceTraceability` 只校验映射，实际测试由对应 Pytest、JUnit 或 Playwright Gate 执行。
