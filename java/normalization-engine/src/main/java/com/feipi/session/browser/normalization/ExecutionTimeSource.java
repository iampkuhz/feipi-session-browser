package com.feipi.session.browser.normalization;

import com.feipi.session.browser.domain.enums.CallScope;
import com.feipi.session.browser.domain.normalized.ByteRange;
import com.feipi.session.browser.domain.normalized.SourceUnitCatalogEntry;
import com.feipi.session.browser.domain.normalized.SourceUnitDirection;
import com.feipi.session.browser.domain.source.SourceReadingEvidence;
import com.feipi.session.browser.domain.source.SourceRecord;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 保留原生任务边界；不将 duration 或日志写出时间还原成没有明示的起止。 */
final class ExecutionTimeSource {
  private ExecutionTimeSource() {}

  static boolean supports(SourceRecord record) {
    return capture(record).isPresent()
        || switch (record.timing().kind()) {
          case "task_started", "task_complete", "turn_aborted" -> true;
          default -> false;
        };
  }

  static SourceUnitCatalogEntry entry(SourceRecord record, long ordinal) {
    var timing = record.timing();
    String scope =
        CallBuilder.callScope(record) == CallScope.MAIN
            ? "main"
            : CallBuilder.displaySubagentId(record).map(id -> "subagent:" + id).orElse("");
    String locator = record.locator();
    String stream = stream(locator);
    var capture = capture(record);
    if (capture.isPresent()) {
      var value = capture.orElseThrow();
      var fields = new LinkedHashMap<String, String>();
      fields.put("scope", scope);
      fields.put("stream", streamKey(locator));
      var names =
          SourceReadingEvidence.ANALYSIS_RESOURCE_INTERVAL.equals(value.kind())
              ? List.of(
                  "kind", "operation", "resourceEvent", "resourceFragment", "clock", "start", "end")
              : List.of(
                  "request",
                  "packet",
                  "requestPart",
                  "producerScope",
                  "tool",
                  "resultEvent",
                  "resultPart",
                  "resultId");
      String[] parts = value.text().split("\\t", -1);
      for (int i = 0; i < names.size() && i < parts.length; i++) fields.put(names.get(i), parts[i]);
      return new SourceUnitCatalogEntry(
          "execution-capture:" + ordinal,
          stream,
          locator,
          value.kind(),
          value.kind(),
          SourceUnitDirection.RESPONSE,
          record.eventIndex(),
          0,
          ByteRange.empty(),
          "",
          Optional.empty(),
          Optional.empty(),
          50,
          Optional.empty(),
          Optional.empty(),
          fields,
          Optional.empty(),
          Optional.empty(),
          List.of());
    }
    return new SourceUnitCatalogEntry(
        "execution-time:" + ordinal,
        stream,
        locator,
        "execution_task_time",
        "execution_task_time",
        SourceUnitDirection.RESPONSE,
        record.eventIndex(),
        0,
        ByteRange.empty(),
        "",
        Optional.empty(),
        Optional.empty(),
        50,
        Optional.empty(),
        Optional.empty(),
        Map.of(
            "phase",
            timing.kind(),
            "turn",
            timing.turnId(),
            "scope",
            scope,
            "start",
            timing.startedAt().orElse(""),
            "end",
            timing.completedAt().orElse(""),
            "invalidBoundary",
            timing.invalidBoundary()),
        Optional.empty(),
        Optional.empty(),
        List.of());
  }

  private static Optional<SourceReadingEvidence> capture(SourceRecord record) {
    return record.readingEvidence().stream()
        .filter(
            value ->
                List.of(
                        SourceReadingEvidence.ANALYSIS_RESOURCE_INTERVAL,
                        SourceReadingEvidence.ANALYSIS_OUTBOUND_PART)
                    .contains(value.kind()))
        .findFirst();
  }

  static Map<String, Object> callEvidence(SourceRecord record) {
    var evidence = TokenAccountant.callEvidence(record);
    var key = nativeStreamKey(record);
    if (key.isEmpty()) return evidence;
    var withStream = new LinkedHashMap<>(evidence);
    withStream.put(SourceReadingEvidence.ANALYSIS_CALL_STREAM, key.orElseThrow());
    withStream.put(SourceReadingEvidence.ANALYSIS_CALL_EVENT, record.eventIndex());
    return withStream;
  }

  static Optional<String> nativeStreamKey(SourceRecord record) {
    String locator = record.locator();
    if (locator.lastIndexOf("#event[") <= 0) return Optional.empty();
    return Optional.of(streamKey(locator));
  }

  private static String streamKey(String locator) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(stream(locator).getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private static String stream(String locator) {
    int event = locator.lastIndexOf("#event[");
    return event < 0 ? locator : locator.substring(0, event);
  }
}
