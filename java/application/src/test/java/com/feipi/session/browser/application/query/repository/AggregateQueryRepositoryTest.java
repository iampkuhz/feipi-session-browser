package com.feipi.session.browser.application.query.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.feipi.session.browser.index.api.query.ProjectStats;
import com.feipi.session.browser.index.store.sqlite.connection.IndexConnection;
import com.feipi.session.browser.index.store.sqlite.connection.PragmaConfig;
import com.feipi.session.browser.index.store.sqlite.repository.SqliteAggregateQueryRepository;
import com.feipi.session.browser.index.store.sqlite.row.TopProjectRow;
import com.feipi.session.browser.index.store.sqlite.schema.IndexSchema;
import com.feipi.session.browser.query.api.PageRequest;
import com.feipi.session.browser.query.api.PageResult;
import com.feipi.session.browser.query.api.ProjectListFilter;
import com.feipi.session.browser.query.api.ProjectSortField;
import com.feipi.session.browser.query.api.Sort;
import com.feipi.session.browser.query.api.SortOrder;
import com.feipi.session.browser.query.api.TitleFilter;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link SqliteAggregateQueryRepository} 测试。
 *
 * <p>覆盖项目统计、Top-N 排行和空数据库边界。
 */
@DisplayName("SqliteAggregateQueryRepository 测试")
class AggregateQueryRepositoryTest {

  @TempDir Path tempDir;

  private Connection writerConnection;
  private IndexConnection indexConnection;
  private SqliteAggregateQueryRepository repo;

  @BeforeEach
  void setUp() throws Exception {
    Path dbFile = tempDir.resolve("test-qa040.db");
    String jdbcUrl = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    writerConnection = DriverManager.getConnection(jdbcUrl);
    PragmaConfig.DEFAULTS.apply(writerConnection);
    indexConnection = IndexConnection.create(writerConnection, PragmaConfig.DEFAULTS, jdbcUrl);
    IndexSchema.ensureSchema(indexConnection.writerConnection());
    insertTestData();
    repo = new SqliteAggregateQueryRepository(indexConnection);
  }

  @AfterEach
  void tearDown() throws Exception {
    try {
      if (indexConnection != null) {
        indexConnection.close();
      }
    } finally {
      // setup 部分失败时仍关闭原始连接；重复 close 对 JDBC 连接安全。
      if (writerConnection != null) {
        writerConnection.close();
      }
    }
  }

  private void insertTestData() throws Exception {
    String sql =
        "INSERT INTO sessions"
            + " (session_key, agent, session_id, title, project_key, project_name, cwd,"
            + " started_at, ended_at, duration_seconds, model_execution_seconds,"
            + " tool_execution_seconds, model, git_branch, source,"
            + " user_message_count, assistant_message_count, tool_call_count,"
            + " output_tokens, fresh_input_tokens, cache_read_tokens, cache_write_tokens,"
            + " total_tokens, failed_tool_count, subagent_instance_count,"
            + " indexed_at, file_mtime, file_path)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,"
            + " ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    insertSession(
        sql,
        "claude_code:sess-001",
        "claude_code",
        "sess-001",
        "实现登录功能",
        "proj-alpha",
        "Alpha 项目",
        "/home/user/alpha",
        "2026-06-22T10:00:00Z",
        "2026-06-22T11:00:00Z",
        3600.0,
        3000.0,
        500.0,
        "claude-3-opus",
        10,
        20,
        50,
        100000,
        50000,
        30000,
        20000,
        200000,
        3,
        2);

    insertSession(
        sql,
        "codex:sess-002",
        "codex",
        "sess-002",
        "修复 bug 和优化性能",
        "proj-beta",
        "Beta 项目",
        "/home/user/beta",
        "2026-06-23T09:00:00Z",
        "2026-06-23T10:00:00Z",
        3600.0,
        2500.0,
        800.0,
        "gpt-4",
        5,
        10,
        30,
        80000,
        40000,
        20000,
        10000,
        150000,
        0,
        0);

    insertSession(
        sql,
        "claude_code:sess-003",
        "claude_code",
        "sess-003",
        "Unicode 日本語テスト",
        "proj-alpha",
        "Alpha 项目",
        "/home/user/alpha",
        "2026-06-23T08:00:00Z",
        "2026-06-23T09:30:00Z",
        5400.0,
        4000.0,
        1200.0,
        "claude-3-opus",
        15,
        30,
        80,
        200000,
        100000,
        50000,
        40000,
        390000,
        0,
        1);
  }

  private void insertSession(
      String sql,
      String sessionKey,
      String agent,
      String sessionId,
      String title,
      String projectKey,
      String projectName,
      String cwd,
      String startedAt,
      String endedAt,
      double duration,
      double modelExec,
      double toolExec,
      String model,
      long userMsg,
      long assistantMsg,
      long toolCall,
      long outputTokens,
      long freshInput,
      long cacheRead,
      long cacheWrite,
      long totalTokens,
      long failedTools,
      long subagentCount)
      throws Exception {
    indexConnection
        .writeQueue()
        .submit(
            c -> {
              try (var ps = c.prepareStatement(sql)) {
                ps.setString(1, sessionKey);
                ps.setString(2, agent);
                ps.setString(3, sessionId);
                ps.setString(4, title);
                ps.setString(5, projectKey);
                ps.setString(6, projectName);
                ps.setString(7, cwd);
                ps.setString(8, startedAt);
                ps.setString(9, endedAt);
                ps.setDouble(10, duration);
                ps.setDouble(11, modelExec);
                ps.setDouble(12, toolExec);
                ps.setString(13, model);
                ps.setString(14, "main");
                ps.setString(15, "cli");
                ps.setLong(16, userMsg);
                ps.setLong(17, assistantMsg);
                ps.setLong(18, toolCall);
                ps.setLong(19, outputTokens);
                ps.setLong(20, freshInput);
                ps.setLong(21, cacheRead);
                ps.setLong(22, cacheWrite);
                ps.setLong(23, totalTokens);
                ps.setLong(24, failedTools);
                ps.setLong(25, subagentCount);
                ps.setDouble(26, 1717200000.0);
                ps.setDouble(27, 1717200000.0);
                ps.setString(28, "/path/" + sessionId + ".json");
                ps.executeUpdate();
              }
            })
        .get();
  }

  // ── 项目查询 ──

  @Nested
  @DisplayName("projectStats：单项目聚合")
  class ProjectStatsTests {

    @Test
    @DisplayName("存在的项目返回完整统计")
    void existingProjectReturnsStats() throws Exception {
      ProjectStats row = repo.projectStats("proj-alpha");
      assertThat(row.projectKey()).isEqualTo("proj-alpha");
      assertThat(row.projectName()).isEqualTo("Alpha 项目");
      assertThat(row.totalSessions()).isEqualTo(2);
      assertThat(row.claudeSessions()).isEqualTo(2);
      assertThat(row.codexSessions()).isEqualTo(0);
      assertThat(row.totalTokens()).isEqualTo(590000);
      assertThat(row.totalToolCalls()).isEqualTo(130);
      assertThat(row.totalFailedTools()).isEqualTo(3);
    }

    @Test
    @DisplayName("不存在的项目返回空统计")
    void missingProjectReturnsEmpty() throws Exception {
      ProjectStats row = repo.projectStats("nonexistent");
      assertThat(row.totalSessions()).isEqualTo(0);
      assertThat(row.totalTokens()).isEqualTo(0);
    }

    @Test
    @DisplayName("absolute project 统计合并 hyphen cache key 并展示 basename")
    void canonicalProjectStatsMergeHyphenCacheKey() throws Exception {
      String sql =
          "INSERT INTO sessions"
              + " (session_key, agent, session_id, title, project_key, project_name, cwd,"
              + " started_at, ended_at, duration_seconds, model_execution_seconds,"
              + " tool_execution_seconds, model, git_branch, source,"
              + " user_message_count, assistant_message_count, tool_call_count,"
              + " output_tokens, fresh_input_tokens, cache_read_tokens, cache_write_tokens,"
              + " total_tokens, failed_tool_count, subagent_instance_count,"
              + " indexed_at, file_mtime, file_path)"
              + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,"
              + " ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
      insertSession(
          sql,
          "codex:workspace-1",
          "codex",
          "workspace-1",
          "canonical workspace",
          "/Users/test/workspace/feipi-session-browser-java",
          "/Users/test/workspace/feipi-session-browser-java",
          "/Users/test/workspace/feipi-session-browser-java",
          "2026-06-24T09:00:00Z",
          "2026-06-24T10:00:00Z",
          100.0,
          90.0,
          10.0,
          "gpt-5",
          1,
          2,
          10,
          100,
          200,
          300,
          400,
          1000,
          1,
          0);
      insertSession(
          sql,
          "qoder:workspace-2",
          "qoder",
          "workspace-2",
          "cache workspace",
          "-Users-test-workspace-feipi-session-browser-java",
          "-Users-test-workspace-feipi-session-browser-java",
          "/Users/test/workspace/feipi-session-browser-java",
          "2026-06-24T11:00:00Z",
          "2026-06-24T12:00:00Z",
          100.0,
          90.0,
          10.0,
          "qoder",
          1,
          2,
          20,
          1000,
          2000,
          3000,
          4000,
          10000,
          2,
          0);

      ProjectStats row = repo.projectStats("/Users/test/workspace/feipi-session-browser-java");
      assertThat(row.projectName()).isEqualTo("feipi-session-browser-java");
      assertThat(row.totalSessions()).isEqualTo(2);
      assertThat(row.codexSessions()).isEqualTo(1);
      assertThat(row.qoderSessions()).isEqualTo(1);
      assertThat(row.totalTokens()).isEqualTo(11000);
      assertThat(row.totalToolCalls()).isEqualTo(30);
      assertThat(row.totalFailedTools()).isEqualTo(3);
    }

    @Test
    @DisplayName("null projectKey 抛 NullPointerException")
    void nullKeyThrows() {
      assertThatThrownBy(() -> repo.projectStats(null)).isInstanceOf(NullPointerException.class);
    }
  }

  @Nested
  @DisplayName("countProjects：项目计数")
  class CountProjects {

    @Test
    @DisplayName("默认过滤器返回全部项目数")
    void defaultCount() throws Exception {
      assertThat(repo.countProjects(ProjectListFilter.defaults())).isEqualTo(2);
    }

    @Test
    @DisplayName("hyphen cache key 按 cwd canonical 后不增加项目数")
    void canonicalCountDoesNotDoubleCountHyphenCacheKey() throws Exception {
      String sql =
          "INSERT INTO sessions"
              + " (session_key, agent, session_id, title, project_key, project_name, cwd,"
              + " started_at, ended_at, duration_seconds, model_execution_seconds,"
              + " tool_execution_seconds, model, git_branch, source,"
              + " user_message_count, assistant_message_count, tool_call_count,"
              + " output_tokens, fresh_input_tokens, cache_read_tokens, cache_write_tokens,"
              + " total_tokens, failed_tool_count, subagent_instance_count,"
              + " indexed_at, file_mtime, file_path)"
              + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,"
              + " ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
      insertSession(
          sql,
          "codex:workspace-count-1",
          "codex",
          "workspace-count-1",
          "canonical workspace",
          "/Users/test/workspace/feipi-session-browser-java",
          "/Users/test/workspace/feipi-session-browser-java",
          "/Users/test/workspace/feipi-session-browser-java",
          "2026-06-24T09:00:00Z",
          "2026-06-24T10:00:00Z",
          100.0,
          90.0,
          10.0,
          "gpt-5",
          1,
          2,
          10,
          100,
          200,
          300,
          400,
          1000,
          1,
          0);
      insertSession(
          sql,
          "qoder:workspace-count-2",
          "qoder",
          "workspace-count-2",
          "cache workspace",
          "-Users-test-workspace-feipi-session-browser-java",
          "-Users-test-workspace-feipi-session-browser-java",
          "/Users/test/workspace/feipi-session-browser-java",
          "2026-06-24T11:00:00Z",
          "2026-06-24T12:00:00Z",
          100.0,
          90.0,
          10.0,
          "qoder",
          1,
          2,
          20,
          1000,
          2000,
          3000,
          4000,
          10000,
          2,
          0);
      assertThat(repo.countProjects(ProjectListFilter.defaults())).isEqualTo(3);
    }

    @Test
    @DisplayName("搜索过滤器匹配项目名")
    void searchByProjectName() throws Exception {
      ProjectListFilter filter = ProjectListFilter.defaults().withTitle(TitleFilter.of("Alpha"));
      assertThat(repo.countProjects(filter)).isEqualTo(1);
    }

    @Test
    @DisplayName("搜索过滤器匹配 cwd")
    void searchByCwd() throws Exception {
      ProjectListFilter filter = ProjectListFilter.defaults().withTitle(TitleFilter.of("beta"));
      assertThat(repo.countProjects(filter)).isEqualTo(1);
    }

    @Test
    @DisplayName("无匹配返回 0")
    void noMatchReturnsZero() throws Exception {
      ProjectListFilter filter =
          ProjectListFilter.defaults().withTitle(TitleFilter.of("zzz_nonexistent"));
      assertThat(repo.countProjects(filter)).isEqualTo(0);
    }
  }

  @Nested
  @DisplayName("listProjects：项目列表")
  class ListProjects {

    @Test
    @DisplayName("默认排序按最近活跃时间降序")
    void defaultSortByLastActive() throws Exception {
      PageResult<ProjectStats> result = repo.listProjects(ProjectListFilter.defaults());
      assertThat(result.size()).isEqualTo(2);
      assertThat(result.totalCount()).isEqualTo(2);
      // proj-beta 末事件时间更晚，降序排首位
      assertThat(result.items().get(0).projectKey()).isEqualTo("proj-beta");
      assertThat(result.items().get(1).projectKey()).isEqualTo("proj-alpha");
    }

    @Test
    @DisplayName("按 token 总量排序")
    void sortByTotalTokens() throws Exception {
      ProjectListFilter filter =
          ProjectListFilter.defaults()
              .withSort(Sort.ofProject(ProjectSortField.TOTAL_TOKENS, SortOrder.ASC));
      PageResult<ProjectStats> result = repo.listProjects(filter);
      // proj-beta token 总量更小，升序排首位
      assertThat(result.items().get(0).projectKey()).isEqualTo("proj-beta");
    }

    @Test
    @DisplayName("分页 limit=1")
    void paginationLimit() throws Exception {
      ProjectListFilter filter = ProjectListFilter.defaults().withPage(PageRequest.ofOffset(0, 1));
      PageResult<ProjectStats> result = repo.listProjects(filter);
      assertThat(result.size()).isEqualTo(1);
      assertThat(result.totalCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("搜索 + 分页")
    void searchAndPagination() throws Exception {
      ProjectListFilter filter =
          ProjectListFilter.defaults()
              .withTitle(TitleFilter.of("Alpha"))
              .withPage(PageRequest.ofOffset(0, 10));
      PageResult<ProjectStats> result = repo.listProjects(filter);
      assertThat(result.size()).isEqualTo(1);
      assertThat(result.items().get(0).projectKey()).isEqualTo("proj-alpha");
    }
  }

  // ── Top-N 查询 ──

  @Nested
  @DisplayName("Top-N 排行")
  class TopN {

    @Test
    @DisplayName("Top 项目按 token 排行")
    void topProjectsByTokens() throws Exception {
      List<TopProjectRow> rows = repo.topProjectsByTokens(10);
      assertThat(rows).hasSize(2);
      assertThat(rows.get(0).projectKey()).isEqualTo("proj-alpha");
      assertThat(rows.get(0).totalTokens()).isEqualTo(590000);
    }

    @Test
    @DisplayName("Top 项目按工具排行")
    void topProjectsByTools() throws Exception {
      List<TopProjectRow> rows = repo.topProjectsByTools(10);
      assertThat(rows).hasSize(2);
      assertThat(rows.get(0).projectKey()).isEqualTo("proj-alpha");
      assertThat(rows.get(0).totalTools()).isEqualTo(130);
    }

    @Test
    @DisplayName("limit 为非正数时抛异常")
    void invalidLimitThrows() {
      assertThatThrownBy(() -> repo.topProjectsByTokens(0))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  // ── 空数据库边界 ──

  @Nested
  @DisplayName("空数据库边界")
  class EmptyDatabase {

    @Test
    @DisplayName("空库返回全零和空列表")
    void emptyDbReturnsZerosAndEmpty() throws Exception {
      Path emptyDb = tempDir.resolve("empty-qa040.db");
      String jdbcUrl = "jdbc:sqlite:" + emptyDb.toAbsolutePath();
      try (Connection writerConn = DriverManager.getConnection(jdbcUrl)) {
        PragmaConfig.DEFAULTS.apply(writerConn);
        try (IndexConnection emptyIc =
            IndexConnection.create(writerConn, PragmaConfig.DEFAULTS, jdbcUrl)) {
          IndexSchema.ensureSchema(emptyIc.writerConnection());
          SqliteAggregateQueryRepository emptyRepo = new SqliteAggregateQueryRepository(emptyIc);

          // 项目统计
          ProjectStats emptyProject = emptyRepo.projectStats("any");
          assertThat(emptyProject.totalSessions()).isEqualTo(0);

          // 项目计数
          assertThat(emptyRepo.countProjects(ProjectListFilter.defaults())).isEqualTo(0);

          // 项目列表
          assertThat(emptyRepo.listProjects(ProjectListFilter.defaults()).isEmpty()).isTrue();

          // Top-N 排行
          assertThat(emptyRepo.topProjectsByTokens(10)).isEmpty();
        }
      }
    }
  }
}
