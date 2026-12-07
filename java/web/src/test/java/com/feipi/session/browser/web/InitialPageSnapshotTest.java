package com.feipi.session.browser.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.feipi.session.browser.application.QueryCache;
import com.feipi.session.browser.application.QueryCompositionRoot;
import com.feipi.session.browser.index.api.query.SessionQueryPort;
import com.feipi.session.browser.index.store.sqlite.connection.IndexConnection;
import com.feipi.session.browser.index.store.sqlite.connection.PragmaConfig;
import com.feipi.session.browser.index.store.sqlite.loader.NormalizedArtifactLoader;
import com.feipi.session.browser.index.store.sqlite.repository.SqliteAggregateQueryRepository;
import com.feipi.session.browser.index.store.sqlite.repository.SqliteIndexWriter;
import com.feipi.session.browser.index.store.sqlite.repository.SqliteSessionDetailRepository;
import com.feipi.session.browser.index.store.sqlite.repository.SqliteSessionQueryRepository;
import com.feipi.session.browser.index.store.sqlite.schema.IndexSchema;
import io.javalin.testtools.JavalinTest;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class InitialPageSnapshotTest {
  @TempDir Path directory;

  @Test
  void dashboardCountsSessionWithoutLastActivity() throws Exception {
    String url = "jdbc:sqlite:" + directory.resolve("unknown-activity.db");
    try (var connection = DriverManager.getConnection(url);
        var index = IndexConnection.withDefaults(connection, url)) {
      IndexSchema.ensureSchema(connection);
      publish(connection);
      JavalinTest.test(
          new WebCompositionRoot(
                  queryRoot(index, new SqliteSessionQueryRepository(index)), WebConfig.defaults())
              .app(),
          (app, client) -> {
            var response = client.get("/dashboard");
            assertThat(response.code()).isEqualTo(200);
            assertDashboardCount(response.body().string());
          });
    }
  }

  @Test
  void dashboardRejectsGenerationChangeAfterCountingSessions() throws Exception {
    String url = "jdbc:sqlite:" + directory.resolve("crossing.db");
    try (var connection = DriverManager.getConnection(url);
        var index = IndexConnection.withDefaults(connection, url);
        var publisher = DriverManager.getConnection(url);
        var executor = Executors.newSingleThreadExecutor()) {
      PragmaConfig.DEFAULTS.apply(connection);
      PragmaConfig.DEFAULTS.apply(publisher);
      IndexSchema.ensureSchema(connection);
      var firstRead = new CountDownLatch(1);
      var committed = new CountDownLatch(1);
      var delegate = new SqliteSessionQueryRepository(index);
      var sessions =
          (SessionQueryPort)
              Proxy.newProxyInstance(
                  SessionQueryPort.class.getClassLoader(),
                  new Class<?>[] {SessionQueryPort.class},
                  (proxy, method, arguments) -> {
                    Object value = method.invoke(delegate, arguments);
                    if (method.getName().equals("countSessionsByFilter")) {
                      firstRead.countDown();
                      assertThat(committed.await(10, TimeUnit.SECONDS)).isTrue();
                    }
                    return value;
                  });
      var root = queryRoot(index, sessions);
      var publication =
          executor.submit(
              () -> {
                assertThat(firstRead.await(10, TimeUnit.SECONDS)).isTrue();
                publish(publisher);
                committed.countDown();
                return null;
              });
      JavalinTest.test(
          new WebCompositionRoot(root, WebConfig.defaults()).app(),
          (app, client) -> {
            var response = client.get("/dashboard");
            String html = response.body().string();
            assertThat(response.code()).as("synthetic SSR response: %s", html).isEqualTo(409);
            assertThat(response.headers().get("Content-Type").getFirst()).contains("text/html");
            assertThat(html).contains("index_generation_changed");
            assertThat(html).containsPattern("(?i)retry|reload|重试");
            assertThat(html).doesNotContain("data-dashboard-bucket");
            assertThat(response.headers().get("Cache-Control").getFirst())
                .contains("no-store", "no-cache", "must-revalidate");
          });
      publication.get(10, TimeUnit.SECONDS);
    }
  }

  @Test
  void stableDashboardStampsItsActualInitialBusinessValuesWithPublishedGeneration()
      throws Exception {
    String url = "jdbc:sqlite:" + directory.resolve("stable.db");
    try (var connection = DriverManager.getConnection(url);
        var index = IndexConnection.withDefaults(connection, url)) {
      IndexSchema.ensureSchema(connection);
      publish(connection);
      var root = queryRoot(index, new SqliteSessionQueryRepository(index));
      JavalinTest.test(
          new WebCompositionRoot(root, WebConfig.defaults()).app(),
          (app, client) -> {
            var response = client.get("/dashboard");
            String html = response.body().string();
            assertThat(response.code()).as("synthetic SSR response: %s", html).isEqualTo(200);
            assertDashboardCount(html);
            assertThat(response.headers().get(IndexSnapshotGuard.HEADER)).isNotEmpty();
            assertGeneration(
                html, response.headers().get(IndexSnapshotGuard.HEADER).getFirst(), root);
            assertThat(response.headers().get("Cache-Control").getFirst())
                .contains("no-store", "no-cache", "must-revalidate");
          });
    }
  }

  private static QueryCompositionRoot queryRoot(IndexConnection index, SessionQueryPort sessions) {
    return new QueryCompositionRoot(
        sessions,
        new SqliteAggregateQueryRepository(index),
        new SqliteSessionDetailRepository(new SqliteSessionQueryRepository(index)),
        NormalizedArtifactLoader::load,
        IndexSchema.CURRENT_VERSION.version(),
        QueryCache.withDefaultSize());
  }

  private static void assertDashboardCount(String html) {
    assertThat(html)
        .contains("data-chart-card=\"sessions\"")
        .containsPattern(
            "<[^>]+(?=[^>]*\\bdata-dashboard-bucket)(?=[^>]*\\bdata-count=\"1\")[^>]*>");
  }

  private static void assertGeneration(String html, String header, QueryCompositionRoot root) {
    assertThat(header).isNotBlank().isEqualTo(root.publishedGeneration());
    assertThat(html)
        .containsPattern("<body\\b[^>]*\\bdata-index-generation=\"" + Pattern.quote(header) + "\"");
  }

  private static void publish(Connection connection) throws Exception {
    var writer = new SqliteIndexWriter(connection);
    long scan = writer.startScan(0, "incremental");
    // 用数据库当前 UTC 时间入库，保留无最后活动时间的边界。
    try (var statement = connection.createStatement()) {
      statement.executeUpdate(
          "INSERT INTO sessions(session_key, agent, session_id, project_key, started_at, ended_at) "
              + "VALUES ('codex:synthetic', 'codex', 'synthetic', '', "
              + "strftime('%Y-%m-%dT%H:%M:%fZ', 'now'), '')");
      statement.executeUpdate(
          "INSERT INTO session_calls(session_key, call_id, call_index, model, call_day) "
              + "VALUES ('codex:synthetic', 'synthetic-call', 1, 'synthetic-model', date('now'))");
    }
    writer.completeScan(scan, 1, Map.of());
  }
}
