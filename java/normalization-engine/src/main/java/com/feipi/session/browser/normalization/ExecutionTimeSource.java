package com.feipi.session.browser.normalization;

import com.feipi.session.browser.domain.enums.CallScope;
import com.feipi.session.browser.domain.normalized.ByteRange;
import com.feipi.session.browser.domain.normalized.SourceUnitCatalogEntry;
import com.feipi.session.browser.domain.normalized.SourceUnitDirection;
import com.feipi.session.browser.domain.source.SourceRecord;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 保留原生任务边界；不将 duration 或日志写出时间还原成没有明示的起止。 */
final class ExecutionTimeSource {
  private ExecutionTimeSource() {}

  static boolean supports(SourceRecord record) {
    return switch (record.timing().kind()) {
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
    int event = locator.lastIndexOf("#event[");
    String stream = event < 0 ? locator : locator.substring(0, event);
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
}
