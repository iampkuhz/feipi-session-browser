package com.feipi.session.browser.normalization;

import com.feipi.session.browser.domain.normalized.ByteRange;
import com.feipi.session.browser.domain.normalized.SourceUnitCatalogEntry;
import com.feipi.session.browser.domain.normalized.SourceUnitDirection;
import com.feipi.session.browser.domain.source.SourceReadingEvidence;
import com.feipi.session.browser.domain.source.SourceRecord;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/** 实际结果独立于消费边保留；目录键使用源位置而非可能重复的裸工具 ID。 */
final class ToolResultContents {
  private static final Pattern BLOCK_INDEX = Pattern.compile("#event\\[\\d+\\]\\[(\\d+)\\]$");

  private ToolResultContents() {}

  static boolean isResult(SourceRecord record) {
    return "tool_result".equals(record.eventType()) && record.toolUseId().isPresent();
  }

  static boolean isCodexOutput(SourceRecord record) {
    String type = record.turnId().orElse("");
    return "function_call_output".equals(type) || "custom_tool_call_output".equals(type);
  }

  static String sourceUnitKey(SourceRecord record, long ordinal) {
    return "tool-result:" + ordinal + ":" + record.locator();
  }

  static SourceUnitCatalogEntry entry(SourceRecord record, long ordinal) {
    String locator = record.locator();
    int suffix = locator.lastIndexOf("#event[");
    String path = suffix < 0 ? locator : locator.substring(0, suffix);
    var block = BLOCK_INDEX.matcher(locator);
    int partIndex = block.find() ? Integer.parseInt(block.group(1)) : 0;
    String id = record.toolUseId().orElseThrow();
    var fields = new java.util.LinkedHashMap<String, String>();
    fields.put("type", "tool_result");
    fields.put("tool_call_id", id);
    record.readingEvidence().stream()
        .filter(value -> SourceReadingEvidence.ANALYSIS_NATIVE_RESULT.equals(value.kind()))
        .findFirst()
        .ifPresent(
            value -> {
              fields.put("native_result_id", value.text());
              ExecutionTimeSource.nativeStreamKey(record)
                  .ifPresent(
                      stream -> fields.put(SourceReadingEvidence.ANALYSIS_RESULT_STREAM, stream));
            });
    return new SourceUnitCatalogEntry(
        sourceUnitKey(record, ordinal),
        path,
        locator,
        "tool_result",
        "",
        SourceUnitDirection.REQUEST,
        record.eventIndex(),
        partIndex,
        ByteRange.empty(),
        "",
        record.timestamp(),
        Optional.of(id),
        50,
        Optional.empty(),
        Optional.of(record.content()),
        fields,
        Optional.empty(),
        Optional.empty(),
        List.of());
  }
}
