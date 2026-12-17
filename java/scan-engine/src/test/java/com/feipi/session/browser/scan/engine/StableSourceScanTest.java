package com.feipi.session.browser.scan.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.feipi.session.browser.index.store.sqlite.repository.SqliteIndexWriter;
import com.feipi.session.browser.source.claude.ClaudeSourceAdapter;
import com.feipi.session.browser.source.codex.CodexSourceAdapter;
import com.feipi.session.browser.source.qoder.QoderSourceAdapter;
import com.feipi.session.browser.source.spi.SourceAdapter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 比较重开后的实际发布结果和同一输入的全新重建。 */
class StableSourceScanTest {
  private static final String ID = "12345678-1234-1234-1234-123456789abc";
  private static final FileTime OLD = FileTime.fromMillis(1000);
  @TempDir Path root;

  @Test
  void claudeChildAddedRewrittenAndRemovedWithoutTouchingParent() throws Exception {
    Files.writeString(
        root.resolve("history.jsonl"),
        """
        {"sessionId":"parent","project":"example","display":"synthetic","timestamp":1000}
        """);
    var parent = write("projects/example/parent.jsonl", message("main", 10));
    var adapter = new ClaudeSourceAdapter();
    seed(adapter);
    Path child = write("projects/example/parent/subagents/child.jsonl", message("side", 16));
    compare(adapter, "side-16", TierConfig.DEFAULT_HOT_WINDOW);
    Files.writeString(child, message("side", 26));
    Files.setLastModifiedTime(child, OLD);
    compare(adapter, "side-26", TierConfig.DEFAULT_WARM_WINDOW);
    Files.delete(child);
    compare(adapter, "main-10", TierConfig.DEFAULT_HOT_WINDOW);
    assertThat(Files.getLastModifiedTime(parent)).isEqualTo(OLD);
  }

  @Test
  void qoderProjectWinsOverCacheAndDetectsAtomicReplacement() throws Exception {
    var adapter = new QoderSourceAdapter();
    Path file = write("projects/example/" + ID + ".jsonl", message("main", 10));
    write("cache/projects/example/12345678.jsonl", message("copy", 40));
    write("cache/projects/example/" + ID + ".jsonl", message("copy", 40));
    seed(adapter);
    replace(file, message("main", 90));
    compare(adapter, "main-90", TierConfig.DEFAULT_HOT_WINDOW);
  }

  @Test
  void cacheOnlyReplacementUpdatesSameSession() throws Exception {
    var adapter = new QoderSourceAdapter();
    String transcript =
        """
        {"role":"user","content":"cached request"}
        {"role":"assistant","content":"cached answer-A"}
        """;
    Path file = write("cache/projects/example/history/short.jsonl", transcript);
    seed(adapter);
    replace(file, transcript.replace("answer-A", "answer-B"));
    compare(adapter, "answer-B", TierConfig.DEFAULT_WARM_WINDOW);
  }

  @Test
  void lateTranscriptWithOldTimestampThenAppendAndTruncate() throws Exception {
    Files.writeString(root.resolve("session_index.jsonl"), "{\"id\":\"main\"}\n");
    var adapter = new CodexSourceAdapter();
    seed(adapter);
    Path path = write("sessions/rollout-main.jsonl", codex("late"));
    compare(adapter, "late", TierConfig.DEFAULT_HOT_WINDOW);
    var tail =
        """
        {"type":"response_item","payload":{"type":"message","role":"user","content":[{"type":"input_text","text":"appended"}]}}
        {"type":"event_msg","payload":{"type":"token_count","info":{"total_token_usage":{"input_tokens":20,"output_tokens":4,"total_tokens":24}}}}
        """;
    Files.writeString(path, tail, java.nio.file.StandardOpenOption.APPEND);
    compare(adapter, "appended", TierConfig.DEFAULT_WARM_WINDOW);
    Files.writeString(path, codex("truncated"));
    Files.setLastModifiedTime(path, OLD);
    compare(adapter, "truncated", TierConfig.DEFAULT_HOT_WINDOW);
  }

  @Test
  void childChangeRefreshesCodexParentWithoutDoublingUsage() throws Exception {
    Files.writeString(root.resolve("session_index.jsonl"), "{\"id\":\"main\"}\n");
    var adapter = new CodexSourceAdapter();
    String parent =
        codex("question")
            + """
        {"type":"response_item","payload":{"type":"function_call","call_id":"start","name":"spawn_agent","arguments":"{}"}}
        {"type":"response_item","payload":{"type":"function_call_output","call_id":"start","output":{"agent_id":"child"}}}
        """;
    write("sessions/rollout-main.jsonl", parent);
    seed(adapter);
    var first =
        codex("child-A")
            .replace("\"id\":\"main\"", "\"id\":\"child\",\"parent_thread_id\":\"main\"");
    Path child = write("sessions/rollout-child.jsonl", first);
    compare(adapter, "child-A", TierConfig.DEFAULT_HOT_WINDOW);
    replace(child, first.replace("child-A", "child-B"));
    compare(adapter, "child-B", TierConfig.DEFAULT_WARM_WINDOW);
  }

  @Test
  void discoveryRaceKeepsLastPublishedArtifactUntilNextStableScan() throws Exception {
    Files.writeString(root.resolve("session_index.jsonl"), "{\"id\":\"main\"}\n");
    var adapter = new CodexSourceAdapter();
    var path = write("sessions/rollout-main.jsonl", codex("before"));
    seed(adapter);
    Files.writeString(path, codex("during"));
    Files.setLastModifiedTime(path, OLD);
    try (var conn = connect("live")) {
      var writer = new SqliteIndexWriter(conn);
      var published = writer.loadStoredSessionFingerprints();
      var previous = artifact(conn);
      assertThat(previous).contains("before");
      var result =
          new IncrementalScanEngine()
              .scan(
                  writer,
                  config(adapter, "live"),
                  1.0,
                  null,
                  new ScanProgress() {
                    public void onSourceStart(String name, int count) {
                      try {
                        replace(path, codex("stable"));
                      } catch (IOException e) {
                        throw new UncheckedIOException(e);
                      }
                    }

                    public void onCandidateProcessed(String name, int processed, int total) {}

                    public void onSourceEnd(String name, int count) {}
                  });
      assertThat(result.issues())
          .extracting(ScanIssue::code)
          .contains("SOURCE_RETRYABLE_INCOMPLETE");
      assertThat(writer.loadStoredSessionFingerprints()).isEqualTo(published);
      assertThat(artifact(conn)).isEqualTo(previous);
    }
    compare(adapter, "stable", TierConfig.DEFAULT_HOT_WINDOW);
  }

  private Path write(String relative, String content) throws IOException {
    var path = root.resolve(relative);
    Files.createDirectories(path.getParent());
    return Files.setLastModifiedTime(Files.writeString(path, content), OLD);
  }

  private static String message(String id, int tokens) {
    return """
        {"type":"user","timestamp":"2026-01-01T00:00:00Z","message":{"role":"user","content":"question"}}
        {"type":"assistant","timestamp":"2026-01-01T00:00:01Z","message":{"id":"%s","role":"assistant","content":[{"type":"text","text":"%s-%d"}],"usage":{"input_tokens":%d,"output_tokens":2}}}
        """
        .formatted(id, id, tokens, tokens);
  }

  private static String codex(String text) {
    return """
        {"type":"session_meta","payload":{"id":"main","cwd":"/synthetic"}}
        {"type":"response_item","payload":{"type":"message","role":"user","content":[{"type":"input_text","text":"%s"}]}}
        {"type":"event_msg","payload":{"type":"token_count","info":{"total_token_usage":{"input_tokens":10,"output_tokens":2,"total_tokens":12}}}}
        """
        .formatted(text);
  }

  private static void replace(Path path, String content) throws IOException {
    var next = Files.writeString(path.resolveSibling("next"), content);
    assertThat(Files.size(next)).isEqualTo(Files.size(path));
    Files.setLastModifiedTime(next, Files.getLastModifiedTime(path));
    Files.move(next, path, StandardCopyOption.ATOMIC_MOVE);
  }

  private Connection connect(String name) throws Exception {
    return DriverManager.getConnection("jdbc:sqlite:" + root.resolve(name + ".db"));
  }

  private ScanConfig config(SourceAdapter adapter, String name) {
    return ScanConfig.defaults(
        List.of(new ScanConfig.SourceEntry(adapter, root)), root.resolve(name));
  }

  private void seed(SourceAdapter adapter) throws Exception {
    try (var conn = connect("live")) {
      var writer = new SqliteIndexWriter(conn);
      var full = new FullScanEngine().scan(writer, config(adapter, "live"));
      assertThat(full.errorCount()).isZero();
      assertThat(full.successCount()).isEqualTo(1);
    }
  }

  private static String artifact(Connection connection) throws Exception {
    try (var stmt = connection.createStatement();
        var rs = stmt.executeQuery("SELECT path FROM session_artifacts")) {
      assertThat(rs.next()).isTrue();
      var text = Files.readString(Path.of(rs.getString(1)));
      assertThat(rs.next()).isFalse();
      return text;
    }
  }

  private static List<String> ledger(Connection conn) throws Exception {
    try (var stmt = conn.createStatement();
        var rs =
            stmt.executeQuery(
                """
        SELECT session_key,total_tokens,fresh_input_tokens,cache_read_tokens,cache_write_tokens,
            output_tokens,tool_call_count,call_index,call_id,session_calls.model
        FROM sessions LEFT JOIN session_calls USING(session_key) ORDER BY session_key,call_index
        """)) {
      var rows = new java.util.ArrayList<String>();
      while (rs.next()) {
        for (int i = 1; i <= 10; i++) rows.add(rs.getString(i));
      }
      return rows;
    }
  }

  private void compare(SourceAdapter adapter, String text, double age) throws Exception {
    String fresh = "clean-" + java.util.UUID.randomUUID();
    try (var live = connect("live");
        var clean = connect(fresh)) {
      var writer = new SqliteIndexWriter(live);
      var engine = new IncrementalScanEngine();
      var cfg = config(adapter, "live");
      var result = engine.scan(writer, cfg, age);
      assertThat(result.rebuildTriggered()).isFalse();
      assertThat(result.issues()).isEmpty();
      assertThat(result.successCount()).isEqualTo(1);
      assertThat(
              new FullScanEngine()
                  .scan(new SqliteIndexWriter(clean), config(adapter, fresh))
                  .successCount())
          .isEqualTo(1);
      assertThat(ledger(live)).isNotEmpty().isEqualTo(ledger(clean));
      var mapper = new ObjectMapper();
      var current = mapper.readTree(artifact(live));
      var expected = mapper.readTree(artifact(clean));
      assertThat(current.toString()).contains(text);
      for (String key : List.of("calls", "tool_executions", "source_unit_catalog")) {
        assertThat(current.required(key)).as(key).isEqualTo(expected.required(key));
      }
      assertThat(engine.scan(writer, cfg, age).unchangedCount()).isEqualTo(1);
    }
  }
}
