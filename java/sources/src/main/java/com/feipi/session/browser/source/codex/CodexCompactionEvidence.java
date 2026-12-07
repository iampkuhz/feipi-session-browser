package com.feipi.session.browser.source.codex;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** 从受限的替换快照投影正文分类估算，不保留压缩历史原文。 */
final class CodexCompactionEvidence {
  private static final Pattern CJK =
      Pattern.compile("[\\u4e00-\\u9fff\\u3040-\\u309f\\u30a0-\\u30ff\\uac00-\\ud7af]");
  private static final Pattern ASCII = Pattern.compile("[ -~]");
  private static final Pattern PUNCT = Pattern.compile("[{}()\\[\\]\"'\\\\;:,.<>+=~`/@#$%^&*|]");
  private static final List<String> TEXT_TYPES = List.of("input_text", "output_text", "text");

  private final JsonNode ownHeader;
  private final EnumMap<Category, Measurement> parts = new EnumMap<>(Category.class);
  private final Set<String> resultItems = new HashSet<>();

  private CodexCompactionEvidence(JsonNode ownHeader) {
    this.ownHeader = ownHeader;
  }

  static ObjectNode measure(JsonNode snapshot, JsonNode ownHeader) {
    var result = JsonNodeFactory.instance.objectNode();
    if (!snapshot.isArray()) return result;
    var projection = new CodexCompactionEvidence(ownHeader);
    snapshot.forEach(projection::item);
    projection.parts.forEach(
        (category, measurement) -> result.put(category.key, measurement.encoded()));
    return result;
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
      case "user" -> {
        if (content.isArray()) {
          for (int index = 0; index < content.size(); index++) {
            Category category =
                CodexUserMessage.injectionReadingKind(node, index).isEmpty()
                    ? Category.USER
                    : Category.INSTRUCTIONS;
            textSection(category, content.get(index));
          }
        } else {
          add(Category.USER, text(content));
        }
      }
      case "assistant" -> sections(Category.ASSISTANT, content);
      case "developer", "system" -> sections(Category.INSTRUCTIONS, content);
      default -> {}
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
    if (TEXT_TYPES.contains(node.path("type").asText())) add(category, text(node.path("text")));
  }

  private static String text(JsonNode node) {
    return node.isTextual() ? node.textValue() : "";
  }

  private void add(Category category, String text) {
    if (text.isBlank()
        || (category == Category.INSTRUCTIONS
            && (text.equals(text(ownHeader.path("base_instructions").path("text")))
                || text.equals(text(ownHeader.path("instructions")))))) return;
    parts.computeIfAbsent(category, ignored -> new Measurement()).append(text);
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
