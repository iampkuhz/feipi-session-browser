package com.feipi.session.browser.source.codex;

import com.fasterxml.jackson.databind.JsonNode;

/** 使用与内容逐项对齐的来源标签区分用户原话和运行时注入。 */
final class CodexUserMessage {
  private CodexUserMessage() {}

  static boolean hasConversationalInput(JsonNode message) {
    var content = message.path("content");
    var kinds = alignedKinds(message);
    if (kinds.isMissingNode()) return true;
    for (int index = 0; index < content.size(); index++) {
      if (injectionKind(kinds.get(index)).isEmpty()) return true;
    }
    return false;
  }

  static String conversationalText(JsonNode message) {
    var content = message.path("content");
    var kinds = alignedKinds(message);
    if (kinds.isMissingNode()) return CodexSourceAdapter.responseText(content);
    var text = new StringBuilder();
    for (int index = 0; index < content.size(); index++) {
      if (injectionKind(kinds.get(index)).isEmpty())
        text.append(CodexSourceAdapter.responseText(content.get(index)));
    }
    return text.toString();
  }

  static String injectionReadingKind(JsonNode message, int index) {
    var kinds = alignedKinds(message);
    return kinds.isMissingNode() ? "" : injectionKind(kinds.get(index));
  }

  private static JsonNode alignedKinds(JsonNode message) {
    var content = message.path("content");
    var kinds =
        message.path("internal_chat_message_metadata_passthrough").path("content_item_kinds");
    return content.isArray()
            && !content.isEmpty()
            && kinds.isArray()
            && kinds.size() == content.size()
        ? kinds
        : com.fasterxml.jackson.databind.node.MissingNode.getInstance();
  }

  private static String injectionKind(JsonNode kind) {
    return switch (kind.asText()) {
      case "agents_md.instructions" -> "developer";
      case "environments.environment_context" -> "system";
      default -> "";
    };
  }
}
