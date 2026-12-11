package com.feipi.session.browser.source.codex;

import com.fasterxml.jackson.databind.JsonNode;
import com.feipi.session.browser.domain.source.SourceReadingEvidence;
import java.util.List;

/** 显式导入的版本化采集元数据；不解析对话正文，不启用新的采集器。 */
final class CodexAnalysisCapture {
  private CodexAnalysisCapture() {}

  static void collect(JsonNode event, List<SourceReadingEvidence> evidence) {
    var payload = event.path("payload");
    if (!payload.isObject()) return;
    if ("feipi_resource_interval_v1".equals(event.path("type").asText())) {
      String kind = value(payload, "kind");
      if (!List.of("skill", "markdown", "mcp").contains(kind)
          || !List.of("read", "activate", "execute").contains(value(payload, "operation"))
          || number(payload, "resource_event").isEmpty()
          || number(payload, "resource_fragment").isEmpty()) return;
      evidence.add(
          new SourceReadingEvidence(
              SourceReadingEvidence.ANALYSIS_RESOURCE_INTERVAL,
              String.join(
                  "\t",
                  kind,
                  value(payload, "operation"),
                  number(payload, "resource_event"),
                  number(payload, "resource_fragment"),
                  value(payload, "clock"),
                  boundary(payload, "started_at"),
                  boundary(payload, "completed_at"))));
    } else {
      String request = value(payload, "request_call_id");
      String packet = value(payload, "capture_id");
      if (request.isEmpty() || packet.isEmpty() || number(payload, "request_part").isEmpty())
        return;
      // 保留已定位到请求位置但缺生产锚的记录，防止另一条同位记录掩盖冲突。
      evidence.add(
          new SourceReadingEvidence(
              SourceReadingEvidence.ANALYSIS_OUTBOUND_PART,
              String.join(
                  "\t",
                  request,
                  packet,
                  number(payload, "request_part"),
                  value(payload, "producer_scope"),
                  value(payload, "result_tool_id"),
                  number(payload, "result_event"),
                  number(payload, "result_part"),
                  value(payload, "result_id"))));
    }
  }

  private static String value(JsonNode input, String name) {
    var value = input.path(name);
    var text = value.isTextual() ? value.textValue() : "";
    return text.matches("[A-Za-z0-9_.:+-]{1,256}") ? text : "";
  }

  private static String boundary(JsonNode payload, String name) {
    var raw = payload.path(name);
    if (raw.isNull() || raw.isMissingNode() || raw.isTextual() && raw.textValue().isEmpty())
      return "";
    String value = value(payload, name);
    return value.isEmpty() ? "invalid_boundary" : value;
  }

  private static String number(JsonNode input, String name) {
    var value = input.path(name);
    return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= 0
        ? Integer.toString(value.intValue())
        : "";
  }
}
