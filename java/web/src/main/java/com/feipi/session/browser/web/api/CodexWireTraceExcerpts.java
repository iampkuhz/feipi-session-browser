package com.feipi.session.browser.web.api;

import static com.feipi.session.browser.web.api.CodexWireTrace.field;

import com.fasterxml.jackson.databind.JsonNode;
import com.feipi.session.browser.application.sessiondetail.EvidenceExcerpt;
import com.feipi.session.browser.web.api.ApiResponses.WireTraceExcerpt;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** 从已核验的 Trace 选取最新的有限对话片段，位置指向各自的 Trace 来源。 */
final class CodexWireTraceExcerpts {
  private static final int MAX_EXCERPTS = 8;
  private static final Set<String> TEXT_TYPES =
      Set.of("input_text", "output_text", "text", "refusal");

  private final List<WireTraceExcerpt> excerpts = new ArrayList<>();
  private final boolean response;

  private CodexWireTraceExcerpts(boolean response) {
    this.response = response;
  }

  static List<WireTraceExcerpt> read(JsonNode payload, boolean response) {
    String key = response ? "output_items" : "input";
    var items = payload.path(key);
    var projection = new CodexWireTraceExcerpts(response);
    if (!response && items.isTextual()) {
      projection.add(key, "user", items.textValue());
    } else if (items.isArray()) {
      for (int i = items.size() - 1; i >= 0 && projection.excerpts.size() < MAX_EXCERPTS; i--) {
        projection.message(key + '[' + i + ']', items.path(i));
      }
    }
    return List.copyOf(projection.excerpts);
  }

  private void message(String locator, JsonNode message) {
    String kind = field(message, "role");
    String type = field(message, "type");
    if ((!"message".equals(type) && !type.isEmpty())
        || (!"assistant".equals(kind) && (response || !"user".equals(kind)))) return;
    var content = message.path("content");
    var origins =
        message.path("internal_chat_message_metadata_passthrough").path("content_item_kinds");
    boolean user = "user".equals(kind);
    if (content.isTextual()) {
      if (conversationOrigin(origins, 1, 0, user))
        add(locator + ".content", kind, content.textValue());
    } else if (content.isArray()) {
      for (int i = content.size() - 1; i >= 0 && excerpts.size() < MAX_EXCERPTS; i--) {
        if (!conversationOrigin(origins, content.size(), i, user)) continue;
        var part = content.path(i);
        String partType = field(part, "type");
        if (!TEXT_TYPES.contains(partType)) continue;
        String field = "refusal".equals(partType) ? "refusal" : "text";
        add(locator + ".content[" + i + "]." + field, kind, field(part, field));
      }
    }
  }

  private static boolean conversationOrigin(JsonNode origins, int size, int index, boolean user) {
    if (origins.isMissingNode()) return true;
    var kind = origins.path(index);
    if (!origins.isArray() || origins.size() != size || !kind.isTextual()) return false;
    String name = kind.textValue();
    if (user) return "user.text".equals(name);
    return !name.endsWith(".instructions") && !"environments.environment_context".equals(name);
  }

  private void add(String locator, String kind, String text) {
    String excerpt = EvidenceExcerpt.conversation(text, "user".equals(kind));
    if (!excerpt.isBlank()) excerpts.addFirst(new WireTraceExcerpt(kind, locator, excerpt));
  }
}
