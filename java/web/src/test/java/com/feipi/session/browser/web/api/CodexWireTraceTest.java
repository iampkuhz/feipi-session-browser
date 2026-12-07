package com.feipi.session.browser.web.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.airlift.compress.zstd.ZstdOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CodexWireTraceTest {
  private static final String THREAD = "synthetic-thread";
  private static final String RESPONSE = "resp_synthetic";
  private static final String WIRE =
      """
      {"model":"synthetic-model","previous_response_id":"resp_synthetic_prior",
      "tools":[{"name":"fake","headers":{"Authorization":"ignored-header"}}],
      "input":[{"type":"message","role":"developer","content":"rules"},
      {"type":"message","role":"user","content":[{"type":"input_text","text":"ab😀"},{"type":"input_image","image_url":"ignored-image"}]},
      {"type":"function_call_output","output":"result"},{"type":"reasoning","encrypted_content":"ignored-opaque"}]}
      """;
  private static final String PREPARED =
      """
      {"input":[{"type":"message","role":"user","content":[{"type":"input_text","text":"work"}],
      "internal_chat_message_metadata_passthrough":{"content_item_kinds":["environments.environment_context"]}},
      """;
  private static final String PREPARED_PART =
      """
      {"type":"message","role":"assistant","content":[{"type":"output_text","text":"older"}]}
      """;
  private static final String PREPARED_END =
      """
      ],"base_instructions":{"text":"base only"}}
      """;

  @TempDir Path temp;

  @Test
  void verifiesTransportAndPreparedPromptWithoutTreatingOpaqueDataAsText() throws IOException {
    Path bundle = Files.createDirectory(temp.resolve("bundle"));
    create(bundle);
    var evidence = CodexWireTrace.read(temp, THREAD, RESPONSE).orElseThrow();

    assertThat(evidence.continuation()).isTrue();
    assertThat(evidence.wire())
        .containsExactly(
            new CodexWireTrace.Category("instructions", 1, 5, 1),
            new CodexWireTrace.Category("user", 1, 3, 1),
            new CodexWireTrace.Category("toolDefinition", 1, 4, 1),
            new CodexWireTrace.Category("toolResult", 1, 6, 2),
            new CodexWireTrace.Category("reasoning", 1, 0, 0),
            new CodexWireTrace.Category("attachment", 1, 0, 0));
    assertThat(evidence.prepared())
        .containsExactly(
            new CodexWireTrace.Category("instructions", 2, 13, 3),
            new CodexWireTrace.Category("assistant", 1, 5, 1));
    assertThat(evidence.toString()).doesNotContain("rules", "ignored-opaque", "older", "resp_");
  }

  @Test
  void keepsWrongScopeDuplicateOrUnclosedEvidenceUnverified() throws IOException {
    Path bundle = Files.createDirectory(temp.resolve("bundle"));
    ObjectNode state = create(bundle);
    assertThat(CodexWireTrace.read(bundle, "another-thread", RESPONSE)).isEmpty();
    assertThat(CodexWireTrace.read(bundle, THREAD, "resp_other")).isEmpty();
    ObjectNode calls = (ObjectNode) state.path("inference_calls");
    calls.set("duplicate", calls.path("call").deepCopy());
    writeState(bundle, state);
    assertThat(CodexWireTrace.read(bundle, THREAD, RESPONSE)).isEmpty();
    calls.remove("duplicate");
    state.put("recording_status", "unclosed");
    writeState(bundle, state);
    assertThat(CodexWireTrace.read(bundle, THREAD, RESPONSE)).isEmpty();
  }

  @Test
  void refusesSameIdentityAcrossMultipleBundles() throws IOException {
    create(Files.createDirectory(temp.resolve("one")));
    create(Files.createDirectory(temp.resolve("two")));
    assertThat(CodexWireTrace.read(temp, THREAD, RESPONSE)).isEmpty();
  }

  @Test
  void rejectsResponseBodyForDifferentIdAndSymlinkShard() throws IOException {
    Path bundle = Files.createDirectory(temp.resolve("bundle"));
    create(bundle);
    Path shard = bundle.resolve("payloads/000001.zst");
    writeShard(shard, "resp_someone_else");
    assertThat(CodexWireTrace.read(bundle, THREAD, RESPONSE)).isEmpty();

    Path outside = temp.resolve("outside.zst");
    Files.move(shard, outside);
    writeShard(outside, RESPONSE);
    Files.createSymbolicLink(shard, outside);
    assertThat(CodexWireTrace.read(bundle, THREAD, RESPONSE)).isEmpty();
  }

  @Test
  void doesNotUseTruncatedPreparedBodyOrMismatchedState() throws IOException {
    Path bundle = Files.createDirectory(temp.resolve("bundle"));
    ObjectNode state = create(bundle);
    var prepared = (ObjectNode) state.path("raw_payloads").path("raw_payload:3");
    prepared.putObject("capture").put("status", "truncated");
    state.put("recording_status", "closed_with_partial_payloads");
    writeState(bundle, state);
    var evidence = CodexWireTrace.read(bundle, THREAD, RESPONSE).orElseThrow();
    assertThat(evidence.wire()).isNotEmpty();
    assertThat(evidence.prepared()).isEmpty();

    state.put("root_thread_id", "unexpected-thread");
    writeState(bundle, state);
    assertThat(CodexWireTrace.read(bundle, THREAD, RESPONSE)).isEmpty();
  }

  @Test
  void onlyCanonicalizesAncestorsOfExplicitRoot() throws IOException {
    Path bundle = Files.createDirectories(temp.resolve("actual/bundle"));
    create(bundle);
    Path alias = Files.createSymbolicLink(temp.resolve("alias"), temp.resolve("actual"));
    assertThat(CodexWireTrace.read(alias.resolve("bundle"), THREAD, RESPONSE)).isPresent();
    Path link = Files.createSymbolicLink(temp.resolve("linked-bundle"), bundle);
    assertThat(CodexWireTrace.read(link, THREAD, RESPONSE)).isEmpty();
    assertThat(CodexWireTrace.read(temp, THREAD, RESPONSE)).isEmpty();
  }

  private static ObjectNode create(Path dir) throws IOException {
    var manifest = CodexWireTrace.JSON.createObjectNode();
    manifest
        .put("schema_version", 3)
        .put("trace_id", "synthetic-trace")
        .put("root_thread_id", THREAD)
        .put("rollout_id", THREAD)
        .put("payloads_dir", "payloads")
        .put("raw_event_log", "trace.jsonl");
    Files.writeString(dir.resolve("manifest.json"), manifest.toString());
    ObjectNode state = manifest.deepCopy();
    state
        .put("recording_status", "complete")
        .put("status", "completed")
        .put("ended_at_unix_ms", 20);
    state.putObject("threads").putObject(THREAD);
    state
        .putObject("inference_calls")
        .putObject("call")
        .put("thread_id", THREAD)
        .put("model", "synthetic-model")
        .put("response_id", RESPONSE)
        .put("raw_request_payload_id", "raw_payload:1")
        .put("raw_response_payload_id", "raw_payload:2")
        .put("prepared_prompt_payload_id", "raw_payload:3")
        .putObject("execution")
        .put("status", "completed");
    var raw = state.putObject("raw_payloads");
    raw.set("raw_payload:1", ref(1, "inference_request"));
    raw.set("raw_payload:2", ref(2, "inference_response"));
    var prepared = ref(3, "prepared_prompt");
    prepared.putArray("parts").add(ref(4, "model_item"));
    raw.set("raw_payload:3", prepared);
    writeState(dir, state);
    Files.createDirectory(dir.resolve("payloads"));
    writeShard(dir.resolve("payloads/000001.zst"), RESPONSE);
    return state;
  }

  private static ObjectNode ref(int id, String kind) {
    var ref = CodexWireTrace.JSON.createObjectNode();
    ref.put("raw_payload_id", "raw_payload:" + id).put("shard", 1);
    ref.putObject("kind").put("type", kind);
    return ref;
  }

  private static void writeState(Path dir, JsonNode state) throws IOException {
    Files.writeString(dir.resolve("state.json"), state.toString());
  }

  private static void writeShard(Path path, String response) throws IOException {
    try (var out = new DataOutputStream(new ZstdOutputStream(Files.newOutputStream(path)))) {
      writeRecord(out, 1, WIRE);
      writeRecord(
          out, 2, CodexWireTrace.JSON.createObjectNode().put("response_id", response).toString());
      writeRecord(
          out, 3, CodexWireTrace.JSON.createArrayNode().add(PREPARED).add(PREPARED_END).toString());
      writeRecord(out, 4, PREPARED_PART);
    }
  }

  private static void writeRecord(DataOutputStream out, int id, String text) throws IOException {
    byte[] name = ("raw_payload:" + id).getBytes(StandardCharsets.UTF_8);
    byte[] body = text.getBytes(StandardCharsets.UTF_8);
    out.writeShort(Short.reverseBytes((short) name.length));
    out.writeLong(Long.reverseBytes(body.length));
    out.write(name);
    out.write(body);
  }
}
