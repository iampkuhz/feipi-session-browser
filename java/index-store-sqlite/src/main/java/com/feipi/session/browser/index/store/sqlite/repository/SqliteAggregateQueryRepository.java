package com.feipi.session.browser.index.store.sqlite.repository;

import com.feipi.session.browser.index.api.IndexQueryException;
import com.feipi.session.browser.index.api.query.AggregateQueryPort;
import com.feipi.session.browser.index.api.query.ProjectListSummary;
import com.feipi.session.browser.index.api.query.ProjectStats;
import com.feipi.session.browser.index.store.sqlite.connection.IndexConnection;
import com.feipi.session.browser.index.store.sqlite.mapper.TokenProvenanceSqlMapper;
import com.feipi.session.browser.index.store.sqlite.row.ProjectListSummaryRow;
import com.feipi.session.browser.index.store.sqlite.row.ProjectStatsRow;
import com.feipi.session.browser.index.store.sqlite.row.TopProjectRow;
import com.feipi.session.browser.index.store.sqlite.tx.ReadTransaction;
import com.feipi.session.browser.index.store.sqlite.util.SqliteSqlUtils;
import com.feipi.session.browser.index.store.sqlite.util.SqliteSqlUtils.WhereClauses;
import com.feipi.session.browser.query.api.PageRequest;
import com.feipi.session.browser.query.api.PageResult;
import com.feipi.session.browser.query.api.ProjectListFilter;
import com.feipi.session.browser.query.api.Sort;
import com.feipi.session.browser.query.api.TitleFilter;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 聚合查询只读仓库。
 *
 * <p>校验放置：
 *
 * <ul>
 *   <li>过滤值格式由 query-api 过滤器类型在 factory 完成校验。
 *   <li>排序字段合法性由 {@link com.feipi.session.browser.query.api.ProjectSortField} 枚举限定。
 *   <li>本类信任已验证的 typed filter，只负责 SQL 拼接和参数绑定。
 * </ul>
 */
public final class SqliteAggregateQueryRepository implements AggregateQueryPort {

  /** 项目统计聚合 SELECT 子句，projectStats 和 listProjects 共享。 */
  private static final String CANONICAL_PROJECT_KEY_EXPR =
      """
      CASE
          WHEN project_key LIKE '/%' THEN project_key
          WHEN project_key LIKE '-Users-%' AND cwd LIKE '/%' THEN cwd
          ELSE project_key
      END\
      """;

  private static final String PROJECT_STATS_SELECT =
      """
      SELECT
          %s as project_key,
          COALESCE(NULLIF(MAX(project_name), ''), %s) as project_name,
          COUNT(*) as total_sessions,
          COUNT(CASE WHEN content_measured = 1 THEN 1 END) as content_sample_count,
          SUM(CASE WHEN agent='claude_code' THEN 1 ELSE 0 END) as claude_sessions,
          SUM(CASE WHEN agent='codex' THEN 1 ELSE 0 END) as codex_sessions,
          SUM(CASE WHEN agent='qoder' THEN 1 ELSE 0 END) as qoder_sessions,
          MIN(NULLIF(started_at, '')) as first_seen,
          MAX(ended_at) as last_seen,
          COALESCE(SUM(fresh_input_tokens), 0) as total_fresh_input_tokens,
          COALESCE(SUM(output_tokens), 0) as total_output_tokens,
          COALESCE(SUM(cache_read_tokens), 0) as total_cache_read_tokens,
          COALESCE(SUM(cache_write_tokens), 0) as total_cache_write_tokens,
          COALESCE(SUM(total_tokens), 0) as total_tokens,
          COALESCE(SUM(tool_call_count), 0) as total_tool_calls,
          COALESCE(SUM(failed_tool_count), 0) as total_failed_tools,
          COALESCE(SUM(user_message_count), 0) as total_user_messages,
          COALESCE(SUM(assistant_message_count), 0) as total_assistant_messages
          , %s
      FROM sessions\
      """
          .formatted(
              CANONICAL_PROJECT_KEY_EXPR,
              CANONICAL_PROJECT_KEY_EXPR,
              TokenProvenanceSqlMapper.aggregateColumns());

  /** Top-N 项目聚合基础 SELECT，topProjectsByTokens 和 topProjectsByTools 共享。 */
  private static final String TOP_PROJECTS_BASE =
      """
      SELECT
          project_key, project_name,
          COALESCE(SUM(total_tokens), 0) as total_tokens,
          COALESCE(SUM(tool_call_count), 0) as total_tools,
          COALESCE(SUM(failed_tool_count), 0) as failed_tools,
          COUNT(*) as session_count
      FROM sessions WHERE project_key != '' GROUP BY project_key\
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
  public SqliteAggregateQueryRepository(IndexConnection indexConnection) {
    this.indexConnection = Objects.requireNonNull(indexConnection, "indexConnection 不得为 null");
  }

  private static <T> T execute(String operation, SqlQuery<T> query) {
    try {
      return query.execute();
    } catch (SQLException e) {
      throw new IndexQueryException("SQLite aggregate query failed: " + operation, e);
    }
  }

  private static PageResult<ProjectStats> projectPage(PageResult<ProjectStatsRow> page) {
    return new PageResult<>(
        new ArrayList<ProjectStats>(page.items()), page.totalCount(), page.nextCursor());
  }

  // ── 项目查询 ──

  /**
   * 查询单个项目的聚合统计。
   *
   * <p>对应 Python {@code get_project_stats}。不存在的项目返回空统计。
   *
   * @param projectKey 项目键
   * @return 项目统计行
   */
  @Override
  public ProjectStats projectStats(String projectKey) {
    return execute("project stats", () -> projectStatsSql(projectKey));
  }

  private ProjectStatsRow projectStatsSql(String projectKey) throws SQLException {
    Objects.requireNonNull(projectKey, "projectKey 不得为 null");
    String sql =
        PROJECT_STATS_SELECT
            + " WHERE "
            + CANONICAL_PROJECT_KEY_EXPR
            + " = ? GROUP BY "
            + CANONICAL_PROJECT_KEY_EXPR;
    try (ReadTransaction rt = indexConnection.readTransaction();
        PreparedStatement ps = rt.connection().prepareStatement(sql)) {
      ps.setString(1, projectKey);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          return mapProjectStatsRow(rs);
        }
        return new ProjectStatsRow(projectKey, "", 0, 0, 0, 0, "", "", 0, 0, 0, 0, 0, 0, 0, 0, 0);
      }
    }
  }

  /**
   * 计数匹配搜索条件的项目数。
   *
   * <p>对应 Python {@code count_projects}。搜索匹配 project_name、project_key 或 cwd。
   *
   * @param filter 项目列表过滤器
   * @return 去重项目数
   */
  @Override
  public long countProjects(ProjectListFilter filter) {
    return execute("count projects", () -> countProjectsSql(filter));
  }

  private long countProjectsSql(ProjectListFilter filter) throws SQLException {
    Objects.requireNonNull(filter, "filter 不得为 null");
    WhereClauses clauses = buildProjectSearchClauses(filter.titleFilter());
    try (ReadTransaction rt = indexConnection.readTransaction()) {
      return countDistinctProjects(rt, clauses);
    }
  }

  /**
   * 查询项目列表页在当前搜索条件下的完整聚合总量。
   *
   * <p>与 Projects list API contract 对齐：返回项目数、会话数、token 四段合计、工具调用和失败工具数。
   *
   * @param filter 项目列表过滤器
   * @return 项目列表聚合摘要
   */
  @Override
  public ProjectListSummary projectListSummary(ProjectListFilter filter) {
    return execute("summarize projects", () -> projectListSummarySql(filter));
  }

  private ProjectListSummaryRow projectListSummarySql(ProjectListFilter filter)
      throws SQLException {
    Objects.requireNonNull(filter, "filter 不得为 null");
    WhereClauses clauses = buildProjectSearchClauses(filter.titleFilter());
    String sql =
        "SELECT COUNT(DISTINCT "
            + CANONICAL_PROJECT_KEY_EXPR
            + ") AS project_count,"
            + " COUNT(*) AS session_count,"
            + " COUNT(CASE WHEN content_measured = 1 THEN 1 END) AS content_sample_count,"
            + " COALESCE(SUM(fresh_input_tokens), 0) AS fresh_input_tokens,"
            + " COALESCE(SUM(cache_read_tokens), 0) AS cache_read_tokens,"
            + " COALESCE(SUM(cache_write_tokens), 0) AS cache_write_tokens,"
            + " COALESCE(SUM(output_tokens), 0) AS output_tokens,"
            + " COALESCE(SUM(total_tokens), 0) AS total_tokens,"
            + " COALESCE(SUM(tool_call_count), 0) AS tool_call_count,"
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
        return new ProjectListSummaryRow(
            rs.getLong("project_count"),
            rs.getLong("session_count"),
            fresh,
            cacheRead,
            cacheWrite,
            output,
            rs.getLong("total_tokens"),
            rs.getLong("tool_call_count"),
            rs.getLong("failed_tool_count"),
            TokenProvenanceSqlMapper.read(rs),
            rs.getLong("content_sample_count"));
      }
    }
  }

  /**
   * 分页查询项目聚合列表。
   *
   * <p>对应 Python {@code list_projects}。排序字段由枚举白名单限定。
   *
   * @param filter 项目列表过滤器
   * @return 分页项目统计结果
   */
  @Override
  public PageResult<ProjectStats> listProjects(ProjectListFilter filter) {
    return execute("list projects", () -> projectPage(listProjectsSql(filter)));
  }

  private PageResult<ProjectStatsRow> listProjectsSql(ProjectListFilter filter)
      throws SQLException {
    Objects.requireNonNull(filter, "filter 不得为 null");
    WhereClauses clauses = buildProjectSearchClauses(filter.titleFilter());
    Sort sort = filter.sort();
    PageRequest page = filter.page();

    String orderExpr = projectSortToSql(sort);
    String sql =
        PROJECT_STATS_SELECT
            + " "
            + clauses.whereFragment()
            + " GROUP BY "
            + CANONICAL_PROJECT_KEY_EXPR
            + " ORDER BY "
            + orderExpr
            + " LIMIT ? OFFSET ?";

    try (ReadTransaction rt = indexConnection.readTransaction()) {
      long totalCount = countDistinctProjects(rt, clauses);
      List<ProjectStatsRow> rows = new ArrayList<>();
      try (PreparedStatement ps = rt.connection().prepareStatement(sql)) {
        int idx = SqliteSqlUtils.bindParams(ps, clauses.params(), 1);
        ps.setInt(idx, page.limit());
        ps.setInt(idx + 1, page.offset());
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            rows.add(mapProjectStatsRow(rs));
          }
        }
      }
      return PageResult.ofOffset(rows, totalCount);
    }
  }

  // ── Top-N 查询 ──

  /**
   * 按 token 总量排行的项目。
   *
   * <p>对应 Python {@code get_top_projects_by_tokens}。
   *
   * @param limit 最大返回行数
   * @return 按 token 总量降序排列的项目行列表
   */
  public List<TopProjectRow> topProjectsByTokens(int limit) throws SQLException {
    validateLimit(limit);
    String sql = TOP_PROJECTS_BASE + " ORDER BY total_tokens DESC LIMIT ?";
    try (ReadTransaction rt = indexConnection.readTransaction();
        PreparedStatement ps = rt.connection().prepareStatement(sql)) {
      ps.setInt(1, limit);
      return readTopProjectRows(ps);
    }
  }

  /**
   * 按工具调用总数排行的项目。
   *
   * <p>对应 Python {@code get_top_projects_by_tools}。
   *
   * @param limit 最大返回行数
   * @return 按工具调用数降序排列的项目行列表
   */
  public List<TopProjectRow> topProjectsByTools(int limit) throws SQLException {
    validateLimit(limit);
    String sql = TOP_PROJECTS_BASE + " ORDER BY total_tools DESC LIMIT ?";
    try (ReadTransaction rt = indexConnection.readTransaction();
        PreparedStatement ps = rt.connection().prepareStatement(sql)) {
      ps.setInt(1, limit);
      return readTopProjectRows(ps);
    }
  }

  // ── 内部辅助方法 ──

  /** 项目搜索 WHERE 子句构建。 */
  private static WhereClauses buildProjectSearchClauses(TitleFilter titleFilter) {
    if (titleFilter.isUnfiltered()) {
      return new WhereClauses("WHERE " + CANONICAL_PROJECT_KEY_EXPR + " != ''", List.of());
    }
    String pattern = "%" + titleFilter.keyword() + "%";
    String where =
        "WHERE "
            + CANONICAL_PROJECT_KEY_EXPR
            + " != '' AND (LOWER(project_name) LIKE LOWER(?) "
            + "OR LOWER(project_key) LIKE LOWER(?) "
            + "OR LOWER(cwd) LIKE LOWER(?))";
    return new WhereClauses(where, List.of(pattern, pattern, pattern));
  }

  /** 将项目排序转为 SQL ORDER BY 片段。LAST_ACTIVE 映射为 last_seen。 */
  private static String projectSortToSql(Sort sort) {
    // ProjectSortField.LAST_ACTIVE 的 sortKey 是 "last_active"，但 SQL 聚合别名是 "last_seen"
    if ("last_active".equals(sort.sortKey())) {
      return "last_seen " + sort.order().name();
    }
    return sort.toSqlFragment();
  }

  /** 统计去重项目数。 */
  private static long countDistinctProjects(ReadTransaction rt, WhereClauses clauses)
      throws SQLException {
    String sql =
        "SELECT COUNT(DISTINCT NULLIF("
            + CANONICAL_PROJECT_KEY_EXPR
            + ", '')) FROM sessions "
            + clauses.whereFragment();
    try (PreparedStatement ps = rt.connection().prepareStatement(sql)) {
      SqliteSqlUtils.bindParams(ps, clauses.params(), 1);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  /** 映射 ProjectStatsRow（单项目和列表共用）。 */
  private static ProjectStatsRow mapProjectStatsRow(ResultSet rs) throws SQLException {
    String projectKey = rs.getString("project_key");
    String projectName = displayProjectName(projectKey, rs.getString("project_name"));
    return new ProjectStatsRow(
        projectKey,
        projectName,
        rs.getLong("total_sessions"),
        rs.getLong("claude_sessions"),
        rs.getLong("codex_sessions"),
        rs.getLong("qoder_sessions"),
        SqliteSqlUtils.nullToEmpty(rs.getString("first_seen")),
        SqliteSqlUtils.nullToEmpty(rs.getString("last_seen")),
        rs.getLong("total_fresh_input_tokens"),
        rs.getLong("total_output_tokens"),
        rs.getLong("total_cache_read_tokens"),
        rs.getLong("total_cache_write_tokens"),
        rs.getLong("total_tokens"),
        rs.getLong("total_tool_calls"),
        rs.getLong("total_failed_tools"),
        rs.getLong("total_user_messages"),
        rs.getLong("total_assistant_messages"),
        TokenProvenanceSqlMapper.read(rs),
        rs.getLong("content_sample_count"));
  }

  /** 详情/列表使用 canonical key 做路由，展示名优先使用路径 basename。 */
  private static String displayProjectName(String projectKey, String rawProjectName) {
    if (projectKey == null || projectKey.isBlank()) {
      return SqliteSqlUtils.nullToEmpty(rawProjectName);
    }
    if (projectKey.startsWith("/")) {
      String trimmed =
          projectKey.endsWith("/") ? projectKey.substring(0, projectKey.length() - 1) : projectKey;
      int lastSlash = trimmed.lastIndexOf('/');
      if (lastSlash >= 0 && lastSlash < trimmed.length() - 1) {
        return trimmed.substring(lastSlash + 1);
      }
    }
    String name = SqliteSqlUtils.nullToEmpty(rawProjectName);
    return name.isBlank() ? projectKey : name;
  }

  /** 读取 Top-N 项目行。 */
  private static List<TopProjectRow> readTopProjectRows(PreparedStatement ps) throws SQLException {
    List<TopProjectRow> rows = new ArrayList<>();
    try (ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        rows.add(
            new TopProjectRow(
                rs.getString("project_key"),
                rs.getString("project_name"),
                rs.getLong("total_tokens"),
                rs.getLong("total_tools"),
                rs.getLong("failed_tools"),
                rs.getLong("session_count")));
      }
    }
    return rows;
  }

  /** 校验 limit 参数为正整数。 */
  private static void validateLimit(int limit) {
    if (limit < 1) {
      throw new IllegalArgumentException("limit 必须为正; got " + limit);
    }
  }
}
