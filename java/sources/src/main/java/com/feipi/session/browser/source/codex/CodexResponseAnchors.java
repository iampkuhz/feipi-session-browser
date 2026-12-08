package com.feipi.session.browser.source.codex;

import com.fasterxml.jackson.databind.JsonNode;
import com.feipi.session.browser.domain.source.SourceCallEvidence;
import com.feipi.session.browser.domain.source.SourceCallEvidence.Actor;
import com.feipi.session.browser.domain.source.SourceCallEvidence.Measurement;
import com.feipi.session.browser.domain.source.SourceRecordUsage;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/** 按活动区显式响应 ID 归并观测；缺少线程标识时保留计量，不发布确证身份。 */
final class CodexResponseAnchors {
  private static final String PROTOCOL = "codex_responses";
  private static final String REPORTED = "provider_reported";
  private static final SourceRecordUsage MISSING =
      new SourceRecordUsage(0, 0, 0, 0, CodexTokenProvenance.forUsage(null, true));

  private CodexResponseAnchors() {}

  static Map<Integer, Anchor> collect(CodexActivityRange range) {
    String thread = safeId(range.ownSessionMeta().path("payload").path("id"));
    Map<Integer, Anchor> canonical = new LinkedHashMap<>();
    Map<String, Anchor> byResponse = new HashMap<>();
    for (int index = range.start(); index < range.events().size(); index++) {
      var event = range.events().get(index);
      if (!"token_usage_record".equals(event.path("type").asText())) continue;
      var payload = event.path("payload");
      String id = safeId(payload.path("response_id"));
      if (id.isEmpty() && !payload.path("usage").isObject()) continue;

      Anchor anchor = id.isEmpty() ? null : byResponse.get(id);
      if (anchor == null) {
        anchor = new Anchor(thread, id, index);
        canonical.put(index, anchor);
        if (!id.isEmpty()) byResponse.put(id, anchor);
      }
      anchor.observe(event);
    }
    return canonical;
  }

  private static String safeId(JsonNode node) {
    String value = node.isTextual() ? node.textValue() : "";
    return SourceCallEvidence.validId(value) ? value : "";
  }

  /** 首次观察固定兼容帧；计量单独选择可对账的报告，绝不把多个报告相加。 */
  static final class Anchor {
    private final String thread;
    private final String responseId;
    private final int eventIndex;
    private int observations;
    private int detail = -1;
    private SourceRecordUsage usage = MISSING;
    private SourceRecordUsage facts = MISSING;
    private Long reportedInput;
    private boolean conflict;

    Anchor(String thread, String responseId, int eventIndex) {
      this.thread = thread;
      this.responseId = responseId;
      this.eventIndex = eventIndex;
    }

    void observe(JsonNode event) {
      observations++;
      if (conflict || !event.path("payload").path("usage").isObject()) return;
      var measurement = CodexSourceAdapter.responseMeasurement(event);
      Long input = reportedInput(measurement);
      if (different(reportedInput, input) || conflicting(facts, measurement)) {
        conflict = true;
        return;
      }
      if (reportedInput == null) reportedInput = input;
      facts = remember(facts, measurement);
      int richness = precision(measurement);
      if (richness > detail) {
        usage = measurement;
        detail = richness;
      }
    }

    String responseId() {
      return responseId;
    }

    int eventIndex() {
      return eventIndex;
    }

    boolean conflict() {
      return conflict;
    }

    SourceRecordUsage usage() {
      return conflict ? MISSING : usage;
    }

    Optional<SourceCallEvidence> evidence(Actor actor) {
      if (thread.isEmpty() || responseId.isEmpty()) return Optional.empty();
      var measurement =
          conflict ? Measurement.CONFLICT : detail > 0 ? Measurement.REPORTED : Measurement.MISSING;
      return Optional.of(
          new SourceCallEvidence(
              PROTOCOL, thread, actor, responseId, eventIndex, observations, measurement));
    }
  }

  private static int precision(SourceRecordUsage usage) {
    return (usage.reportedTotal() == null ? 0 : 1)
        + (int) usage.provenance().values().stream().filter(REPORTED::equals).count();
  }

  private static boolean conflicting(SourceRecordUsage left, SourceRecordUsage right) {
    return different(knownTotal(left), knownTotal(right))
        || different(
            component(left, "freshInputTokenPrecision", left.inputTokens()),
            component(right, "freshInputTokenPrecision", right.inputTokens()))
        || different(
            component(left, "cacheReadTokenPrecision", left.cacheReadInputTokens()),
            component(right, "cacheReadTokenPrecision", right.cacheReadInputTokens()))
        || different(
            component(left, "cacheWriteTokenPrecision", left.cacheCreationInputTokens()),
            component(right, "cacheWriteTokenPrecision", right.cacheCreationInputTokens()))
        || different(
            component(left, "outputTokenPrecision", left.outputTokens()),
            component(right, "outputTokenPrecision", right.outputTokens()));
  }

  private static boolean different(Long left, Long right) {
    return left != null && right != null && !left.equals(right);
  }

  private static Long reportedInput(SourceRecordUsage usage) {
    String input = usage.provenance().get("providerInputTokens");
    return input == null ? null : Long.valueOf(input);
  }

  private static Long knownTotal(SourceRecordUsage usage) {
    Long input = reportedInput(usage);
    if (input != null && REPORTED.equals(usage.provenance().get("outputTokenPrecision"))) {
      return input + usage.outputTokens();
    }
    return usage.reportedTotal();
  }

  private static Long component(SourceRecordUsage usage, String key, long value) {
    return REPORTED.equals(usage.provenance().get(key)) ? value : null;
  }

  /** 累积的是一致性约束，不是计量；不拿它对外报数。 */
  private static SourceRecordUsage remember(SourceRecordUsage left, SourceRecordUsage right) {
    var precision = new HashMap<>(right.provenance());
    left.provenance()
        .forEach(
            (key, value) -> {
              if (REPORTED.equals(value)) precision.put(key, value);
            });
    return new SourceRecordUsage(
        choose(left, right, "freshInputTokenPrecision", left.inputTokens(), right.inputTokens()),
        choose(
            left,
            right,
            "cacheReadTokenPrecision",
            left.cacheReadInputTokens(),
            right.cacheReadInputTokens()),
        choose(
            left,
            right,
            "cacheWriteTokenPrecision",
            left.cacheCreationInputTokens(),
            right.cacheCreationInputTokens()),
        choose(left, right, "outputTokenPrecision", left.outputTokens(), right.outputTokens()),
        knownTotal(left) == null ? knownTotal(right) : knownTotal(left),
        precision);
  }

  private static long choose(
      SourceRecordUsage left, SourceRecordUsage right, String key, long a, long b) {
    return REPORTED.equals(left.provenance().get(key))
        ? a
        : REPORTED.equals(right.provenance().get(key)) ? b : 0;
  }
}
