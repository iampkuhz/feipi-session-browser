package com.feipi.session.browser.application.sessiondetail;

import com.feipi.session.browser.application.analysis.ExecutionTokenLedger;
import com.feipi.session.browser.domain.normalized.NormalizedAgent;
import com.feipi.session.browser.domain.normalized.NormalizedCall;
import com.feipi.session.browser.domain.normalized.NormalizedSessionContent;
import com.feipi.session.browser.domain.source.SourceReadingEvidence;
import com.feipi.session.browser.query.api.PayloadVisibility;
import com.feipi.session.browser.query.api.SensitiveFieldPolicy;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** 仅重放请求调用所属作用域的历史，保持原始载荷不变。 */
public final class CallReadingEvidence {
  private static final String PREFIX = "codex_context_";
  private static final int MAX_REPLACEMENT_EXCERPTS = 8;
  private static final int MAX_ACTIVITY_SOURCES = 100;
  private static final int MAX_ACTIVITY_UNITS = 4096;
  private static final List<String> HISTORY_PARTS =
      List.of("instructions", "user", "assistant", "tool_input", "tool_result", "tool_definitions");
  private static final Pattern HOST_SKILLS =
      Pattern.compile(
          "(?m)^<skills_instructions>[ \\t]*\\R(?:(?:[ \\t]*\\R)*## Host skills[ \\t]*\\R)?"
              + "(?:[ \\t]*\\R)*## Skills[ \\t]*\\R[\\s\\S]*?^</skills_instructions>[ \\t]*$");
  private static final Pattern BASE_SKILLS =
      Pattern.compile("(?m)^#{1,3} (?:Host skills|Skills)[ \\t]*$");
  private static final Pattern LIST = Pattern.compile("(?m)^#{2,4} Available skills[ \\t]*$");

  private static final Pattern REGISTRATION =
      Pattern.compile(
          "(?m)^- ([A-Za-z0-9][A-Za-z0-9_-]*(?::[A-Za-z0-9][A-Za-z0-9_-]*)*): [^\\r\\n]* \\(file: ([^\\r\\n]+)\\)[ \\t]*$");

  private static final Pattern LOADED_SKILL =
      Pattern.compile(
          "\\A<skill>\\R<name>([A-Za-z0-9][A-Za-z0-9_-]*(?::[A-Za-z0-9][A-Za-z0-9_-]*)*)</name>\\R"
              + "<path>([^<>\\r\\n]+)</path>\\R([\\s\\S]+)\\R</skill>\\z");

  private CallReadingEvidence() {}

  /** 只返回结构化线索的归一化位置；不解析当前文件或推断实际启用、读取和外发。 */
  public static List<ResourceSignal> resourceSignals(NormalizedAgent agent, NormalizedCall call) {
    var signals = new ArrayList<ResourceSignal>();
    var declarations = Set.copyOf(call.response().toolCallIds());
    for (int i = 0; i < call.sourceUnits().size() && signals.size() < 100; i++) {
      var unit = call.sourceUnits().get(i);
      var type = unit.get("type");
      if ("tool_use".equals(type)
          && declarations.contains(java.util.Objects.toString(unit.get("id"), ""))
          && unit.get("name") instanceof String name
          && name.startsWith("mcp__")) {
        signals.add(new ResourceSignal("mcp", "declared_name_only", "response", i));
      } else if (agent == NormalizedAgent.CODEX) {
        resourceContext(unit, i).ifPresent(signals::add);
      }
    }
    return List.copyOf(signals);
  }

  private static Optional<ResourceSignal> resourceContext(Map<String, Object> unit, int part) {
    String type = String.valueOf(unit.get("type"));
    String text = PayloadCallContentExtractor.extractTextValue(unit);
    if (text.isBlank() || text.length() > 1_000_000) return Optional.empty();
    if ((PREFIX + "developer").equals(type) && isLoadedSkill(LOADED_SKILL.matcher(text.strip()))) {
      return Optional.of(new ResourceSignal("skill", "definition_in_context", "request", part));
    }
    if (List.of(PREFIX + "base", PREFIX + "session", PREFIX + "developer", PREFIX + "system")
        .contains(type)) {
      var catalog = HOST_SKILLS.matcher(text);
      boolean declared =
          catalog.find() && LIST.matcher(catalog.group()).find()
              || (PREFIX + "base").equals(type)
                  && BASE_SKILLS.matcher(text).find()
                  && LIST.matcher(text).find();
      if (declared)
        return Optional.of(new ResourceSignal("skill", "catalog_in_context", "request", part));
    }
    if ("user".equals(type)
        && "user".equals(unit.get("role"))
        && !PayloadCallContentExtractor.projectInstructions(text).isEmpty()) {
      return Optional.of(
          new ResourceSignal("markdown", "instruction_envelope_only", "request", part));
    }
    return Optional.empty();
  }

  /** 返回结构化来源位置，不把名称、路径、指令包装或参数提升成执行/依赖。 摘要只暴露不透明资源标识，原文沿既有载荷入口按权限回读。 */
  public static ActivitySources activitySources(NormalizedAgent agent, NormalizedCall call) {
    var sources = new ArrayList<ActivitySource>();
    var declarations = Set.copyOf(call.response().toolCallIds());
    var units = call.sourceUnits();
    String scope = call.subagentId().map(id -> "subagent:" + id).orElse(call.scope().getValue());
    String prefix =
        call.scope() == com.feipi.session.browser.domain.enums.CallScope.SUBAGENT ? "sa:" : "main:";
    int scanSize = Math.min(units.size(), MAX_ACTIVITY_UNITS);
    boolean limited = scanSize < units.size();
    // 多确认一个符合条件的条目，恰好达到上限不等于截断。
    for (int index = 0; index < scanSize && sources.size() <= MAX_ACTIVITY_SOURCES; index++) {
      var unit = units.get(index);
      if (agent == NormalizedAgent.CODEX
          && Boolean.TRUE.equals(unit.get(SourceReadingEvidence.MCP_CATALOG_LIMITED))) {
        limited = true;
      }
      if (!(unit.get("source_event_index") instanceof Integer event) || event < 0) continue;
      Object type = unit.get("type");
      String request = prefix + "req:" + call.callId();
      if ("tool_use".equals(type)
          && unit.get("id") instanceof String id
          && declarations.contains(id)) {
        String name = String.valueOf(unit.get("name"));
        String kind = name.startsWith("mcp__") ? "mcp" : "tool";
        sources.add(
            new ActivitySource(
                kind,
                "declared_name_only",
                scope,
                event,
                index,
                0,
                identity(kind, name),
                "tool:input:" + id,
                id));
      } else if (agent == NormalizedAgent.CODEX) {
        addContextSources(sources, unit, scope, event, index, request);
      }
    }
    return new ActivitySources(
        List.copyOf(sources.subList(0, Math.min(sources.size(), MAX_ACTIVITY_SOURCES))),
        limited || sources.size() > MAX_ACTIVITY_SOURCES);
  }

  private static void addContextSources(
      List<ActivitySource> sources,
      Map<String, Object> unit,
      String scope,
      int event,
      int part,
      String payload) {
    String text = PayloadCallContentExtractor.extractTextValue(unit);
    if (text.isBlank() || text.length() > 1_000_000) return;
    if ((PREFIX + "mcp_tool_catalog").equals(unit.get("type"))) {
      sources.add(
          new ActivitySource(
              "mcp",
              "advertised_definition",
              scope,
              event,
              part,
              0,
              identity("mcp", text),
              payload,
              null));
      return;
    }
    var signal = resourceContext(unit, part);
    if (signal.isEmpty()) return;
    switch (signal.get().observation()) {
      case "catalog_in_context" -> {
        var matches = REGISTRATION.matcher(text);
        for (int item = 0; sources.size() <= MAX_ACTIVITY_SOURCES && matches.find(); item++) {
          sources.add(
              new ActivitySource(
                  "skill",
                  "catalog_in_context",
                  scope,
                  event,
                  part,
                  item,
                  identity("skill", matches.group(2)),
                  payload,
                  null));
        }
      }
      case "definition_in_context" -> {
        var skill = LOADED_SKILL.matcher(text.strip());
        if (isLoadedSkill(skill)) {
          sources.add(
              new ActivitySource(
                  "skill",
                  "definition_in_context",
                  scope,
                  event,
                  part,
                  0,
                  identity("skill", skill.group(2)),
                  payload,
                  null));
        }
      }
      case "instruction_envelope_only" -> {
        String envelope = PayloadCallContentExtractor.projectInstructions(text);
        String heading = envelope.lines().findFirst().orElse("");
        if (heading.startsWith("# AGENTS.md instructions for ")) {
          sources.add(
              new ActivitySource(
                  "markdown",
                  "instruction_envelope_only",
                  scope,
                  event,
                  part,
                  0,
                  identity("markdown", heading),
                  payload,
                  null));
        }
      }
      default -> {}
    }
  }

  private static String identity(String kind, String reference) {
    try {
      var digest = java.security.MessageDigest.getInstance("SHA-256");
      return java.util.HexFormat.of()
          .formatHex(
              digest.digest(
                  (kind + "\n" + reference).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  /**
   * 单个调用的有界来源投影。
   *
   * @param items 保留原有顺序和位置的条目
   * @param limited 有未返回的条目，或扫描预算外仍有单元而无法确认完整
   */
  public record ActivitySources(List<ActivitySource> items, boolean limited) {}

  /**
   * 调用拥有的可回读来源片段；资源身份不等同一次执行。
   *
   * @param kind 活动或资源类别
   * @param observation 原生事件实际支持的观测层级
   * @param scope 拥有记录的执行作用域
   * @param eventIndex 原始日志的事件位置
   * @param part 当前调用的来源单元位置
   * @param fragment 同一来源单元内的目录条目位置
   * @param resourceKey 不暴露原路径或名称的资源标识
   * @param payloadId 既有的阅读入口标识
   * @param toolId 工具声明身份，非工具来源为空
   */
  public record ActivitySource(
      String kind,
      String observation,
      String scope,
      int eventIndex,
      int part,
      int fragment,
      String resourceKey,
      String payloadId,
      String toolId) {}

  private static boolean isLoadedSkill(java.util.regex.Matcher envelope) {
    return envelope.matches()
        && !envelope.group(3).contains("<skill>")
        && !envelope.group(3).contains("</skill>");
  }

  /**
   * 来源可定位的三类资源线索，不带正文、文件路径或权限。
   *
   * @param kind 资源线索所属类别
   * @param observation 明确观测类别，不扩大解释为资源执行
   * @param direction 命中的请求或响应方向
   * @param part 当前载荷内的归一化片段位置
   */
  public record ResourceSignal(String kind, String observation, String direction, int part) {}

  /** 判断调用是否具有逐响应计量证据，即使其可见助手正文缺失。 */
  public static boolean hasObservedResponse(NormalizedCall call) {
    return call.sourceUnits().stream()
        .anyMatch(unit -> (PREFIX + "response_usage").equals(unit.get("type")));
  }

  /** 已确认的当次输入计量可单独阅读，不要求有用户正文。 */
  public static boolean hasObservedInputUsage(NormalizedCall call) {
    return call.sourceUnits().stream()
        .anyMatch(unit -> (PREFIX + "input_tokens").equals(unit.get("type")));
  }

  /**
   * 仅对可确认调用和载荷方向的内容返回阅读证据。
   *
   * @param content 不可变会话内容
   * @param entry 已校验的载荷标识与当前文本
   * @param visibility 源文本遮蔽策略
   * @return 可定位到一个 Codex 调用时返回该调用的阅读投影
   * @throws IOException 会话内容重放失败
   */
  public static Optional<View> read(
      NormalizedSessionContent content,
      PayloadLookup.PayloadEntry entry,
      PayloadVisibility visibility)
      throws IOException {
    String id = entry.payloadId();
    var agent = content.header().agent();
    if (agent != NormalizedAgent.CODEX && agent != NormalizedAgent.QODER) return Optional.empty();
    String[] parts = id.split(":", 3);
    if (parts.length != 3 || !List.of("req", "resp").contains(parts[1])) return Optional.empty();
    boolean request = "req".equals(parts[1]);
    NormalizedCall selected =
        switch (parts[0]) {
          case "main", "sa" -> find(content, entry.callId());
          case "round" -> uniqueRoundCall(content, parts[2]);
          default -> null;
        };
    if (selected == null) return Optional.empty();
    if (agent == NormalizedAgent.QODER) {
      var direction =
          request
              ? ExecutionTokenLedger.Direction.REQUEST
              : ExecutionTokenLedger.Direction.RESPONSE;
      var tokens = ExecutionTokenLedger.readingTokens(agent, selected, direction);
      if (tokens.isEmpty()) return Optional.empty();
      var blocks =
          entry.reading().stream()
              .map(text -> new Block("conversation", text.label(), "current", text.text()))
              .toList();
      return Optional.of(new View(blocks, Map.of(), tokens, List.of()));
    }
    String target = selected.callId();
    var replay = new Replay(request, SensitiveFieldPolicy.fromVisibility(visibility));
    try (var cursor = content.openCursor()) {
      seek:
      while (cursor.hasNext()) {
        for (var call : cursor.next().calls()) {
          boolean matched = target.equals(call.callId());
          if (call.scope() == selected.scope() && call.subagentId().equals(selected.subagentId())) {
            replay.accept(call, matched);
          }
          if (matched) break seek;
        }
      }
    }
    if (!request || !replay.currentUserRecorded) {
      for (var text : entry.reading()) {
        replay.blocks.add(new Block("conversation", text.label(), "current", text.text()));
      }
    }
    if (request) {
      replay.configuration();
      replay.tokens.putAll(replay.historyMeasurements);
    } else {
      replay.declarations(selected, "current");
      replay.observedResponse();
    }
    return Optional.of(
        new View(replay.blocks, replay.protocol, replay.tokens, replay.skillNames()));
  }

  private static NormalizedCall uniqueRoundCall(NormalizedSessionContent content, String number)
      throws IOException {
    // PayloadLookup 已校验标识；不把多调用轮次归给单个调用。
    int round = Integer.parseInt(number);
    var reader = new SessionContentReader(content, 0);
    if (round < 1 || round > reader.roundIndex().roundCount()) return null;
    var window = reader.calls(round, 0, 2, call -> call);
    return window.total() == 1 ? window.items().getFirst() : null;
  }

  private static NormalizedCall find(NormalizedSessionContent content, String id)
      throws IOException {
    try (var cursor = content.openCursor()) {
      while (cursor.hasNext()) {
        for (var call : cursor.next().calls()) {
          if (id.equals(call.callId())) return call;
        }
      }
    }
    return null;
  }

  /** 历史继承和压缩替换互斥，避免同一前缀被两套估算重复计入。 */
  private enum HistoryEpoch {
    INITIAL,
    COMPACTED,
    MEASURED_REPLACEMENT
  }

  /** 收集同一作用域的证据，并在压缩处清除历史对话。 */
  private static final class Replay {
    private final boolean request;
    private final SensitiveFieldPolicy policy;
    private final ArrayList<Block> blocks = new ArrayList<>();
    private final Map<String, String> protocol = new LinkedHashMap<>();
    private final Map<String, Long> tokens = new LinkedHashMap<>();
    private final LinkedHashSet<String> dedup = new LinkedHashSet<>();
    private final LinkedHashSet<Block> stable = new LinkedHashSet<>();
    private final LinkedHashSet<String> sessionInstructions = new LinkedHashSet<>();
    private final LinkedHashSet<String> toolResultOccurrences = new LinkedHashSet<>();
    private final LinkedHashSet<String> toolDeclarations = new LinkedHashSet<>();
    private boolean currentUserRecorded;
    private boolean responseUsage;
    private String responseCompaction = "";
    private int replacementExcerpts;
    private final Map<String, Long> historyMeasurements = new LinkedHashMap<>();
    private HistoryEpoch historyEpoch = HistoryEpoch.INITIAL;
    private String latestConfiguration = "";
    private String configurationSource = "";

    private Replay(boolean request, SensitiveFieldPolicy policy) {
      this.request = request;
      this.policy = policy;
    }

    private void accept(NormalizedCall call, boolean target) {
      var resultIds = Set.copyOf(call.request().toolResultIds());
      int sideContextChars = 0;
      for (var unit : call.sourceUnits()) {
        String type = String.valueOf(unit.get("type"));
        String role = String.valueOf(unit.get("role"));
        String text = PayloadCallContentExtractor.extractTextValue(unit);
        if ((PREFIX + "side_context_chars").equals(type)) {
          if (request) sideContextChars = sideContextLength(text);
          continue;
        }
        if (sideContextChars > 0 && !type.startsWith(PREFIX)) {
          if ("user".equals(role)
              && Boolean.TRUE.equals(unit.get("isMeta"))
              && sideContextChars <= text.length()) {
            add(
                "side_context",
                "Side Chat 启动上下文",
                target ? "current" : "reconstructed",
                text.substring(0, sideContextChars));
          }
          sideContextChars = 0;
        }
        if (type.startsWith(PREFIX)) {
          context(type.substring(PREFIX.length()), text, target);
        } else if (request && !Boolean.TRUE.equals(unit.get("isMeta"))) {
          String source = target ? "current" : "reconstructed";
          if ("user".equals(role) && PayloadCallContentExtractor.isToolResult(type)) {
            toolResult(unit, resultIds, source, text);
          } else if ("user".equals(role)
              || (!target
                  && "assistant".equals(role)
                  && List.of("assistant", "response_item").contains(type))) {
            String agents =
                "user".equals(role) ? PayloadCallContentExtractor.projectInstructions(text) : "";
            add("agents", "AGENTS.md", source, agents);
            var visible = new PayloadCallContentExtractor.ReadingText("user".equals(role));
            visible.add(text);
            currentUserRecorded |= target && "user".equals(role) && !visible.text().isBlank();
            add("conversation", "user".equals(role) ? "User" : "Assistant", source, visible.text());
          }
        }
      }
      if (request && !target) declarations(call, "reconstructed");
    }

    private void toolResult(
        Map<String, Object> unit, Set<String> resultIds, String source, String text) {
      String id = PayloadCallContentExtractor.toolResultId(unit);
      if (id.isEmpty() || text.isBlank() || !resultIds.contains(id)) return;
      Object rawKey = unit.get("result_source_unit_key");
      String occurrence =
          rawKey instanceof String key && key.startsWith("tool-result:") ? dedupKey(id, key) : id;
      if (toolResultOccurrences.add(occurrence)) addTool("tool_result", id, source, text, id);
    }

    private static int sideContextLength(String text) {
      try {
        return Math.max(0, Integer.parseInt(text));
      } catch (NumberFormatException invalid) {
        return 0;
      }
    }

    private void declarations(NormalizedCall call, String source) {
      var declared = Set.copyOf(call.response().toolCallIds());
      for (var input : ToolInputContents.inline(call).values()) {
        if (declared.contains(input.id()) && toolDeclarations.add(input.id())) {
          addTool("tool_call", input.name(), source, input.input(), input.id());
        }
      }
    }

    private void context(String type, String text, boolean current) {
      if (type.startsWith("fork_")) {
        if (request && historyEpoch == HistoryEpoch.INITIAL)
          historyMeasurement(type, "fork_", text);
        return;
      }
      if ("compaction_excerpt_user".equals(type) || "compaction_excerpt_assistant".equals(type)) {
        if (request
            && historyEpoch == HistoryEpoch.MEASURED_REPLACEMENT
            && replacementExcerpts < MAX_REPLACEMENT_EXCERPTS) {
          boolean user = "compaction_excerpt_user".equals(type);
          String excerpt = EvidenceExcerpt.conversation(text, user);
          if (!excerpt.isBlank()) {
            replacementExcerpts++;
            add(
                "context_snapshot_excerpt",
                user ? "压缩替换快照 · User" : "压缩替换快照 · Assistant",
                "replacement_history",
                excerpt);
          }
        }
        return;
      }
      if (type.startsWith("compaction_")) {
        if (request && historyEpoch == HistoryEpoch.MEASURED_REPLACEMENT)
          historyMeasurement(type, "compaction_", text);
        return;
      }
      String field =
          switch (type) {
            case "model_provider" -> "modelProvider";
            case "source" -> "source";
            case "originator" -> "originator";
            case "cli_version" -> "cliVersion";
            default -> "";
          };
      if (!field.isEmpty()) {
        protocol.put(field, policy.applyMasking(text));
        return;
      }
      if (List.of(
              "total_tokens",
              "reasoning_tokens",
              "input_tokens",
              "output_tokens",
              "turn_total_tokens")
          .contains(type)) {
        if (current) {
          try {
            long amount = Long.parseLong(text);
            if (amount >= 0) {
              String fieldName =
                  "turn_total_tokens".equals(type)
                      ? "turnTotal"
                      : type.substring(0, type.indexOf('_'));
              tokens.put(fieldName, amount);
            }
          } catch (NumberFormatException ignored) {
            // 不从正文或不完整的快照估算。
          }
        }
        return;
      }
      if (!request) {
        if (current && "response_usage".equals(type)) responseUsage = true;
        if (current && "response_compaction".equals(type)) responseCompaction = text;
        return;
      }
      String source = current ? "current" : "reconstructed";
      if ("boundary".equals(type)) {
        replaceHistory(source, text);
        return;
      }
      switch (type) {
        case "collaboration_instructions", "collaboration_clear" -> {
          latestConfiguration = "collaboration_clear".equals(type) ? "" : text;
          configurationSource = source;
        }
        case "base" -> {
          sessionInstructions.add(text.strip());
          instructions("Base instructions", text, source, true);
        }
        case "session" -> {
          if (sessionInstructions.add(text.strip()))
            instructions("Session instructions", text, source, true);
        }
        case "developer" -> developerInstructions(text, source);
        case "system" -> instructions("System instructions", text, source, false);
        case "session_dynamic_tools" -> sessionTools("Dynamic tools", source, text);
        case "session_additional_tools" -> sessionTools("Additional tools", source, text);
        case "dynamic_tools" -> add("tools", "Dynamic tools", source, text);
        case "additional_tools" -> add("tools", "Additional tools", source, text);
        default -> {}
      }
    }

    private void replaceHistory(String source, String marker) {
      historyEpoch =
          "replacement_history_measured".equals(marker)
              ? HistoryEpoch.MEASURED_REPLACEMENT
              : HistoryEpoch.COMPACTED;
      historyMeasurements.clear();
      replacementExcerpts = 0;
      blocks.removeIf(block -> !stable.contains(block));
      dedup.clear();
      stable.forEach(block -> dedup.add(dedupKey(block.kind(), block.text())));
      toolResultOccurrences.clear();
      toolDeclarations.clear();
      currentUserRecorded = false;
      String snapshot =
          switch (marker) {
            case "replacement_history_measured" -> "按源记录的 replacement_history 估算可辨识片段，不等同于服务商分项。";
            case "replacement_history" -> "源记录含 replacement_history 字段；无可用的替换快照分项。";
            default -> "此记录未提供 replacement_history 字段。";
          };
      add(
          "context_snapshot",
          "上下文压缩边界",
          source,
          "源记录包含 Codex 上下文压缩边界（compacted）。压缩前的对话不再拼接。"
              + snapshot
              + "请比较两次调用各自的输入总量，不用任务累计；无法仅凭这个边界解释完整差额。");
    }

    private void historyMeasurement(String key, String prefix, String evidence) {
      if (!HISTORY_PARTS.contains(key.substring(prefix.length()))
          || historyMeasurements.containsKey(key)
          || !evidence.matches("[0-9]{1,9}:[0-9]{1,9}:[0-9]{1,9}")) return;
      String[] fields = evidence.split(":");
      long items = Long.parseLong(fields[0]);
      long chars = Long.parseLong(fields[1]);
      long estimated = Long.parseLong(fields[2]);
      if (items == 0 || estimated < items || estimated > chars) return;
      historyMeasurements.put(key + "_items", items);
      historyMeasurements.put(key + "_chars", chars);
      historyMeasurements.put(key, estimated);
    }

    private void observedResponse() {
      if (responseUsage && blocks.isEmpty()) {
        add(
            "response_evidence",
            "响应计量证据",
            "current",
            "源记录含当前逐响应 token 用量（token_usage_record），但未记录可见的助手正文或工具声明。");
      }
      if (!responseCompaction.isEmpty()) {
        boolean identity = "identity".equals(responseCompaction);
        Long output = tokens.get("output");
        Long reasoning = tokens.get("reasoning");
        String split = "";
        if (identity && output != null && output > 0) {
          if (reasoning == null) {
            split = "来源未单列推理，压缩和推理各自的份额未知。";
          } else if (reasoning <= output
              && blocks.stream().allMatch(block -> "response_evidence".equals(block.kind()))) {
            tokens.put("compactionOutput", output - reasoning);
            split = "压缩输出按来源报告的总输出减去推理用量计算，不是单独上报的计量。";
          }
        }
        add(
            "response_compaction",
            identity ? "上下文压缩响应" : "相邻压缩事件",
            "current",
            identity
                ? "压缩记录与本次模型响应的 ID 完全一致。这次返回的是上下文压缩产物，不是助手对话正文。" + split
                : "此响应的用量记录后，下一个解析到的事件是压缩（compacted）。相邻不等于已确认该快照是模型响应正文。");
      }
    }

    private void configuration() {
      if (latestConfiguration.isBlank()) return;
      String masked = policy.applyMasking(latestConfiguration).strip();
      if (blocks.stream()
          .anyMatch(
              block ->
                  List.of("instructions", "base_instructions", "agents").contains(block.kind())
                      && block.text().contains(masked))) return;
      add("configuration", "协作模式 Instructions（配置）", configurationSource, latestConfiguration);
    }

    private void sessionTools(String label, String source, String text) {
      int begin = blocks.size();
      add("tools", label, source, text);
      stable.addAll(blocks.subList(begin, blocks.size()));
    }

    private void developerInstructions(String text, String source) {
      if (sessionInstructions.contains(text.strip())) return;
      var envelope = LOADED_SKILL.matcher(text.strip());
      if (isLoadedSkill(envelope)) {
        add("loaded_skill", envelope.group(1), source, envelope.group(3));
      } else {
        instructions("Developer instructions", text, source, false);
      }
    }

    private void instructions(String label, String text, String source, boolean base) {
      int begin = blocks.size();
      String kind = "Base instructions".equals(label) ? "base_instructions" : "instructions";
      var wrapper = HOST_SKILLS.matcher(text);
      if (wrapper.find() && LIST.matcher(wrapper.group()).find()) {
        String captured = wrapper.group();
        add(
            "skills",
            "Skills",
            source,
            captured.substring(captured.indexOf('>') + 1, captured.lastIndexOf('<')).strip());
        add(
            kind,
            label,
            source,
            (text.substring(0, wrapper.start()) + text.substring(wrapper.end())).strip());
      } else {
        var heading = BASE_SKILLS.matcher(text);
        if (base && heading.find() && LIST.matcher(text.substring(heading.start())).find()) {
          add(kind, label, source, text.substring(0, heading.start()).stripTrailing());
          add("skills", "Skills", source, text.substring(heading.start()));
        } else {
          add(kind, label, source, text);
        }
      }
      if (base) stable.addAll(blocks.subList(begin, blocks.size()));
    }

    private void add(String kind, String label, String source, String text) {
      if (text.isBlank()) return;
      String masked = policy.applyMasking(text);
      if (List.of("instructions", "base_instructions", "agents", "skills", "tools").contains(kind)
          && !dedup.add(dedupKey(kind, masked))) return;
      if ("loaded_skill".equals(kind) && !dedup.add(dedupKey(kind, label + '\0' + masked))) return;
      blocks.add(new Block(kind, policy.applyMasking(label), source, masked));
    }

    private void addTool(String kind, String label, String source, String text, String id) {
      if (text.isBlank()) return;
      blocks.add(
          new Block(
              kind,
              policy.applyMasking(label),
              source,
              policy.applyMasking(text),
              policy.applyMasking(id)));
    }

    private static String dedupKey(String kind, String text) {
      return kind + '\0' + text.strip();
    }

    private List<String> skillNames() {
      var names = new LinkedHashSet<String>();
      for (var block : blocks) {
        if (!"skills".equals(block.kind())) continue;
        var heading = LIST.matcher(block.text());
        if (!heading.find()) continue;
        var entries =
            REGISTRATION.matcher(block.text()).region(heading.end(), block.text().length());
        while (entries.find()) names.add(entries.group(1));
      }
      return List.copyOf(names);
    }
  }

  /**
   * 带独立来源标记的阅读片段，不属于原始载荷。
   *
   * @param kind 正文类别
   * @param label 简短展示标签
   * @param source 当前或历史重建证据
   * @param text 已按策略遮蔽的正文
   * @param toolCallId 观测到的关联工具调用标识
   */
  public record Block(String kind, String label, String source, String text, String toolCallId) {
    /** 构造无关联工具调用的阅读片段。 */
    public Block(String kind, String label, String source, String text) {
      this(kind, label, source, text, "");
    }
  }

  /**
   * 单个调用的有序阅读证据与原始协议元数据。
   *
   * @param blocks 阅读片段
   * @param protocol 观测到的提供方、入口类型、客户端和版本
   * @param tokens 单独观测到的输入、输出、总量和推理 token 数
   * @param skillNames 已记录的可用技能名称
   */
  public record View(
      List<Block> blocks,
      Map<String, String> protocol,
      Map<String, Long> tokens,
      List<String> skillNames) {
    /** 保存完整投影的不可变副本。 */
    public View {
      blocks = List.copyOf(blocks);
      protocol = Map.copyOf(protocol);
      tokens = Map.copyOf(tokens);
      skillNames = List.copyOf(skillNames);
    }
  }
}
