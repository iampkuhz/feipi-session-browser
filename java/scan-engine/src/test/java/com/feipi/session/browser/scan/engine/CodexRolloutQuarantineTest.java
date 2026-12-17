package com.feipi.session.browser.scan.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.feipi.session.browser.index.store.sqlite.repository.SqliteIndexWriter;
import com.feipi.session.browser.source.codex.CodexSourceAdapter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 使用真实 Codex 适配器与 SQLite 核对隔离、发布和回滚边界。 */
class CodexRolloutQuarantineTest {
  @TempDir Path directory;

  @Test
  void coldRolloutChangesSurviveReopenAndArePublishedOnlyOnce() throws Exception {
    var config = config("cold");
    Path file = rollout("cold");
    var oldTime = java.nio.file.attribute.FileTime.fromMillis(1000);
    Files.setLastModifiedTime(file, oldTime);
    try (var connection = connect()) {
      var writer = new SqliteIndexWriter(connection);
      assertThat(new FullScanEngine().scan(writer, config).successCount()).isEqualTo(1);
    }
    for (boolean replace : List.of(false, true)) {
      Path target = replace ? file.resolveSibling("next") : file;
      String project = replace ? "project" : "another";
      Files.writeString(target, transcript("cold").replace("project", project));
      Files.setLastModifiedTime(target, oldTime);
      if (replace) Files.move(target, file, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
      try (var connection = connect()) {
        var writer = new SqliteIndexWriter(connection);
        var engine = new IncrementalScanEngine();
        var scan = engine.scan(writer, config, 1.0);
        assertThat(scan.rebuildTriggered()).isFalse();
        assertThat(scan.successCount()).isEqualTo(1);
        assertThat(sql(connection, "SELECT cwd FROM sessions")).isEqualTo("/synthetic/" + project);
        assertThat(engine.scan(writer, config, 86400.0).unchangedCount()).isEqualTo(1);
      }
    }
  }

  @Test
  void fullScanPublishesOnlyValidRolloutsAndIncrementalRemovesTheOldIndexAndCanRetry()
      throws Exception {
    var config = config("bad", "valid");
    Path bad = rollout("bad");
    Path valid = rollout("valid");
    byte[] damaged = damage(bad);
    try (var connection = connect()) {
      var writer = new SqliteIndexWriter(connection);
      var full = new FullScanEngine();
      var first = full.scan(writer, config);
      assertThat(first.successCount()).isEqualTo(1);
      assertThat(first.quarantinedCount()).isEqualTo(1);
      assertThat(first.errorCount()).isZero();
      assertThat(writer.loadStoredSessionFingerprints()).containsOnlyKeys("codex:valid");
      assertThat(sql(connection, "SELECT status FROM scan_log ORDER BY id DESC LIMIT 1"))
          .isEqualTo("success");
      assertThat(latestReport(connection))
          .contains("QUARANTINE", "INVALID_UTF8")
          .doesNotContain("codex:bad", directory.toString());
      assertThat(Files.readAllBytes(bad)).isEqualTo(damaged);

      Files.writeString(bad, transcript("bad"));
      var incremental = new IncrementalScanEngine();
      assertThat(incremental.scan(writer, config).successCount()).isEqualTo(1);
      String previous = generation(connection);
      byte[] damagedReplacement = damage(valid);
      var second = incremental.scan(writer, config);
      assertThat(second.quarantinedCount()).isEqualTo(1);
      assertThat(second.errorCount()).isZero();
      assertThat(second.unchangedCount()).isEqualTo(1);
      assertThat(writer.loadStoredSessionFingerprints()).containsOnlyKeys("codex:bad");
      assertThat(
              sql(
                  connection,
                  "SELECT count(*) FROM session_artifacts WHERE session_key='codex:valid'"))
          .isEqualTo("0");
      assertThat(generation(connection)).isNotEqualTo(previous);
      assertThat(Files.readAllBytes(valid)).isEqualTo(damagedReplacement);

      Files.writeString(valid, transcript("valid"));
      assertThat(incremental.scan(writer, config).successCount()).isEqualTo(1);
      assertThat(writer.loadStoredSessionFingerprints())
          .containsOnlyKeys("codex:bad", "codex:valid");
    }
  }

  @Test
  void allInvalidRolloutsRollbackAndLeavePreviousDataExplicitlyStale() throws Exception {
    var config = config("old");
    Path rollout = rollout("old");
    try (var connection = connect()) {
      var writer = new SqliteIndexWriter(connection);
      var full = new FullScanEngine();
      assertThat(full.scan(writer, config).errorCount()).isZero();
      String initial = generation(connection);
      byte[] damaged = damage(rollout);

      for (boolean incremental : List.of(false, true)) {
        if (incremental) {
          var summary = new IncrementalScanEngine().scan(writer, config);
          assertThat(summary.errorCount()).isEqualTo(1);
          assertThat(summary.quarantinedCount()).isEqualTo(1);
        } else {
          var summary = full.scan(writer, config);
          assertThat(summary.errorCount()).isEqualTo(1);
          assertThat(summary.quarantinedCount()).isEqualTo(1);
        }
        assertThat(latestReport(connection)).contains("SCAN_NO_VALID_CANDIDATES", "INVALID_UTF8");
        assertThat(generation(connection)).isEqualTo(initial);
        assertThat(writer.loadStoredSessionFingerprints()).containsOnlyKeys("codex:old");
        assertThat(Files.readAllBytes(rollout)).isEqualTo(damaged);
      }
    }
  }

  @Test
  void mixedQuarantineAndHistoryStructureFailureRollsBackAlreadyStagedRemoval() throws Exception {
    var config = config("a-old", "b-valid", "z-structure");
    Path old = rollout("a-old");
    rollout("b-valid");
    Path malformed = rollout("z-structure");
    try (var connection = connect()) {
      var writer = new SqliteIndexWriter(connection);
      assertThat(new FullScanEngine().scan(writer, config).errorCount()).isZero();
      String initial = generation(connection);
      damage(old);
      Files.writeString(
          malformed,
          """
          {"type":"session_meta","payload":{"id":"z-structure","subagent_history_start_ordinal":99}}
          """);
      var summary = new IncrementalScanEngine().scan(writer, config);
      assertThat(summary.errorCount()).isEqualTo(1);
      assertThat(summary.quarantinedCount()).isEqualTo(1);
      assertThat(latestReport(connection))
          .contains("CODEX_HISTORY_BOUNDARY_INVALID", "INVALID_UTF8");
      assertThat(generation(connection)).isEqualTo(initial);
      assertThat(writer.loadStoredSessionFingerprints())
          .containsOnlyKeys("codex:a-old", "codex:b-valid", "codex:z-structure");
    }
  }

  @Test
  void unreadableRolloutFailsDiscoveryInsteadOfBeingQuarantinedOrPublishedAsMissing()
      throws Exception {
    var config = config("valid", "unreadable");
    rollout("valid");
    Path unreadable = rollout("unreadable");
    try (var connection = connect()) {
      var writer = new SqliteIndexWriter(connection);
      var full = new FullScanEngine();
      assertThat(full.scan(writer, config).errorCount()).isZero();
      String initial = generation(connection);
      var previousPermissions = Files.getPosixFilePermissions(unreadable);
      try {
        Files.setPosixFilePermissions(unreadable, PosixFilePermissions.fromString("---------"));
        var summary = new IncrementalScanEngine().scan(writer, config);
        assertThat(summary.errorCount()).isEqualTo(1);
        assertThat(summary.quarantinedCount()).isZero();
        assertThat(latestReport(connection))
            .contains("DISCOVERY_FAILED")
            .doesNotContain("INVALID_UTF8");
        assertThat(generation(connection)).isEqualTo(initial);
        assertThat(writer.loadStoredSessionFingerprints())
            .containsOnlyKeys("codex:valid", "codex:unreadable");
      } finally {
        Files.setPosixFilePermissions(unreadable, previousPermissions);
      }
    }
  }

  @Test
  void linkedChildWithDamagedTailIsExcludedOnceWithoutDiscardingValidParent() throws Exception {
    var config = config("parent", "child", "valid");
    Path parent = rollout("parent");
    rollout("valid");
    Path child = rollout("child");
    Files.writeString(
        parent,
        transcript("parent")
            + """
            {"type":"response_item","payload":{"type":"message","role":"assistant","id":"parent-response","content":[{"type":"output_text","text":"Synthetic parent response"}]}}
            {"type":"response_item","payload":{"type":"function_call","call_id":"spawn-single","name":"spawn_agent","arguments":"{}"}}
            {"type":"response_item","payload":{"type":"function_call_output","call_id":"spawn-single","output":{"agent_id":"child"}}}
            {"type":"token_usage_record","payload":{"response_id":"parent-response","usage":{"input_tokens":10,"output_tokens":2}}}
            """);
    String childHeader =
        """

        {"type":"session_meta","payload":{"id":"child","parent_thread_id":"parent"}}
        """;
    String childUsage =
        """
        {"type":"token_usage_record","payload":{"response_id":"child-usage","usage":{"input_tokens":19,"output_tokens":2}}}
        """;
    Files.writeString(child, childHeader + childUsage);
    String parentTokens = "SELECT total_tokens FROM sessions WHERE session_key='codex:parent'";
    try (var connection = connect()) {
      var writer = new SqliteIndexWriter(connection);
      var initial = new FullScanEngine().scan(writer, config);
      assertThat(initial.errorCount()).as("%s", initial.issues()).isZero();
      assertThat(initial.successCount()).isEqualTo(2);
      String withChild = sql(connection, parentTokens);
      assertThat(Integer.parseInt(withChild)).isGreaterThanOrEqualTo(21);
      byte[] damaged = damage(child);
      var incremental = new IncrementalScanEngine();
      var excluded = incremental.scan(writer, config);
      assertThat(excluded.errorCount()).isZero();
      assertThat(excluded.successCount()).isEqualTo(1);
      assertThat(excluded.quarantinedCount()).isEqualTo(1);
      assertThat(writer.loadStoredSessionFingerprints())
          .containsOnlyKeys("codex:parent", "codex:valid");
      assertThat(latestReport(connection))
          .contains("QUARANTINE_CHILD", "INVALID_UTF8")
          .doesNotContain("rollout-", directory.toString());
      assertThat(Integer.parseInt(withChild) - Integer.parseInt(sql(connection, parentTokens)))
          .isEqualTo(21);
      assertThat(Files.readAllBytes(child)).isEqualTo(damaged);

      String published = generation(connection);
      Files.writeString(
          child,
          """
          {"type":"session_meta","payload":{"id":"child","parent_thread_id":"parent","subagent_history_start_ordinal":99}}
          """
              + childUsage);
      var unsupported = incremental.scan(writer, config);
      assertThat(unsupported.errorCount()).isEqualTo(1);
      assertThat(unsupported.quarantinedCount()).isZero();
      assertThat(latestReport(connection)).contains("CODEX_HISTORY_BOUNDARY_INVALID");
      assertThat(generation(connection)).isEqualTo(published);

      Files.writeString(child, childHeader + childUsage);
      assertThat(incremental.scan(writer, config).successCount()).isEqualTo(1);
      assertThat(sql(connection, parentTokens)).isEqualTo(withChild);
    }
  }

  private ScanConfig config(String... ids) throws Exception {
    Path source = Files.createDirectories(directory.resolve("source"));
    String index = "";
    for (String id : ids) index += "{\"id\":\"" + id + "\"}\n";
    Files.writeString(source.resolve("session_index.jsonl"), index);
    return ScanConfig.defaults(
        List.of(new ScanConfig.SourceEntry(new CodexSourceAdapter(), source)),
        directory.resolve("artifacts"));
  }

  private Path rollout(String id) throws Exception {
    Path directoryForRollout =
        Files.createDirectories(directory.resolve("source/sessions/2026/01/01"));
    return Files.writeString(
        directoryForRollout.resolve("rollout-2026-01-01-" + id + ".jsonl"), transcript(id));
  }

  private static String transcript(String id) {
    return """
        {"timestamp":"2026-01-01T00:00:00Z","type":"session_meta","payload":{"id":"%s","cwd":"/synthetic/project"}}
        {"timestamp":"2026-01-01T00:00:01Z","type":"response_item","payload":{"type":"message","role":"user","content":[{"type":"input_text","text":"synthetic fixture"}]}}
        """
        .formatted(id);
  }

  private static byte[] damage(Path file) throws Exception {
    byte[] prefix = Files.readString(file, StandardCharsets.UTF_8).getBytes(StandardCharsets.UTF_8);
    byte[] damaged = java.util.Arrays.copyOf(prefix, prefix.length + 2);
    damaged[prefix.length] = (byte) 0xc3;
    damaged[prefix.length + 1] = 0x28;
    Files.write(file, damaged);
    return damaged;
  }

  private Connection connect() throws Exception {
    return DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("index.db"));
  }

  private static String generation(Connection connection) throws Exception {
    return sql(connection, "SELECT value FROM index_metadata WHERE key = 'published_generation'");
  }

  private static String latestReport(Connection connection) throws Exception {
    return sql(connection, "SELECT failures_json FROM scan_log ORDER BY id DESC LIMIT 1");
  }

  private static String sql(Connection connection, String query) throws Exception {
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery(query)) {
      assertThat(rows.next()).isTrue();
      return rows.getString(1);
    }
  }
}
