package com.feipi.session.browser.source.codex;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.feipi.session.browser.domain.source.SourceReadingEvidence;
import com.feipi.session.browser.domain.source.SourceRecord;
import com.feipi.session.browser.source.common.JsonlReader;
import com.feipi.session.browser.source.common.JsonlReaderConfig;
import com.feipi.session.browser.source.spi.Candidate;
import com.feipi.session.browser.source.spi.SourceResult;
import java.io.File;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CodexEventProjectionTest {
  @TempDir Path directory;

  @Test
  void defaultReaderPreservesRawImagesAndProjectionKeepsTextIdentityAndUnknownFields()
      throws Exception {
    String content =
        """
        {"type":"response_item","timestamp":"2026-11-05T10:00:00Z","payload":{"type":"custom_tool_call_output","call_id":"tool","output":[{"type":"input_image","image_url":"data:image/png;base64,AAAA"},{"type":"input_text","text":"valid tool text"},{"type":"future_wrapper","nested":{"type":"input_image","image_url":"must stay"}}],"unknown":{"text":"future content","data":"must stay"}}}
        {"type":"response_item","payload":{"type":"reasoning","encrypted_content":"opaque","summary":[{"type":"text","text":"visible summary"}],"unknown":"must stay"}}
        {"type":"event_msg","payload":{"type":"item_completed","turn_id":"turn","item":{"snapshot":"large"},"unknown":"must stay"}}
        {"type":"compacted","payload":{"message":"visible compacted summary","replacement_history":[{"role":"user","content":"historical snapshot"}],"unknown":"must stay"}}
        {"type":"future_event","payload":{"type":"future_image","image_url":"must stay","text":"future body"}}
        """;
    Path file = Files.writeString(directory.resolve("projection.jsonl"), content);
    var raw = new JsonlReader().read(file);
    assertThat(
            raw.events()
                .getFirst()
                .path("payload")
                .path("output")
                .get(0)
                .path("image_url")
                .asText())
        .isEqualTo("data:image/png;base64,AAAA");
    var projected = CodexEventProjection.read(new JsonlReader(), file);
    assertThat(projected.stats()).isEqualTo(raw.stats());
    assertThat(projected.stoppedByLimit()).isEqualTo(raw.stoppedByLimit());
    var mapper = new ObjectMapper();
    var expected = mapper.readTree("[" + content.strip().replace("}\n{", "},{") + "]");
    ((com.fasterxml.jackson.databind.node.ObjectNode)
            expected.get(0).path("payload").path("output").get(0))
        .remove("image_url");
    ((com.fasterxml.jackson.databind.node.ObjectNode) expected.get(1).path("payload"))
        .remove("encrypted_content");
    ((com.fasterxml.jackson.databind.node.ObjectNode) expected.get(2).path("payload"))
        .remove("item");
    var compacted =
        (com.fasterxml.jackson.databind.node.ObjectNode) expected.get(3).path("payload");
    compacted.remove("replacement_history");
    compacted.put(CodexEventProjection.PROJECTED_HISTORY_FIELD, true);
    assertThat(mapper.<com.fasterxml.jackson.databind.JsonNode>valueToTree(projected.events()))
        .isEqualTo(expected);
    assertThat(Files.readString(file)).isEqualTo(content);
    assertThat(projected.diagnostics())
        .anySatisfy(
            diagnostic ->
                assertThat(diagnostic.code()).isEqualTo("CODEX_NON_TEXT_PAYLOAD_PROJECTED"));
  }

  @Test
  void confirmedImageCanProjectBeforeCapWhileDefaultReaderStillRejectsRaw() throws Exception {
    Path file =
        Files.writeString(
            directory.resolve("overflow.jsonl"),
            "{\"type\":\"response_item\",\"payload\":{\"type\":\"message\",\"content\":[{\"type\":\"input_image\",\"image_url\":\""
                + "A".repeat(300)
                + "\"}]}}\n");
    var reader = new JsonlReader(new JsonlReaderConfig(100, 200, 40));
    var raw = reader.read(file);
    var projected = CodexEventProjection.read(reader, file);
    assertThat(raw.events()).isEmpty();
    assertThat(raw.diagnostics())
        .anyMatch(diagnostic -> diagnostic.code().contains("BUFFER_OVERFLOW"));
    assertThat(projected.events()).hasSize(1);
    assertThat(projected.diagnostics())
        .noneMatch(diagnostic -> diagnostic.code().contains("BUFFER_OVERFLOW"));
  }

  @Test
  void largeCompactionRetainsOnlyPresenceAndNeverTrustsAnInjectedProjectionMarker()
      throws Exception {
    String marker = CodexEventProjection.PROJECTED_HISTORY_FIELD;
    String measurement = CodexEventProjection.PROJECTED_HISTORY_MEASUREMENTS;
    Path file =
        Files.writeString(
            directory.resolve("compaction.jsonl"),
            "{\"type\":\"compacted\",\"payload\":{\"replacement_history\":[\""
                + "x".repeat(4096)
                + "\"]}}\n"
                + "{\"type\":\"compacted\",\"payload\":{\""
                + marker
                + "\":true,\""
                + measurement
                + "\":{\"compaction_user\":\"1:8:2\"}}}\n");
    var projected =
        CodexEventProjection.read(new JsonlReader(new JsonlReaderConfig(100, 200, 40)), file);
    assertThat(projected.events()).hasSize(2);
    var actual = projected.events().getFirst().path("payload");
    assertThat(actual.path(marker).booleanValue()).isTrue();
    assertThat(actual.has("replacement_history")).isFalse();
    assertThat(projected.events().getLast().path("payload").has(marker)).isFalse();
    assertThat(projected.events().getLast().path("payload").has(measurement)).isFalse();
  }

  @Test
  void recordedReplacementHistoryEmitsTextCategoryMeasurementsWithoutNewUsage() throws Exception {
    String content =
        """
        {"ordinal":0,"type":"session_meta","payload":{"id":"synthetic","base_instructions":{"text":"abcdefgh"},"instructions":"ijklmnop","dynamic_tools":[{"name":"registered"}]}}
        {"ordinal":1,"type":"response_item","payload":{"type":"message","role":"user","content":"synthetic prior question"}}
        {"ordinal":2,"type":"token_usage_record","payload":{"response_id":"before","usage":{"input_tokens":10,"output_tokens":2}}}
        {"ordinal":3,"type":"compacted","payload":{"replacement_history":[{"type":"message","role":"developer","content":[{"type":"input_text","text":"abcdefgh"},{"type":"input_text","text":"qrstuvwx"}]},{"type":"message","role":"system","content":"ijklmnop"},{"type":"message","role":"user","content":[{"type":"input_text","text":"synthetic compacted summary"}]},{"type":"message","role":"assistant","content":[{"type":"output_text","text":"12345678"}]},{"type":"reasoning","summary":[{"type":"text","text":"synthetic reasoning excluded"}],"encrypted_content":"synthetic opaque excluded"},{"type":"function_call","call_id":"tool-historical","arguments":"12345678"},{"type":"function_call_output","call_id":"tool-historical","output":[{"type":"input_text","text":"abcd"},{"type":"input_image","text":"not a textual result"}]},{"type":"function_call_output","id":"snapshot-item","name":"Read","output":"efghijkl"},{"type":"function_call_output","id":"snapshot-item","name":"Read","output":"repeated item excluded"},{"type":"function_call_output","id":"incomplete-item","output":"unnamed entry excluded"},{"type":"function_call_output","output":"orphan excluded"},{"type":"additional_tools","tools":[{"name":"registered"}]},{"type":"future_type","content":"future excluded"}],"message":"not counted again"}}
        {"ordinal":4,"type":"response_item","payload":{"type":"message","role":"user","content":"synthetic following question"}}
        {"ordinal":5,"type":"token_usage_record","payload":{"response_id":"after","usage":{"input_tokens":20,"output_tokens":3}}}
        """;
    Path file = Files.writeString(directory.resolve("snapshot.jsonl"), content);
    var projection = CodexEventProjection.read(new JsonlReader(), file);
    var snapshot = projection.events().get(3).path("payload");
    assertThat(snapshot.has("replacement_history")).isFalse();
    assertThat(snapshot.toString())
        .doesNotContain(
            "qrstuvwx", "synthetic reasoning excluded", "not a textual result", "efghijkl");
    assertThat(
            projection
                .events()
                .get(2)
                .path("payload")
                .has(CodexEventProjection.PROJECTED_HISTORY_MEASUREMENTS))
        .isFalse();
    var adapter = new CodexSourceAdapter();
    try (var result =
        (SourceResult.Success)
            adapter.parse(
                new Candidate(adapter.fingerprint(file), "codex:synthetic", "", Map.of()), null)) {
      var records = result.records();
      assertThat(records.stream().mapToLong(record -> record.usage().total()).sum()).isEqualTo(35);
      assertThat(records)
          .filteredOn(record -> record.eventIndex() == 3)
          .singleElement()
          .satisfies(
              record ->
                  assertThat(record.readingEvidence())
                      .containsExactly(
                          new SourceReadingEvidence("boundary", "replacement_history_measured"),
                          new SourceReadingEvidence("compaction_instructions", "1:8:2"),
                          new SourceReadingEvidence("compaction_user", "1:27:7"),
                          new SourceReadingEvidence("compaction_assistant", "1:8:2"),
                          new SourceReadingEvidence("compaction_tool_input", "1:8:2"),
                          new SourceReadingEvidence("compaction_tool_result", "2:12:3"),
                          new SourceReadingEvidence(
                              "compaction_excerpt_user", "synthetic compacted summary"),
                          new SourceReadingEvidence("compaction_excerpt_assistant", "12345678")));
      assertThat(records)
          .filteredOn(record -> record.eventIndex() != 3)
          .flatExtracting(SourceRecord::readingEvidence)
          .noneMatch(evidence -> evidence.kind().startsWith("compaction_"));
    }
    assertThat(Files.readString(file)).isEqualTo(content);
  }

  @Test
  void replacementProjectionCapsExcerptsAndWithholdsInjectedUserText() throws Exception {
    var mapper = new ObjectMapper();
    var event =
        mapper.readTree(
            """
        {"type":"compacted","payload":{"replacement_history":[
        {"type":"message","role":"user","content":"PRIVATE PROJECT RULE",
        "internal_chat_message_metadata_passthrough":{"content_item_kinds":["agents_md.instructions"]}},
        {"type":"message","role":"user","content":"FUTURE CONTEXT LABEL",
        "internal_chat_message_metadata_passthrough":{"content_item_kinds":["future_kind"]}},
        {"type":"message","role":"user","content":[{"type":"input_text","text":"Known user message"}],
        "internal_chat_message_metadata_passthrough":{"content_item_kinds":["user.text"]}}]}}
        """);
    var items =
        (com.fasterxml.jackson.databind.node.ArrayNode)
            event.path("payload").path("replacement_history");
    items
        .addObject()
        .put("type", "message")
        .put("role", "assistant")
        .put("content", "oversized".repeat(600));
    for (int i = 0; i < 10; i++) {
      items
          .addObject()
          .put("type", "message")
          .put("role", "assistant")
          .put("content", "synthetic " + i);
    }
    var payload = new CodexEventProjection().apply(event).path("payload");
    var excerpts = payload.path(CodexEventProjection.PROJECTED_HISTORY_EXCERPTS);
    assertThat(excerpts).hasSize(8);
    assertThat(excerpts.path(0).path("text").asText()).isEqualTo("Known user message");
    assertThat(excerpts.path(7).path("text").asText()).isEqualTo("synthetic 6");
    assertThat(payload.toString())
        .doesNotContain("PRIVATE PROJECT RULE", "FUTURE CONTEXT LABEL", "oversized");
  }

  @Test
  void manyLargeImagePayloadsKeepQuestionToolTextUsageAndLocatorsWithinBoundedHeap()
      throws Exception {
    Path root = Files.createDirectories(directory.resolve("codex"));
    Files.writeString(root.resolve("session_index.jsonl"), "{\"id\":\"bounded\"}\n");
    Path rollout =
        Files.createDirectories(root.resolve("sessions")).resolve("rollout-bounded.jsonl");
    String image = "A".repeat(1024 * 1024);
    try (var writer = Files.newBufferedWriter(rollout)) {
      writer.write("{\"type\":\"session_meta\",\"payload\":{\"id\":\"bounded\"}}\n");
      writer.write(
          "{\"type\":\"response_item\",\"payload\":{\"type\":\"message\",\"role\":\"user\",\"content\":\"bounded"
              + " prompt\"}}\n");
      for (int index = 0; index < 72; index++) {
        writer.write(
            "{\"type\":\"response_item\",\"payload\":{\"type\":\"custom_tool_call\",\"call_id\":\"tool-"
                + index
                + "\",\"name\":\"synthetic\",\"input\":\"keep input\"}}\n");
        writer.write(
            "{\"type\":\"response_item\",\"payload\":{\"type\":\"custom_tool_call_output\",\"call_id\":\"tool-"
                + index
                + "\",\"output\":[{\"type\":\"input_image\",\"image_url\":\"data:image/png;base64,"
                + image
                + "\"},{\"type\":\"input_text\",\"text\":\"tool text "
                + index
                + "\"}]}}\n");
      }
      writer.write(
          "{\"type\":\"response_item\",\"payload\":{\"type\":\"message\",\"role\":\"assistant\",\"content\":\"bounded"
              + " answer\"}}\n");
      writer.write(
          "{\"type\":\"token_usage_record\",\"payload\":{\"response_id\":\"bounded-response\",\"usage\":{\"input_tokens\":10,\"output_tokens\":3}}}\n");
    }
    var classpath = new LinkedHashSet<String>();
    for (ClassLoader loader = getClass().getClassLoader();
        loader != null;
        loader = loader.getParent()) {
      if (loader instanceof URLClassLoader urls) {
        for (var url : urls.getURLs()) {
          if ("file".equals(url.getProtocol())) classpath.add(Path.of(url.toURI()).toString());
        }
      }
    }
    classpath.addAll(
        Arrays.asList(System.getProperty("java.class.path").split(File.pathSeparator)));
    Path log = directory.resolve("bounded-heap.log");
    var process =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:+UseSerialGC",
                "-Xms16m",
                "-Xmx64m",
                "-cp",
                String.join(File.pathSeparator, classpath),
                HeapProbe.class.getName(),
                root.toString())
            .redirectErrorStream(true)
            .redirectOutput(log.toFile())
            .start();
    boolean finished = process.waitFor(90, TimeUnit.SECONDS);
    if (!finished) process.destroyForcibly();
    assertThat(finished).as("bounded heap probe completion").isTrue();
    assertThat(process.exitValue()).as(Files.readString(log)).isZero();
  }

  public static final class HeapProbe {
    public static void main(String[] args) throws Exception {
      var adapter = new CodexSourceAdapter();
      var candidates = adapter.discover(Path.of(args[0])).orderedItems();
      if (candidates.size() != 1) throw new AssertionError("candidate count");
      var candidate = candidates.getFirst();
      var before = adapter.fingerprint(Path.of(candidate.fingerprint().locator()));
      var parsed = (SourceResult.Success) adapter.parse(candidate, null);
      String bodies =
          parsed.records().stream()
              .map(record -> record.content())
              .collect(Collectors.joining("\n"));
      if (!bodies.contains("bounded prompt")
          || !bodies.contains("bounded answer")
          || !bodies.contains("tool text 0")
          || !bodies.contains("tool text 71")) throw new AssertionError("text lost");
      if (parsed.records().stream().mapToLong(record -> record.usage().total()).sum() != 13)
        throw new AssertionError("usage changed");
      if (parsed.candidateCount() != 148 || parsed.records().size() != 148)
        throw new AssertionError("physical count changed");
      for (var record : parsed.records()) {
        if (!record
            .locator()
            .equals(candidate.fingerprint().locator() + "#event[" + record.eventIndex() + "]"))
          throw new AssertionError("locator changed");
      }
      if (!before.equals(adapter.fingerprint(Path.of(candidate.fingerprint().locator()))))
        throw new AssertionError("source modified");
    }
  }
}
