package com.feipi.session.browser.web.api;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.feipi.session.browser.web.api.ApiResponses.WireTraceExcerpt;
import io.airlift.compress.MalformedInputException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;

/** 从显式启用的本地 Codex 诊断包提取指定调用的证据。 */
final class CodexWireTrace {
  private static final int SCHEMA = 3;
  private static final int MAX_BUNDLES = 128;
  private static final int MAX_MANIFEST = 16 * 1024;
  private static final int MAX_STATE = 12 * 1024 * 1024;
  private static final Semaphore READS = new Semaphore(1);
  private static final Pattern THREAD_ID = Pattern.compile("[a-zA-Z0-9_-]{1,128}");
  private static final Pattern RESPONSE_ID = Pattern.compile("resp_[a-zA-Z0-9_-]{1,256}");
  static final ObjectMapper JSON =
      new ObjectMapper(
              JsonFactory.builder()
                  .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                  .streamReadConstraints(
                      StreamReadConstraints.builder()
                          .maxNestingDepth(96)
                          .maxStringLength(MAX_STATE)
                          .build())
                  .build())
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

  private CodexWireTrace() {}

  static Optional<Evidence> read(Path root, String threadId, String responseId) {
    if (root == null
        || threadId == null
        || responseId == null
        || !THREAD_ID.matcher(threadId).matches()
        || !RESPONSE_ID.matcher(responseId).matches()
        || !READS.tryAcquire()) return Optional.empty();
    try {
      Path dir = root.toAbsolutePath().normalize();
      if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) return Optional.empty();
      var match = select(dir.toRealPath(), threadId, responseId);
      return match == null ? Optional.empty() : evidence(match, responseId);
    } catch (IOException
        | SecurityException
        | IllegalArgumentException
        | MalformedInputException ignored) {
      return Optional.empty();
    } finally {
      READS.release();
    }
  }

  private static Match select(Path root, String threadId, String responseId) throws IOException {
    if (Files.exists(root.resolve("manifest.json"), NOFOLLOW_LINKS)) {
      return match(root, threadId, responseId, new StateBudget());
    }
    try (var entries = Files.newDirectoryStream(root)) {
      Match result = null;
      int count = 0;
      var budget = new StateBudget();
      for (Path dir : entries) {
        if (++count > MAX_BUNDLES) return null;
        if (!isDirectory(dir)) continue;
        var candidate = match(dir, threadId, responseId, budget);
        if (candidate == null) continue;
        if (result != null) return null;
        result = candidate;
      }
      return result;
    }
  }

  private static Match match(Path dir, String threadId, String responseId, StateBudget budget)
      throws IOException {
    JsonNode manifest = readJson(dir.resolve("manifest.json"), MAX_MANIFEST);
    if (!schema(manifest)
        || !"payloads".equals(field(manifest, "payloads_dir"))
        || !"trace.jsonl".equals(field(manifest, "raw_event_log"))) return null;
    Path path = dir.resolve("state.json");
    int size = fileSize(path, MAX_STATE);
    if (size < 0) return null;
    budget.consume(size);
    JsonNode state = readJson(path, size);
    if (!schema(state)
        || !closed(state)
        || !sameIdentity(manifest, state)
        || !state.path("threads").path(threadId).isObject()) return null;
    JsonNode calls = state.path("inference_calls");
    if (!calls.isObject()) return null;
    JsonNode found = null;
    for (var call : calls) {
      if (!threadId.equals(field(call, "thread_id"))
          || !responseId.equals(field(call, "response_id"))) continue;
      if (found != null || !"completed".equals(field(call.path("execution"), "status")))
        throw new IOException("Unverified trace invocation");
      found = call;
    }
    if (found == null) return null;
    String request = field(found, "raw_request_payload_id");
    if (!request.isEmpty()) {
      int references = 0;
      for (var call : calls)
        if (request.equals(field(call, "raw_request_payload_id"))) references++;
      if (references != 1) throw new IOException("Unverified trace reference");
    }
    return new Match(dir, state.path("raw_payloads"), found);
  }

  private static Optional<Evidence> evidence(Match match, String responseId) throws IOException {
    var payloads = new CodexWireTracePayloads(match.dir(), match.payloads());
    JsonNode wire =
        payloads.read(field(match.call(), "raw_request_payload_id"), "inference_request");
    JsonNode response =
        payloads.read(field(match.call(), "raw_response_payload_id"), "inference_response");
    if (!responseId.equals(field(response, "response_id"))
        || field(wire, "model").isEmpty()
        || !field(wire, "model").equals(field(match.call(), "model"))
        || (!wire.path("input").isArray() && !wire.path("input").isTextual())) {
      return Optional.empty();
    }
    JsonNode prepared = payloads.readPrepared(field(match.call(), "prepared_prompt_payload_id"));
    boolean continuation = !field(wire, "previous_response_id").isEmpty();
    return Optional.of(
        new Evidence(
            CodexWireTraceCategories.summarize(wire, false),
            CodexWireTraceCategories.summarize(prepared, true),
            continuation,
            CodexWireTraceExcerpts.read(wire, false),
            CodexWireTraceExcerpts.read(prepared, false),
            CodexWireTraceExcerpts.read(response, true)));
  }

  private static boolean schema(JsonNode node) {
    var schema = node.path("schema_version");
    return schema.isIntegralNumber() && schema.canConvertToInt() && schema.intValue() == SCHEMA;
  }

  private static boolean closed(JsonNode state) {
    String recording = field(state, "recording_status");
    return "completed".equals(field(state, "status"))
        && state.path("ended_at_unix_ms").isIntegralNumber()
        && ("complete".equals(recording) || "closed_with_partial_payloads".equals(recording));
  }

  private static boolean sameIdentity(JsonNode manifest, JsonNode state) {
    for (String key : List.of("trace_id", "rollout_id", "root_thread_id")) {
      if (field(manifest, key).isEmpty() || !field(manifest, key).equals(field(state, key)))
        return false;
    }
    return true;
  }

  private static boolean isDirectory(Path path) throws IOException {
    return Files.isDirectory(path, NOFOLLOW_LINKS) && path.equals(path.toRealPath());
  }

  static int fileSize(Path path, int maximum) throws IOException {
    if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || !path.equals(path.toRealPath())) return -1;
    long size = Files.size(path);
    return size > 0 && size <= maximum ? (int) size : -1;
  }

  static InputStream open(Path path) throws IOException {
    return Channels.newInputStream(
        Files.newByteChannel(path, StandardOpenOption.READ, NOFOLLOW_LINKS));
  }

  private static JsonNode readJson(Path path, int maximum) throws IOException {
    if (fileSize(path, maximum) >= 0) {
      try (var in = open(path)) {
        byte[] bytes = in.readNBytes(maximum + 1);
        if (bytes.length <= maximum) {
          JsonNode node = JSON.readTree(bytes);
          if (node != null && node.isObject()) return node;
        }
      }
    }
    return JSON.missingNode();
  }

  static String field(JsonNode node, String name) {
    return node.path(name).textValue() == null ? "" : node.path(name).textValue();
  }

  /** 跨候选状态文件的累计读取上限。 */
  private static final class StateBudget {
    private int remaining = MAX_STATE * 2;

    void consume(int size) throws IOException {
      remaining -= size;
      if (remaining < 0) throw new IOException("Trace state limit exceeded");
    }
  }

  /**
   * 通过清单与状态身份核对的候选。
   *
   * @param dir 本地诊断包目录
   * @param payloads 按载荷标识索引的引用
   * @param call 与请求对应的推理记录
   */
  private record Match(Path dir, JsonNode payloads, JsonNode call) {}

  /**
   * 同一次已验证调用的独立观察来源。
   *
   * @param wire 传输请求的分类摘要
   * @param prepared 客户端准备阶段的独立分类摘要
   * @param continuation 传输是否引用上一次响应
   * @param requestExcerpts 实际发送请求中的脱敏片段
   * @param preparedExcerpts 客户端准备阶段的脱敏片段
   * @param responseExcerpts 从传输响应组装的脱敏片段
   */
  record Evidence(
      List<Category> wire,
      List<Category> prepared,
      boolean continuation,
      List<WireTraceExcerpt> requestExcerpts,
      List<WireTraceExcerpt> preparedExcerpts,
      List<WireTraceExcerpt> responseExcerpts) {}

  /**
   * 不含正文的分类计数。
   *
   * @param kind 展示用的固定类别
   * @param count 此类别中已观察到的项目数
   * @param characters 可计数文本的 Unicode 字符数
   * @param estimatedTokens 仅由可读文本估算的数量，零不代表服务商实测
   */
  record Category(String kind, int count, long characters, long estimatedTokens) {}
}
