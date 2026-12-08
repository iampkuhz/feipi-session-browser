package com.feipi.session.browser.index.store.sqlite.repository;

import com.feipi.session.browser.index.api.IndexQueryException;
import com.feipi.session.browser.index.api.query.ProjectOption;
import com.feipi.session.browser.index.api.query.SessionInvestigationTarget;
import com.feipi.session.browser.index.api.query.SessionListSummary;
import com.feipi.session.browser.index.api.query.SessionQueryPort;
import com.feipi.session.browser.index.api.query.SessionRecord;
import com.feipi.session.browser.index.store.sqlite.connection.IndexConnection;
import com.feipi.session.browser.index.store.sqlite.mapper.SqliteSessionResultSetMapper;
import com.feipi.session.browser.index.store.sqlite.mapper.TokenProvenanceSqlMapper;
import com.feipi.session.browser.index.store.sqlite.row.ProjectOptionRow;
import com.feipi.session.browser.index.store.sqlite.row.SessionListAggregate;
import com.feipi.session.browser.index.store.sqlite.row.SessionListSummaryRow;
import com.feipi.session.browser.index.store.sqlite.row.SessionRow;
import com.feipi.session.browser.index.store.sqlite.tx.ReadTransaction;
import com.feipi.session.browser.index.store.sqlite.util.SqliteSqlUtils;
import com.feipi.session.browser.index.store.sqlite.util.SqliteSqlUtils.WhereClauses;
import com.feipi.session.browser.query.api.AgentFilter;
import com.feipi.session.browser.query.api.FailureStatus;
import com.feipi.session.browser.query.api.ModelFilter;
import com.feipi.session.browser.query.api.PageRequest;
import com.feipi.session.browser.query.api.PageResult;
import com.feipi.session.browser.query.api.ProjectFilter;
import com.feipi.session.browser.query.api.SessionInvestigationFilter;
import com.feipi.session.browser.query.api.SessionListFilter;
import com.feipi.session.browser.query.api.Sort;
import com.feipi.session.browser.query.api.TitleFilter;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 会话只读查询仓库。
 *
 * <p>迁移 Python {@code queries.py} 中 session list、search、count 和 lookup 四个查询。 所有 SQL
 * 使用参数化绑定，用户输入仅作为参数，不拼接 SQL。
 *
 * <p>校验放置：
 *
 * <ul>
 *   <li>过滤值格式由 {@link SessionListFilter} 及其子过滤器在 factory 完成校验。
 *   <li>排序字段合法性由 {@link com.feipi.session.browser.query.api.SessionSortField} 枚举限定。
 *   <li>本类信任已验证的 typed filter，只负责 SQL 拼接和参数绑定。
 * </ul>
 *
 * <p>读事务短生命周期：每个方法在 try-with-resources 中使用 {@link ReadTransaction}， 查询完成即释放。
 */
public final class SqliteSessionQueryRepository implements SessionQueryPort {

  private static final String ROUND_SORT_VALUE =
      "CASE WHEN model_call_count IS NULL THEN round_count ELSE NULLIF(model_call_count, 0) END";

  private static final String ACTIVE_TASK_SORT_VALUE =
      "CASE WHEN json_valid(timing_json) THEN CASE WHEN "
          + "json_extract(timing_json, '$.activeTaskPrecision') IN ('measured', 'partial') "
          + "AND json_type(timing_json, '$.activeTaskSeconds') IN ('integer', 'real') "
          + "AND json_extract(timing_json, '$.activeTaskSeconds') >= 0 "
          + "THEN json_extract(timing_json, '$.activeTaskSeconds') END END";

  private static final String CANONICAL_PROJECT_KEY_EXPR =
      """
      CASE
          WHEN project_key LIKE '/%' THEN project_key
          WHEN project_key LIKE '-Users-%' AND cwd LIKE '/%' THEN cwd
          ELSE project_key
      END\
      """;

  private final IndexConnection indexConnection;

  /**
   * 封装一次可能抛出 {@link SQLException} 的只读查询。
   *
   * @param <T> 查询结果类型
   */
  @FunctionalInterface
  private interface SqlQuery<T> {
    T execute() throws SQLException;
  }

  /**
   * 使用已有 {@link IndexConnection} 创建仓库。
   *
   * @param indexConnection 已初始化的 index 连接，schema 必须已就绪
   */
  public SqliteSessionQueryRepository(IndexConnection indexConnection) {
    this.indexConnection = Objects.requireNonNull(indexConnection, "indexConnection 不得为 null");
  }

  /** 最新扫描状态直读数据库，独立于发布代号及数据查询缓存。 */
  @Override
  public Optional<com.feipi.session.browser.index.api.query.ScanStatus> latestScan() {
    return execute(
        "latest scan",
        () -> {
          try (ReadTransaction transaction = indexConnection.readTransaction();
              PreparedStatement statement =
                  transaction
                      .connection()
                      .prepareStatement(
                          "SELECT id, status, mode, started_at, finished_at, error_count, failures_json, processed_count, EXISTS(SELECT 1 FROM index_metadata WHERE key = 'published_generation') AS published FROM scan_log ORDER BY id DESC LIMIT 1");
              ResultSet result = statement.executeQuery()) {
            if (!result.next()) return Optional.empty();
            double finished = result.getDouble("finished_at");
            Double finishedAt = result.wasNull() ? null : finished;
            java.util.List<com.feipi.session.browser.index.api.write.ScanFailure> failures;
            try {
              failures =
                  new com.fasterxml.jackson.databind.ObjectMapper()
                      .readValue(
                          result.getString("failures_json"),
                          new com.fasterxml.jackson.core.type.TypeReference<
                              java.util.List<
                                  com.feipi.session.browser.index.api.write.ScanFailure>>() {});
            } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
              failures =
                  java.util.List.of(
                      com.feipi.session.browser.index.api.write.ScanFailure.generic());
            }
            return Optional.of(
                new com.feipi.session.browser.index.api.query.ScanStatus(
                    result.getLong("id"),
                    result.getString("status"),
                    result.getString("mode"),
                    result.getDouble("started_at"),
                    finishedAt,
                    result.getInt("processed_count"),
                    result.getInt("error_count"),
                    failures,
                    result.getInt("published") == 1));
          }
        });
  }

  /** 每次读取独立的已提交发布代号，不使用查询缓存。 */
  @Override
  public String publishedGeneration() {
    return execute(
        "published generation",
        () -> {
          try (ReadTransaction transaction = indexConnection.readTransaction();
              PreparedStatement statement =
                  transaction
                      .connection()
                      .prepareStatement(
                          "SELECT value FROM index_metadata WHERE key = 'published_generation'");
              ResultSet result = statement.executeQuery()) {
            return result.next() ? result.getString(1) : "legacy";
          }
        });
  }

  /**
   * 获取底层 index 连接。
   *
   * <p>供 application 层详情仓库共享连接池。
   *
   * @return 已初始化的 index 连接
   */
  public IndexConnection indexConnection() {
    return indexConnection;
  }

  private static <T> T execute(String operation, SqlQuery<T> query) {
    try {
      return query.execute();
    } catch (SQLException e) {
      throw new IndexQueryException("SQLite session query failed: " + operation, e);
    }
  }

  private static PageResult<SessionRecord> sessionPage(PageResult<SessionRow> page) {
    return new PageResult<>(
        new ArrayList<SessionRecord>(page.items()), page.totalCount(), page.nextCursor());
  }

  /**
   * 按主键查找单个会话。
   *
   * <p>对应 Python {@code get_session}。详情路由使用此查询。
   *
   * @param sessionKey 会话主键，格式 {@code agent:session_id}
   * @return 匹配的行，不存在时返回 empty
   */
  @Override
  public Optional<SessionRecord> getSession(String sessionKey) {
    return execute("get session", () -> getSessionSql(sessionKey).map(row -> (SessionRecord) row));
  }

  private Optional<SessionRow> getSessionSql(String sessionKey) throws SQLException {
    Objects.requireNonNull(sessionKey, "sessionKey 不得为 null");
    String sql =
        "SELECT "
            + SqliteSessionResultSetMapper.ALL_COLUMNS
            + " FROM sessions"
            + " WHERE session_key = ?"
            + " OR (agent = ? AND session_id = ?)"
            + " ORDER BY CASE WHEN session_key = ? THEN 0 ELSE 1 END,"
            + " ended_at DESC, indexed_at DESC, session_key ASC"
            + " LIMIT 1";
    try (ReadTransaction rt = indexConnection.readTransaction();
        PreparedStatement ps = rt.connection().prepareStatement(sql)) {
      ps.setString(1, sessionKey);
      RouteIdentity routeIdentity = RouteIdentity.fromSessionKey(sessionKey);
      ps.setString(2, routeIdentity.agent());
      ps.setString(3, routeIdentity.sessionId());
      ps.setString(4, sessionKey);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          return Optional.of(SqliteSessionResultSetMapper.mapRow(rs));
        }
        return Optional.empty();
      }
    }
  }

  /**
   * 表示 RouteIdentity 数据。
   *
   * @param agent agent 类型标识。
   * @param sessionId provider session 标识符。
   */
  private record RouteIdentity(String agent, String sessionId) {
    static RouteIdentity fromSessionKey(String sessionKey) {
      int colonIdx = sessionKey.indexOf(':');
      if (colonIdx <= 0 || colonIdx >= sessionKey.length() - 1) {
        return new RouteIdentity("", "");
      }
      return new RouteIdentity(
          sessionKey.substring(0, colonIdx), sessionKey.substring(colonIdx + 1));
    }
  }

  /**
   * 过滤、排序、分页查询会话列表。
   *
   * <p>对应 Python {@code list_sessions}。排序字段来自枚举白名单，无 SQL 注入风险。
   *
   * @param filter 会话列表复合过滤器
   * @return 分页结果，包含会话行和总数
   */
  @Override
  public PageResult<SessionRecord> listSessions(SessionListFilter filter) {
    return execute("list sessions", () -> sessionPage(listSessionsSql(filter)));
  }

  private PageResult<SessionRow> listSessionsSql(SessionListFilter filter) throws SQLException {
    Objects.requireNonNull(filter, "filter 不得为 null");

    WhereClauses clauses = buildFilterClauses(filter);
    Sort sort = filter.sort();
    PageRequest page = filter.page();

    String orderBy =
        "active_task_seconds".equals(sort.sortKey())
            ? "("
                + ACTIVE_TASK_SORT_VALUE
                + ") IS NULL, "
                + ACTIVE_TASK_SORT_VALUE
                + " "
                + sort.order().getValue()
                + ", session_key ASC"
            : "round_count".equals(sort.sortKey())
                ? ROUND_SORT_VALUE
                    + " IS NULL, "
                    + ROUND_SORT_VALUE
                    + " "
                    + sort.order().getValue()
                    + ", session_key ASC"
                : sort.toSqlFragment();

    // 列表查询：SELECT + WHERE + ORDER BY + LIMIT + OFFSET
    String listSql =
        "SELECT "
            + SqliteSessionResultSetMapper.ALL_COLUMNS
            + " FROM sessions "
            + clauses.whereFragment()
            + " ORDER BY "
            + orderBy
            + " LIMIT ? OFFSET ?";

    try (ReadTransaction rt = indexConnection.readTransaction()) {
      // 先查总数
      long totalCount = executeCountQuery(rt.connection(), clauses);

      // 再查列表
      List<SessionRow> rows = new ArrayList<>();
      try (PreparedStatement ps = rt.connection().prepareStatement(listSql)) {
        int paramIndex = SqliteSqlUtils.bindParams(ps, clauses.params(), 1);
        ps.setInt(paramIndex, page.limit());
        ps.setInt(paramIndex + 1, page.offset());
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            rows.add(SqliteSessionResultSetMapper.mapRow(rs));
          }
        }
      }

      return PageResult.ofOffset(rows, totalCount);
    }
  }

  /**
   * 过滤后会话总数。
   *
   * <p>对应 Python {@code count_sessions}。与 {@link #listSessions} 共享 WHERE 构建逻辑。
   *
   * @param filter 会话列表复合过滤器
   * @return 匹配会话数
   */
  @Override
  public long countSessions(SessionListFilter filter) {
    return execute("count sessions", () -> countSessionsSql(filter));
  }

  @Override
  public List<Long> countSessionsByFilter(List<SessionListFilter> filters) {
    return execute(
        "count session scopes",
        () -> {
          try (ReadTransaction transaction = indexConnection.readTransaction()) {
            var counts = new ArrayList<Long>(filters.size());
            for (SessionListFilter filter : filters) {
              counts.add(executeCountQuery(transaction.connection(), buildFilterClauses(filter)));
            }
            return List.copyOf(counts);
          }
        });
  }

  private long countSessionsSql(SessionListFilter filter) throws SQLException {
    Objects.requireNonNull(filter, "filter 不得为 null");
    WhereClauses clauses = buildFilterClauses(filter);
    try (ReadTransaction rt = indexConnection.readTransaction()) {
      return executeCountQuery(rt.connection(), clauses);
    }
  }

  /**
   * 过滤后会话列表完整聚合总量。
   *
   * <p>与列表 API contract 对齐：返回会话数、项目数、token 四段合计和 failed tool 数。
   *
   * @param filter 会话列表复合过滤器
   * @return 完整聚合结果
   */
  @Override
  public SessionListSummary listSummary(SessionListFilter filter) {
    return execute("summarize sessions", () -> listSummarySql(filter));
  }

  private SessionListSummaryRow listSummarySql(SessionListFilter filter) throws SQLException {
    Objects.requireNonNull(filter, "filter 不得为 null");
    WhereClauses clauses = buildFilterClauses(filter);
    String sql =
        "SELECT COUNT(*) AS session_count,"
            + " COUNT(DISTINCT NULLIF("
            + CANONICAL_PROJECT_KEY_EXPR
            + ", '')) AS project_count,"
            + " COALESCE(SUM(fresh_input_tokens), 0) AS fresh_input_tokens,"
            + " COALESCE(SUM(cache_read_tokens), 0) AS cache_read_tokens,"
            + " COALESCE(SUM(cache_write_tokens), 0) AS cache_write_tokens,"
            + " COALESCE(SUM(output_tokens), 0) AS output_tokens,"
            + " COALESCE(SUM(total_tokens), 0) AS total_tokens,"
            + " COALESCE(SUM(failed_tool_count), 0) AS failed_tool_count"
            + ", "
            + TokenProvenanceSqlMapper.aggregateColumns()
            + " FROM sessions "
            + clauses.whereFragment();

    try (ReadTransaction rt = indexConnection.readTransaction();
        PreparedStatement ps = rt.connection().prepareStatement(sql)) {
      SqliteSqlUtils.bindParams(ps, clauses.params(), 1);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        long fresh = rs.getLong("fresh_input_tokens");
        long cacheRead = rs.getLong("cache_read_tokens");
        long cacheWrite = rs.getLong("cache_write_tokens");
        long output = rs.getLong("output_tokens");
        return new SessionListSummaryRow(
            rs.getLong("session_count"),
            rs.getLong("project_count"),
            fresh,
            cacheRead,
            cacheWrite,
            output,
            rs.getLong("total_tokens"),
            rs.getLong("failed_tool_count"),
            TokenProvenanceSqlMapper.read(rs));
      }
    }
  }

  /**
   * 返回当前过滤条件下可用的 model 候选项。
   *
   * @param filter 会话列表复合过滤器
   * @return 按大小写无关顺序排列的非空 model 列表
   */
  @Override
  public List<String> listModelOptions(SessionListFilter filter) {
    return execute("list model options", () -> listModelOptionsSql(filter));
  }

  @Override
  public List<String> listCallModelOptions(SessionListFilter filter) {
    return execute(
        "list call model options",
        () -> {
          try (var transaction = indexConnection.readTransaction()) {
            return SqliteSessionInvestigation.callModels(
                transaction.connection(),
                buildFilterClauses(filter.withInvestigation(SessionInvestigationFilter.NONE)),
                filter.investigation());
          }
        });
  }

  @Override
  public Map<String, SessionInvestigationTarget> investigationTargets(
      SessionListFilter filter, List<String> sessionKeys) {
    if (sessionKeys.isEmpty() || !filter.investigation().selectsCall()) return Map.of();
    return execute(
        "locate investigation targets",
        () -> {
          try (var transaction = indexConnection.readTransaction()) {
            return SqliteSessionInvestigation.targets(
                transaction.connection(), filter.investigation(), sessionKeys);
          }
        });
  }

  private List<String> listModelOptionsSql(SessionListFilter filter) throws SQLException {
    Objects.requireNonNull(filter, "filter 不得为 null");
    WhereClauses clauses = buildFilterClauses(filter);
    String sql =
        "SELECT DISTINCT model FROM sessions "
            + clauses.whereFragment()
            + (clauses.whereFragment().isEmpty() ? " WHERE" : " AND")
            + " model <> '' ORDER BY LOWER(model), model";
    try (ReadTransaction rt = indexConnection.readTransaction();
        PreparedStatement ps = rt.connection().prepareStatement(sql)) {
      SqliteSqlUtils.bindParams(ps, clauses.params(), 1);
      try (ResultSet rs = ps.executeQuery()) {
        List<String> result = new ArrayList<>();
        while (rs.next()) {
          result.add(rs.getString(1));
        }
        return List.copyOf(result);
      }
    }
  }

  /**
   * 返回当前过滤条件下可用的 project 候选项。
   *
   * @param filter 会话列表复合过滤器
   * @return 按显示名称和 key 排列的项目候选项
   */
  @Override
  public List<ProjectOption> listProjectOptions(SessionListFilter filter) {
    return execute(
        "list project options", () -> new ArrayList<ProjectOption>(listProjectOptionsSql(filter)));
  }

  private List<ProjectOptionRow> listProjectOptionsSql(SessionListFilter filter)
      throws SQLException {
    Objects.requireNonNull(filter, "filter 不得为 null");
    WhereClauses clauses = buildFilterClauses(filter);
    String projectKeyExpr = CANONICAL_PROJECT_KEY_EXPR;
    String sql =
        "SELECT "
            + projectKeyExpr
            + " AS project_key,"
            + " COALESCE(NULLIF(project_name, ''), "
            + projectKeyExpr
            + ") AS project_name"
            + " FROM sessions "
            + clauses.whereFragment()
            + (clauses.whereFragment().isBlank() ? " WHERE " : " AND ")
            + "NULLIF("
            + projectKeyExpr
            + ", '') IS NOT NULL"
            + " GROUP BY project_key"
            + " ORDER BY LOWER(project_name), LOWER(project_key)";
    try (ReadTransaction rt = indexConnection.readTransaction();
        PreparedStatement ps = rt.connection().prepareStatement(sql)) {
      SqliteSqlUtils.bindParams(ps, clauses.params(), 1);
      try (ResultSet rs = ps.executeQuery()) {
        List<ProjectOptionRow> result = new ArrayList<>();
        while (rs.next()) {
          result.add(
              new ProjectOptionRow(rs.getString("project_key"), rs.getString("project_name")));
        }
        return List.copyOf(result);
      }
    }
  }

  /**
   * 对应 Python {@code get_sessions_list_aggregate}。返回会话数、去重项目数和 令牌总数量。
   *
   * @param filter 会话列表复合过滤器
   * @return 聚合结果
   */
  @Override
  public com.feipi.session.browser.index.api.query.SessionListAggregate listAggregate(
      SessionListFilter filter) {
    return execute("aggregate sessions", () -> listAggregateSql(filter));
  }

  private SessionListAggregate listAggregateSql(SessionListFilter filter) throws SQLException {
    Objects.requireNonNull(filter, "filter 不得为 null");
    WhereClauses clauses = buildFilterClauses(filter);
    String sql =
        "SELECT COUNT(*) AS session_count,"
            + " COUNT(DISTINCT NULLIF("
            + CANONICAL_PROJECT_KEY_EXPR
            + ", '')) AS project_count,"
            + " COALESCE(SUM(total_tokens), 0) AS total_tokens"
            + ", "
            + TokenProvenanceSqlMapper.aggregateColumns()
            + " FROM sessions "
            + clauses.whereFragment();

    try (ReadTransaction rt = indexConnection.readTransaction();
        PreparedStatement ps = rt.connection().prepareStatement(sql)) {
      SqliteSqlUtils.bindParams(ps, clauses.params(), 1);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return new SessionListAggregate(
            rs.getLong("session_count"),
            rs.getLong("project_count"),
            rs.getLong("total_tokens"),
            TokenProvenanceSqlMapper.read(rs));
      }
    }
  }

  /**
   * 构建过滤 WHERE 子句和参数列表。
   *
   * <p>list、count、aggregate 三个查询共享同一过滤逻辑。 所有用户输入作为参数绑定，不拼接 SQL。
   */
  private static WhereClauses buildFilterClauses(SessionListFilter filter) {
    List<String> clauses = new ArrayList<>();
    List<Object> params = new ArrayList<>();

    // agent 过滤
    AgentFilter agentFilter = filter.agentFilter();
    if (!agentFilter.isUnfiltered()) {
      clauses.add("agent = ?");
      params.add(agentFilter.agent());
    }

    // 项目过滤
    ProjectFilter projectFilter = filter.projectFilter();
    if (!projectFilter.isUnfiltered()) {
      clauses.add(CANONICAL_PROJECT_KEY_EXPR + " = ?");
      params.add(projectFilter.projectKey());
    }

    // 模型过滤
    ModelFilter modelFilter = filter.modelFilter();
    if (!modelFilter.isUnfiltered()) {
      clauses.add("model = ?");
      params.add(modelFilter.model());
    }

    // 全局搜索：匹配 title、session_id、project、agent 和 model。
    TitleFilter titleFilter = filter.titleFilter();
    if (!titleFilter.isUnfiltered()) {
      clauses.add(
          "(LOWER(title) LIKE LOWER(?)"
              + " OR LOWER(session_id) LIKE LOWER(?)"
              + " OR LOWER(project_name) LIKE LOWER(?)"
              + " OR LOWER("
              + CANONICAL_PROJECT_KEY_EXPR
              + ") LIKE LOWER(?)"
              + " OR LOWER(agent) LIKE LOWER(?)"
              + " OR LOWER(model) LIKE LOWER(?))");
      String pattern = "%" + titleFilter.keyword() + "%";
      params.add(pattern);
      params.add(pattern);
      params.add(pattern);
      params.add(pattern);
      params.add(pattern);
      params.add(pattern);
    }

    // 失败状态过滤
    FailureStatus failureStatus = filter.failureStatus();
    if (failureStatus == FailureStatus.FAILED_ONLY) {
      clauses.add("failed_tool_count > 0");
    } else if (failureStatus == FailureStatus.SUCCESS_ONLY) {
      clauses.add("content_measured = 1 AND failed_tool_count = 0");
    }

    if (filter.investigation().selectsCall()) {
      clauses.add(
          "EXISTS (SELECT 1 FROM session_calls facts WHERE facts.session_key = sessions.session_key"
              + SqliteSessionInvestigation.predicates(filter.investigation(), params)
              + ")");
    }

    String whereFragment = clauses.isEmpty() ? "" : "WHERE " + String.join(" AND ", clauses);
    return new WhereClauses(whereFragment, List.copyOf(params));
  }

  /** 执行 COUNT(*) 查询。 */
  private static long executeCountQuery(Connection conn, WhereClauses clauses) throws SQLException {
    String sql = "SELECT COUNT(*) FROM sessions " + clauses.whereFragment();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      SqliteSqlUtils.bindParams(ps, clauses.params(), 1);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }
}
