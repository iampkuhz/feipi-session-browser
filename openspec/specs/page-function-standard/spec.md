# Page Function Standard Spec

## Requirements

### Requirement: Page behavior follows page-first UI specs

页面行为 SHALL 以 `docs/page-ui-specs/` 中的页面规约为真源，代码、模板、CSS、JS、测试和质量门必须对齐这些要求。

#### Scenario: Review page behavior

- **Given** 开发者需要确认页面行为
- **When** 读取仓库
- **Then** 优先查看 `docs/page-ui-specs/README.md`
- **And** 结合 `docs/page-ui-specs/common.md` 与对应 `docs/page-ui-specs/pages/*.md` 判断实现是否合规

### Requirement: UI specs stay page-first

页面细节 SHALL 按页面文件维护；跨页面要求 SHALL 只放在通用规约。

#### Scenario: Update UI requirements

- **Given** 开发者调整页面要求
- **When** 要求只影响单个页面
- **Then** 更新对应 `docs/page-ui-specs/pages/*.md`
- **And** 不把页面细节分散到主题型 contract 文件

### Requirement: Main navigation remains focused

Sidebar navigation SHALL include Dashboard, Sessions, and Projects. Single-agent investigation SHALL be available from Dashboard agent scope.

#### Scenario: Define sidebar navigation

- **Given** 开发者修改 Sidebar
- **When** 调整导航项
- **Then** 不新增与当前页面结构无关的入口

### Requirement: Dashboard leads to the same Sessions investigation scope

Dashboard SHALL present one session trend and one observed tool failure entry with shared Agent and UTC date controls.

#### Scenario: Open a session trend bucket

- **Given** the user has selected an Agent scope and a UTC date range
- **When** the user opens a nonempty trend bucket
- **Then** Sessions SHALL select the same distinct sessions by calls in that bucket and Agent scope
- **And** the shareable URL SHALL open the matching call in Session Detail through the list

#### Scenario: Investigate observed tool failures

- **Given** a session has an observed outer tool failure tied to a call in the Dashboard range
- **When** the user opens the failure entry and chooses that session
- **Then** the existing Sessions investigation SHALL open the matching call and tool evidence
- **And** missing call dates or tool evidence SHALL be excluded from matching without implying success

### Requirement: Session Detail uses one execution workspace

Session Detail SHALL explain a single session's trace, payload, and attribution within one round-based execution workspace.

#### Scenario: Open a source record from Session Detail

- **Given** 开发者修改 Session Detail
- **When** 用户查看模型或工具的原文与归因
- **Then** 页面 SHALL 从对应轮次、调用或工具查看原文及归因，不使用平行主 tab 或独立执行表

### Requirement: List pages preserve complete user operations

Sessions, Projects, and project-level sessions tables SHALL preserve search, filtering, sorting, pagination, row navigation, and core fields.

#### Scenario: Reorganize a list page

- **Given** 开发者调整列表页
- **When** 重组字段、控件、列宽中的任一项
- **Then** UI MAY reorganize information
- **And** UI SHALL NOT reduce visible or operable information
- **And** Sessions SHALL use the compact list presentation defined below; the explicit removal of its Wall Duration column and failure sorting does not remove underlying metrics or affect other pages
- **And** constrained layouts SHALL use horizontal scrolling, truncation, and tooltip
- **And** constrained layouts SHALL NOT allow text overlap

### Requirement: Sessions uses a compact, identifiable list

Sessions SHALL preserve metric semantics and use the page-specific presentation in `docs/page-ui-specs/pages/02_sessions.md`.

#### Scenario: Read a session row and its disclosures

- **Given** synthetic sessions with known, partial, and unknown measurements
- **When** viewing `/sessions` at desktop or narrower widths
- **Then** Tokens SHALL keep the cell total and miniature bar, with four aligned category/bar/quantity/share rows in its hover/focus disclosure and no repeated total row or enlarged total bar
- **And** Token shares SHALL retain the shown-total denominator, provenance and unknown markers
- **And** Rounds SHALL retain its count and sorting semantics under the shorter header
- **And** Tools SHALL show total(failed) for known failures, total alone for known zero failures, and explicit unknown markers otherwise, sorting only by call total
- **And** Task Active Partial SHALL have a keyboard-operable explanation of locatable main-task windows, union accounting, incomplete/unpaired tasks and non-inference semantics; no usable windows SHALL remain N/A
- **And** Sessions SHALL NOT expose Wall Duration or failure sorting, while retaining underlying metrics and other pages' behavior
- **And** Updated SHALL display one decimal in its relative-time unit and sort by raw timestamps
- **And** titles SHALL have stronger two-line hierarchy, subordinate ID/branch metadata, full-title disclosure and an Untitled session fallback without losing detail navigation
- **And** loading, empty, search, filtering, pagination and row navigation SHALL remain usable

### Requirement: Sessions preserves the scope of a call investigation

Sessions SHALL share one selection predicate for rows, count, pagination and aggregate. `model` SHALL retain the session model label. `call_model`, the inclusive UTC dates `from` and `to`, and the observed outer tool failure condition `status=tool-failure` SHALL constrain the same canonical call. Aggregates SHALL count each matching session once and report the whole session metrics. Existing legacy status URLs SHALL retain their session interpretation when used without a call model.

#### Scenario: A failed tool belongs to a different model

- **WHEN** one session contains a failed tool declared by model A and a healthy call from model B
- **THEN** selecting model B and observed tool failure SHALL exclude the session from all result resources. The model A selection SHALL open A and the tool that A declared. Missing observations SHALL carry no success claim.

#### Scenario: Return to the investigation

- **WHEN** a user follows a Sessions investigation result
- **THEN** the detail page SHALL locate the canonical call or tool by identity and offer a same-origin Sessions return URL preserving filters, sorting and page.
