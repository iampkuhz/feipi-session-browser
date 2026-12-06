# 页面 UI 规约入口

本目录维护页面布局、文案、数据口径和交互行为。先查[通用 UI 规约](common.md)，再读对应页面与[页面验收清单](page-acceptance-checklist.md)。

## 目标页面

- [Dashboard](pages/01_dashboard.md)：全局和单 agent 范围概览。
- [Sessions](pages/02_sessions.md)：session 检索、过滤、排序、分页和行跳转。
- [Session Detail](pages/03_session_detail.md)：单 session 的 Trace、Payload 和 attribution。
- [Projects](pages/04_projects.md)：项目列表和项目级统计入口。
- [Project Detail](pages/05_project_detail.md)：单项目统计和项目内 sessions。
- [Token Glossary](pages/07_token_glossary.md)：术语、token 口径和 provider 映射。
- [状态页](pages/08_state_pages.md)：404、Error、默认空态、过滤无结果。
- [导入分析](pages/09_imports.md)：单个外部 JSONL 的独立上传与详情分析。

## 非目标页面

- 目标结构不提供独立 Agents 列表页；agent 汇总和单 agent 深度信息都放到 Dashboard。
- Sidebar 主导航包含 Dashboard、Sessions、Projects、导入分析；前三者保持个人统计范围，导入分析独立。Glossary 可作为辅助入口但不作为核心业务导航。

## 使用方式

- 改共享组件、壳层、CSS import、状态页或相关质量门时，先按通用 UI 规约核对共享要求。
- 页面文件统一按定位、页面布局、控件和候选项、文字内容、数据指标与口径、交互逻辑、状态、禁止项组织。
- 代码、模板、CSS、JS、测试和质量门与本目录冲突时，先判断真源，再更新实现和规约中需要变更的部分，不允许长期分叉。
