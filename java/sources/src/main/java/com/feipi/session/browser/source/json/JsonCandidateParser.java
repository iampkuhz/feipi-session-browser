package com.feipi.session.browser.source.json;

import com.fasterxml.jackson.databind.JsonNode;
import com.feipi.session.browser.domain.source.SourceRecord;
import com.feipi.session.browser.domain.source.SourceToolCall;
import com.feipi.session.browser.source.common.JsonNodeSpool;
import com.feipi.session.browser.source.common.JsonlReader;
import com.feipi.session.browser.source.common.JsonlReaderResult;
import com.feipi.session.browser.source.common.ToolFailureClassifier;
import com.feipi.session.browser.source.spi.Candidate;
import com.feipi.session.browser.source.spi.SourceAdapter;
import com.feipi.session.browser.source.spi.SourceDiagnostic;
import com.feipi.session.browser.source.spi.SourceId;
import com.feipi.session.browser.source.spi.SourceResult;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * JSONL 候选项解析模板。
 *
 * <p>该模板集中处理取消、文件存在性、JSONL 读取、源中性 {@link SourceRecord} 构建和 {@link SourceResult.Success} 组装；各 source
 * adapter 只提供 provider 特有的 event type 判定和诊断逻辑，避免三个 adapter 复制相同解析骨架。
 */
public final class JsonCandidateParser {

  /** 防止实例化。 */
  private JsonCandidateParser() {}

  /** 针对单条 JSON 事件补充 provider 特有诊断。 */
  @FunctionalInterface
  public interface DiagnosticCollector {

    /**
     * 收集当前事件的 provider 特有诊断。
     *
     * @param event JSON 事件节点
     * @param eventIndex 事件在源输入中的零基序号
     * @param eventType 已转换为源中性的事件类型
     * @param locator 源文件定位符
     * @param diagnostics 可追加的诊断列表
     */
    void collect(
        JsonNode event,
        int eventIndex,
        String eventType,
        String locator,
        List<SourceDiagnostic> diagnostics);
  }

  /**
   * 解析单个候选 JSONL 文件。
   *
   * @param candidate 待解析候选项
   * @param cancellation 可选取消信号；为 null 时按未取消处理
   * @param jsonlReader JSONL 读取器
   * @param eventTypeExtractor provider 特有事件类型提取器
   * @param diagnosticCollector provider 特有逐事件诊断收集器
   * @param completionDiagnostics provider 特有收尾诊断收集器
   * @return 密封解析结果
   */
  public static SourceResult parse(
      Candidate candidate,
      SourceAdapter.CancellationSignal cancellation,
      JsonlReader jsonlReader,
      Function<JsonNode, String> eventTypeExtractor,
      DiagnosticCollector diagnosticCollector,
      BiConsumer<List<SourceDiagnostic>, Integer> completionDiagnostics) {
    return parse(
        candidate,
        cancellation,
        jsonlReader,
        eventTypeExtractor,
        diagnosticCollector,
        completionDiagnostics,
        (events, records) -> records);
  }

  /**
   * 解析 JSONL，并在同一次读取的原始事件仍可用时执行 provider 专用记录转换。
   *
   * <p>转换保留原始记录定位；候选计数和诊断仍对应原始事件，不因逻辑响应合并重新编号。
   *
   * @param candidate 待解析候选项
   * @param cancellation 可选取消信号
   * @param jsonlReader JSONL 读取器
   * @param eventTypeExtractor 事件类型提取器
   * @param diagnosticCollector 逐事件诊断收集器
   * @param completionDiagnostics 收尾诊断收集器
   * @param recordTransform 原始事件和已映射记录到最终记录的转换
   * @return 密封解析结果
   */
  public static SourceResult parse(
      Candidate candidate,
      SourceAdapter.CancellationSignal cancellation,
      JsonlReader jsonlReader,
      Function<JsonNode, String> eventTypeExtractor,
      DiagnosticCollector diagnosticCollector,
      BiConsumer<List<SourceDiagnostic>, Integer> completionDiagnostics,
      BiFunction<List<JsonNode>, List<SourceRecord>, List<SourceRecord>> recordTransform) {
    Objects.requireNonNull(candidate, "candidate 不得为 null");
    Objects.requireNonNull(jsonlReader, "jsonlReader 不得为 null");
    Objects.requireNonNull(eventTypeExtractor, "eventTypeExtractor 不得为 null");
    Objects.requireNonNull(diagnosticCollector, "diagnosticCollector 不得为 null");
    Objects.requireNonNull(completionDiagnostics, "completionDiagnostics 不得为 null");
    Objects.requireNonNull(recordTransform, "recordTransform 不得为 null");

    if (cancellation != null && cancellation.isCancelled()) {
      return new SourceResult.Skipped(List.of(), "解析已取消");
    }

    Path filePath = Path.of(candidate.fingerprint().locator());
    if (!Files.exists(filePath)) {
      return new SourceResult.Skipped(List.of(), "文件不存在: " + filePath);
    }

    try (var events = new JsonNodeSpool()) {
      JsonlReaderResult result = jsonlReader.readTo(filePath, events);
      if (result.retryable()) {
        return new SourceResult.RetryableIncomplete(
            result.diagnostics().stream().limit(SourceResult.MAX_DIAGNOSTICS).toList(),
            "Source changed during read");
      }
      events.seal();
      String locator = candidate.fingerprint().locator();
      List<SourceDiagnostic> diagnostics = new ArrayList<>(result.diagnostics());
      List<SourceRecord> records = new ArrayList<>(events.size());
      Map<String, String> toolNamesById = new LinkedHashMap<>();

      for (int eventIndex = 0; eventIndex < events.size(); eventIndex++) {
        JsonNode event = events.get(eventIndex);
        String eventType = eventTypeExtractor.apply(event);
        if (JsonRecordTypes.ignoredMetadata(eventType)) continue;
        diagnosticCollector.collect(event, eventIndex, eventType, locator, diagnostics);
        List<SourceRecord> eventRecords =
            JsonSourceRecordMapper.toSourceRecords(
                locator, eventIndex, event, eventType, candidate.sourceId() == SourceId.QODER);
        for (SourceRecord record : eventRecords) {
          record = enrichToolResultError(record, toolNamesById);
          records.add(record);
          rememberToolNames(record, toolNamesById);
        }
      }

      completionDiagnostics.accept(diagnostics, events.size());
      return new SourceResult.Success(
          diagnostics,
          events.size(),
          recordTransform.apply(events, List.copyOf(records)),
          candidate.fingerprint(),
          locator);
    } catch (java.io.UncheckedIOException e) {
      return SourceResult.Fatal.ioFailure("SOURCE_TEMP_IO_FAILED", e);
    } catch (IOException e) {
      return SourceResult.Fatal.ioFailure("SOURCE_IO_FAILED", e);
    }
  }

  private static void rememberToolNames(SourceRecord record, Map<String, String> toolNamesById) {
    for (SourceToolCall toolCall : record.toolCalls()) {
      toolNamesById.putIfAbsent(toolCall.toolCallId(), toolCall.name());
    }
    if ("tool_use".equals(record.eventType())
        && record.callId().isPresent()
        && record.toolName().isPresent()) {
      toolNamesById.putIfAbsent(record.callId().get(), record.toolName().get());
    }
  }

  private static SourceRecord enrichToolResultError(
      SourceRecord record, Map<String, String> toolNamesById) {
    if (!"tool_result".equals(record.eventType()) || record.toolUseId().isEmpty()) {
      return record;
    }
    String toolName =
        record.toolName().orElse(toolNamesById.getOrDefault(record.toolUseId().get(), ""));
    if (toolName.isBlank()) {
      return record;
    }
    Optional<String> toolError = record.toolError();
    if (toolError.isEmpty()) {
      String content = record.content();
      if (!content.isBlank() && ToolFailureClassifier.looksFailed(content, toolName)) {
        toolError = Optional.of("text_heuristic_failure");
      }
    }
    if (toolError.equals(record.toolError()) && record.toolName().isPresent()) {
      return record;
    }
    return new SourceRecord(
        record.locator(),
        record.eventIndex(),
        record.eventType(),
        record.callId(),
        record.model(),
        record.timestamp(),
        record.turnId(),
        record.usage(),
        record.toolCalls(),
        record.toolUseId(),
        Optional.of(toolName),
        toolError,
        record.relation(),
        record.content(),
        record.responseMessageId(),
        record.responseStopReason(),
        record.timing(),
        record.metaContext(),
        record.messageRole());
  }
}
