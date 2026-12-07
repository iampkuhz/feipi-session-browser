package com.feipi.session.browser.web.api;

import static com.feipi.session.browser.web.api.CodexWireTrace.field;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 只按实际角色和字段分类，不返回正文、不计加密数据或附件编码长度。 */
final class CodexWireTraceCategories {
  private static final List<String> ORDER =
      List.of(
          "instructions",
          "user",
          "assistant",
          "toolDefinition",
          "toolCall",
          "toolResult",
          "reasoning",
          "compaction",
          "attachment",
          "other");
  private static final Set<String> TEXT_TYPES =
      Set.of("input_text", "output_text", "text", "refusal");
  private static final Set<String> ATTACHMENT_TYPES =
      Set.of(
          "input_image",
          "input_file",
          "input_audio",
          "output_image",
          "output_file",
          "output_audio");
  private final Map<String, Counts> categories = new LinkedHashMap<>();
  private final boolean prepared;

  private CodexWireTraceCategories(boolean prepared) {
    this.prepared = prepared;
  }

  static List<CodexWireTrace.Category> summarize(JsonNode body, boolean prepared) {
    if (!body.isObject()) return List.of();
    var projection = new CodexWireTraceCategories(prepared);
    projection.addInstructions(body);
    projection.addTools(body.path("tools"));
    JsonNode input = body.path("input");
    if (input.isArray()) input.forEach(projection::item);
    else if (input.isTextual()) projection.add("user", measure(input));
    var items = new ArrayList<CodexWireTrace.Category>();
    for (String kind : ORDER) {
      var tally = projection.categories.get(kind);
      if (tally != null)
        items.add(
            new CodexWireTrace.Category(
                kind, tally.items, tally.amount.characters(), tally.amount.estimatedTokens()));
    }
    return List.copyOf(items);
  }

  private void addInstructions(JsonNode body) {
    JsonNode instructions =
        prepared ? body.path("base_instructions").path("text") : body.path("instructions");
    if (instructions.isTextual() && !instructions.textValue().isEmpty()) {
      add("instructions", measure(instructions));
    } else if (!prepared && instructions.isArray()) {
      for (JsonNode item : instructions) message(item, "instructions");
    }
  }

  private void addTools(JsonNode tools) {
    if (!tools.isArray()) return;
    for (var tool : tools) {
      if (!tool.isObject()) continue;
      JsonNode function = tool.path("function").isObject() ? tool.path("function") : tool;
      var amount = measure(function.path("name")).plus(measure(function.path("description")));
      JsonNode parameters = function.path("parameters");
      if (parameters.isObject()) amount = amount.plus(estimate(parameters.toString()));
      add("toolDefinition", amount);
    }
  }

  private void item(JsonNode item) {
    if (!item.isObject()) {
      add("other", Amount.ZERO);
      return;
    }
    String type = field(item, "type");
    switch (type) {
      case "", "message" -> message(item, role(item));
      case "function_call",
          "custom_tool_call",
          "local_shell_call",
          "shell_call",
          "computer_call",
          "mcp_call",
          "web_search_call",
          "file_search_call",
          "image_generation_call",
          "code_interpreter_call",
          "apply_patch_call",
          "tool_search_call" ->
          add("toolCall", measure(item.path("arguments")).plus(measure(item.path("input"))));
      case "function_call_output",
          "custom_tool_call_output",
          "local_shell_call_output",
          "shell_call_output",
          "computer_call_output",
          "apply_patch_call_output",
          "tool_search_output" ->
          add("toolResult", outputAmount(item.path("output")));
      case "additional_tools" -> {
        JsonNode tools = item.path("tools");
        if (tools.isArray()) addTools(tools);
        else add("other", Amount.ZERO);
      }
      case "reasoning" -> add("reasoning", Amount.ZERO);
      case "compaction" -> add("compaction", Amount.ZERO);
      default -> add(ATTACHMENT_TYPES.contains(type) ? "attachment" : "other", Amount.ZERO);
    }
  }

  private void message(JsonNode item, String defaultKind) {
    JsonNode content = item.path("content");
    if (!content.isArray() || content.isEmpty()) {
      add(defaultKind, measure(content));
      return;
    }
    JsonNode origins =
        item.path("internal_chat_message_metadata_passthrough").path("content_item_kinds");
    Map<String, Amount> text = new LinkedHashMap<>();
    for (int i = 0; i < content.size(); i++) {
      JsonNode fragment = content.path(i);
      String type = field(fragment, "type");
      if (ATTACHMENT_TYPES.contains(type)) {
        add("attachment", Amount.ZERO);
      } else if (TEXT_TYPES.contains(type)) {
        String kind =
            prepared && isInstruction(origins.path(i).asText()) ? "instructions" : defaultKind;
        Amount amount = measure(fragment.path("text")).plus(measure(fragment.path("refusal")));
        text.merge(kind, amount, Amount::plus);
      } else add("other", Amount.ZERO);
    }
    text.forEach(this::add);
  }

  private static boolean isInstruction(String kind) {
    return kind.endsWith(".instructions") || "environments.environment_context".equals(kind);
  }

  private static String role(JsonNode item) {
    return switch (field(item, "role")) {
      case "system", "developer" -> "instructions";
      case "user" -> "user";
      case "assistant" -> "assistant";
      default -> "other";
    };
  }

  private Amount outputAmount(JsonNode output) {
    if (!output.isArray()) return measure(output);
    Amount amount = Amount.ZERO;
    for (var fragment : output) {
      String type = field(fragment, "type");
      if (TEXT_TYPES.contains(type)) amount = amount.plus(measure(fragment.path("text")));
      else if (ATTACHMENT_TYPES.contains(type)) add("attachment", Amount.ZERO);
    }
    return amount;
  }

  private void add(String kind, Amount amount) {
    var counts = categories.computeIfAbsent(kind, ignored -> new Counts());
    counts.items++;
    counts.amount = counts.amount.plus(amount);
  }

  private static Amount measure(JsonNode node) {
    return node.isTextual() ? estimate(node.textValue()) : Amount.ZERO;
  }

  private static Amount estimate(String text) {
    return new Amount(
        text.codePointCount(0, text.length()), SessionDetailParityAnalyzer.estimateTokens(text));
  }

  /** 单类项目与字符的累加状态。 */
  private static final class Counts {
    private int items;
    private Amount amount = Amount.ZERO;
  }

  /**
   * 从同一段可读文本获取的两项局部数据。
   *
   * @param characters Unicode 字符数
   * @param estimatedTokens 本地估算，不标为服务商计量
   */
  private record Amount(long characters, long estimatedTokens) {
    private static final Amount ZERO = new Amount(0, 0);

    private Amount plus(Amount other) {
      return new Amount(characters + other.characters, estimatedTokens + other.estimatedTokens);
    }
  }
}
