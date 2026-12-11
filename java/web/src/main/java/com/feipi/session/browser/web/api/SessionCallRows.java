package com.feipi.session.browser.web.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.feipi.session.browser.domain.enums.CallScope;
import com.feipi.session.browser.domain.normalized.CallEvidenceCodec;
import com.feipi.session.browser.domain.normalized.NormalizedCall;
import com.feipi.session.browser.domain.normalized.NormalizedSessionContent;
import com.feipi.session.browser.domain.source.SourceCallEvidence;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 从冻结制品读取响应观察，不读取 Trace 或输出正文。 */
final class SessionCallRows {
  private static final String REPORTED = "provider_reported";
  private static final String UNAVAILABLE = "unavailable";
  private static final int MAX_TOOL_LINKS = 4;

  private SessionCallRows() {}

  /**
   * 当前冻结制品的有界调用清单。
   *
   * @param calls 当前窗口的已确认调用
   * @param callCount 全会话的已确认调用数
   * @param legacyRecordCount 未绑定响应身份的本地记录数
   * @param measuredCallCount 有服务商计量的调用数
   * @param knownTokenTotal 可确认的用量之和，不为缺测补零
   * @param offset 当前窗口在已确认调用序列中的位置
   */
  record Page(
      List<Row> calls,
      long callCount,
      long legacyRecordCount,
      long measuredCallCount,
      long knownTokenTotal,
      long offset) {}

  /**
   * 一次有客户端响应身份观测的模型调用。
   *
   * @param identity 由来源、线程及响应组成的规范身份
   * @param callId 冻结制品中的调用别名
   * @param callKey 本地显示编号
   * @param scope Agent 归属
   * @param threadId 来源线程标识
   * @param protocol 响应协议
   * @param responseId 来源响应标识
   * @param purpose 调用目的，缺证时保持未知
   * @param model 本地记录的模型
   * @param timestamp 来源中的记录时间
   * @param identityEvidence 客户端的响应身份观测
   * @param usage 服务商上报或缺测的分段用量
   * @param request 请求方向的正文及归因入口
   * @param response 响应方向的正文及归因入口
   * @param localTools 已验证本地声明且可定位的工具入口样本
   * @param moreLocalTools 是否还有工具入口可从 Response 查看
   */
  record Row(
      String identity,
      String callId,
      String callKey,
      String scope,
      String threadId,
      String protocol,
      String responseId,
      String purpose,
      String model,
      String timestamp,
      IdentityEvidence identityEvidence,
      Usage usage,
      Direction request,
      Direction response,
      List<LocalTool> localTools,
      boolean moreLocalTools) {}

  /**
   * 客户端观测，不替代服务商调用日志。
   *
   * @param kind 观测类型
   * @param eventIndex 当次来源记录的位置
   * @param observations 指向同一规范身份的来源观测条数，包含重复记录，不是调用数
   */
  record IdentityEvidence(String kind, int eventIndex, int observations) {}

  /**
   * 方向专属入口，兼容重建不代表完整的实际传输内容。
   *
   * @param evidence 实际传输证据状态
   * @param compatibilityContent 本地兼容内容类型
   * @param payloadUrl 精确正文入口
   * @param attributionUrl 精确归因入口
   */
  record Direction(
      String evidence, String compatibilityContent, String payloadUrl, String attributionUrl) {}

  /**
   * 从已有来源事实读取的调用用量。
   *
   * @param status 调用计量是实报、缺测还是冲突
   * @param input 上报的输入总量，缓存计入输入
   * @param fresh 上报的新鲜输入
   * @param cacheRead 上报的缓存读取
   * @param cacheWrite 上报的缓存写入
   * @param output 上报的输出
   * @param total 完整可确认的报告总量
   * @param knownTotal 可确认计量的下界
   * @param unsegmented 已确认但未分项的部分
   * @param provenance 可确认分项的计量来源
   */
  record Usage(
      String status,
      Long input,
      Long fresh,
      Long cacheRead,
      Long cacheWrite,
      Long output,
      Long total,
      Long knownTotal,
      Long unsegmented,
      Map<String, String> provenance) {}

  /**
   * 响应声明下的本地结果入口，不关联实际发送内容。
   *
   * @param id 本地唯一声明的工具标识
   * @param name 安全的工具显示名称
   * @param resultUrl 已记录结果的本地入口；没有明确结果时为空
   * @param evidence 本地重建或缺证
   * @param outputPresence 缺测结果的原生字段形态；不是可读结果
   */
  record LocalTool(
      String id,
      String name,
      String resultUrl,
      String evidence,
      @JsonInclude(JsonInclude.Include.NON_NULL) String outputPresence) {}

  /**
   * 只保留当前窗口用于最终投影的调用。
   *
   * @param call 冻结制品中的调用
   * @param fact 来源响应观测
   * @param usage 已归一的报告用量
   */
  private record Candidate(NormalizedCall call, SourceCallEvidence fact, Usage usage) {}

  static Page read(
      NormalizedSessionContent content,
      String apiBase,
      String visibility,
      long offset,
      int limit,
      String target)
      throws IOException {
    var candidates = new ArrayList<Candidate>(limit);
    long count = 0;
    long legacyCount = 0;
    long measuredCount = 0;
    long total = 0;
    long start = target == null ? offset : -1;
    if (content == null) return new Page(List.of(), 0, 0, 0, 0, start);

    try (var cursor = content.openCursor()) {
      while (cursor.hasNext()) {
        for (var call : cursor.next().calls()) {
          var observed = CallEvidenceCodec.decode(call.attributionCandidates());
          if (observed.isEmpty()) {
            legacyCount++;
            continue;
          }
          var fact = observed.orElseThrow();
          var usage = usage(call, fact.measurement());
          if (usage.knownTotal() != null) {
            measuredCount++;
            total = Math.addExact(total, usage.knownTotal());
          }
          if (start == -1 && (fact.identity().equals(target) || call.callId().equals(target))) {
            start = count;
          }
          if (start >= 0 && count >= start && candidates.size() < limit) {
            candidates.add(new Candidate(call, fact, usage));
          }
          count++;
        }
      }
    }
    var tools =
        candidates.stream()
                .anyMatch(candidate -> !candidate.call().response().toolCallIds().isEmpty())
            ? SessionContentPreviews.read(content)
            : null;
    var rows =
        candidates.stream().map(candidate -> row(apiBase, visibility, candidate, tools)).toList();
    return new Page(rows, count, legacyCount, measuredCount, total, start);
  }

  private static Row row(
      String apiBase, String visibility, Candidate candidate, SessionContentPreviews tools) {
    var call = candidate.call();
    var fact = candidate.fact();
    var local =
        tools == null ? List.<ApiResponses.ResponseToolEvidence>of() : tools.responseTools(call);
    return new Row(
        fact.identity(),
        call.callId(),
        call.callKey(),
        lower(fact.actor()),
        fact.threadId(),
        fact.protocol(),
        fact.responseId(),
        "unknown",
        call.model(),
        call.timestamp().orElse(null),
        new IdentityEvidence("client_observed", fact.eventIndex(), fact.observations()),
        candidate.usage(),
        direction(apiBase, visibility, call, fact, true),
        direction(apiBase, visibility, call, fact, false),
        local.stream()
            .limit(MAX_TOOL_LINKS)
            .map(tool -> localTool(apiBase, visibility, tool))
            .toList(),
        local.size() > MAX_TOOL_LINKS);
  }

  private static LocalTool localTool(
      String apiBase, String visibility, ApiResponses.ResponseToolEvidence tool) {
    // 旧制品可按位置分配复用的裸工具 ID；该别名不证明结果属于本次模型响应。
    if (tool.id().startsWith("normalized-tool:")) {
      return new LocalTool(
          tool.id(), tool.name(), null, "ownership_unverified", tool.outputPresence());
    }
    var resultUrl =
        tool.resultObserved()
            ? apiBase
                + "/payload/"
                + ApiQueryParams.url("tool:result:" + tool.id())
                + "?view=local_results"
                + ("full".equals(visibility) ? "&visibility=full" : "")
            : null;
    return new LocalTool(
        tool.id(),
        tool.name(),
        resultUrl,
        resultUrl == null ? "missing" : "local_reconstruction",
        tool.outputPresence());
  }

  private static Direction direction(
      String apiBase,
      String visibility,
      NormalizedCall call,
      SourceCallEvidence fact,
      boolean request) {
    String kind = request ? "request" : "response";
    String scope = call.scope() == CallScope.SUBAGENT ? "sa:" : "main:";
    String payload = scope + (request ? "req:" : "resp:") + call.callId();
    String query =
        "?call_identity="
            + ApiQueryParams.url(fact.identity())
            + ("full".equals(visibility) ? "&visibility=full" : "");
    return new Direction(
        "missing",
        "local_reconstruction",
        apiBase + "/payload/" + ApiQueryParams.url(payload) + query,
        apiBase + "/attribution/call/" + ApiQueryParams.url(call.callId()) + "/" + kind + query);
  }

  private static Usage usage(NormalizedCall call, SourceCallEvidence.Measurement measurement) {
    if (measurement != SourceCallEvidence.Measurement.REPORTED) {
      return new Usage(
          lower(measurement), null, null, null, null, null, null, null, null, Map.of());
    }
    var amount = call.usage();
    var source = call.usageSource();
    var provenance =
        Map.of(
            "input", precision(source, "inputTokenPrecision"),
            "freshInput", precision(source, "freshInputTokenPrecision"),
            "cacheRead", precision(source, "cacheReadTokenPrecision"),
            "cacheWrite", precision(source, "cacheWriteTokenPrecision"),
            "output", precision(source, "outputTokenPrecision"));
    Long fresh = reported(provenance.get("freshInput"), amount.fresh());
    Long cacheRead = reported(provenance.get("cacheRead"), amount.cacheRead());
    Long cacheWrite = reported(provenance.get("cacheWrite"), amount.cacheWrite());
    Long output = reported(provenance.get("output"), amount.output());
    long segmented = value(fresh) + value(cacheRead) + value(cacheWrite) + value(output);
    Long input = reportedAmount(source, "providerInputTokens");
    long known = input == null ? segmented : input + value(output);
    Long independentlyReported =
        REPORTED.equals(source.get("totalTokenPrecision"))
            ? reportedAmount(source, "providerTotalTokens")
            : null;
    Long total = input != null && output != null ? Long.valueOf(known) : independentlyReported;
    if (total != null && total < known) total = null;
    return new Usage(
        "reported",
        input,
        fresh,
        cacheRead,
        cacheWrite,
        output,
        total,
        total == null ? known : total,
        total == null ? null : total - segmented,
        provenance);
  }

  private static String precision(Map<String, Object> source, String key) {
    return REPORTED.equals(source.get(key)) ? REPORTED : UNAVAILABLE;
  }

  private static Long reportedAmount(Map<String, Object> source, String key) {
    try {
      return source.get(key) instanceof String text ? Long.valueOf(text) : null;
    } catch (NumberFormatException invalid) {
      return null;
    }
  }

  private static Long reported(String precision, long value) {
    return REPORTED.equals(precision) ? value : null;
  }

  private static long value(Long amount) {
    return amount == null ? 0 : amount;
  }

  private static String lower(Enum<?> value) {
    return value.name().toLowerCase(Locale.ROOT);
  }
}
