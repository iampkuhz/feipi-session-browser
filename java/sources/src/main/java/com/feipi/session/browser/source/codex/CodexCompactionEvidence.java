package com.feipi.session.browser.source.codex;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** 从受限的替换快照投影分类估算与少量对话证据。 */
final class CodexCompactionEvidence {
  private static final int MAX_EXCERPTS = 8;
  private static final int MAX_EXCERPT_UNITS = 4096;
  private static final Pattern CJK =
      Pattern.compile("[\\u4e00-\\u9fff\\u3040-\\u309f\\u30a0-\\u30ff\\uac00-\\ud7af]");
  private static final Pattern ASCII = Pattern.compile("[ -~]");
  private static final Pattern PUNCT = Pattern.compile("[{}()\\[\\]\"'\\\\;:,.<>+=~`/@#$%^&*|]");
  private static final List<String> TEXT_TYPES = List.of("input_text", "output_text", "text");

  private final JsonNode ownHeader;
  private final EnumMap<Category, Measurement> parts = new EnumMap<>(Category.class);
  private final Set<String> resultItems = new HashSet<>();
  private final ArrayNode excerpts = JsonNodeFactory.instance.arrayNode();

  private CodexCompactionEvidence(JsonNode ownHeader) {
    this.ownHeader = ownHeader;
  }

  static void project(JsonNode snapshot, JsonNode ownHeader, ObjectNode payload) {
    if (!snapshot.isArray()) return;
    var projection = new CodexCompactionEvidence(ownHeader);
    snapshot.forEach(projection::item);
    if (!projection.parts.isEmpty()) {
      var measurements = payload.putObject(CodexEventProjection.PROJECTED_HISTORY_MEASUREMENTS);
      projection.parts.forEach(
          (category, measurement) -> measurements.put(category.key, measurement.encoded()));
    }
    if (!projection.excerpts.isEmpty()) {
      payload.set(CodexEventProjection.PROJECTED_HISTORY_EXCERPTS, projection.excerpts);
    }
  }

  private void item(JsonNode node) {
    switch (node.path("type").asText()) {
      case "message" -> message(node);
      case "function_call" -> addToolInput(node, "arguments");
      case "custom_tool_call" -> addToolInput(node, "input");
      case "function_call_output", "custom_tool_call_output" -> toolResult(node);
      case "additional_tools" -> {
        var tools = node.path("tools");
        if ((tools.isArray() || tools.isObject())
            && !tools.isEmpty()
            && !tools.equals(ownHeader.path("dynamic_tools"))
            && !tools.equals(ownHeader.path("additional_tools"))) {
          add(Category.TOOL_DEFINITIONS, tools.toString());
        }
      }
      default -> {}
    }
  }

  private void message(JsonNode node) {
    var content = node.path("content");
    switch (node.path("role").asText()) {
      case "user" -> conversation(node, content, Category.USER);
      case "assistant" -> conversation(node, content, Category.ASSISTANT);
      case "developer", "system" -> sections(Category.INSTRUCTIONS, content);
      default -> {}
    }
  }

  private void conversation(JsonNode node, JsonNode content, Category role) {
    var origins =
        node.path("internal_chat_message_metadata_passthrough").path("content_item_kinds");
    boolean user = role == Category.USER;
    if (content.isArray()) {
      for (int index = 0; index < content.size(); index++) {
        Category category =
            user && !CodexUserMessage.injectionReadingKind(node, index).isEmpty()
                ? Category.INSTRUCTIONS
                : role;
        add(
            category,
            sectionText(content.get(index)),
            conversationOrigin(origins, content.size(), index, user));
      }
    } else {
      add(role, text(content), conversationOrigin(origins, 1, 0, user));
    }
  }

  private static boolean hasCallId(JsonNode node) {
    return !text(node.path("call_id")).isBlank();
  }

  private void addToolInput(JsonNode node, String field) {
    if (hasCallId(node)) add(Category.TOOL_INPUT, text(node.path(field)));
  }

  private void toolResult(JsonNode node) {
    String itemId = text(node.path("id"));
    if (!hasCallId(node) && (itemId.isBlank() || text(node.path("name")).isBlank())) return;
    // 压缩后只剩结果项 ID 的记录仍可估算正文，但不能据此建立工具调用关系。
    if (itemId.isBlank() || resultItems.add(itemId)) {
      sections(Category.TOOL_RESULT, node.path("output"));
    }
  }

  private void sections(Category category, JsonNode node) {
    if (node.isArray()) {
      node.forEach(section -> textSection(category, section));
    } else {
      add(category, text(node));
    }
  }

  private void textSection(Category category, JsonNode node) {
    add(category, sectionText(node));
  }

  private static String sectionText(JsonNode node) {
    return TEXT_TYPES.contains(node.path("type").asText()) ? text(node.path("text")) : "";
  }

  private static boolean conversationOrigin(JsonNode origins, int size, int index, boolean user) {
    if (origins.isMissingNode()) return true;
    var kind = origins.path(index);
    if (!origins.isArray() || origins.size() != size || !kind.isTextual()) return false;
    String name = kind.textValue();
    if (user) return "user.text".equals(name);
    return !name.endsWith(".instructions") && !"environments.environment_context".equals(name);
  }

  private static String text(JsonNode node) {
    return node.isTextual() ? node.textValue() : "";
  }

  private void add(Category category, String text) {
    add(category, text, true);
  }

  private void add(Category category, String text, boolean includeExcerpt) {
    if (text.isBlank()
        || (category == Category.INSTRUCTIONS
            && (text.equals(text(ownHeader.path("base_instructions").path("text")))
                || text.equals(text(ownHeader.path("instructions")))))) return;
    parts.computeIfAbsent(category, ignored -> new Measurement()).append(text);
    if (includeExcerpt
        && (category == Category.USER || category == Category.ASSISTANT)
        && excerpts.size() < MAX_EXCERPTS
        && text.length() <= MAX_EXCERPT_UNITS) {
      excerpts
          .addObject()
          .put("kind", category == Category.USER ? "user" : "assistant")
          .put("text", text);
    }
  }

  /** 只统计可归类的快照载荷片段。 */
  private enum Category {
    INSTRUCTIONS("compaction_instructions"),
    USER("compaction_user"),
    ASSISTANT("compaction_assistant"),
    TOOL_INPUT("compaction_tool_input"),
    TOOL_RESULT("compaction_tool_result"),
    TOOL_DEFINITIONS("compaction_tool_definitions");

    private final String key;

    Category(String key) {
      this.key = key;
    }
  }

  /** 累计此类别的片段数、字符数和本地 Token 估算。 */
  private static final class Measurement {
    private long items;
    private long chars;
    private long tokens;

    private void append(String text) {
      int cjk = count(CJK, text);
      int ascii = count(ASCII, text);
      int punct = count(PUNCT, text);
      items++;
      chars += text.codePointCount(0, text.length());
      tokens +=
          Math.max(
              1,
              Math.round(
                  cjk / 1.8
                      + punct / 3.0
                      + (ascii - punct) / 4.0
                      + (text.length() - cjk - ascii) / 2.5));
    }

    private String encoded() {
      return items + ":" + chars + ":" + tokens;
    }

    private static int count(Pattern pattern, String text) {
      var matcher = pattern.matcher(text);
      int matches = 0;
      while (matcher.find()) matches++;
      return matches;
    }
  }
}
