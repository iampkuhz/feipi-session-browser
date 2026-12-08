package com.feipi.session.browser.web.api;

import com.feipi.session.browser.application.QueryCompositionRoot;
import com.feipi.session.browser.application.SessionListUseCase;
import com.feipi.session.browser.index.api.query.ProjectOption;
import com.feipi.session.browser.index.api.query.SessionInvestigationTarget;
import com.feipi.session.browser.index.api.query.SessionListSummary;
import com.feipi.session.browser.index.api.query.SessionRecord;
import com.feipi.session.browser.query.api.PageResult;
import com.feipi.session.browser.query.api.SessionListFilter;
import com.feipi.session.browser.web.api.PageApiDtos.ActiveFilterDto;
import com.feipi.session.browser.web.api.PageApiDtos.ActiveFiltersResponse;
import com.feipi.session.browser.web.api.PageApiDtos.ApiLink;
import com.feipi.session.browser.web.api.PageApiDtos.PageStateDto;
import com.feipi.session.browser.web.api.PageApiDtos.SelectOptionDto;
import com.feipi.session.browser.web.api.PageApiDtos.TokenSegments;
import com.feipi.session.browser.web.api.SessionsApiResponses.SessionRowDto;
import com.feipi.session.browser.web.api.SessionsApiResponses.SessionsOptionsResponse;
import com.feipi.session.browser.web.api.SessionsApiResponses.SessionsRowsResponse;
import com.feipi.session.browser.web.page.QueryParams;
import io.javalin.http.Context;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

/** Sessions list 页面的资源 API。 */
public final class SessionsApiHandler {

  private final QueryCompositionRoot queryRoot;

  /** 创建对应对象。 */
  public SessionsApiHandler(QueryCompositionRoot queryRoot) {
    this.queryRoot = Objects.requireNonNull(queryRoot, "queryRoot must not be null");
  }

  /** 处理 /api/sessions/summary 的 GET 请求。 */
  public void handleSummary(Context ctx) {
    Map<String, String> params = QueryParams.sessionsPageParams(ApiQueryParams.flat(ctx));
    SessionListFilter filter = QueryParams.parseSessionsPageFilter(params);
    SessionListSummary summary = queryRoot.sessionList().summary(filter);
    ctx.json(
        ApiSessionSummaries.response(
            params, summary, summaryState(summary.sessionCount(), hasUserFilter(params))));
  }

  /** 处理 /api/sessions/options 的 GET 请求。 */
  public void handleOptions(Context ctx) {
    Map<String, String> params = QueryParams.sessionsPageParams(ApiQueryParams.flat(ctx));
    SessionListFilter filter = QueryParams.parseSessionsPageFilter(params);
    SessionListUseCase useCase = queryRoot.sessionList();
    List<SelectOptionDto> modelOptions =
        useCase.modelOptions(filter).stream()
            .map(value -> new SelectOptionDto(value, value))
            .toList();
    List<SelectOptionDto> projectOptions =
        useCase.projectOptions(filter).stream().map(SessionsApiHandler::projectOption).toList();
    ctx.json(
        new SessionsOptionsResponse(
            ApiResponses.SCHEMA_VERSION,
            ApiQueryParams.sessionsFilterEcho(params),
            agentOptions(),
            modelOptions,
            useCase.callModelOptions(filter).stream()
                .map(value -> new SelectOptionDto(value, value))
                .toList(),
            projectOptions,
            statusOptions()));
  }

  /** 处理 /api/sessions/rows 的 GET 请求。 */
  public void handleRows(Context ctx) {
    Map<String, String> params = QueryParams.sessionsPageParams(ApiQueryParams.flat(ctx));
    SessionListFilter filter = QueryParams.parseSessionsPageFilter(params);
    SessionListUseCase.AnnotatedPageResult result =
        queryRoot.sessionList().listWithAnomalies(filter);
    PageResult<SessionRecord> page = result.page();
    String search = params.getOrDefault("q", "");
    String back = QueryParams.sessionsUrl(params);
    List<SessionRowDto> rows =
        page.items().stream()
            .map(
                row ->
                    rowDto(
                        row, search, detailUrl(row, result.targets().get(row.sessionKey()), back)))
            .toList();
    ctx.json(
        ApiPageRows.response(
            params,
            ApiQueryParams::sessionsFilterEcho,
            rows,
            page.totalCount(),
            rowsState(page.totalCount(), hasUserFilter(params)),
            SessionsRowsResponse::new));
  }

  /** 处理 /api/sessions/active-filters 的 GET 请求。 */
  public void handleActiveFilters(Context ctx) {
    Map<String, String> params = QueryParams.sessionsPageParams(ApiQueryParams.flat(ctx));
    List<ActiveFilterDto> chips =
        Stream.of(
                chip(
                    params,
                    "agent",
                    "Agent",
                    labelForOption(params.getOrDefault("agent", ""), agentOptions())),
                chip(params, "model", "Model label", params.getOrDefault("model", "")),
                chip(
                    params,
                    "call_model",
                    "Actual call model",
                    params.getOrDefault("call_model", "")),
                chip(params, "project", "Project", params.getOrDefault("project", "")),
                chip(params, "from", "Call from (UTC)", params.getOrDefault("from", "")),
                chip(params, "to", "Call through (UTC)", params.getOrDefault("to", "")),
                chip(
                    params,
                    "status",
                    "Status",
                    labelForOption(params.getOrDefault("status", ""), statusOptions())),
                chip(params, "q", "Search", params.getOrDefault("q", "")))
            .filter(Objects::nonNull)
            .toList();
    ctx.json(
        new ActiveFiltersResponse(
            ApiResponses.SCHEMA_VERSION,
            chips,
            "/sessions",
            chips.isEmpty()
                ? PageStateDto.empty("No active filters", "Sessions list is using the full scope.")
                : PageStateDto.ready()));
  }

  static SessionRowDto rowDto(SessionRecord row) {
    return rowDto(row, "");
  }

  static SessionRowDto rowDto(SessionRecord row, String search) {
    return rowDto(row, search, detailUrl(row, null, "/sessions"));
  }

  private static SessionRowDto rowDto(SessionRecord row, String search, String detailUrl) {
    return new SessionRowDto(
        row.sessionKey(),
        row.sessionId(),
        row.title(),
        row.projectKey(),
        row.projectName(),
        row.cwd(),
        row.agent(),
        row.model(),
        row.gitBranch(),
        new TokenSegments(
            row.freshInputTokens(),
            row.cacheReadTokens(),
            row.cacheWriteTokens(),
            row.outputTokens(),
            row.totalTokens(),
            row.tokenProvenance()),
        row.roundCount(),
        row.modelCallCount(),
        row.llmCallCount(),
        row.assistantMessageMeasured() ? row.assistantMessageCount() : null,
        row.contentMeasured() ? row.toolCallCount() : null,
        row.contentMeasured() ? row.subagentInstanceCount() : null,
        row.durationSeconds(),
        ApiSessionTimings.available(
            row.timing().activeTaskSeconds(), row.timing().activeTaskPrecision()),
        row.timing(),
        row.contentMeasured() ? row.failedToolCount() : null,
        row.startedAt(),
        row.endedAt(),
        detailUrl,
        "/projects/" + ApiQueryParams.url(row.projectKey()),
        matchReasons(row, search));
  }

  private static String detailUrl(
      SessionRecord row, SessionInvestigationTarget target, String back) {
    String detail =
        "/sessions/" + ApiQueryParams.url(row.agent()) + "/" + ApiQueryParams.url(row.sessionId());
    if (target == null && "/sessions".equals(back)) return detail;
    StringBuilder url = new StringBuilder(detail).append("?back=").append(ApiQueryParams.url(back));
    if (target != null) {
      url.append("&call=").append(ApiQueryParams.url(target.callId()));
      if (!target.toolCallId().isEmpty())
        url.append("&execution=").append(ApiQueryParams.url(target.toolCallId()));
    }
    return url.toString();
  }

  private static PageStateDto summaryState(long totalCount, boolean hasFilter) {
    if (totalCount > 0) {
      return PageStateDto.ready();
    }
    return hasFilter
        ? PageStateDto.noResults(
            "No sessions match your current filters",
            "Clear filters or adjust your search.",
            List.of(ApiLink.get("clear_all_filters", "/api/sessions/summary")))
        : PageStateDto.empty("No sessions indexed yet", "Run a scan before browsing sessions.");
  }

  private static PageStateDto rowsState(long totalCount, boolean hasFilter) {
    if (totalCount > 0) {
      return PageStateDto.ready();
    }
    return hasFilter
        ? PageStateDto.noResults(
            "No sessions match your current filters",
            "Clear filters or adjust your search.",
            List.of(ApiLink.get("clear_all_filters", "/sessions")))
        : PageStateDto.empty("No sessions indexed yet", "Run a scan before browsing sessions.");
  }

  private static List<SelectOptionDto> agentOptions() {
    return List.of(
        new SelectOptionDto("all", "All Agents"),
        new SelectOptionDto("claude_code", "Claude Code"),
        new SelectOptionDto("qoder", "Qoder"),
        new SelectOptionDto("codex", "Codex"));
  }

  private static List<SelectOptionDto> statusOptions() {
    return List.of(
        new SelectOptionDto("", "All"),
        new SelectOptionDto("tool-failure", "Observed tool failure"),
        new SelectOptionDto("failed", "Recorded session failure"),
        new SelectOptionDto("no-failures", "No recorded session failures"));
  }

  private static SelectOptionDto projectOption(ProjectOption row) {
    String label = row.projectName().isBlank() ? row.projectKey() : row.projectName();
    return new SelectOptionDto(row.projectKey(), label);
  }

  private static ActiveFilterDto chip(
      Map<String, String> params, String key, String label, String displayValue) {
    String raw = params.getOrDefault(key, "").trim();
    if (raw.isEmpty() || ("agent".equals(key) && "all".equalsIgnoreCase(raw))) {
      return null;
    }
    Map<String, String> remaining = new HashMap<>(params);
    remaining.remove(key);
    remaining.remove("page");
    return new ActiveFilterDto(key, label, displayValue, QueryParams.sessionsUrl(remaining));
  }

  private static List<String> matchReasons(SessionRecord row, String search) {
    String q = search == null ? "" : search.trim().toLowerCase(Locale.ROOT);
    if (q.isEmpty()) {
      return List.of();
    }
    return Stream.of(
            Map.entry("title", Objects.toString(row.title(), "")),
            Map.entry("projectKey", Objects.toString(row.projectKey(), "")),
            Map.entry("projectName", Objects.toString(row.projectName(), "")),
            Map.entry("sessionId", Objects.toString(row.sessionId(), "")),
            Map.entry("model", Objects.toString(row.model(), "")),
            Map.entry("agent", Objects.toString(row.agent(), "")))
        .filter(entry -> entry.getValue().toLowerCase(Locale.ROOT).contains(q))
        .map(Map.Entry::getKey)
        .toList();
  }

  private static String labelForOption(String value, List<SelectOptionDto> options) {
    return options.stream()
        .filter(option -> option.value().equals(value))
        .findFirst()
        .map(SelectOptionDto::label)
        .orElse(value);
  }

  private static boolean hasUserFilter(Map<String, String> params) {
    for (String key : QueryParams.SESSION_FILTER_KEYS) {
      String value = params.getOrDefault(key, "").trim();
      if (!value.isEmpty() && !("agent".equals(key) && "all".equalsIgnoreCase(value))) {
        return true;
      }
    }
    return false;
  }
}
