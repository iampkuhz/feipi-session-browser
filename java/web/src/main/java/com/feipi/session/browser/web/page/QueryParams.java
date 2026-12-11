package com.feipi.session.browser.web.page;

import com.feipi.session.browser.query.api.AgentFilter;
import com.feipi.session.browser.query.api.FailureStatus;
import com.feipi.session.browser.query.api.ModelFilter;
import com.feipi.session.browser.query.api.PageRequest;
import com.feipi.session.browser.query.api.ProjectFilter;
import com.feipi.session.browser.query.api.ProjectListFilter;
import com.feipi.session.browser.query.api.SessionInvestigationFilter;
import com.feipi.session.browser.query.api.SessionListFilter;
import com.feipi.session.browser.query.api.Sort;
import com.feipi.session.browser.query.api.TitleFilter;
import io.javalin.http.BadRequestResponse;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * HTTP 查询参数解析。
 *
 * <p>将 Javalin {@code ctx.queryParamMap()} 的原始字符串映射转换为 typed query-api 过滤器对象。 校验在 HTTP adapter
 * 入口一次性完成，下游 use case 信任已验证的 typed filter。
 *
 * <p>对应 Python presenters 中的 {@code parse_*_query_params} 函数族。
 */
public final class QueryParams {

  /** Sessions URL 中可回显、移除或随分页带回的筛选条件。 */
  public static final List<String> SESSION_FILTER_KEYS =
      List.of("agent", "model", "project", "status", "q", "call_model", "from", "to");

  private static final Set<Integer> VALID_PAGE_SIZES = Set.of(1, 25, 50, 100);

  private static final Map<String, String> SESSION_AGENT_ALIASES =
      Map.of("all", "", "claude-code", "claude_code");

  /** Sessions 页面 UI sort key 到 query-api 排序字段的映射。 */
  private static final Map<String, String> SESSION_SORT_MAP =
      Map.ofEntries(
          Map.entry("ended-at", "ended_at"),
          Map.entry("updated", "ended_at"),
          Map.entry("created", "started_at"),
          Map.entry("duration", "duration_seconds"),
          Map.entry("process-time", "active_task_seconds"),
          Map.entry("tokens", "total_tokens"),
          Map.entry("total-tokens", "total_tokens"),
          Map.entry("rounds", "round_count"),
          Map.entry("tools", "tool_call_count"),
          Map.entry("subagents", "subagent_instance_count"),
          Map.entry("failure", "failed_tool_count"));

  /** Projects 页面 UI sort key 到 query-api ProjectSortField 的映射。 */
  private static final Map<String, String> PROJECT_SORT_MAP =
      Map.ofEntries(
          Map.entry("sessions", "total_sessions"),
          Map.entry("tokens", "total_tokens"),
          Map.entry("tools", "total_tool_calls"),
          Map.entry("failed", "total_failed_tools"),
          Map.entry("first_seen", "first_seen"),
          Map.entry("last_active", "last_active"));

  private QueryParams() {}

  /** 仅 Sessions 列表移除的排序入口回退到 Updated 降序，不影响 Project Detail。 */
  public static Map<String, String> sessionsPageParams(Map<String, String> params) {
    String sort = params.getOrDefault("sort", "").trim().toLowerCase();
    if (!"failure".equals(sort) && !"duration".equals(sort)) {
      return params;
    }
    Map<String, String> normalized = new HashMap<>(params);
    normalized.put("sort", "updated");
    normalized.put("dir", "desc");
    return normalized;
  }

  /** 将当前筛选、排序和分页编码为可返回的站内列表 URL。 */
  public static String sessionsUrl(Map<String, String> params) {
    String query =
        Stream.concat(SESSION_FILTER_KEYS.stream(), Stream.of("sort", "dir", "page_size", "page"))
            .map(
                key ->
                    Map.entry(
                        key,
                        "agent".equals(key)
                            ? normalizeSessionAgent(params.getOrDefault(key, ""))
                            : params.getOrDefault(key, "").trim()))
            .filter(entry -> !entry.getValue().isEmpty())
            .map(
                entry ->
                    entry.getKey()
                        + "="
                        + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8)
                            .replace("+", "%20"))
            .collect(Collectors.joining("&"));
    return query.isEmpty() ? "/sessions" : "/sessions?" + query;
  }

  /** 仅接受列表本身及其查询参数，无有效回跳时返回空串。 */
  static String sessionsReturnUrl(String value) {
    if (value == null) return "";
    URI target;
    try {
      target = URI.create(value);
    } catch (IllegalArgumentException ignored) {
      return "";
    }
    return value.startsWith("/sessions")
            && target.getScheme() == null
            && target.getRawAuthority() == null
            && "/sessions".equals(target.getRawPath())
            && target.getRawFragment() == null
        ? value
        : "";
  }

  /**
   * 从 Javalin query param map 解析 page 参数。
   *
   * @param params query param map
   * @return 1-based 页码，最小为 1
   */
  public static int parsePage(Map<String, String> params) {
    try {
      int page = Integer.parseInt(params.getOrDefault("page", "1"));
      return Math.max(page, 1);
    } catch (NumberFormatException e) {
      return 1;
    }
  }

  /**
   * 从 Javalin query param map 解析 page_size 参数。
   *
   * <p>接受 contract test 使用的最小页长 1 和 UI 暴露的 25/50/100，其余回退到 25。
   *
   * @param params query param map
   * @return 合法的页面大小
   */
  public static int parsePageSize(Map<String, String> params) {
    String raw = params.getOrDefault("page_size", "25").trim().toLowerCase();
    try {
      int size = Integer.parseInt(raw);
      if (VALID_PAGE_SIZES.contains(size)) {
        return size;
      }
    } catch (NumberFormatException ignored) {
      // 回退到默认值
    }
    return 25;
  }

  /**
   * 解析会话列表查询参数，构建 typed SessionListFilter。
   *
   * @param params Javalin 扁平 query param map
   * @return 已验证的会话列表过滤器
   */
  public static SessionListFilter parseSessionListFilter(Map<String, String> params) {
    SessionListFilter filter = SessionListFilter.defaults();

    String agent = normalizeSessionAgent(params.getOrDefault("agent", ""));
    if (!agent.isEmpty()) {
      filter = filter.withAgent(AgentFilter.of(agent));
    }

    String model = params.getOrDefault("model", "").trim();
    if (!model.isEmpty()) {
      filter = filter.withModel(ModelFilter.of(model));
    }

    String project = params.getOrDefault("project", "").trim();
    if (!project.isEmpty()) {
      filter = filter.withProject(ProjectFilter.of(project));
    }

    String q = params.getOrDefault("q", "").trim();
    if (!q.isEmpty()) {
      filter = filter.withTitle(TitleFilter.of(q));
    }

    String status = params.getOrDefault("status", "").trim().toLowerCase();
    if ("failed".equals(status)) {
      filter = filter.withFailureStatus(FailureStatus.FAILED_ONLY);
    } else if ("no-failures".equals(status)) {
      filter = filter.withFailureStatus(FailureStatus.SUCCESS_ONLY);
    }

    String rawSort = params.getOrDefault("sort", "").trim().toLowerCase();
    String rawDir = params.getOrDefault("dir", "desc").trim().toLowerCase();
    String dir = ("asc".equals(rawDir)) ? "asc" : "desc";
    if (!rawSort.isEmpty()) {
      String dbField = SESSION_SORT_MAP.getOrDefault(rawSort, "ended_at");
      filter = filter.withSort(Sort.ofSession(dbField, dir));
    }

    int page = parsePage(params);
    int pageSize = parsePageSize(params);
    int offset = (page - 1) * pageSize;
    filter = filter.withPage(PageRequest.ofOffset(offset, pageSize));

    return filter;
  }

  /** 为 Sessions 追加按 UTC 日期和同一调用筛选的条件。 */
  public static SessionListFilter parseSessionsPageFilter(Map<String, String> params) {
    SessionListFilter filter = parseSessionListFilter(params);
    String callModel = params.getOrDefault("call_model", "").trim();
    boolean observedFailure =
        "tool-failure".equals(params.get("status"))
            || (!callModel.isEmpty() && filter.failureStatus() == FailureStatus.FAILED_ONLY);
    if (observedFailure) filter = filter.withFailureStatus(FailureStatus.ALL);
    LocalDate from = date(params, "from");
    LocalDate through = date(params, "to");
    if (from != null && through != null && from.isAfter(through)) {
      throw new BadRequestResponse("The start date must not follow the end date.");
    }
    return filter.withInvestigation(
        new SessionInvestigationFilter(from, through, callModel, observedFailure));
  }

  static LocalDate date(Map<String, String> params, String key) {
    String value = params.getOrDefault(key, "").trim();
    if (value.isEmpty()) return null;
    LocalDate parsed = utcDate(value);
    if (parsed == null)
      throw new BadRequestResponse("Expected a UTC calendar date in yyyy-MM-dd format.");
    return parsed;
  }

  private static LocalDate utcDate(String value) {
    if (value.length() != 10) return null;
    try {
      return LocalDate.parse(value);
    } catch (DateTimeParseException e) {
      return null;
    }
  }

  /**
   * 解析项目列表查询参数，构建 typed ProjectListFilter。
   *
   * @param params Javalin 扁平 query param map
   * @return 已验证的项目列表过滤器
   */
  public static ProjectListFilter parseProjectListFilter(Map<String, String> params) {
    ProjectListFilter filter = ProjectListFilter.defaults();

    String q = params.getOrDefault("q", "").trim();
    if (!q.isEmpty()) {
      filter = filter.withTitle(TitleFilter.of(q));
    }

    String rawSort = params.getOrDefault("sort", "last_active").trim().toLowerCase();
    String rawDir = params.getOrDefault("dir", "desc").trim().toLowerCase();
    String dir = ("asc".equals(rawDir)) ? "asc" : "desc";
    String sortKey = PROJECT_SORT_MAP.getOrDefault(rawSort, "last_active");
    filter = filter.withSort(Sort.ofProject(sortKey, dir));

    int page = parsePage(params);
    int pageSize = parsePageSize(params);
    int offset = (page - 1) * pageSize;
    filter = filter.withPage(PageRequest.ofOffset(offset, pageSize));

    return filter;
  }

  /**
   * 将 UI sort key 解析为会话列表的数据库排序字段。
   *
   * <p>未知 key 回退到指定默认排序字段。
   *
   * @param uiSortKey UI 排序键
   * @param defaultDbField 默认排序字段
   * @return 数据库排序字段
   */
  public static String resolveSessionSortField(String uiSortKey, String defaultDbField) {
    return SESSION_SORT_MAP.getOrDefault(uiSortKey, defaultDbField);
  }

  /**
   * 返回 UI 使用的 sort key echo（模板需要回显当前排序字段）。
   *
   * <p>Python 中 template 使用 'updated' 代替 'ended-at'，此处做等价映射。
   *
   * @param params Javalin 扁平 query param map
   * @return UI sort key
   */
  public static String uiSortKey(Map<String, String> params) {
    String raw = params.getOrDefault("sort", "").trim().toLowerCase();
    if ("ended-at".equals(raw)) {
      return "updated";
    }
    return raw.isEmpty() ? "ended-at" : raw;
  }

  /**
   * 归一化 Sessions 页面 agent 查询值。
   *
   * <p>{@code all} 与空值都表示不过滤；{@code claude-code} 是 {@code claude_code} 的 URL 别名。
   *
   * @param agent 原始 agent query 值
   * @return repository 使用的 canonical agent 值，空字符串表示不过滤
   */
  public static String normalizeSessionAgent(String agent) {
    String normalized = agent == null ? "" : agent.trim().toLowerCase();
    return SESSION_AGENT_ALIASES.getOrDefault(normalized, normalized);
  }
}
