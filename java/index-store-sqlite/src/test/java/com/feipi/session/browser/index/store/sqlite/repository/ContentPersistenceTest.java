package com.feipi.session.browser.index.store.sqlite.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.feipi.session.browser.domain.enums.CallScope;
import com.feipi.session.browser.domain.normalized.NormalizedAgent;
import com.feipi.session.browser.domain.normalized.NormalizedCall;
import com.feipi.session.browser.domain.normalized.NormalizedCallRequest;
import com.feipi.session.browser.domain.normalized.NormalizedCallResponse;
import com.feipi.session.browser.domain.normalized.NormalizedCallUsage;
import com.feipi.session.browser.domain.normalized.NormalizedConstants;
import com.feipi.session.browser.domain.normalized.NormalizedContentHeader;
import com.feipi.session.browser.domain.normalized.NormalizedContentUnit;
import com.feipi.session.browser.domain.normalized.NormalizedSessionContent;
import com.feipi.session.browser.domain.normalized.NormalizedSessionMetadata;
import com.feipi.session.browser.domain.normalized.NormalizedToolExecution;
import com.feipi.session.browser.domain.source.SourceToolObservation;
import com.feipi.session.browser.index.store.sqlite.connection.IndexConnection;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ContentPersistenceTest {
  @TempDir Path tempDir;

  @Test
  void oneLogicalSessionAndAssociationPublishAndRollbackTogether() throws Exception {
    String url = "jdbc:sqlite:" + tempDir.resolve("content.db");
    try (var connection = IndexConnection.withDefaults(DriverManager.getConnection(url), url)) {
      var writer = new SqliteIndexWriter(connection.writerConnection());
      writer.ensureSchema();
      long scan = writer.startScan(1, "full");
      writer.writeNormalizedContent(
          content(10234, tools()),
          tempDir.resolve("content.json"),
          "synthetic.jsonl",
          3,
          9,
          Instant.EPOCH);
      writer.completeScan(scan, 2, Map.of("codex", 1));
      try (var stmt = connection.writerConnection().createStatement();
          var result =
              stmt.executeQuery("SELECT llm_call_count, round_count, total_tokens FROM sessions")) {
        assertThat(result.next()).isTrue();
        assertThat(result.getLong(1)).isEqualTo(10234);
        assertThat(result.getLong(2)).isEqualTo(10234);
        assertThat(result.getLong(3)).isEqualTo(10234);
        assertThat(result.next()).isFalse();
      }
      assertThat(countCalls(connection.writerConnection())).isEqualTo(10234);
      assertCallFacts(connection.writerConnection());
      scan = writer.startScan(3, "incremental");
      writer.writeNormalizedContent(
          content(1, List.of()),
          tempDir.resolve("replacement.json"),
          "synthetic.jsonl",
          4,
          10,
          Instant.EPOCH);
      writer.flushPendingWrites();
      assertThat(countCalls(connection.writerConnection())).isOne();
      writer.failScan(scan, 4, Map.of());
      assertThat(countCalls(connection.writerConnection())).isEqualTo(10234);
      assertCallFacts(connection.writerConnection());
      try (var stmt = connection.writerConnection().createStatement();
          var result = stmt.executeQuery("SELECT path FROM session_artifacts")) {
        assertThat(result.next()).isTrue();
        assertThat(result.getString(1)).endsWith("content.json");
        assertThat(result.next()).isFalse();
      }
      assertThat(
              writer
                  .loadStoredSessionFingerprints()
                  .get("codex:large")
                  .candidateMetadataFingerprint())
          .isEqualTo("synthetic-fingerprint");
      scan = writer.startScan(5, "incremental");
      writer.removeIndexedSession("codex:large");
      writer.completeScan(scan, 6, Map.of());
      assertThat(countCalls(connection.writerConnection())).isZero();
    }
  }

  @Test
  void legacyArtifactProjectionPublishesOnFlushAndReplacesOlderCalls() throws Exception {
    try (var connection = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      var writer = new SqliteIndexWriter(connection);
      writer.ensureSchema();
      writer.writeNormalizedArtifact(
          content(5, tools()).toArtifact(),
          tempDir.resolve("legacy.json"),
          "synthetic.jsonl",
          0,
          1,
          Instant.EPOCH);
      assertThat(countCalls(connection)).isZero();
      writer.flushPendingWrites();
      assertCallFacts(connection);
      writer.writeNormalizedArtifact(
          content(1, List.of()).toArtifact(),
          tempDir.resolve("legacy-replacement.json"),
          "synthetic.jsonl",
          1,
          2,
          Instant.EPOCH);
      writer.flushPendingWrites();
      assertThat(countCalls(connection)).isOne();
      try (var statement = connection.createStatement();
          var result = statement.executeQuery("SELECT failed_tool_id FROM session_calls")) {
        assertThat(result.next()).isTrue();
        assertThat(result.getString(1)).isNull();
      }
    }
  }

  @Test
  void contentWrittenOutsideAScanCanFlushAfterItsSourceIsReleased() throws Exception {
    try (var connection = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      var writer = new SqliteIndexWriter(connection);
      writer.ensureSchema();
      var valid = content(5, tools());
      var released = new AtomicBoolean();
      var content =
          new NormalizedSessionContent() {
            @Override
            public NormalizedContentHeader header() {
              return valid.header();
            }

            @Override
            public ContentCursor openCursor() throws IOException {
              if (released.get()) throw new IOException("synthetic source is closed");
              return valid.openCursor();
            }
          };
      writer.writeNormalizedContent(
          content, tempDir.resolve("content.json"), "synthetic.jsonl", 0, 1, Instant.EPOCH);
      assertThat(countCalls(connection)).isZero();
      released.set(true);
      writer.flushPendingWrites();
      assertCallFacts(connection);
    }
  }

  @Test
  void failedProjectionTraversalRollsBackTheSessionAndAssociation() throws Exception {
    String url = "jdbc:sqlite:" + tempDir.resolve("failure.db");
    try (var connection = IndexConnection.withDefaults(DriverManager.getConnection(url), url)) {
      var writer = new SqliteIndexWriter(connection.writerConnection());
      writer.ensureSchema();
      long scan = writer.startScan(1, "full");
      var valid = content(2, List.of());
      var broken =
          new NormalizedSessionContent() {
            @Override
            public NormalizedContentHeader header() {
              return valid.header();
            }

            @Override
            public ContentCursor openCursor() throws IOException {
              var cursor = valid.openCursor();
              return new ContentCursor() {
                @Override
                public boolean hasNext() throws IOException {
                  try {
                    if (countCalls(connection.writerConnection()) > 0)
                      throw new IOException("synthetic truncated content");
                  } catch (SQLException error) {
                    throw new IOException(error);
                  }
                  return cursor.hasNext();
                }

                @Override
                public NormalizedContentUnit next() throws IOException {
                  return cursor.next();
                }

                @Override
                public void close() throws IOException {
                  cursor.close();
                }
              };
            }
          };
      assertThatThrownBy(
              () ->
                  writer.writeNormalizedContent(
                      broken,
                      tempDir.resolve("broken.json"),
                      "synthetic.jsonl",
                      0,
                      1,
                      Instant.EPOCH))
          .isInstanceOf(IOException.class)
          .hasMessage("synthetic truncated content");
      assertThat(writer.pendingWriteCount()).isZero();
      try (var statement = connection.writerConnection().createStatement();
          var result =
              statement.executeQuery(
                  "SELECT (SELECT count(*) FROM sessions),"
                      + " (SELECT count(*) FROM session_artifacts),"
                      + " (SELECT count(*) FROM session_calls)")) {
        assertThat(result.next()).isTrue();
        assertThat(result.getInt(1)).isZero();
        assertThat(result.getInt(2)).isZero();
        assertThat(result.getInt(3)).isZero();
      }
      writer.failScan(scan, 2, Map.of());
    }
  }

  private static int countCalls(Connection connection) throws SQLException {
    try (var statement = connection.createStatement();
        var result = statement.executeQuery("SELECT count(*) FROM session_calls")) {
      assertThat(result.next()).isTrue();
      return result.getInt(1);
    }
  }

  private static void assertCallFacts(Connection connection) throws Exception {
    try (var statement = connection.createStatement();
        var result =
            statement.executeQuery(
                "SELECT call_id, call_index, model, call_day, failed_tool_id"
                    + " FROM session_calls ORDER BY call_index LIMIT 5")) {
      assertThat(result.next()).isTrue();
      assertThat(result.getString(1)).isEqualTo("c1");
      assertThat(result.getInt(2)).isOne();
      assertThat(result.getString(3)).isEqualTo("model-a");
      assertThat(result.getString(4)).isEqualTo("2026-05-01");
      assertThat(result.getString(5)).isEqualTo("first-outer");
      assertThat(result.next()).isTrue();
      assertThat(result.getString(3)).isEqualTo("model-b");
      assertThat(result.getString(4)).isNull();
      assertThat(result.getString(5)).isNull();
      assertThat(result.next()).isTrue();
      assertThat(result.getString(4)).isNull();
      assertThat(result.getString(5)).isEqualTo("result-signal");
      assertThat(result.next()).isTrue();
      assertThat(result.getString(5)).isEqualTo("child-failure");
      assertThat(result.next()).isTrue();
      assertThat(result.getString(5)).isNull();
    }
  }

  private static List<NormalizedToolExecution> tools() {
    return List.of(
        tool("wrong-scope", "c2", CallScope.SUBAGENT, "child", "failed", null),
        tool("unknown-owner", "unknown", CallScope.MAIN, null, "failed", null),
        tool(
            "inner-only",
            "c2",
            CallScope.MAIN,
            null,
            null,
            new SourceToolObservation(
                "inner-only",
                null,
                9,
                "failed",
                null,
                SourceToolObservation.INNER_COMMAND,
                "codex:item_completed#event[1]",
                null)),
        tool(
            "first-outer",
            "c1",
            CallScope.MAIN,
            null,
            null,
            new SourceToolObservation(
                "first-outer", null, 2, null, null, "tool_execution", "synthetic", null)),
        tool("later-outer", "c1", CallScope.MAIN, null, "failed", null),
        tool("result-signal", "c3", CallScope.MAIN, null, "failed", null),
        tool("wrong-child", "c4", CallScope.SUBAGENT, "child-other", "failed", null),
        tool("child-failure", "c4", CallScope.SUBAGENT, "child", "failed", null),
        tool("missing-child", "c5", CallScope.SUBAGENT, null, "failed", null));
  }

  private static NormalizedToolExecution tool(
      String id,
      String owner,
      CallScope scope,
      String subagent,
      String status,
      SourceToolObservation observation) {
    return new NormalizedToolExecution(
        id,
        "exec_command",
        scope,
        owner,
        Optional.of("c2"),
        Optional.ofNullable(status),
        Optional.ofNullable(
            observation != null && observation.measuresTool() ? observation.exitCode() : null),
        null,
        List.of(),
        Optional.ofNullable(subagent),
        Optional.ofNullable(observation));
  }

  private static NormalizedSessionContent content(int size, List<NormalizedToolExecution> tools) {
    var calls =
        IntStream.rangeClosed(1, size)
            .mapToObj(
                i ->
                    new NormalizedCall(
                        "c" + i,
                        i,
                        "C" + i,
                        i == 4 || i == 5 ? CallScope.SUBAGENT : CallScope.MAIN,
                        Optional.empty(),
                        Optional.empty(),
                        Optional.of("t" + i),
                        i == 1 ? "model-a" : "model-b",
                        switch (i) {
                          case 1 -> Optional.of("2026-05-02T00:30:00+02:00");
                          case 2 -> Optional.of("invalid-timestamp");
                          default -> Optional.empty();
                        },
                        new NormalizedCallUsage(0, 0, 0, 1, 1),
                        NormalizedCallRequest.empty(),
                        NormalizedCallResponse.empty(),
                        List.of(),
                        List.of(),
                        Map.of(),
                        Map.of(),
                        i == 4 ? Optional.of("child") : Optional.empty(),
                        Optional.empty()))
            .toList();
    var header =
        new NormalizedContentHeader(
            NormalizedConstants.SCHEMA_VERSION,
            NormalizedAgent.CODEX,
            NormalizedSessionMetadata.fromMap(
                Map.of(
                    "session_key",
                    "codex:large",
                    "session_id",
                    "large",
                    "candidate_metadata_fingerprint",
                    "synthetic-fingerprint")),
            Map.of(
                "calls",
                (long) size,
                "toolExecutions",
                (long) tools.size(),
                "diagnostics",
                0L,
                "sourceFiles",
                0L,
                "sourceUnitCatalog",
                0L,
                "sourceUnitSequenceEntries",
                0L));
    return NormalizedSessionContent.fromLists(
        header, List.of(), calls, tools, List.of(), Map.of(), Map.of());
  }
}
