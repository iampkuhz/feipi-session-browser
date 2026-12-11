package com.feipi.session.browser.normalization;

import com.feipi.session.browser.domain.enums.CallScope;
import com.feipi.session.browser.domain.normalized.NormalizedCall;
import com.feipi.session.browser.domain.normalized.NormalizedCallRequest;
import com.feipi.session.browser.domain.normalized.NormalizedCallResponse;
import com.feipi.session.browser.domain.normalized.NormalizedCallUsage;
import com.feipi.session.browser.domain.normalized.NormalizedToolExecution;
import com.feipi.session.browser.domain.source.SourceRecord;
import com.feipi.session.browser.domain.source.SourceRecordRelation;
import com.feipi.session.browser.domain.source.SourceToolCall;
import com.feipi.session.browser.validation.ValidationSupport;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/** 调用构建器。 */
public final class CallBuilder {

  /** 防止实例化。 */
  private CallBuilder() {}

  /**
   * 从源中性记录列表和分类记录构建归一化调用列表。
   *
   * @param records 源中性记录列表（保持事件流顺序）
   * @param classified 分类后的记录
   * @return 不可变的 {@link NormalizedCall} 列表，按遍历顺序排列
   */
  public static List<NormalizedCall> buildCalls(
      List<? extends SourceRecord> records, EventClassifier.ClassifiedEvents classified) {
    return buildCalls(records, classified, records, null);
  }

  static List<NormalizedCall> buildCalls(
      List<? extends SourceRecord> records,
      EventClassifier.ClassifiedEvents classified,
      List<? extends SourceRecord> originals,
      List<NormalizationEngine.ToolBinding> bindings) {
    return buildCalls(records, classified, originals, bindings, null, Set.of());
  }

  static List<NormalizedCall> buildCalls(
      List<? extends SourceRecord> records,
      EventClassifier.ClassifiedEvents classified,
      List<? extends SourceRecord> originals,
      List<NormalizationEngine.ToolBinding> bindings,
      List<CallSourceUnitBuilder.Occurrence> independent,
      Set<Long> unboundResults) {
    CallBuildContext context = CallBuildContext.create(records, classified.assistantMessages());
    var assigned =
        CallSourceUnitBuilder.buildAssigned(records, CallBuilder::recordScopeKey, unboundResults);
    if (independent != null) independent.addAll(assigned.independent());
    var calls = new ArrayList<NormalizedCall>();
    for (int index = 0; index < context.frames().size(); index++) {
      var call = buildCall(context, context.frames().get(index), assigned.calls().get(index));
      calls.add(call);
      if (bindings == null) continue;
      for (var unit : call.sourceUnits()) {
        var occurrence = assigned.occurrences().get(unit);
        if (occurrence == null) continue;
        var original = originals.get(occurrence.ordinal());
        var rawTool = original.toolCalls().get(occurrence.slot());
        bindings.add(
            new NormalizationEngine.ToolBinding(
                occurrence.ordinal(),
                original.locator(),
                original.eventIndex(),
                occurrence.slot(),
                rawTool.toolCallId(),
                rawTool.name(),
                rawTool.input(),
                call.callId(),
                call.scope(),
                call.subagentId(),
                unit));
      }
    }
    return List.copyOf(calls);
  }

  /**
   * 从源中性记录列表和分类记录构建工具执行边列表。
   *
   * @param records 源中性记录列表（保持事件流顺序）
   * @param classified 分类后的记录
   * @param calls 已构建的调用列表
   * @return 不可变的 {@link NormalizedToolExecution} 列表
   */
  public static List<NormalizedToolExecution> buildToolExecutions(
      List<? extends SourceRecord> records,
      EventClassifier.ClassifiedEvents classified,
      List<NormalizedCall> calls) {
    return buildToolExecutions(records, classified, calls, Set.of());
  }

  static List<NormalizedToolExecution> buildToolExecutions(
      List<? extends SourceRecord> records,
      EventClassifier.ClassifiedEvents classified,
      List<NormalizedCall> calls,
      Set<Long> unboundResults) {
    ExecutionContext context =
        ExecutionContext.create(records, classified.assistantMessages(), calls, unboundResults);
    Map<String, String> toolErrors = buildToolErrorMap(records, unboundResults);
    var collaboration = new CollaborationActions();
    records.forEach(collaboration::accept);
    var actors = new java.util.HashMap<String, Optional<String>>();
    calls.forEach(call -> actors.put(call.callId(), call.subagentId()));
    var observations = new ToolObservations();
    records.forEach(record -> record.toolObservation().ifPresent(observations::accept));
    return Stream.concat(
            assistantToolExecutions(context, toolErrors).stream(),
            standaloneToolExecutions(
                classified.toolUses(),
                calls,
                context.toolResultConsumers(),
                toolErrors,
                context.toolDeclarations())
                .stream())
        .map(tool -> withObservation(tool, observations))
        .map(
            tool ->
                collaboration.apply(
                    tool, actors.getOrDefault(tool.declaredByCallId(), Optional.empty())))
        .toList();
  }

  private static NormalizedCall buildCall(
      CallBuildContext context, AssistantCallFrame frame, List<Map<String, Object>> sourceUnits) {
    SourceRecord record = frame.record();
    NormalizedCallUsage usage = TokenAccountant.extractUsage(record);

    return new NormalizedCall(
        frame.callId(),
        frame.index(),
        "C" + frame.index(),
        frame.scope(),
        frame.parentCallId(),
        frame.parentToolCallId(),
        record.turnId(),
        record.model().orElse(""),
        record.timestamp(),
        usage,
        new NormalizedCallRequest(toolResultIdsForCall(sourceUnits)),
        new NormalizedCallResponse(context.declaredTools().getOrDefault(frame.callId(), List.of())),
        List.of(),
        sourceUnits,
        ExecutionTimeSource.callEvidence(record),
        new LinkedHashMap<String, Object>(TokenAccountant.usageProvenance(record.usage())),
        frame.subagentId(),
        frame.parentToolName());
  }

  private static List<String> toolResultIdsForCall(List<Map<String, Object>> sourceUnits) {
    return sourceUnits.stream()
        .filter(unit -> "tool_result".equals(unit.get("type")))
        .map(unit -> unit.get("tool_call_id"))
        .filter(String.class::isInstance)
        .map(String.class::cast)
        .toList();
  }

  private static List<NormalizedToolExecution> assistantToolExecutions(
      ExecutionContext context, Map<String, String> toolErrors) {
    return context.frames().stream()
        .flatMap(frame -> assistantToolExecutions(context.toolResultConsumers(), toolErrors, frame))
        .toList();
  }

  private static Stream<NormalizedToolExecution> assistantToolExecutions(
      Map<String, String> consumers, Map<String, String> toolErrors, AssistantCallFrame frame) {
    return frame.record().toolCalls().stream()
        .map(
            toolCall ->
                toolExecution(
                    toolCall.toolCallId(),
                    toolCall.name(),
                    frame.callId(),
                    Optional.ofNullable(consumers.get(toolCall.toolCallId())),
                    Optional.ofNullable(toolErrors.get(toolCall.toolCallId())),
                    frame.scope(),
                    frame.subagentId()));
  }

  private static List<NormalizedToolExecution> standaloneToolExecutions(
      List<SourceRecord> toolUses,
      List<NormalizedCall> calls,
      Map<String, String> consumers,
      Map<String, String> toolErrors,
      Map<String, String> declarations) {
    List<NormalizedToolExecution> executions = new ArrayList<>();
    for (SourceRecord toolUseRecord : toolUses) {
      Optional<String> toolCallId = toolUseRecord.callId();
      Optional<String> toolName = toolUseRecord.toolName();
      if (toolCallId.isEmpty() || toolName.isEmpty()) {
        continue;
      }
      executions.add(
          toolExecution(
              toolCallId.get(),
              toolName.get(),
              declarations.getOrDefault(toolCallId.get(), "unknown"),
              Optional.ofNullable(consumers.get(toolCallId.get())),
              toolUseRecord
                  .toolError()
                  .or(() -> Optional.ofNullable(toolErrors.get(toolCallId.get()))),
              callScope(toolUseRecord),
              toolExecutionSubagentId(toolUseRecord)));
    }
    return executions;
  }

  private static NormalizedToolExecution toolExecution(
      String toolCallId,
      String name,
      String declaredByCallId,
      Optional<String> consumedByCallId,
      Optional<String> errorStatus,
      CallScope scope,
      Optional<String> subagentId) {
    return new NormalizedToolExecution(
        toolCallId,
        name,
        scope,
        declaredByCallId,
        consumedByCallId,
        errorStatus,
        Optional.empty(),
        null,
        List.of(),
        subagentId,
        Optional.empty());
  }

  /** 两种归一化路径共用同一观测投影；旧 status 只保留原错误语义。 */
  static NormalizedToolExecution withObservation(
      NormalizedToolExecution tool, ToolObservations observations) {
    var observation = observations.get(tool.toolCallId());
    var outer =
        observation.filter(
            com.feipi.session.browser.domain.source.SourceToolObservation::measuresTool);
    return new NormalizedToolExecution(
        tool.toolCallId(),
        tool.name(),
        tool.scope(),
        tool.declaredByCallId(),
        tool.resultConsumedByCallId(),
        tool.status(),
        outer.map(value -> value.exitCode()),
        outer.map(value -> value.durationMs()).orElse(null),
        tool.filesTouched(),
        tool.subagentId(),
        observation,
        tool.collaboration());
  }

  /**
   * 从工具结果记录构建 toolCallId → error 映射。
   *
   * @param records 来源记录列表
   * @param unboundResults 缺少唯一声明身份的原生结果位置
   * @return 工具调用标识到错误信息的映射
   */
  private static Map<String, String> buildToolErrorMap(
      List<? extends SourceRecord> records, Set<Long> unboundResults) {
    Map<String, String> errors = new LinkedHashMap<>();
    for (int index = 0; index < records.size(); index++) {
      var record = records.get(index);
      if (record == null
          || !"tool_result".equals(record.eventType())
          || unboundResults.contains((long) index)) continue;
      record
          .toolUseId()
          .filter(id -> record.toolError().isPresent())
          .ifPresent(id -> errors.put(id, record.toolError().get()));
    }
    return errors;
  }

  private static Map<String, String> mapToolResultConsumers(
      List<? extends SourceRecord> records, List<String> callIds, Set<Long> unboundResults) {
    var occurrences =
        mapToolResultOccurrences(records, callIds, CallBuilder::recordScopeKey, unboundResults);
    Map<String, String> summary = new LinkedHashMap<>();
    var conflicts = new HashSet<String>();
    for (int ordinal = 0; ordinal < records.size(); ordinal++) {
      var record = records.get(ordinal);
      if (record != null
          && "tool_result".equals(record.eventType())
          && record.toolUseId().isPresent()
          && !unboundResults.contains((long) ordinal))
        mergeResultConsumer(
            summary, conflicts, record.toolUseId().get(), occurrences.get((long) ordinal));
    }
    return summary;
  }

  static List<String> sourceFrameIds(List<? extends SourceRecord> records) {
    return CallBuildContext.callIds(
        CallBuildContext.assistantFrames(
            records.stream()
                .filter(record -> record != null && "assistant".equals(record.eventType()))
                .map(record -> (SourceRecord) record)
                .toList()));
  }

  static Map<Long, String> mapToolResultOccurrences(
      List<? extends SourceRecord> records,
      List<String> callIds,
      java.util.function.Function<SourceRecord, String> scopeKey,
      Set<Long> unboundResults) {
    Map<Long, String> map = new LinkedHashMap<>();
    if (callIds.isEmpty()) {
      return map;
    }

    Map<String, List<String>> scopedCalls = scopedCallIds(records, callIds, scopeKey);
    Map<String, String> declarations = mapToolDeclarations(records, callIds, scopeKey);
    Map<String, Integer> nextIndices = new LinkedHashMap<>();
    for (int index = 0; index < records.size(); index++) {
      SourceRecord record = records.get(index);
      long ordinal = index;
      if (record == null) {
        continue;
      }
      String scope = scopeKey.apply(record);
      List<String> scopeCalls = scopedCalls.getOrDefault(scope, List.of());
      int nextAssistantIndex = nextIndices.getOrDefault(scope, 0);
      if ("assistant".equals(record.eventType())) {
        nextIndices.put(scope, Math.min(nextAssistantIndex + 1, scopeCalls.size()));
      } else if ("tool_result".equals(record.eventType())
          && nextAssistantIndex < scopeCalls.size()
          && !unboundResults.contains(ordinal)) {
        record
            .toolUseId()
            .ifPresent(
                id -> {
                  int consumer =
                      resultConsumerIndex(
                          nextAssistantIndex,
                          scopeCalls.get(nextAssistantIndex),
                          declarations.get(id));
                  if (consumer < scopeCalls.size()) map.put(ordinal, scopeCalls.get(consumer));
                });
      }
    }
    return map;
  }

  /** 仅全部已观察结果均指向同一调用时保留工具级摘要。 */
  static void mergeResultConsumer(
      Map<String, String> summary, java.util.Set<String> conflicts, String id, String consumer) {
    if (conflicts.contains(id)) return;
    if (consumer == null || (summary.containsKey(id) && !consumer.equals(summary.get(id)))) {
      summary.remove(id);
      conflicts.add(id);
    } else {
      summary.put(id, consumer);
    }
  }

  /** 同响应声明产生的结果只能交给再下一实际响应，不能成为自身输入。 */
  static int resultConsumerIndex(int next, String candidate, String owner) {
    return candidate.equals(owner) ? next + 1 : next;
  }

  private static Map<String, String> mapToolDeclarations(
      List<? extends SourceRecord> records, List<String> callIds) {
    return mapToolDeclarations(records, callIds, CallBuilder::recordScopeKey);
  }

  private static Map<String, String> mapToolDeclarations(
      List<? extends SourceRecord> records,
      List<String> callIds,
      java.util.function.Function<SourceRecord, String> scopeKey) {
    Map<String, String> map = new LinkedHashMap<>();
    Map<String, List<String>> scopedCalls = scopedCallIds(records, callIds, scopeKey);
    Map<String, Integer> nextIndices = new LinkedHashMap<>();
    Map<String, String> currentCallIds = new LinkedHashMap<>();
    Map<String, Boolean> currentClosingFrames = new LinkedHashMap<>();
    // user 标记新模型输入；只有非 meta user 结束真实用户段，延迟结果不撤销声明。
    var pendingInput = new HashSet<String>();
    var pendingOwners = new HashSet<String>();
    for (SourceRecord record : records) {
      if (record == null) {
        continue;
      }
      String scope = scopeKey.apply(record);
      if ("user".equals(record.eventType())) {
        if (!record.metaContext() && pendingOwners.contains(scope)) {
          throw new IllegalArgumentException("TOOL_OWNER_UNAVAILABLE");
        }
        pendingInput.add(scope);
      } else if ("assistant".equals(record.eventType())) {
        pendingInput.remove(scope);
        pendingOwners.remove(scope);
      } else if ("tool_use".equals(record.eventType()) && pendingInput.contains(scope)) {
        pendingOwners.add(scope);
      }
      List<String> scopeCalls = scopedCalls.getOrDefault(scope, List.of());
      if (scopeCalls.isEmpty()) {
        continue;
      }
      int nextAssistantIndex = nextIndices.getOrDefault(scope, 0);
      String currentAssistantCallId = currentCallIds.getOrDefault(scope, "");
      if ("assistant".equals(record.eventType())) {
        currentAssistantCallId =
            scopeCalls.get(Math.min(nextAssistantIndex, scopeCalls.size() - 1));
        nextIndices.put(scope, Math.min(nextAssistantIndex + 1, scopeCalls.size()));
        currentCallIds.put(scope, currentAssistantCallId);
        currentClosingFrames.put(
            scope, TokenAccountant.isUsageClosingFrame(record.callId().orElse("")));
        String owner = currentAssistantCallId;
        for (SourceToolCall toolCall : record.toolCalls()) {
          map.put(toolCall.toolCallId(), owner);
        }
      } else if ("tool_use".equals(record.eventType())) {
        String owner =
            declaredToolOwner(
                scopeCalls,
                nextAssistantIndex,
                pendingInput.contains(scope) ? "" : currentAssistantCallId,
                currentClosingFrames.getOrDefault(scope, false));
        record.callId().ifPresent(toolCallId -> map.put(toolCallId, owner));
      }
    }
    if (!pendingOwners.isEmpty()) {
      throw new IllegalArgumentException("TOOL_OWNER_UNAVAILABLE");
    }
    return map;
  }

  private static String declaredToolOwner(
      List<String> callIds,
      int nextAssistantIndex,
      String currentAssistantCallId,
      boolean currentIsClosingFrame) {
    if (currentAssistantCallId.isBlank()) {
      return callIds.get(Math.min(nextAssistantIndex, callIds.size() - 1));
    }
    if (currentIsClosingFrame && nextAssistantIndex < callIds.size()) {
      return callIds.get(nextAssistantIndex);
    }
    return currentAssistantCallId;
  }

  private static Map<String, List<String>> scopedCallIds(
      List<? extends SourceRecord> records,
      List<String> callIds,
      java.util.function.Function<SourceRecord, String> scopeKey) {
    Map<String, List<String>> scoped = new LinkedHashMap<>();
    int index = 0;
    for (SourceRecord record : records) {
      if (record != null && "assistant".equals(record.eventType()) && index < callIds.size()) {
        scoped
            .computeIfAbsent(scopeKey.apply(record), ignored -> new ArrayList<>())
            .add(callIds.get(index++));
      }
    }
    return scoped;
  }

  static String extractCallId(SourceRecord record, int fallbackIndex) {
    return record.callId().orElse("C" + fallbackIndex);
  }

  static String recordScopeKey(SourceRecord record) {
    return ToolIdentityPlan.associationScope(record);
  }

  static CallScope callScope(SourceRecord record) {
    boolean relationSubagent = relationValue(record, SourceRecordRelation::subagentId).isPresent();
    Optional<String> parentToolCallId =
        relationValue(record, SourceRecordRelation::parentToolCallId);
    boolean parentSpawnTool =
        "spawn_agent"
                .equals(
                    record
                        .toolName()
                        .or(() -> relationValue(record, SourceRecordRelation::parentToolName))
                        .orElse(""))
            && parentToolCallId.isPresent()
            && (record.callId().equals(parentToolCallId)
                || record.toolUseId().equals(parentToolCallId));
    if (relationSubagent && !parentSpawnTool) {
      return CallScope.SUBAGENT;
    }
    return subagentId(record).isPresent() ? CallScope.SUBAGENT : CallScope.MAIN;
  }

  static Optional<String> displaySubagentId(SourceRecord record) {
    return relationValue(record, SourceRecordRelation::subagentId)
        .or(() -> subagentId(record).map(id -> "agent-" + id));
  }

  static Optional<String> toolExecutionSubagentId(SourceRecord record) {
    return displaySubagentId(record);
  }

  private static Optional<String> subagentId(SourceRecord record) {
    String locator = record.locator().replace('\\', '/');
    int marker = locator.lastIndexOf("/subagents/");
    if (marker < 0) {
      return Optional.empty();
    }
    String tail = locator.substring(marker + "/subagents/".length());
    int hash = tail.indexOf('#');
    if (hash >= 0) {
      tail = tail.substring(0, hash);
    }
    int slash = tail.indexOf('/');
    if (slash >= 0) {
      tail = tail.substring(0, slash);
    }
    if (tail.endsWith(".jsonl")) {
      tail = tail.substring(0, tail.length() - ".jsonl".length());
    }
    if (tail.startsWith("agent-")) {
      tail = tail.substring("agent-".length());
    }
    return tail.isBlank() ? Optional.empty() : Optional.of(tail);
  }

  /**
   * 表示 AssistantCallFrame 数据。
   *
   * @param index 顺序索引。
   * @param record 原始记录对象。
   * @param callId 调用标识符。
   * @param scope 调用作用域。
   * @param parentCallId 父调用标识符。
   * @param subagentId subagent 标识符。
   * @param parentToolCallId 父工具调用标识符。
   * @param parentToolName 父工具名。
   */
  private record AssistantCallFrame(
      /* 顺序索引 */
      @PositiveOrZero int index,
      /* 原始记录对象 */
      @NotNull SourceRecord record,
      /* 调用标识符 */
      @NotNull String callId,
      /* 调用作用域 */
      @NotNull CallScope scope,
      /* 父调用标识符 */
      @NotNull Optional<String> parentCallId,
      /* 子代理实例标识符 */
      @NotNull Optional<String> subagentId,
      /* 父工具调用标识符 */
      @NotNull Optional<String> parentToolCallId,
      /* 父工具名 */
      @NotNull Optional<String> parentToolName) {
    public AssistantCallFrame {
      ValidationSupport.validateCanonicalConstructor(
          AssistantCallFrame.class,
          index,
          record,
          callId,
          scope,
          parentCallId,
          subagentId,
          parentToolCallId,
          parentToolName);
    }
  }

  /**
   * 表示 CallBuildContext 数据。
   *
   * @param frames assistant 调用帧列表。
   * @param declaredTools 已确定声明归属的工具标识，包含独立 tool_use 记录。
   */
  private record CallBuildContext(
      /* assistant 调用帧列表 */
      @NotNull List<AssistantCallFrame> frames,
      /* 已确定声明归属的工具标识 */
      @NotNull Map<String, List<String>> declaredTools) {

    private static CallBuildContext create(
        List<? extends SourceRecord> records, List<SourceRecord> assistantMessages) {
      List<AssistantCallFrame> frames = assistantFrames(assistantMessages);
      Map<String, String> declarations = mapToolDeclarations(records, callIds(frames));
      frames = attachParentCallIds(frames, declarations);
      Map<String, List<String>> declaredTools = new LinkedHashMap<>();
      declarations.forEach(
          (id, owner) ->
              declaredTools.computeIfAbsent(owner, ignored -> new ArrayList<>()).add(id));
      return new CallBuildContext(frames, declaredTools);
    }

    public CallBuildContext {
      ValidationSupport.validateCanonicalConstructor(CallBuildContext.class, frames, declaredTools);
      declaredTools = Map.copyOf(declaredTools);
    }

    private static List<AssistantCallFrame> attachParentCallIds(
        List<AssistantCallFrame> frames, Map<String, String> declarations) {
      List<AssistantCallFrame> result = new ArrayList<>(frames.size());
      for (AssistantCallFrame frame : frames) {
        Optional<String> parentCallId =
            frame
                .parentCallId()
                .or(() -> frame.parentToolCallId().map(declarations::get))
                .filter(value -> value != null && !value.isBlank());
        result.add(
            new AssistantCallFrame(
                frame.index(),
                frame.record(),
                frame.callId(),
                frame.scope(),
                parentCallId,
                frame.subagentId(),
                frame.parentToolCallId(),
                frame.parentToolName()));
      }
      return List.copyOf(result);
    }

    private static List<AssistantCallFrame> assistantFrames(List<SourceRecord> assistantMessages) {
      List<AssistantCallFrame> frames = new ArrayList<>();
      Map<String, Integer> subagentCounters = new LinkedHashMap<>();
      for (int index = 0; index < assistantMessages.size(); index++) {
        SourceRecord record = assistantMessages.get(index);
        Optional<String> subagent = displaySubagentId(record);
        Optional<String> parentToolCallId =
            relationValue(record, SourceRecordRelation::parentToolCallId);
        Optional<String> parentToolName =
            relationValue(record, SourceRecordRelation::parentToolName);
        if (subagent.isPresent()) {
          String id = subagent.get();
          int subRound = subagentCounters.merge(id, 1, Integer::sum);
          frames.add(
              new AssistantCallFrame(
                  index + 1,
                  record,
                  id + "-SR" + subRound,
                  CallScope.SUBAGENT,
                  relationValue(record, SourceRecordRelation::parentCallId),
                  Optional.of(id),
                  parentToolCallId,
                  parentToolName));
        } else {
          String callId = extractCallId(record, index + 1);
          frames.add(
              new AssistantCallFrame(
                  index + 1,
                  record,
                  callId,
                  CallScope.MAIN,
                  Optional.empty(),
                  Optional.empty(),
                  Optional.empty(),
                  Optional.empty()));
        }
      }
      return List.copyOf(frames);
    }

    private static List<String> callIds(List<AssistantCallFrame> frames) {
      return frames.stream().map(AssistantCallFrame::callId).toList();
    }
  }

  /**
   * 表示 ExecutionContext 数据。
   *
   * @param frames assistant 调用帧列表。
   * @param toolResultConsumers tool result 消费者映射。
   * @param toolDeclarations tool declaration 归属映射。
   */
  private record ExecutionContext(
      /* assistant 调用帧列表 */
      @NotNull List<AssistantCallFrame> frames,
      /* tool result 消费者映射 */
      @NotNull Map<String, String> toolResultConsumers,
      /* tool declaration 归属映射 */
      @NotNull Map<String, String> toolDeclarations) {

    private static ExecutionContext create(
        List<? extends SourceRecord> records,
        List<SourceRecord> assistantMessages,
        List<NormalizedCall> calls,
        Set<Long> unboundResults) {
      List<String> callIds = calls.stream().map(NormalizedCall::callId).toList();
      List<AssistantCallFrame> frames =
          IntStream.range(0, assistantMessages.size())
              .mapToObj(index -> executionFrame(assistantMessages.get(index), index, callIds))
              .toList();
      List<String> consumerCallIds = callIds.isEmpty() ? CallBuildContext.callIds(frames) : callIds;
      return new ExecutionContext(
          frames,
          mapToolResultConsumers(records, consumerCallIds, unboundResults),
          mapToolDeclarations(records, consumerCallIds));
    }

    public ExecutionContext {
      ValidationSupport.validateCanonicalConstructor(
          ExecutionContext.class, frames, toolResultConsumers, toolDeclarations);
      toolResultConsumers = Map.copyOf(toolResultConsumers);
      toolDeclarations = Map.copyOf(toolDeclarations);
    }

    private static AssistantCallFrame executionFrame(
        SourceRecord record, int zeroBasedIndex, List<String> callIds) {
      int callIndex = zeroBasedIndex + 1;
      String callId =
          zeroBasedIndex < callIds.size()
              ? callIds.get(zeroBasedIndex)
              : extractCallId(record, callIndex);
      Optional<String> subagent = displaySubagentId(record);
      Optional<String> parentToolCallId =
          relationValue(record, SourceRecordRelation::parentToolCallId);
      return new AssistantCallFrame(
          callIndex,
          record,
          callId,
          subagent.isPresent() ? CallScope.SUBAGENT : CallScope.MAIN,
          relationValue(record, SourceRecordRelation::parentCallId),
          subagent,
          parentToolCallId,
          relationValue(record, SourceRecordRelation::parentToolName));
    }
  }

  private static Optional<String> relationValue(
      SourceRecord record, Function<SourceRecordRelation, Optional<String>> getter) {
    SourceRecordRelation relation = record.relation();
    return relation == null ? Optional.empty() : getter.apply(relation);
  }
}
