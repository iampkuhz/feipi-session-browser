package com.feipi.session.browser.scan.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.feipi.session.browser.index.store.sqlite.repository.SqliteIndexWriter;
import com.feipi.session.browser.source.claude.ClaudeSourceAdapter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 以调用归属、独立行与子件实账检验历史兜底。 */
class ClaudeSessionOwnershipTest {
  @TempDir Path root;

  private Path put(String name, int input) throws Exception {
    var file = root.resolve("projects/example/" + name + ".jsonl");
    Files.createDirectories(file.getParent());
    return Files.writeString(
        file,
        """
        {"type":"user","message":{"role":"user","content":"question"}}
        {"type":"assistant","message":{"role":"assistant","id":"r%d","content":[{"type":"text","text":"answer"}],"usage":{"input_tokens":%d,"output_tokens":2}}}
        """
            .formatted(input, input));
  }

  private Path seed() throws Exception {
    Files.writeString(
        root.resolve("history.jsonl"),
        """
        {"sessionId":"A","project":"example","display":"a","timestamp":1000}
        {"sessionId":"B","project":"example","display":"b","timestamp":1001}
        """);
    put("A", 10);
    var b = put("B", 20);
    scan("initial", true, false, "A:12:1", "B:22:1");
    scan("live", true, false, "A:12:1", "B:22:1");
    return b;
  }

  private void scan(String db, boolean full, boolean fails, String... expected) throws Exception {
    var config =
        ScanConfig.defaults(
            List.of(new ScanConfig.SourceEntry(new ClaudeSourceAdapter(), root)),
            root.resolve(db + "-artifacts"));
    try (var conn = DriverManager.getConnection("jdbc:sqlite:" + root.resolve(db + ".db"));
        var stmt = conn.createStatement()) {
      var writer = new SqliteIndexWriter(conn);
      var issues =
          full
              ? new FullScanEngine().scan(writer, config).issues()
              : new IncrementalScanEngine()
                  .scan(writer, config, (double) TierConfig.DEFAULT_HOT_WINDOW)
                  .issues();
      assertThat(issues.isEmpty()).as("%s", issues).isEqualTo(!fails);
      var actual = new ArrayList<String>();
      try (var rows =
          stmt.executeQuery(
              "SELECT session_key, total_tokens, count(call_id) FROM sessions LEFT JOIN session_calls USING(session_key) GROUP BY session_key ORDER BY session_key")) {
        while (rows.next())
          actual.add(
              rows.getString(1).substring("claude_code:".length())
                  + ":"
                  + rows.getLong(2)
                  + ":"
                  + rows.getLong(3));
      }
      assertThat(actual).containsExactly(expected);
    }
  }

  @Test
  void movedTranscriptHasOneOwnerAndCanBecomeIndependentAgain() throws Exception {
    var b = seed();
    var sub = Files.createDirectories(b.resolveSibling("A/subagents")).resolve("B.jsonl");
    Files.move(b, sub);
    scan("live", false, false, "A:34:2");
    scan("live", false, false, "A:34:2");
    scan("clean", true, false, "A:34:2");
    put("A/subagents/B", 90);
    scan("live", false, false, "A:104:2");
    Files.move(sub, b);
    scan("live", false, false, "A:12:1", "B:92:1");
  }

  @Test
  void sameNameWithSeparateBodyRemainsASeparateSession() throws Exception {
    seed();
    put("A/subagents/B", 90);
    scan("live", false, false, "A:104:2", "B:22:1");
    scan("clean", true, false, "A:104:2", "B:22:1");
  }

  @Test
  void missingMergedTranscriptDoesNotDropCalls() throws Exception {
    var b = seed();
    var sub = Files.createDirectories(b.resolveSibling("A/subagents")).resolve("B.jsonl");
    Files.move(b, sub);
    scan("live", false, false, "A:34:2");
    Files.delete(sub);
    scan("live", false, true, "A:34:2");
    put("A/subagents/B", 90);
    scan("live", false, false, "A:104:2");
  }

  @Test
  void missingStandaloneBodyKeepsLastPublishedCalls() throws Exception {
    Files.delete(seed());
    scan("live", false, false, "A:12:1", "B:22:1");
    put("B", 90);
    scan("live", false, false, "A:12:1", "B:92:1");
  }

  @Test
  void sameChildNameInTwoParentsMustNotTakeAnExistingIndependentRow() throws Exception {
    var b = seed();
    put("C", 30);
    Files.writeString(
        root.resolve("history.jsonl"),
        """
        {"sessionId":"C","project":"example","display":"c","timestamp":1002}
        """,
        java.nio.file.StandardOpenOption.APPEND);
    Files.move(b, Files.createDirectories(b.resolveSibling("A/subagents")).resolve("B.jsonl"));
    put("C/subagents/B", 50);
    scan("live", false, true, "A:12:1", "B:22:1");
    Files.delete(b.resolveSibling("C/subagents/B.jsonl"));
    scan("live", false, false, "A:34:2", "C:32:1");
  }

  @Test
  void removingHistoryDoesNotReleaseAnExistingChild() throws Exception {
    var history = root.resolve("history.jsonl");
    var a = "{\"sessionId\":\"A\",\"project\":\"example\",\"timestamp\":1000}\n";
    Files.writeString(
        history, a + "{\"sessionId\":\"B\",\"project\":\"example\",\"timestamp\":1001}\n");
    put("A", 10);
    var b = put("A/subagents/B", 20);
    scan("live", true, false, "A:34:2");
    Files.writeString(history, a);
    scan("live", false, false, "A:34:2");
    put("A/subagents/B", 90);
    scan("live", false, false, "A:104:2");
    scan("fresh", true, false, "A:104:2");
    Files.delete(b);
    scan("live", false, true, "A:104:2");
    put("A/subagents/B", 20);
    scan("live", false, false, "A:34:2");
  }

  @Test
  void childMovingWithoutHistoryStillRequiresARealBody() throws Exception {
    var b = seed();
    var history = root.resolve("history.jsonl");
    Files.writeString(history, Files.readAllLines(history).getFirst() + "\n");
    var child =
        Files.move(b, Files.createDirectories(b.resolveSibling("A/subagents")).resolve("B.jsonl"));
    scan("live", false, false, "A:34:2");
    Files.delete(child);
    scan("live", false, true, "A:34:2");
    put("A/subagents/B", 90);
    scan("live", false, false, "A:104:2");
  }

  @Test
  void separateBodyIsNotClaimedByAChildWithAnotherSpelling() throws Exception {
    var direct = seed();
    var child = put("A/subagents/b", 30);
    assertThat(Files.isSameFile(direct, child)).isFalse();
    scan("live", false, false, "A:44:2", "B:22:1");
    scan("live", false, false, "A:44:2", "B:22:1");
    put("A/subagents/b", 90);
    scan("live", false, false, "A:104:2", "B:22:1");
    scan("clean", true, false, "A:104:2", "B:22:1");
    Files.delete(direct);
    scan("live", false, false, "A:104:2");
    put("B", 20);
    scan("live", false, false, "A:104:2", "B:22:1");
    scan("live", false, false, "A:104:2", "B:22:1");
  }

  @Test
  void twoParentsCanKeepDistinctChildrenUntilTheyCompeteForAMissingBody() throws Exception {
    var direct = seed();
    put("C", 30);
    Files.writeString(
        root.resolve("history.jsonl"),
        """
        {"sessionId":"C","project":"example","display":"c","timestamp":1002}
        """,
        java.nio.file.StandardOpenOption.APPEND);
    put("A/subagents/B", 40);
    var other = put("C/subagents/b", 50);
    scan("live", false, false, "A:54:2", "B:22:1", "C:84:2");
    scan("clean", true, false, "A:54:2", "B:22:1", "C:84:2");
    Files.delete(direct);
    scan("live", false, true, "A:54:2", "B:22:1", "C:84:2");
    Files.delete(other);
    scan("live", false, false, "A:54:2", "C:32:1");
    scan("rebuild", true, false, "A:54:2", "C:32:1");
  }

  @Test
  void withdrawnHistoryCannotReassignAStillPresentIndependentBody() throws Exception {
    var direct = seed();
    var history = root.resolve("history.jsonl");
    var original = Files.readString(history);
    Files.writeString(history, Files.readAllLines(history).getFirst() + "\n");
    put("A/subagents/b", 90);
    scan("live", false, false, "A:104:2", "B:22:1");
    Files.delete(direct);
    scan("live", false, false, "A:104:2");
    Files.writeString(history, original);
    scan("live", false, false, "A:104:2");
    scan("rebuild", true, false, "A:104:2");
  }

  @Test
  void differentSpellingsOfTheSameSubagentDirectoryKeepOneOwner() throws Exception {
    var direct = seed();
    var actual =
        Files.move(
            direct,
            Files.createDirectories(direct.resolveSibling("a/SUBAGENTS")).resolve("b.jsonl"));
    assertThat(Files.isSameFile(actual, direct.resolveSibling("A/subagents/B.jsonl"))).isTrue();
    scan("live", false, false, "A:34:2");
    scan("clean", true, false, "A:34:2");
    put("a/SUBAGENTS/b", 90);
    scan("live", false, false, "A:104:2");
  }

  @Test
  void linkedSpellingOfOneBodyIsNotAnIndependentSecondCall() throws Exception {
    var direct = seed();
    var link =
        Files.createLink(
            Files.createDirectories(direct.resolveSibling("A/subagents")).resolve("b.jsonl"),
            direct);
    scan("live", false, false, "A:34:2");
    scan("clean", true, false, "A:34:2");
    Files.delete(link);
    put("A/subagents/b", 90);
    scan("live", false, false, "A:104:2", "B:22:1");
    scan("rebuild", true, false, "A:104:2", "B:22:1");
  }
}
