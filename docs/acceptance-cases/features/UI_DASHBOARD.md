# Dashboard 页面验收用例

| 用例 ID | 优先级 | 分层 | 场景 | 怎么测 | 必须断言 | 测试类型 | 关联检查 | 代码位置 |
|---|---:|---|---|---|---|---|---|---|
| UI-DASHBOARD-001 | P0 | visual | 通过 Dashboard 调查实际调用与失败 | 启动合成来源的正常服务，切换 Agent、日期和粒度，打开趋势桶、工具失败及对应详情 | 全部和单 Agent 的 UTC 桶与 Sessions ID 集合一致；周内去重；精确工具、Response 与筛选返回；空记录、缺测、窄屏与退役请求 | Playwright | `browserTests` | `java/tests/playwright/dashboard-investigation.spec.js` |
| DASHBOARD-CSS-001 | P1 | visual | Dashboard 使用共享控件 | 读取 Dashboard 样式 | 无共享组件重复定义 | JUnit | `javaBuildVerification` | `java/web/src/test/java/com/feipi/session/browser/web/page/WebStaticResourceContractTest.java` |
