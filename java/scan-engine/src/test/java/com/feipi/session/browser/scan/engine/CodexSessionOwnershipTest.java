package com.feipi.session.browser.scan.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.feipi.session.browser.index.store.sqlite.repository.SqliteIndexWriter;
import com.feipi.session.browser.source.codex.CodexSourceAdapter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 以真实 Codex 来源和文件索引核验父子归属发生变化时的发布边界。 */
class CodexSessionOwnershipTest {
  private static final String EDGE = ",\"parent_thread_id\":\"parent\"";
  private static final String SPAWN =
      """
      {"type":"response_item","payload":{"type":"function_call","call_id":"spawn-one","name":"spawn_agent","arguments":"{}"}}
      {"type":"response_item","payload":{"type":"function_call_output","call_id":"spawn-one","output":{"agent_id":"child"}}}
      """;
  @TempDir Path root;

  private static String body(String id, int input, String edge) {
    return """
        {"type":"session_meta","payload":{"id":"%s"%s}}
        {"type":"response_item","payload":{"type":"message","role":"user","content":[{"type":"input_text","text":"question"}]}}
        {"type":"response_item","payload":{"type":"message","id":"%s-r","role":"assistant","content":[{"type":"output_text","text":"answer"}]}}
        {"type":"token_usage_record","payload":{"response_id":"%s-r","usage":{"input_tokens":%d,"output_tokens":2}}}
        """
        .formatted(id, edge, id, id, input);
  }

  private Path child() {
    return root.resolve("sessions/rollout-child.jsonl");
  }

  private void changeRole(boolean linked) throws Exception {
    var file = child();
    var time = Files.exists(file) ? Files.getLastModifiedTime(file) : null;
    var bytes = Files.exists(file) ? Files.size(file) : 0;
    Files.writeString(file, body("child", 15, linked ? EDGE : " ".repeat(EDGE.length())));
    if (time != null) {
      assertThat(Files.size(file)).isEqualTo(bytes);
      Files.setLastModifiedTime(file, time);
    }
  }

  private ScanConfig config() {
    return ScanConfig.defaults(
        List.of(new ScanConfig.SourceEntry(new CodexSourceAdapter(), root)),
        root.resolve("artifacts"));
  }

  private Connection open() throws Exception {
    return DriverManager.getConnection("jdbc:sqlite:" + root.resolve("index.db"));
  }

  private void seed(boolean missing) throws Exception {
    Files.createDirectories(child().getParent());
    Files.writeString(
        root.resolve("session_index.jsonl"), "{\"id\":\"parent\"}\n{\"id\":\"child\"}\n");
    Files.writeString(
        root.resolve("sessions/rollout-parent.jsonl"), body("parent", 20, "") + SPAWN);
    if (!missing) changeRole(false);
    try (var conn = open()) {
      var result = new FullScanEngine().scan(new SqliteIndexWriter(conn), config());
      assertThat(result.issues()).isEmpty();
      assertThat(result.successCount()).isEqualTo(2);
    }
    changeRole(true);
  }

  private void scan() throws Exception {
    try (var conn = open()) {
      var result =
          new IncrementalScanEngine()
              .scan(new SqliteIndexWriter(conn), config(), (double) TierConfig.DEFAULT_HOT_WINDOW);
      assertThat(result.issues()).isEmpty();
      assertThat(result.rebuildTriggered()).isFalse();
    }
  }

  private void ledger(boolean linked) throws Exception {
    try (var conn = open();
        var stmt = conn.createStatement();
        var rs =
            stmt.executeQuery(
                """
        SELECT (SELECT count(*) FROM sessions), (SELECT count(*) FROM session_calls),
          (SELECT sum(total_tokens) FROM sessions), (SELECT count(*) FROM session_artifacts),
          (SELECT count(*) FROM index_metadata WHERE key='scan_candidate_metadata:codex:child'),
          (SELECT total_tokens FROM sessions WHERE session_key='codex:parent')
        """)) {
      assertThat(rs.next()).isTrue();
      assertThat(
              List.of(
                  rs.getInt(1),
                  rs.getInt(2),
                  rs.getInt(3),
                  rs.getInt(4),
                  rs.getInt(5),
                  rs.getInt(6)))
          .isEqualTo(linked ? List.of(1, 2, 39, 1, 0, 39) : List.of(2, 2, 39, 2, 1, 22));
    }
  }

  private void archive() throws Exception {
    Path archive = Files.createDirectory(root.resolve("archived_sessions"));
    Files.move(child(), archive.resolve(child().getFileName()));
    Files.move(
        root.resolve("sessions/rollout-parent.jsonl"), archive.resolve("rollout-parent.jsonl"));
  }

  private void assertConflict() throws Exception {
    try (var conn = open()) {
      var result = new IncrementalScanEngine().scan(new SqliteIndexWriter(conn), config());
      assertThat(result.issues())
          .extracting(ScanIssue::code)
          .contains("SCAN_MERGED_SESSION_CONFLICT");
    }
    ledger(false);
  }

  @Test
  void secondLocationWithUnknownHeaderCannotProveUniqueIdentity() throws Exception {
    seed(false);
    archive();
    Files.writeString(root.resolve("session_index.jsonl"), "{\"id\":\"parent\"}\n");
    Path copy = child().resolveSibling("rollout-extra-child.jsonl");
    Files.writeString(copy, "{}\n");
    assertConflict();
    Files.delete(copy);
    scan();
    ledger(true);
  }

  @Test
  void changedDestinationAfterParentWriteCannotRetireOldRow() throws Exception {
    seed(false);
    archive();
    Path target = root.resolve("archived_sessions/rollout-child.jsonl");
    try (var conn = open()) {
      var progress =
          new ScanProgress() {
            public void onSourceStart(String source, int count) {}

            public void onCandidateProcessed(String source, int processed, int total) {
              try {
                Files.writeString(target, body("other", 15, EDGE));
              } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
              }
            }

            public void onSourceEnd(String source, int count) {}
          };
      var result =
          new IncrementalScanEngine()
              .scan(new SqliteIndexWriter(conn), config(), null, null, progress);
      assertThat(result.issues())
          .extracting(ScanIssue::code)
          .contains("SCAN_MERGED_SESSION_CONFLICT");
    }
    ledger(false);
    Files.writeString(target, body("child", 15, EDGE));
    scan();
    ledger(true);
  }

  @Test
  void renamedChildIsCountedOnceAfterReopen() throws Exception {
    seed(false);
    Files.move(child(), child().resolveSibling("rollout-new-child.jsonl"));
    scan();
    ledger(true);
    scan();
    ledger(true);
  }

  @Test
  void archivedPairRetiresOnlyTheMovedChild() throws Exception {
    seed(false);
    archive();
    scan();
    ledger(true);
    scan();
    ledger(true);
  }

  @Test
  void oldLocationStillOccupiedDoesNotPublishTwoCopies() throws Exception {
    seed(false);
    archive();
    changeRole(false);
    assertConflict();
    Files.delete(child());
    scan();
    ledger(true);
  }

  @Test
  void brokenLinkAtOldLocationIsNotAnAbsentFile() throws Exception {
    seed(false);
    archive();
    Files.createSymbolicLink(child(), root.resolve("absent"));
    assertConflict();
    Files.delete(child());
    scan();
    ledger(true);
  }

  @Test
  void unknownOldIdentityCannotBeRetiredOnAbsenceAlone() throws Exception {
    seed(false);
    archive();
    try (var conn = open();
        var stmt = conn.createStatement()) {
      stmt.execute(
          "UPDATE sessions SET file_path=replace(file_path,'rollout-child','rollout-other') WHERE session_key='codex:child'");
    }
    assertConflict();
  }

  @Test
  void secondChildInAnotherDirectoryPreventsRetirementUntilResolved() throws Exception {
    seed(false);
    archive();
    Path other =
        Files.createDirectory(root.resolve("sessions/other")).resolve("rollout-copy-child.jsonl");
    Files.writeString(other, body("child", 15, EDGE));
    assertConflict();
    Files.delete(other);
    scan();
    ledger(true);
  }

  @Test
  void correctedRoleAndReverseTransitionSurviveReopen() throws Exception {
    seed(false);
    scan();
    ledger(true);
    scan();
    ledger(true);
    changeRole(false);
    scan();
    ledger(false);
    changeRole(true);
    scan();
    ledger(true);
  }

  @Test
  void lateChildRetiresOnlyItsPlaceholder() throws Exception {
    seed(true);
    scan();
    ledger(true);
    scan();
    ledger(true);
  }

  @Test
  void temporaryAbsenceCannotReplacePublishedTranscriptWithAnEmptyRow() throws Exception {
    seed(false);
    var saved = Files.readAllBytes(child());
    Files.delete(child());
    scan();
    ledger(false);
    Files.write(child(), saved);
    scan();
    ledger(true);
  }

  @Test
  void linkedRolloutCannotBeCountedAgainThroughAStaleThreadListing() throws Exception {
    seed(false);
    try (var conn = DriverManager.getConnection("jdbc:sqlite:" + root.resolve("state_5.sqlite"));
        var stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE threads (id TEXT)");
      stmt.execute("INSERT INTO threads VALUES ('parent'),('child')");
    }
    scan();
    ledger(true);
    try (var conn = open()) {
      assertThat(new FullScanEngine().scan(new SqliteIndexWriter(conn), config()).successCount())
          .isOne();
    }
    ledger(true);
  }

  @Test
  void childRemovalFailureDoesNotCommitParentOrItsFingerprint() throws Exception {
    seed(false);
    try (var conn = open();
        var stmt = conn.createStatement()) {
      stmt.execute(
          """
          CREATE TEMP TRIGGER stop_child BEFORE DELETE ON sessions
          WHEN OLD.session_key='codex:child' BEGIN SELECT RAISE(ABORT,'synthetic delete failure'); END
          """);
      var result = new IncrementalScanEngine().scan(new SqliteIndexWriter(conn), config());
      assertThat(result.issues())
          .extracting(ScanIssue::code)
          .contains("SCAN_MERGED_SESSION_REMOVE_FAILED");
    }
    ledger(false);
    scan();
    ledger(true);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void parentWriteFailureRollsBackTheEntireTransition(boolean moved) throws Exception {
    seed(false);
    if (moved) archive();
    try (var conn = open();
        var stmt = conn.createStatement()) {
      stmt.execute(
          """
          CREATE TEMP TRIGGER stop_parent BEFORE INSERT ON sessions
          WHEN NEW.session_key='codex:parent' BEGIN SELECT RAISE(ABORT,'synthetic write failure'); END
          """);
      var result = new IncrementalScanEngine().scan(new SqliteIndexWriter(conn), config());
      assertThat(result.issues()).isNotEmpty();
    }
    ledger(false);
    scan();
    ledger(true);
  }

  @Test
  void filteredOrUnprovenChildDoesNotRetireAnIndependentSession() throws Exception {
    seed(false);
    var cfg = config();
    try (var conn = open()) {
      var filtered =
          new ScanConfig(cfg.sourceEntries(), cfg.artifactOutputDir(), Set.of("qoder"), 1);
      var result = new IncrementalScanEngine().scan(new SqliteIndexWriter(conn), filtered);
      assertThat(result.issues()).isEmpty();
    }
    ledger(false);
    var parent = root.resolve("sessions/rollout-parent.jsonl");
    Files.writeString(parent, body("parent", 20, ""));
    scan();
    ledger(false);
    Files.writeString(parent, body("parent", 20, "") + SPAWN);
    var saved = Files.readAllBytes(child());
    Files.write(child(), new byte[] {(byte) 0xc3, 0x28}, java.nio.file.StandardOpenOption.APPEND);
    scan();
    ledger(false);
    Files.write(child(), saved);
    scan();
    ledger(true);
  }

  @Test
  void cancellationAfterLastParentLeavesBothPriorRowsRetryable() throws Exception {
    seed(false);
    var token = new ScanCancelToken();
    try (var conn = open()) {
      var writer = new SqliteIndexWriter(conn);
      var progress =
          new ScanProgress() {
            public void onSourceStart(String source, int count) {}

            public void onCandidateProcessed(String source, int processed, int total) {
              token.cancel();
            }

            public void onSourceEnd(String source, int count) {}
          };
      assertThatThrownBy(
              () -> new IncrementalScanEngine().scan(writer, config(), null, token, progress))
          .isInstanceOf(CancellationException.class);
    }
    ledger(false);
    scan();
    ledger(true);
  }
}
