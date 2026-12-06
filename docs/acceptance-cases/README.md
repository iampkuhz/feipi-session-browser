# 验收用例总账

活跃的 `DATA`、`UI`、`ROUTE` 和 `HOOK` 验收用例集中在 [`features/`](features/)。用 [ID 与模块映射](TEST_CASE_ID_RULES.md#模块缩写)
定位单个功能用例，再从该行「代码位置」读取实际测试。页面行为以[页面规格](../page-ui-specs/README.md)为准。
历史实现描述只解释用例来源；标记为「待补充」的行没有现成验证证据。

## 维护规则

- 本总账中的每个用例 ID 必须在对应模块的“验收用例”表中定义。新增或维护用例表时，保留上方“范围”表和下方
  “验收用例”表。[数据索引验收范围](features/DATA_INDEX.md)只指向现行 Java 与扫描验证，不另列已退役的绑定。
- “验收用例”表格行必须包含用例 ID、优先级、分层、场景、怎么测、必须断言、测试类型、关联检查和代码位置。
- 按[绑定方式](TEST_CASE_ID_RULES.md#绑定方式)在实际 Pytest、JUnit 或 Playwright 测试中保留对应 ID，
  并在用例行写明真实测试文件。

## 与 Gate 的关系

- `acceptanceTraceability` Gate 只校验用例定义、结构化绑定和代码位置，不执行测试。
- 修改本目录、Python/JUnit/Playwright 测试、marker/annotation 配置或映射实现时，
  `acceptanceTraceability` 由它自己的 `trigger.paths` 直接选中。
- 测试源码同时会触发它所属的 Pytest、Gradle 或 Playwright Gate；映射 Gate 不替代这些执行 Gate。
- TargetPreset 仅是人工调用的 Gate 分组；本目录不注册也不需要 `acceptance-cases` TargetPreset。

发行验收另见 [DS-010 发行契约](ds-010-distribution-contract.md)。
对照 Python 到 Java 的切换时，可读 [QA-010 查询边界](qa-010-query-application.md)、
[WEB-010 Web 与安全边界](web-010-http-route-template-asset-security.md)、
[AC-010 产物切换](features/AC_ARTIFACT_CUTOVER.md)和 [AC-020 Python Bridge](features/AC_JAVA_BRIDGE.md)。
QA-010 和 WEB-010 列出现行入口；AC-010 和 AC-020 记录历史设计，其 ID 不属于追踪检查。
