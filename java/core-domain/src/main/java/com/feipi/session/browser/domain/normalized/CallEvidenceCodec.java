package com.feipi.session.browser.domain.normalized;

import com.feipi.session.browser.domain.source.SourceCallEvidence;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/** 在现有调用归因扩展中写入、读取版本化响应观测；旧制品无此证据。 */
public final class CallEvidenceCodec {
  private static final String KEY = "callEvidence";
  private static final String VERSION = "1";

  /** 证据编解码不持有运行状态。 */
  private CallEvidenceCodec() {}

  /** 保留其他归因字段，只写单个已裁定的观测摘要。 */
  public static Map<String, Object> encode(
      Map<String, Object> candidates, Optional<SourceCallEvidence> evidence) {
    if (evidence.isEmpty()) return candidates;
    var fact = evidence.orElseThrow();
    var result = new LinkedHashMap<>(candidates);
    result.put(
        KEY,
        Map.of(
            "version", VERSION,
            "protocol", fact.protocol(),
            "threadId", fact.threadId(),
            "actor", fact.actor().name(),
            "responseId", fact.responseId(),
            "eventIndex", Integer.toString(fact.eventIndex()),
            "observations", Integer.toString(fact.observations()),
            "measurement", fact.measurement().name()));
    return Map.copyOf(result);
  }

  /** 未识别的版本或旧字段不能提供已确认的响应身份。 */
  public static Optional<SourceCallEvidence> decode(Map<String, Object> candidates) {
    if (!(candidates.get(KEY) instanceof Map<?, ?> fields)
        || !VERSION.equals(fields.get("version"))) return Optional.empty();
    try {
      return Optional.of(
          new SourceCallEvidence(
              text(fields, "protocol"),
              text(fields, "threadId"),
              SourceCallEvidence.Actor.valueOf(text(fields, "actor")),
              text(fields, "responseId"),
              Integer.parseInt(text(fields, "eventIndex")),
              Integer.parseInt(text(fields, "observations")),
              SourceCallEvidence.Measurement.valueOf(text(fields, "measurement"))));
    } catch (IllegalArgumentException invalid) {
      return Optional.empty();
    }
  }

  /** 只接受扩展约定中的字符串值。 */
  private static String text(Map<?, ?> fields, String key) {
    return fields.get(key) instanceof String value ? value : "";
  }
}
