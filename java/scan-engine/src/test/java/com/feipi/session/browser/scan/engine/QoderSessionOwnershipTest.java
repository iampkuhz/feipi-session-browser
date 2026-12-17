package com.feipi.session.browser.scan.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.feipi.session.browser.index.store.sqlite.repository.SqliteIndexWriter;
import com.feipi.session.browser.source.qoder.QoderSourceAdapter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** 以真实文件和重开的 SQLite 对照短键与项目会话的发布边界。 */
class QoderSessionOwnershipTest {
  private static final String SHORT = "12345678";
  private static final String ID = SHORT + "-1234-4234-8234-123456789abc";
  private static final String BODY =
      """
      {"type":"user","message":{"role":"user","content":"synthetic question"}}
      {"type":"assistant","message":{"id":"response-70","role":"assistant","content":"answer","usage":{"input_tokens":10,"output_tokens":2}}}
      """;
  @TempDir Path root;

  private Path cache() {
    return root.resolve(
        "cache/projects/example/conversation-history/" + SHORT + "/" + SHORT + ".jsonl");
  }

  private Path project(String key) {
    return root.resolve("projects/example/" + key + ".jsonl");
  }

  private ScanConfig config() {
    return ScanConfig.defaults(
        List.of(new ScanConfig.SourceEntry(new QoderSourceAdapter(), root)),
        root.resolve("artifacts"));
  }

  private Connection open() throws Exception {
    return DriverManager.getConnection("jdbc:sqlite:" + root.resolve("index.db"));
  }

  private void seed() throws Exception {
    Files.createDirectories(cache().getParent());
    Files.createDirectories(project(ID).getParent());
    Files.writeString(cache(), BODY);
    try (var conn = open()) {
      assertThat(new FullScanEngine().scan(new SqliteIndexWriter(conn), config()).issues())
          .isEmpty();
    }
    assertOwners(SHORT);
  }

  private void assertOwners(String... ids) throws Exception {
    try (var conn = open();
        var stmt = conn.createStatement()) {
      for (String query :
          List.of(
              "SELECT session_key FROM sessions WHERE total_tokens=12",
              "SELECT session_key FROM session_calls WHERE call_id='qr$response-70$1'",
              "SELECT session_key FROM session_artifacts",
              "SELECT substr(key,length('scan_candidate_metadata:')+1) FROM index_metadata WHERE key LIKE 'scan_candidate_metadata:qoder:%'")) {
        try (var rows = stmt.executeQuery(query)) {
          var keys = new ArrayList<String>();
          while (rows.next()) keys.add(rows.getString(1));
          assertThat(keys)
              .as(query)
              .containsExactlyInAnyOrderElementsOf(
                  java.util.Arrays.stream(ids).map(id -> "qoder:" + id).toList());
        }
      }
    }
  }

  private void scan(int count) throws Exception {
    try (var conn = open()) {
      var result =
          new IncrementalScanEngine()
              .scan(new SqliteIndexWriter(conn), config(), (double) TierConfig.DEFAULT_HOT_WINDOW);
      assertThat(result.issues()).isEmpty();
      assertThat(result.rebuildTriggered()).isFalse();
      assertThat(result.successCount()).isEqualTo(count);
    }
  }

  @Test
  void projectReplacesOnlyThePreviouslyPublishedCache() throws Exception {
    seed();
    Files.writeString(project(ID), BODY);
    scan(1);
    assertOwners(ID);
    scan(0);
    assertOwners(ID);
  }

  @Test
  void absentCacheInAnotherProjectCannotAuthorizeRemoval() throws Exception {
    seed();
    Files.delete(cache());
    var other = root.resolve("projects/other/" + ID + ".jsonl");
    Files.createDirectories(other.getParent());
    Files.writeString(other, BODY);
    scan(1);
    assertOwners(SHORT, ID);
    Files.writeString(cache(), BODY);
    scan(1);
    assertOwners(ID);
    scan(0);
  }

  @Test
  void twoMatchingProjectsDoNotOwnTheShortKey() throws Exception {
    seed();
    var other = SHORT + "-ffff-4234-8234-123456789abc";
    Files.writeString(project(ID), BODY);
    Files.writeString(project(other), BODY);
    scan(2);
    assertOwners(SHORT, ID, other);
  }

  @ParameterizedTest
  @ValueSource(strings = {"INSERT", "DELETE"})
  void transactionFailurePreservesTheOldLedgerAndRetries(String operation) throws Exception {
    seed();
    Files.writeString(project(ID), BODY);
    try (var conn = open();
        var stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TEMP TRIGGER fail_transition BEFORE "
              + operation
              + " ON sessions BEGIN SELECT RAISE(ABORT,'synthetic failure'); END");
      var result = new IncrementalScanEngine().scan(new SqliteIndexWriter(conn), config());
      assertThat(result.issues()).isNotEmpty();
    }
    assertOwners(SHORT);
    scan(1);
    assertOwners(ID);
  }

  @Test
  void cacheDisappearingDuringDiscoveryCannotAuthorizeRetirement() throws Exception {
    seed();
    Files.writeString(project(ID), BODY);
    try (var conn = open()) {
      var result =
          new IncrementalScanEngine()
              .scan(
                  new SqliteIndexWriter(conn),
                  config(),
                  1.0,
                  null,
                  new ScanProgress() {
                    public void onSourceStart(String agent, int count) {
                      try {
                        Files.delete(cache());
                      } catch (IOException ex) {
                        throw new UncheckedIOException(ex);
                      }
                    }

                    public void onCandidateProcessed(String agent, int processed, int total) {}

                    public void onSourceEnd(String agent, int count) {}
                  });
      assertThat(result.issues())
          .extracting(ScanIssue::code)
          .contains("SOURCE_RETRYABLE_INCOMPLETE");
    }
    assertOwners(SHORT);
    Files.writeString(cache(), BODY);
    scan(1);
    assertOwners(ID);
  }

  @Test
  void exactSpellingAndTwoShortAliasesResolveInOneTransaction() throws Exception {
    seed();
    var upper = ID.toUpperCase(java.util.Locale.ROOT);
    var longer = ID.substring(0, 13);
    Files.writeString(cache().resolveSibling(upper + ".jsonl"), BODY);
    Files.writeString(cache().resolveSibling(longer + ".jsonl"), BODY);
    scan(3);
    assertOwners(SHORT, longer, upper);
    Files.writeString(project(ID), BODY);
    scan(1);
    assertOwners(ID);
    scan(0);
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "{}\n", "{bad json}\n"})
  void emptyProjectIsNotAnAuthority(String content) throws Exception {
    seed();
    Files.writeString(project(ID), content);
    try (var conn = open()) {
      assertThat(new IncrementalScanEngine().scan(new SqliteIndexWriter(conn), config()).issues())
          .isNotEmpty();
    }
    assertOwners(SHORT);
    Files.writeString(project(ID), BODY);
    scan(1);
    assertOwners(ID);
  }

  @Test
  void uniqueSameProjectMoveCanAlsoReplaceTheOldBody() throws Exception {
    seed();
    Files.delete(cache());
    Files.writeString(project(ID), BODY);
    scan(1);
    assertOwners(ID);
    scan(0);
  }

  @Test
  void conflictingCopiesCannotOscillateOrReplaceThePublishedRow() throws Exception {
    seed();
    Files.writeString(project(ID), BODY);
    scan(1);
    var second = root.resolve("projects/other/" + ID + ".jsonl");
    Files.createDirectories(second.getParent());
    Files.writeString(second, BODY.replace(":10", ":90"));
    for (int i = 0; i < 3; i++) {
      try (var conn = open()) {
        assertThat(new IncrementalScanEngine().scan(new SqliteIndexWriter(conn), config()).issues())
            .isNotEmpty();
      }
      assertOwners(ID);
    }
    Files.writeString(second, BODY);
    scan(1);
    scan(0);
    assertOwners(ID);
  }

  @Test
  void emptyProjectCannotClearAnExactKeyCache() throws Exception {
    Files.createDirectories(cache().getParent());
    Files.createDirectories(project(ID).getParent());
    Files.writeString(cache().resolveSibling(ID + ".jsonl"), BODY);
    try (var conn = open()) {
      assertThat(new FullScanEngine().scan(new SqliteIndexWriter(conn), config()).issues())
          .isEmpty();
    }
    assertOwners(ID);
    Files.writeString(project(ID), "");
    try (var conn = open()) {
      assertThat(new IncrementalScanEngine().scan(new SqliteIndexWriter(conn), config()).issues())
          .isNotEmpty();
    }
    assertOwners(ID);
    Files.writeString(project(ID), BODY);
    scan(1);
    assertOwners(ID);
  }

  @Test
  void missingProjectDoesNotRepublishAnObsoleteCache() throws Exception {
    seed();
    Files.writeString(project(ID), BODY);
    scan(1);
    Files.delete(project(ID));
    scan(0);
    assertOwners(ID);
    Files.writeString(project(ID), BODY);
    scan(1);
    assertOwners(ID);
  }

  @ParameterizedTest
  @ValueSource(strings = {"projects/example", "cache/projects/example", "cache/projects/other"})
  void renamedFileOwnsOnlyOnePublishedRow(String directory) throws Exception {
    var name = directory.startsWith("projects/") ? ID : "abcdef12";
    var source = root.resolve(directory.replace("other", "example")).resolve(name + ".jsonl");
    Files.createDirectories(source.getParent());
    Files.writeString(source, BODY);
    try (var conn = open()) {
      assertThat(new FullScanEngine().scan(new SqliteIndexWriter(conn), config()).issues())
          .isEmpty();
    }
    assertOwners(name);
    var upper = name.toUpperCase(java.util.Locale.ROOT);
    var target = Files.createDirectories(root.resolve(directory)).resolve(upper + ".jsonl");
    Files.move(source, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    try (var files = Files.list(target.getParent())) {
      assertThat(files.map(Path::getFileName).toList()).contains(target.getFileName());
    }
    scan(1);
    assertOwners(upper);
    scan(0);
    assertOwners(upper);
  }

  @Test
  void unrelatedCacheWithSameShortSpellingCannotRetireAStoredFile() throws Exception {
    var source =
        Files.createDirectories(root.resolve("cache/projects/example")).resolve("abcdef12.jsonl");
    Files.writeString(source, BODY);
    try (var conn = open()) {
      assertThat(new FullScanEngine().scan(new SqliteIndexWriter(conn), config()).issues())
          .isEmpty();
    }
    Files.move(source, root.resolve("absent"));
    var other =
        Files.createDirectories(root.resolve("cache/projects/other")).resolve("ABCDEF12.jsonl");
    Files.writeString(other, BODY.replace(":10", ":90"));
    try (var conn = open()) {
      assertThat(new IncrementalScanEngine().scan(new SqliteIndexWriter(conn), config()).issues())
          .isNotEmpty();
    }
    assertOwners("abcdef12");
    Files.delete(other);
    Files.move(root.resolve("absent"), source);
    scan(1);
    assertOwners("abcdef12");
  }
}
