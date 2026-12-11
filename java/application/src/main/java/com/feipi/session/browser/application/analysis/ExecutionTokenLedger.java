package com.feipi.session.browser.application.analysis;

import com.feipi.session.browser.application.sessiondetail.PayloadCallContentExtractor;
import com.feipi.session.browser.domain.normalized.NormalizedAgent;
import com.feipi.session.browser.domain.normalized.NormalizedCall;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 对同一会话或导入内的唯一逻辑调用按方向对账，不按载荷或工具结果引用计量。 */
public final class ExecutionTokenLedger {
  private static final String REPORTED = "provider_reported";

  private ExecutionTokenLedger() {}

  /** 调用计量的方向。 */
  public enum Direction {
    REQUEST,
    RESPONSE
  }

  /**
   * 方向计量。缺测为 null；缓存和推理是子项，不额外计入 total。
   *
   * <p>目前三源均无排他的精确片段分配，故完整方向的全部总量为残差。
   *
   * @param total 方向已完整上报的总用量，缺完整分母时为空
   * @param knownLowerBound 完整分母缺失时仍可确认的实报下限
   * @param fresh 来源明确单列的非缓存输入用量
   * @param cacheRead 来源单列的缓存读取用量，未上报为空
   * @param cacheWrite 来源单列的缓存写入用量，未上报为空
   * @param reasoning 已上报且未超出输出总量的推理用量
   * @param estimatedTokens 当前可见对话的本地估算，缺正文为空，不参与归因
   */
  public record Measurement(
      Long total,
      Long knownLowerBound,
      Long fresh,
      Long cacheRead,
      Long cacheWrite,
      Long reasoning,
      Long estimatedTokens) {
    /** 无完整分母时不提供数值残差。 */
    public Long residual() {
      return total;
    }
  }

  /**
   * 账本只接收真实归一化调用；同一调用的阅读窗口应复用相同身份。
   *
   * @param callId 当前内容范围内的归一化调用标识
   * @param ownerScope 当前对象的独占归属作用域
   * @param request 请求方向的计量
   * @param response 响应方向的计量
   * @param reasoningEvidence 独立导入已校验推理用量的来源位置
   */
  public record CallUsage(
      String callId,
      String ownerScope,
      Measurement request,
      Measurement response,
      Map<String, Object> reasoningEvidence) {}

  /**
   * 聚合覆盖分母限于完整方向；部分实报另列，绝不扣入残差。
   *
   * @param completeRecords 有完整方向分母的记录数
   * @param records 所选方向的全部记录数，包含缺测
   * @param total 方向已完整上报的总用量，缺完整分母时为空
   * @param located 在完整分母内具有精确片段证据的用量
   * @param residual 完整分母扣减精确片段归因后的残差
   * @param coverage 精确归因占完整分母的比例，分母为空或零时为空
   * @param partialKnown 不完整方向的部分实报下限之和
   * @param estimatedTokens 可见对话估算之和，没有估算时为空
   * @param estimatedRecords 有可见对话估算的记录数
   * @param missingRecords 缺完整方向分母的记录数
   * @param missingRecordRatio 按记录数计算的分母缺测比例，空窗口时为空
   * @param unlocatedRatio 未定位用量占已知非零分母的比例
   */
  public record Distribution(
      int completeRecords,
      int records,
      Long total,
      long located,
      Long residual,
      Double coverage,
      Long partialKnown,
      Long estimatedTokens,
      int estimatedRecords,
      int missingRecords,
      Double missingRecordRatio,
      Double unlocatedRatio) {}

  /** 以归一化调用的拥有作用域构造账目，父引用不参与计量。 */
  public static CallUsage measure(NormalizedAgent agent, NormalizedCall call) {
    var usage = call.usage();
    var source = call.usageSource();
    Long read = reported(source, "cacheReadTokenPrecision", usage.cacheRead());
    Long write = reported(source, "cacheWriteTokenPrecision", usage.cacheWrite());
    Long input = amount(source.get("providerInputTokens"));
    if (!REPORTED.equals(source.get("inputTokenPrecision"))) input = null;
    boolean inclusive = input != null || agent == NormalizedAgent.CODEX;
    // 包含缓存的总额减去已知子项并不成为独立上报的 fresh。
    Long fresh = inclusive ? null : reported(source, "freshInputTokenPrecision", usage.fresh());
    Long known = sum(fresh, read, write);
    if (!inclusive && fresh != null && read != null && write != null) input = known;
    Long output = reported(source, "outputTokenPrecision", usage.output());
    if (agent == NormalizedAgent.CODEX) {
      if (input == null) input = codexAmount(call, "input_tokens");
      if (output == null) output = codexAmount(call, "output_tokens");
    }
    Map<?, ?> claudeEvidence =
        agent == NormalizedAgent.CLAUDE_CODE
                && source.get("claudeTerminalUsage") instanceof Map<?, ?> evidence
                && REPORTED.equals(evidence.get("precision"))
            ? evidence
            : null;
    Long reasoning =
        switch (agent) {
          case CLAUDE_CODE ->
              claudeEvidence == null ? null : amount(source.get("claudeReasoningOutputTokens"));
          case CODEX -> codexAmount(call, "reasoning_tokens");
          case QODER -> amount(source.get("qoderReasoningOutputTokens"));
        };
    if (output == null || reasoning == null || reasoning > output) reasoning = null;
    Map<String, Object> reasoningEvidence = null;
    if (reasoning != null && claudeEvidence != null) {
      reasoningEvidence = new LinkedHashMap<>();
      for (String key :
          List.of(
              "precision",
              "cliVersion",
              "field",
              "startLine",
              "assistantLine",
              "terminalLine",
              "stopLine")) {
        if (claudeEvidence.containsKey(key)) reasoningEvidence.put(key, claudeEvidence.get(key));
      }
      reasoningEvidence.put("unclassifiedOutput", output - reasoning);
    }
    String scope = call.subagentId().map(id -> "subagent:" + id).orElse(call.scope().getValue());
    boolean codex = agent == NormalizedAgent.CODEX;
    return new CallUsage(
        call.callId(),
        scope,
        new Measurement(
            input,
            input == null ? known : input,
            fresh,
            read,
            write,
            null,
            PayloadCallContentExtractor.inlineTextEstimate(call, true, codex)),
        new Measurement(
            output,
            output,
            null,
            null,
            null,
            reasoning,
            PayloadCallContentExtractor.inlineTextEstimate(call, false, codex)),
        reasoningEvidence == null ? null : Map.copyOf(reasoningEvidence));
  }

  /** 返回现有阅读 API 使用的方向总量和已确证的推理子项。 */
  public static Map<String, Long> readingTokens(
      NormalizedAgent agent, NormalizedCall call, Direction direction) {
    var measured = measure(agent, call);
    var tokens = new LinkedHashMap<String, Long>();
    Measurement selected =
        direction == Direction.REQUEST ? measured.request() : measured.response();
    if (selected.total() != null) {
      tokens.put(direction == Direction.REQUEST ? "input" : "output", selected.total());
    }
    if (selected.reasoning() != null) tokens.put("reasoning", selected.reasoning());
    return Map.copyOf(tokens);
  }

  /** 按拥有作用域过滤（null 表示全部），各 CallRef 在本会话内至多计一次。 */
  public static Distribution summarize(
      List<CallUsage> ledger, Direction direction, String ownerScope) {
    var unique = new LinkedHashMap<String, CallUsage>();
    for (var call : ledger) {
      var previous = unique.putIfAbsent(call.callId(), call);
      if (previous != null && !Objects.equals(previous, call)) {
        throw new IllegalArgumentException("conflicting measures for one call");
      }
    }
    int records = 0;
    int complete = 0;
    long total = 0;
    Long partial = null;
    Long estimated = null;
    int estimatedRecords = 0;
    for (var call : unique.values()) {
      if (ownerScope != null && !ownerScope.equals(call.ownerScope())) continue;
      records++;
      var measure = direction == Direction.REQUEST ? call.request() : call.response();
      if (measure.estimatedTokens() != null) {
        estimated = sum(estimated, measure.estimatedTokens());
        estimatedRecords++;
      }
      if (measure.total() != null) {
        complete++;
        total = Math.addExact(total, measure.total());
      } else {
        partial = sum(partial, measure.knownLowerBound());
      }
    }
    Long denominator = complete == 0 ? null : total;
    return new Distribution(
        complete,
        records,
        denominator,
        0,
        denominator,
        total > 0 ? 0.0 : null,
        partial,
        estimated,
        estimatedRecords,
        records - complete,
        records == 0 ? null : (double) (records - complete) / records,
        total > 0 ? 1.0 : null);
  }

  private static Long sum(Long... counts) {
    long total = 0;
    boolean known = false;
    for (Long count : counts) {
      if (count != null) {
        known = true;
        total = Math.addExact(total, count);
      }
    }
    return known ? total : null;
  }

  private static Long reported(Map<String, Object> source, String field, long value) {
    return REPORTED.equals(source.get(field)) ? value : null;
  }

  private static Long codexAmount(NormalizedCall call, String name) {
    Long found = null;
    for (var unit : call.sourceUnits()) {
      if (!("codex_context_" + name).equals(unit.get("type"))) continue;
      Long next = amount(unit.get("text"));
      if (next == null || (found != null && !found.equals(next))) return null;
      found = next;
    }
    return found;
  }

  private static Long amount(Object raw) {
    if (!(raw instanceof String text)) return null;
    try {
      long value = Long.parseLong(text);
      return value >= 0 ? value : null;
    } catch (NumberFormatException ignored) {
      return null;
    }
  }
}
