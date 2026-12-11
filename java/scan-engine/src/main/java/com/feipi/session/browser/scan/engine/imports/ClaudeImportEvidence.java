package com.feipi.session.browser.scan.engine.imports;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.feipi.session.browser.domain.enums.CallScope;
import com.feipi.session.browser.domain.normalized.NormalizedAgent;
import com.feipi.session.browser.domain.normalized.NormalizedCall;
import com.feipi.session.browser.index.api.imports.ImportLimits;
import com.feipi.session.browser.index.api.imports.SessionImportException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 在独立导入时验证一次性绑定；不保留原始流、绑定摘要或标识。 */
final class ClaudeImportEvidence {
  private static final String VERSION = "2.1.287";
  private static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;
  private static final int MAX_ENTRIES = 128;
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,256}");
  private static final Pattern NONCE = Pattern.compile("[0-9a-f]{32}");
  private static final Pattern BINDING = Pattern.compile("[0-9a-f]{64}");
  private static final Set<String> ROOT = Set.of("schemaVersion", "cliVersion", "nonce", "calls");
  private static final Set<String> FIELDS =
      Set.of(
          "binding",
          "stopReason",
          "output",
          "reasoning",
          "startLine",
          "assistantLine",
          "terminalLine",
          "stopLine");
  private static final Set<String> STOP_REASONS =
      Set.of(
          "end_turn",
          "tool_use",
          "max_tokens",
          "stop_sequence",
          "pause_turn",
          "refusal",
          "model_context_window_exceeded");

  private final String nonce;
  private final Map<String, Entry> entries;
  private final Map<String, String> requestsByMessage = new HashMap<>();
  private final Map<String, String> messagesByRequest = new HashMap<>();
  private final Set<String> conflicts = new HashSet<>();
  private final Map<Integer, String> identityByEvent = new HashMap<>();
  private final Set<String> verifiedTerminals = new HashSet<>();

  private ClaudeImportEvidence(String nonce, Map<String, Entry> entries) {
    this.nonce = nonce;
    this.entries = entries;
  }

  static ClaudeImportEvidence read(String body, NormalizedAgent agent, ImportLimits limits)
      throws IOException {
    if (body == null) return null;
    if (agent != NormalizedAgent.CLAUDE_CODE
        || body.getBytes(StandardCharsets.UTF_8).length > ImportLimits.CLAUDE_EVIDENCE_BYTES) {
      throw invalid();
    }
    try (JsonParser parser = JSON.createParser(body)) {
      parser.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
      JsonNode root = JSON.readTree(parser);
      if (root == null
          || !hasFields(root, ROOT)
          || parser.nextToken() != null
          || number(root.path("schemaVersion")) != 1
          || !VERSION.equals(text(root.path("cliVersion")))) throw invalid();
      String nonce = text(root.path("nonce"));
      JsonNode calls = root.path("calls");
      if (!NONCE.matcher(nonce).matches() || !calls.isArray() || calls.size() > MAX_ENTRIES)
        throw invalid();
      var entries = new HashMap<String, Entry>();
      for (JsonNode call : calls) {
        String key = text(call.path("binding"));
        if (!hasFields(call, FIELDS)
            || !BINDING.matcher(key).matches()
            || entries.putIfAbsent(key, entry(call, limits.maxRecords())) != null) throw invalid();
      }
      return new ClaudeImportEvidence(nonce, entries);
    } catch (SessionImportException e) {
      throw e;
    } catch (IOException e) {
      throw invalid(e);
    }
  }

  private static boolean hasFields(JsonNode node, Set<String> fields) {
    return node.isObject() && node.size() == fields.size() && fields.stream().allMatch(node::has);
  }

  private static Entry entry(JsonNode call, int maxRows) throws IOException {
    String reason = text(call.path("stopReason"));
    long output = number(call.path("output"));
    long thinking = number(call.path("reasoning"));
    long start = number(call.path("startLine"));
    long assistant = number(call.path("assistantLine"));
    long terminal = number(call.path("terminalLine"));
    long stop = number(call.path("stopLine"));
    if (!STOP_REASONS.contains(reason)
        || thinking < 0
        || thinking > output
        || start < 1
        || assistant <= start
        || terminal <= start
        || assistant == terminal
        || stop <= Math.max(assistant, terminal)
        || stop > maxRows) throw invalid();
    return new Entry(reason, output, thinking, start, assistant, terminal, stop);
  }

  void observe(JsonNode row, int eventIndex) {
    if (entries.isEmpty() || !"assistant".equals(text(row.path("type"))) || !isMain(row)) return;
    JsonNode message = row.path("message");
    String session = text(row.path("sessionId"));
    String request = text(row.path("requestId"));
    String id = text(message.path("id"));
    if (!ID.matcher(session).matches()
        || !ID.matcher(request).matches()
        || !ID.matcher(id).matches()) return;

    String binding = digest(session, request, id);
    register(requestsByMessage, id, binding);
    register(messagesByRequest, request, binding);
    Entry entry = entries.get(binding);
    if (entry == null) return;
    identityByEvent.put(eventIndex, binding);
    String reason = text(message.path("stop_reason"));
    if (message.path("stop_reason").isMissingNode() || message.path("stop_reason").isNull()) return;
    if (entry.reason.equals(reason)
        && entry.output == number(message.path("usage").path("output_tokens"))) {
      verifiedTerminals.add(binding);
    } else {
      conflicts.add(binding);
    }
  }

  private static boolean isMain(JsonNode row) {
    return !row.path("isSidechain").asBoolean()
        && !row.path("isCompactSummary").asBoolean()
        && !row.path("isMeta").asBoolean()
        && !row.hasNonNull("agentId")
        && !row.hasNonNull("parent_tool_use_id")
        && !row.hasNonNull("parentToolUseId");
  }

  private void register(Map<String, String> seen, String id, String binding) {
    String previous = seen.putIfAbsent(id, binding);
    if (previous == null || previous.equals(binding)) return;
    conflicts.add(previous);
    conflicts.add(binding);
  }

  private String digest(String session, String request, String message) {
    // 组成项限 ASCII 原生标识，与浏览器的 JSON 数组编码逐字节一致。
    String input =
        "[\"%s\",\"%s\",\"main\",\"%s\",\"%s\"]".formatted(nonce, session, request, message);
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  List<NormalizedCall> bind(List<NormalizedCall> calls) {
    var bindingByCall = new HashMap<Integer, String>();
    var claimed = new HashSet<String>();
    for (var call : calls) {
      if (call.scope() != CallScope.MAIN || call.subagentId().isPresent()) continue;
      var bindings = new HashSet<String>();
      for (var unit : call.sourceUnits()) {
        if ("assistant".equals(unit.get("type"))
            && unit.get("source_event_index") instanceof Number event) {
          var binding = identityByEvent.get(event.intValue());
          if (binding != null) bindings.add(binding);
        }
      }
      if (bindings.size() != 1) {
        conflicts.addAll(bindings);
        continue;
      }
      String binding = bindings.iterator().next();
      if (!claimed.add(binding)) conflicts.add(binding);
      bindingByCall.put(call.callIndex(), binding);
    }
    var result = new ArrayList<NormalizedCall>(calls.size());
    for (var call : calls) {
      String binding = bindingByCall.get(call.callIndex());
      Entry entry = entries.get(binding);
      result.add(
          entry != null
                  && verifiedTerminals.contains(binding)
                  && !conflicts.contains(binding)
                  && entry.output == call.usage().output()
                  && "provider_reported".equals(call.usageSource().get("outputTokenPrecision"))
              ? project(call, entry)
              : call);
    }
    return List.copyOf(result);
  }

  private static NormalizedCall project(NormalizedCall call, Entry entry) {
    var source = new LinkedHashMap<>(call.usageSource());
    source.put("claudeReasoningOutputTokens", Long.toString(entry.thinking));
    source.put(
        "claudeTerminalUsage",
        Map.of(
            "precision", "provider_reported",
            "cliVersion", VERSION,
            "field", "event.usage.output_tokens_details.thinking_tokens",
            "startLine", entry.start,
            "assistantLine", entry.assistant,
            "terminalLine", entry.terminal,
            "stopLine", entry.stop));
    return new NormalizedCall(
        call.callId(),
        call.callIndex(),
        call.callKey(),
        call.scope(),
        call.parentCallId(),
        call.parentToolCallId(),
        call.turnId(),
        call.model(),
        call.timestamp(),
        call.usage(),
        call.request(),
        call.response(),
        call.sourceUnitRefRanges(),
        call.sourceUnits(),
        call.attributionCandidates(),
        source,
        call.subagentId(),
        call.parentToolName());
  }

  private static String text(JsonNode node) {
    return node.isTextual() ? node.textValue() : "";
  }

  private static long number(JsonNode node) {
    if (!node.isIntegralNumber() || !node.canConvertToLong()) return -1;
    long value = node.longValue();
    return value >= 0 && value <= MAX_SAFE_INTEGER ? value : -1;
  }

  private static SessionImportException invalid(IOException cause) {
    // 保留堆栈，解析器异常消息可能含不应回传的原始值。
    var failure = invalid();
    failure.setStackTrace(cause.getStackTrace());
    return failure;
  }

  private static SessionImportException invalid() {
    return new SessionImportException("invalid_claude_evidence", "Claude 流式证据无效或超限。可移除附加证据，仅导入转录。");
  }

  /**
   * 已校验的终态子项。
   *
   * @param reason 终止原因
   * @param output 输出分母
   * @param thinking 实报推理量
   * @param start 开始行号
   * @param assistant 身份镜像行号
   * @param terminal 终态用量行号
   * @param stop 停止行号
   */
  private record Entry(
      String reason,
      long output,
      long thinking,
      long start,
      long assistant,
      long terminal,
      long stop) {}
}
