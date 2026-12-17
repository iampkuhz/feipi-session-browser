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
    ledger(linked, 39);
  }

  private void ledger(boolean linked, int tokens) throws Exception {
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
          .isEqualTo(linked ? List.of(1, 2, tokens, 1, 0, tokens) : List.of(2, 2, 39, 2, 1, 22));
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

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void changedDestinationAfterParentWriteCannotRetireOldRow(boolean damaged) throws Exception {
    seed(false);
    if (damaged) damageChild();
    else archive();
    Path target = damaged ? child() : root.resolve("archived_sessions/rollout-child.jsonl");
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

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void spellingChangeRetiresOnlyThePreviousIndependentRow(boolean damaged) throws Exception {
    seed(false);
    changeRole(false);
    var previous = Files.move(child(), child().resolveSibling("rollout-t00-child.jsonl"));
    scan();
    ledger(false);

    // 经中间名移动，避免同一文件在不区分大小写的卷上被当成无需移动。
    Files.move(previous, child());
    if (damaged) damageChild();
    else changeRole(true);
    var current = Files.move(child(), child().resolveSibling("rollout-T00-child.jsonl"));
    for (int pass = 0; pass < 2; pass++) {
      scan();
      if (damaged) assertQuarantined();
      else ledger(true);
    }
    Files.writeString(current, body("child", 90, EDGE));
    scan();
    ledger(true, 114);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void linkAtPreviousLocationIsNotASpellingChange(boolean symbolic) throws Exception {
    seed(false);
    var current = Files.move(child(), child().resolveSibling("rollout-new-child.jsonl"));
    if (symbolic) Files.createSymbolicLink(child(), current);
    else Files.createLink(child(), current);
    assertConflict();
    Files.delete(child());
    scan();
    ledger(true);
  }

  @Test
  void renamedAncestorAndAtomicReplacementRetireTheOldRow() throws Exception {
    seed(false);
    changeRole(false);
    var folder = Files.createDirectory(child().resolveSibling("fixture"));
    var previous = Files.move(child(), folder.resolve(child().getFileName()));
    scan();
    ledger(false);

    var time = Files.getLastModifiedTime(previous);
    var temporary = Files.move(folder, folder.resolveSibling("temporary"));
    var renamed = Files.move(temporary, folder.resolveSibling("FiXTURe"));
    var destination = renamed.resolve(previous.getFileName());
    changeRole(true);
    Files.setLastModifiedTime(child(), time);
    Files.move(child(), destination, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    scan();
    ledger(true);
    scan();
    ledger(true);
  }

  @Test
  void symlinkInPreviousParentCannotProveAMove() throws Exception {
    seed(false);
    changeRole(false);
    var folder = Files.createDirectory(child().resolveSibling("former"));
    Files.move(child(), folder.resolve(child().getFileName()));
    scan();
    ledger(false);
    var moved = Files.move(folder, folder.resolveSibling("new"));
    Files.writeString(moved.resolve(child().getFileName()), body("child", 15, EDGE));
    Files.createSymbolicLink(folder, moved);
    assertConflict();
    Files.delete(folder);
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

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void childRemovalFailureDoesNotCommitParentOrItsFingerprint(boolean damaged) throws Exception {
    seed(false);
    if (damaged) damageChild();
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
    if (damaged) assertQuarantined();
    else ledger(true);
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
    var saved = Files.readAllBytes(child());
    damageChild();
    scan();
    ledger(false);
    Files.write(child(), saved);
    Files.writeString(parent, body("parent", 20, "") + SPAWN);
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

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(
      strings = {"sessions/2026/01/02", "archived_sessions"})
  void separatedChildFollowsEditsAndFreshRebuild(String directory) throws Exception {
    seed(false);
    var file =
        Files.move(
            child(),
            Files.createDirectories(root.resolve(directory)).resolve(child().getFileName()));
    scan();
    ledger(true);
    var timestamp = Files.getLastModifiedTime(file);
    Files.writeString(file, body("child", 35, EDGE));
    Files.setLastModifiedTime(file, timestamp);
    scan();
    ledger(true, 59);
    scan();
    ledger(true, 59);
    try (var conn = open()) {
      var full = new FullScanEngine().scan(new SqliteIndexWriter(conn), config());
      assertThat(full.issues()).isEmpty();
      assertThat(full.successCount()).isOne();
    }
    ledger(true, 59);
  }

  @Test
  void childCanArriveBeforeParentInAnotherDirectory() throws Exception {
    Files.createDirectories(child().getParent());
    changeRole(true);
    Files.writeString(root.resolve("session_index.jsonl"), "{\"id\":\"child\"}\n");
    try (var conn = open()) {
      var initial = new FullScanEngine().scan(new SqliteIndexWriter(conn), config());
      assertThat(initial.issues()).isEmpty();
      assertThat(initial.successCount()).isZero();
    }
    var archive = Files.createDirectory(root.resolve("archived_sessions"));
    Files.writeString(archive.resolve("rollout-parent.jsonl"), body("parent", 20, "") + SPAWN);
    Files.writeString(
        root.resolve("session_index.jsonl"), "{\"id\":\"child\"}\n{\"id\":\"parent\"}\n");
    scan();
    ledger(true);
  }

  @Test
  void previouslyMergedChildMustNotDisappearThroughMissingOrLinkedDirectory() throws Exception {
    seed(false);
    scan();
    ledger(true);
    var outside = Files.createDirectory(root.resolve("outside"));
    var saved = Files.move(child(), outside.resolve(child().getFileName()));
    Files.createSymbolicLink(root.resolve("sessions/escape"), outside);
    try (var conn = open()) {
      var result = new IncrementalScanEngine().scan(new SqliteIndexWriter(conn), config());
      assertThat(result.issues())
          .extracting(ScanIssue::code)
          .contains("SCAN_MERGED_SESSION_CONFLICT");
    }
    ledger(true);
    Files.move(
        saved,
        Files.createDirectory(root.resolve("archived_sessions")).resolve(child().getFileName()));
    scan();
    ledger(true);
  }

  @Test
  void ambiguousChildCannotReplacePreviouslyMergedUsage() throws Exception {
    seed(false);
    scan();
    var copy =
        Files.createDirectory(root.resolve("archived_sessions")).resolve(child().getFileName());
    Files.writeString(copy, body("child", 35, EDGE));
    try (var conn = open()) {
      var result = new IncrementalScanEngine().scan(new SqliteIndexWriter(conn), config());
      assertThat(result.issues())
          .extracting(ScanIssue::code)
          .contains("SCAN_MERGED_SESSION_CONFLICT");
    }
    ledger(true);
    Files.delete(child());
    scan();
    ledger(true, 59);
  }

  @Test
  void actualHeaderWinsOverFileNameAndStaleThreadPath() throws Exception {
    Files.createDirectories(child().getParent());
    changeRole(true);
    var parent =
        Files.createDirectory(root.resolve("archived_sessions")).resolve("rollout-relocated.jsonl");
    Files.writeString(parent, body("parent", 20, "") + SPAWN);
    Files.writeString(
        root.resolve("session_index.jsonl"), "{\"id\":\"child\"}\n{\"id\":\"parent\"}\n");
    try (var conn = DriverManager.getConnection("jdbc:sqlite:" + root.resolve("state_5.sqlite"));
        var stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE threads (id TEXT, rollout_path TEXT)");
      try (var row = conn.prepareStatement("INSERT INTO threads VALUES ('parent', ?)")) {
        row.setString(1, child().toString());
        row.executeUpdate();
      }
    }
    try (var conn = open()) {
      var full = new FullScanEngine().scan(new SqliteIndexWriter(conn), config());
      assertThat(full.issues()).isEmpty();
      assertThat(full.successCount()).isOne();
    }
    ledger(true);
    scan();
    ledger(true);
  }

  private Path seedThreeSessions() throws Exception {
    Files.createDirectories(child().getParent());
    Files.writeString(
        root.resolve("session_index.jsonl"),
        "{\"id\":\"parent\"}\n{\"id\":\"child\"}\n{\"id\":\"leaf\"}\n");
    Files.writeString(child().resolveSibling("rollout-parent.jsonl"), body("parent", 20, ""));
    Files.writeString(child(), body("child", 15, "") + SPAWN.replace("child", "leaf"));
    Path leaf =
        Files.createDirectory(root.resolve("archived_sessions")).resolve("rollout-leaf.jsonl");
    Files.writeString(leaf, body("leaf", 40, ",\"parent_thread_id\":\"child\""));
    try (var conn = open()) {
      assertThat(new FullScanEngine().scan(new SqliteIndexWriter(conn), config()).issues())
          .isEmpty();
    }
    assertOriginalOwners();
    return leaf;
  }

  private void assertOwners(String... expected) throws Exception {
    try (var conn = open();
        var stmt = conn.createStatement();
        var rows =
            stmt.executeQuery(
                """
            SELECT s.session_key, s.total_tokens, c.call_id
            FROM sessions s LEFT JOIN session_calls c ON s.session_key=c.session_key
            """)) {
      var actual = new java.util.ArrayList<String>();
      while (rows.next())
        actual.add(rows.getString(1) + "/" + rows.getInt(2) + "/" + rows.getString(3));
      assertThat(actual).containsExactlyInAnyOrder(expected);
    }
  }

  private void assertOriginalOwners() throws Exception {
    assertOwners(
        "codex:parent/22/token_usage_record:parent-r",
        "codex:child/59/token_usage_record:child-r",
        "codex:child/59/leaf-SR1");
  }

  private void adoptMiddle(boolean detach) throws Exception {
    Files.writeString(
        child().resolveSibling("rollout-parent.jsonl"), body("parent", 20, "") + SPAWN);
    Files.writeString(
        child(), body("child", 15, EDGE) + (detach ? "" : SPAWN.replace("child", "leaf")));
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void formerOwnerCanBeMergedWithOrWithoutItsChild(boolean detach) throws Exception {
    var leaf = seedThreeSessions();
    adoptMiddle(detach);
    if (detach) Files.writeString(leaf, body("leaf", 40, ""));
    for (int round = 0; round < 2; round++) {
      scan();
      if (detach) {
        assertOwners(
            "codex:parent/39/token_usage_record:parent-r",
            "codex:parent/39/child-SR1",
            "codex:leaf/42/token_usage_record:leaf-r");
      } else {
        assertNestedOwners();
      }
    }
  }

  private void assertNestedOwners() throws Exception {
    assertOwners(
        "codex:parent/81/token_usage_record:parent-r",
        "codex:parent/81/child-SR1",
        "codex:parent/81/leaf-SR1");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void formerOwnerCannotBeRetiredWhileItsChildIsMissingOrAmbiguous(boolean duplicate)
      throws Exception {
    var leaf = seedThreeSessions();
    adoptMiddle(false);
    String saved = Files.readString(leaf);
    var other = child().resolveSibling(leaf.getFileName());
    if (duplicate) Files.copy(leaf, other);
    else Files.delete(leaf);
    try (var conn = open()) {
      var result = new IncrementalScanEngine().scan(new SqliteIndexWriter(conn), config());
      assertThat(result.issues())
          .extracting(ScanIssue::code)
          .contains("SCAN_MERGED_SESSION_CONFLICT");
    }
    assertOriginalOwners();
    if (duplicate) Files.delete(other);
    else Files.writeString(leaf, saved);
    scan();
    assertNestedOwners();
  }

  private void damageChild() throws Exception {
    Files.write(child(), new byte[] {(byte) 0xc3, 0x28}, java.nio.file.StandardOpenOption.APPEND);
  }

  private void assertQuarantined() throws Exception {
    assertOwners("codex:parent/22/token_usage_record:parent-r");
    try (var conn = open();
        var stmt = conn.createStatement();
        var rows =
            stmt.executeQuery(
                """
            SELECT (SELECT count(*) FROM session_artifacts),
                   (SELECT count(*) FROM index_metadata WHERE key='scan_candidate_metadata:codex:child')
            """)) {
      assertThat(rows.next()).isTrue();
      assertThat(rows.getInt(1)).isOne();
      assertThat(rows.getInt(2)).isZero();
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void confirmedQuarantineRetiresPriorIndependentRowAndAllowsRepair(boolean moved)
      throws Exception {
    seed(false);
    damageChild();
    var original = Files.readAllBytes(child());
    if (moved) archive();
    var file = moved ? root.resolve("archived_sessions/rollout-child.jsonl") : child();
    scan();
    assertQuarantined();
    scan();
    assertQuarantined();
    assertThat(Files.readAllBytes(file)).isEqualTo(original);
    Files.writeString(file, body("child", 90, EDGE));
    scan();
    ledger(true, 114);
  }

  @Test
  void quarantineDoesNotProveThatAnOccupiedOldPathWasMoved() throws Exception {
    seed(false);
    damageChild();
    archive();
    Files.createSymbolicLink(child(), root.resolve("absent"));
    assertConflict();
    Files.delete(child());
    scan();
    assertQuarantined();
  }

  @Test
  void quarantineCannotDiscardAnUnaccountedGrandchild() throws Exception {
    seedThreeSessions();
    adoptMiddle(false);
    damageChild();
    try (var conn = open()) {
      var result = new IncrementalScanEngine().scan(new SqliteIndexWriter(conn), config());
      assertThat(result.issues())
          .extracting(ScanIssue::code)
          .contains("SCAN_MERGED_SESSION_CONFLICT");
    }
    assertOriginalOwners();
    adoptMiddle(false);
    scan();
    assertNestedOwners();
  }

  private static String inheritedChild(String copiedParent) {
    var header = EDGE + ",\"forked_from_id\":\"parent\",\"subagent_history_start_ordinal\":2";
    var lines = body("child", 15, header).lines().toList();
    var history = new java.util.ArrayList<>(lines);
    history.add(1, "{\"type\":\"session_meta\",\"payload\":{\"id\":\"" + copiedParent + "\"}}");
    var text = new StringBuilder();
    for (int i = 0; i < history.size(); i++) {
      text.append("{\"ordinal\":")
          .append(i)
          .append(',')
          .append(history.get(i).substring(1))
          .append('\n');
    }
    return text.toString();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void badCopiedHistoryRetiresOnlyConfirmedChildAndKeepsSibling(boolean attached) throws Exception {
    seed(false);
    Files.writeString(
        root.resolve("session_index.jsonl"),
        "{\"id\":\"sibling\"}\n{\"id\":\"other\"}\n",
        java.nio.file.StandardOpenOption.APPEND);
    var sibling = child().resolveSibling("rollout-sibling.jsonl");
    var other = child().resolveSibling("rollout-other.jsonl");
    Files.writeString(sibling, body("sibling", 40, ""));
    Files.writeString(other, body("other", 4, ""));
    if (!attached) changeRole(false);
    scan();
    assertOwners(
        "codex:parent/" + (attached ? 39 : 22) + "/token_usage_record:parent-r",
        attached ? "codex:parent/39/child-SR1" : "codex:child/17/token_usage_record:child-r",
        "codex:sibling/42/token_usage_record:sibling-r",
        "codex:other/6/token_usage_record:other-r");
    Files.writeString(
        child().resolveSibling("rollout-parent.jsonl"),
        body("parent", 20, "")
            + SPAWN
            + SPAWN.replace("spawn-one", "spawn-two").replace("child", "sibling"));
    Files.writeString(child(), inheritedChild("other"));
    Files.writeString(sibling, body("sibling", 40, EDGE));
    Files.writeString(other, body("other", 5, ""));
    for (int round = 0; round < 2; round++) {
      scan();
      assertOwners(
          "codex:parent/64/token_usage_record:parent-r",
          "codex:parent/64/sibling-SR1",
          "codex:other/7/token_usage_record:other-r");
    }
    Files.writeString(child(), inheritedChild("parent"));
    scan();
    assertOwners(
        "codex:parent/81/token_usage_record:parent-r",
        "codex:parent/81/sibling-SR1",
        "codex:parent/81/child-SR1",
        "codex:other/7/token_usage_record:other-r");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void conflictingLiveParentsCannotRetireAnIndependentChild(boolean invalidBytes) throws Exception {
    seed(false);
    String conflicting =
        EDGE + ",\"source\":{\"subagent\":{\"thread_spawn\":{\"parent_thread_id\":\"elsewhere\"}}}";
    Files.writeString(child(), inheritedChild("parent").replace(EDGE, conflicting));
    if (invalidBytes) damageChild();
    scan();
    ledger(false);

    Files.writeString(child(), body("child", 15, EDGE));
    scan();
    ledger(true);
  }

  @Test
  void formerlyIndependentGrandchildCanBeQuarantinedAtDepthTwo() throws Exception {
    seed(false);
    Path leaf = child().resolveSibling("rollout-leaf.jsonl");
    Files.writeString(
        root.resolve("session_index.jsonl"),
        "{\"id\":\"leaf\"}\n",
        java.nio.file.StandardOpenOption.APPEND);
    Files.writeString(leaf, body("leaf", 40, ""));
    scan();
    assertOwners(
        "codex:parent/39/token_usage_record:parent-r",
        "codex:parent/39/child-SR1",
        "codex:leaf/42/token_usage_record:leaf-r");
    adoptMiddle(false);
    Files.writeString(leaf, body("leaf", 40, ",\"parent_thread_id\":\"child\""));
    Files.write(leaf, new byte[] {(byte) 0xff}, java.nio.file.StandardOpenOption.APPEND);
    scan();
    assertOwners("codex:parent/39/token_usage_record:parent-r", "codex:parent/39/child-SR1");
    Files.writeString(leaf, body("leaf", 40, ",\"parent_thread_id\":\"child\""));
    scan();
    assertNestedOwners();
  }

  private Path detachDamaged(boolean parentDamaged) throws Exception {
    seed(false);
    scan();
    ledger(true);
    var parent = child().resolveSibling("rollout-parent.jsonl");
    Files.writeString(parent, body("parent", 20, ""));
    changeRole(false);
    var bad = parentDamaged ? parent : child();
    Files.write(bad, new byte[] {(byte) 0xff, 10}, java.nio.file.StandardOpenOption.APPEND);
    return bad;
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void detachedQuarantinePublishesHealthyCallsAndRecovers(boolean parentDamaged) throws Exception {
    var bad = detachDamaged(parentDamaged);
    var bytes = Files.readAllBytes(bad);
    for (int pass = 0; pass < 2; pass++) {
      try (var conn = open()) {
        var writer = new SqliteIndexWriter(conn);
        var result = new IncrementalScanEngine().scan(writer, config());
        assertThat(result.issues()).isEmpty();
        assertThat(result.rebuildTriggered()).isFalse();
        assertThat(result.successCount()).isEqualTo(1 - pass);
        assertThat(result.quarantinedCount()).isOne();
        assertThat(writer.loadStoredSessionFingerprints())
            .containsOnlyKeys(parentDamaged ? "codex:child" : "codex:parent");
      }
      assertOwners(
          parentDamaged
              ? "codex:child/17/token_usage_record:child-r"
              : "codex:parent/22/token_usage_record:parent-r");
    }
    assertThat(Files.readAllBytes(bad)).isEqualTo(bytes);
    Files.writeString(bad, parentDamaged ? body("parent", 20, "") : body("child", 15, ""));
    scan();
    ledger(false);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void detachedQuarantineCannotCountTheChildInsideAnAbsentOwner(boolean listed) throws Exception {
    detachDamaged(false);
    var parent = child().resolveSibling("rollout-parent.jsonl");
    Files.delete(parent);
    var index = root.resolve("session_index.jsonl");
    var remaining = "{\"id\":\"child\"}\n{\"id\":\"other\"}\n";
    var all = "{\"id\":\"parent\"}\n" + remaining;
    Files.writeString(index, listed ? all : remaining);
    Files.writeString(child().resolveSibling("rollout-other.jsonl"), body("other", 5, ""));
    try (var conn = open()) {
      var result = new IncrementalScanEngine().scan(new SqliteIndexWriter(conn), config());
      assertThat(result.issues())
          .extracting(ScanIssue::code)
          .contains("SCAN_MERGED_SESSION_CONFLICT");
    }
    ledger(true);
    Files.writeString(index, all);
    Files.writeString(parent, body("parent", 20, ""));
    scan();
    assertOwners(
        "codex:parent/22/token_usage_record:parent-r", "codex:other/7/token_usage_record:other-r");
  }

  @Test
  void detachedQuarantineCannotRetireAnOccupiedPreviousLocation() throws Exception {
    var parent = detachDamaged(true);
    var moved =
        Files.createDirectory(root.resolve("archived_sessions")).resolve(parent.getFileName());
    Files.move(parent, moved);
    Files.writeString(parent, body("other", 20, ""));
    try (var conn = open()) {
      var result = new IncrementalScanEngine().scan(new SqliteIndexWriter(conn), config());
      assertThat(result.issues())
          .extracting(ScanIssue::code)
          .contains("SCAN_MERGED_SESSION_CONFLICT");
    }
    ledger(true);
    Files.delete(parent);
    scan();
    assertOwners("codex:child/17/token_usage_record:child-r");
  }

  @Test
  void detachedQuarantineCannotRetireAnUnaccountedChildWithoutOtherWrites() throws Exception {
    var leaf = seedThreeSessions();
    Files.delete(leaf);
    damageChild();
    try (var conn = open()) {
      var result = new IncrementalScanEngine().scan(new SqliteIndexWriter(conn), config());
      assertThat(result.issues())
          .extracting(ScanIssue::code)
          .contains("SCAN_MERGED_SESSION_CONFLICT");
    }
    assertOriginalOwners();
  }
}
