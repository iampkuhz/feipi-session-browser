package com.feipi.session.browser.web.api;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.feipi.session.browser.application.analysis.SessionEvidenceLedger;
import com.feipi.session.browser.application.analysis.SessionEvidenceLedger.Record;
import com.feipi.session.browser.application.sessiondetail.CallReadingEvidence.ActivitySource;
import com.feipi.session.browser.application.sessiondetail.SessionContentReader;
import com.feipi.session.browser.domain.normalized.NormalizedAgent;
import com.feipi.session.browser.domain.normalized.NormalizedSessionContent;
import com.feipi.session.browser.query.api.PayloadVisibility;
import com.feipi.session.browser.web.api.SessionDetailApiHandler.LoadedDetail;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/** 以单次冻结会话为边界，为账本里的原生资源位置签发可解引用锚点。 */
final class SessionActivitySourceApi {
  private static final int MAX_LINKS = 512;
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String READ_OBSERVED = "read_result_observed";

  private final NormalizedSessionContent content;
  private final String base;
  private final String cache;
  private final String generation;

  SessionActivitySourceApi(
      LoadedDetail loaded, NormalizedSessionContent content, String generation) {
    this.content = content;
    this.base = loaded.apiBase();
    this.cache = loaded.annotated().detail().cacheKey();
    this.generation = generation;
  }

  LedgerPage links(SessionEvidenceLedger.ReadResult result) {
    var ledger = result.view();
    var rows = new ArrayList<SourceLink>();
    for (var call : ledger.records()) {
      for (var source : call.activitySources()) {
        if (rows.size() == MAX_LINKS) return new LedgerPage(ledger, rows, true);
        rows.add(link(call.callId(), call.callIndex(), source));
      }
    }
    return new LedgerPage(ledger, rows, result.activitySourcesLimited());
  }

  SourceLink link(String callId, int callIndex, ActivitySource source) {
    String handle =
        SessionContentCursor.seal(
            scope(),
            revision(),
            List.of(
                Integer.toString(callIndex),
                callId,
                Integer.toString(source.part()),
                Integer.toString(source.fragment())));
    return new SourceLink(
        callId,
        source.part(),
        source.fragment(),
        base + "/evidence/ledger?source=" + ApiQueryParams.url(handle));
  }

  SourceDetail source(String handle) throws IOException {
    var key = SessionContentCursor.open(handle, scope(), revision());
    if (key.size() != 4) throw new IllegalArgumentException("invalid source handle");
    int index = Integer.parseInt(key.getFirst());
    int part = Integer.parseInt(key.get(2));
    int fragment = Integer.parseInt(key.get(3));
    var values =
        SessionEvidenceLedger.read(content, index, Math.addExact(index, 1)).view().records();
    if (values.size() != 1 || !values.getFirst().callId().equals(key.get(1)))
      throw new IllegalArgumentException("source call no longer available");
    var call = values.getFirst();
    var source =
        call.activitySources().stream()
            .filter(item -> item.part() == part && item.fragment() == fragment)
            .findFirst()
            .orElseThrow(() -> new IllegalArgumentException("source part no longer available"));
    String payload = base + "/payload/" + ApiQueryParams.url(source.payloadId());
    return new SourceDetail(call.callId(), source, payload, toolObservation(call, source));
  }

  private ToolObservation toolObservation(Record call, ActivitySource source) throws IOException {
    if (source.toolId() == null) return null;
    var reader = new SessionContentReader(content, 0);
    String server = "mcp".equals(source.kind()) ? "missing_server_evidence" : null;
    var tool = reader.findTool(call.callId(), source.toolId());
    if (tool.isEmpty())
      return new ToolObservation("not_confirmed", List.of(), false, null, null, null, null, server);
    String result = "tool:result:" + source.toolId();
    var observed = reader.localResults(result, PayloadVisibility.STANDARD);
    var links =
        observed.occurrences().stream()
            .filter(
                item ->
                    "confirmed".equals(item.identity())
                        && "available".equals(item.content().state()))
            .map(
                item ->
                    SessionLocalResultPayload.occurrenceLink(
                        base, generation, cache, result, item.occurrenceId()))
            .toList();
    boolean complete =
        observed.nextCursor() == null
            && "complete".equals(observed.coverage())
            && observed.occurrences().size() == links.size();
    var execution = tool.orElseThrow();
    boolean noRecordedFailure = execution.status().isEmpty() && execution.exitCode().orElse(0) == 0;
    String file =
        complete && links.size() == 1 && noRecordedFailure
            ? readResource(reader, call, source)
            : null;
    boolean skill = file != null && file.endsWith("/SKILL.md");
    return new ToolObservation(
        links.isEmpty() ? "not_confirmed" : "client_result_observed",
        links,
        complete,
        file == null ? null : resourceKey("markdown", file),
        file == null ? null : READ_OBSERVED,
        skill ? resourceKey("skill", file) : null,
        skill ? READ_OBSERVED : null,
        server);
  }

  private String readResource(SessionContentReader reader, Record call, ActivitySource source)
      throws IOException {
    if (content.header().agent() != NormalizedAgent.CLAUDE_CODE) return null;
    var exact = reader.findCall(call.callId());
    if (exact.isEmpty() || source.part() >= exact.orElseThrow().sourceUnits().size()) return null;
    var unit = exact.orElseThrow().sourceUnits().get(source.part());
    if (!"Read".equals(unit.get("name"))
        || !(unit.get("input") instanceof String args)
        || args.length() > 8192) return null;
    try {
      var input = JSON.readTree(args);
      if (input == null || !input.path("file_path").isTextual()) return null;
      String path = input.path("file_path").asText();
      if (!path.startsWith("/") || !(path.endsWith(".md") || path.endsWith(".markdown")))
        return null;
      return path;
    } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) {
      return null;
    }
  }

  private static String resourceKey(String kind, String path) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest((kind + "\n" + path).getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private String scope() {
    return base + "|ledger-activity-source";
  }

  private String revision() {
    return generation == null ? cache : generation + "|" + cache;
  }

  /**
   * 维持旧账本字段，附有界的来源导航。
   *
   * @param ledger 已选调用与旧账本统计
   * @param sourceLinks 能回查的原生来源
   * @param sourceLinksLimited 单个调用的来源投影或整页导航未能返回全部来源
   */
  record LedgerPage(
      @JsonUnwrapped SessionEvidenceLedger.View ledger,
      List<SourceLink> sourceLinks,
      boolean sourceLinksLimited) {}

  /**
   * 同一冻结制品中的调用片段导航。
   *
   * @param callId 拥有片段的调用
   * @param part 调用中的原生片段位置
   * @param fragment 同一片段中的条目
   * @param sourcePath 精确源观测的读取地址
   */
  record SourceLink(String callId, int part, int fragment, String sourcePath) {}

  /**
   * 资源或工具的可回读证据，不泄露本机文件路径。
   *
   * @param callId 片段的拥有者
   * @param source 该片段的原生位置和观测层级
   * @param payloadPath 既有原文阅读入口
   * @param toolObservation 工具特有的结果观测或缺证状态
   */
  record SourceDetail(
      String callId, ActivitySource source, String payloadPath, ToolObservation toolObservation) {}

  /**
   * 客户端观察到的可定位结果，不等同服务端执行或模型使用。
   *
   * @param outcome 已确认客户端结果或缺证状态
   * @param occurrences 各独立工具结果的有界回读入口
   * @param complete 当前已知结果目录是否全部扫描并可核验
   * @param markdownKey 专用阅读工具带回结果的文件标识，不直接输出文件路径
   * @param markdownObservation 文件阅读结果被客户端观察到时的有限结论
   * @param skillKey 读取目标为 SKILL.md 时的资源标识，不直接输出文件路径
   * @param skillObservation 已观察到的 Skill 文件结果，不代表启用、采纳或实际外发
   * @param serverExecution 缺服务端证据时明确标记，不从客户端结果推断
   */
  record ToolObservation(
      String outcome,
      List<String> occurrences,
      boolean complete,
      String markdownKey,
      String markdownObservation,
      String skillKey,
      String skillObservation,
      String serverExecution) {}
}
