package com.feipi.session.browser.web.api;

import com.feipi.session.browser.application.sessiondetail.CallReadingEvidence;
import com.feipi.session.browser.application.sessiondetail.PayloadCallContentExtractor;
import com.feipi.session.browser.application.sessiondetail.PayloadLookup;
import com.feipi.session.browser.application.sessiondetail.ToolInputContents;
import com.feipi.session.browser.domain.enums.CallScope;
import com.feipi.session.browser.domain.normalized.NormalizedCall;
import com.feipi.session.browser.domain.normalized.NormalizedCallUsage;
import com.feipi.session.browser.domain.normalized.NormalizedToolExecution;
import com.feipi.session.browser.domain.source.SourceToolObservation;
import com.feipi.session.browser.index.api.IndexQueryException;
import com.feipi.session.browser.index.api.query.ContentRoundIndex;
import com.feipi.session.browser.query.api.CallRound;
import com.feipi.session.browser.query.api.PayloadVisibility;
import com.feipi.session.browser.query.api.SensitiveFieldPolicy;
import com.feipi.session.browser.web.IndexSnapshotGuard;
import com.feipi.session.browser.web.api.ApiResponses.AttributionData;
import com.feipi.session.browser.web.api.ApiResponses.AttributionResponse;
import com.feipi.session.browser.web.api.ApiResponses.BucketDetailResponse;
import com.feipi.session.browser.web.api.ApiResponses.CallSummary;
import com.feipi.session.browser.web.api.ApiResponses.CallUsage;
import com.feipi.session.browser.web.api.ApiResponses.PayloadNotFoundResponse;
import com.feipi.session.browser.web.api.ApiResponses.PayloadResponse;
import com.feipi.session.browser.web.api.ApiResponses.RoundResponse;
import com.feipi.session.browser.web.api.ApiResponses.RoundSummary;
import com.feipi.session.browser.web.api.ApiResponses.ToolExecutionSummary;
import com.feipi.session.browser.web.api.SessionApiService.SessionApiContext;
import com.feipi.session.browser.web.api.SessionApiService.SessionDataException;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * JSON API 端点路由处理器。
 *
 * <p>处理所有 {@code /api/sessions/{agent}/{sessionId}/*} 请求：payload、round、attribution 和 bucket-detail
 * API。 每个端点使用 typed request/response，无 {@code Map} 响应。
 *
 * <p>校验放置：
 *
 * <ul>
 *   <li>路径参数（agent、sessionId、roundIndex 等）在路由层解析并校验一次。
 *   <li>use case 信任已验证的 typed request。
 *   <li>数据库约束和 domain 不变量不在本层重复校验。
 * </ul>
 *
 * <p>统一错误 envelope：{@code {"error": "<code>", "message": "<description>"}}, HTTP status 决定错误类别。
 */
public final class SessionApiHandler {

  private static final Logger LOG = LoggerFactory.getLogger(SessionApiHandler.class);
  private static final String ERROR_BAD_REQUEST = "bad_request";
  private static final String ERROR_NOT_FOUND = "not_found";
  private static final String MESSAGE_SESSION_NOT_FOUND = "session not found";
  private static final String ATTRIBUTION_KIND_REQUEST = "request";
  private static final String ATTRIBUTION_KIND_RESPONSE = "response";

  private final SessionApiService apiService;
  private final SessionRequestWireTrace wireTrace;

  /**
   * 创建 API 处理器。
   *
   * @param apiService 会话 API 数据服务
   */
  public SessionApiHandler(SessionApiService apiService) {
    this(apiService, Optional.empty());
  }

  /**
   * 创建个人会话处理器，独立导入不装配本机请求证据。
   *
   * @param apiService 从个人索引加载会话的数据服务
   * @param root 显式配置的本机 Codex Trace 根
   * @return 个人会话处理器
   */
  public static SessionApiHandler forPersonalSessions(
      SessionApiService apiService, Optional<Path> root) {
    return new SessionApiHandler(
        apiService,
        root.map(path -> (thread, response) -> CodexWireTrace.read(path, thread, response)));
  }

  SessionApiHandler(SessionApiService apiService, Optional<SessionRequestWireTrace.Lookup> lookup) {
    this.apiService = Objects.requireNonNull(apiService, "apiService 不得为 null");
    this.wireTrace = new SessionRequestWireTrace(lookup);
  }

  /**
   * 处理 payload API。
   *
   * <p>返回指定 payload_id 的内容。
   *
   * @param ctx Javalin 请求上下文
   * @param agent agent 标识
   * @param sessionId 会话标识
   * @param payloadId payload 标识符
   */
  public void handlePayload(Context ctx, String agent, String sessionId, String payloadId) {
    if (payloadId.isBlank()) {
      ApiSessionDetails.sendError(
          ctx, HttpStatus.BAD_REQUEST, ERROR_BAD_REQUEST, "payload_id 不得为空");
      return;
    }

    executeWithExceptionHandling(
        ctx,
        agent,
        sessionId,
        "payload",
        () -> {
          if ("local_results".equals(ctx.queryParam("view"))) {
            var context =
                apiService.getContext(
                    agent + ":" + sessionId, ApiQueryParams.payloadVisibility(ctx));
            if (context.isEmpty()) {
              ApiSessionDetails.sendError(
                  ctx, HttpStatus.NOT_FOUND, ERROR_NOT_FOUND, MESSAGE_SESSION_NOT_FOUND);
              return;
            }
            SessionLocalResultPayload.send(ctx, context.get(), payloadId, this::encodePayload);
            return;
          }
          Optional<SessionApiContext> ctxOpt = loadContextOrSend(ctx, agent, sessionId);
          if (ctxOpt.isEmpty()) {
            return;
          }

          SessionApiContext sessionCtx = ctxOpt.get();
          PayloadLookup lookup = sessionCtx.payloadLookup();
          var reader =
              sessionCtx.artifact() == null && sessionCtx.content() != null
                  ? sessionCtx.contentReader()
                  : null;
          Optional<PayloadLookup.PayloadEntry> entryOpt =
              reader != null
                  ? reader.payload(payloadId, sessionCtx.detail().visibility())
                  : lookup.lookup(payloadId);

          if (entryOpt.isEmpty()) {
            List<String> availableIds = lookup == null ? List.of() : lookup.allPayloadIds();
            List<String> sample = availableIds.subList(0, Math.min(availableIds.size(), 10));
            ctx.status(HttpStatus.NOT_FOUND);
            ctx.json(
                new PayloadNotFoundResponse(
                    ERROR_NOT_FOUND, "payload " + payloadId + " not found", sample));
            return;
          }
          String identity = ctx.queryParam("call_identity");
          if (identity != null) {
            var call =
                reader == null
                    ? sessionCtx.findCall(entryOpt.get().callId())
                    : reader.findCall(entryOpt.get().callId());
            if (!matchesObservedCall(call, identity)) {
              ApiSessionDetails.sendError(
                  ctx,
                  HttpStatus.NOT_FOUND,
                  ERROR_NOT_FOUND,
                  "payload does not match observed call");
              return;
            }
          }

          var response =
              encodePayload(
                  sessionCtx, entryOpt.get(), reader == null ? null : reader.roundIndex());
          if (response.wireTrace() != null) ctx.header("Cache-Control", "no-store");
          ctx.json(response);
        });
  }

  private PayloadResponse encodePayload(
      SessionApiContext session, PayloadLookup.PayloadEntry entry, ContentRoundIndex roundIndex)
      throws IOException {
    return payloadResponse(session, entry, roundIndex, wireTrace.read(session, entry, roundIndex));
  }

  /** 保持非 opt-in 与显式结果视图的原文、Copy 和安全阅读合同一致。 */
  static PayloadResponse payloadResponse(
      SessionApiContext sessionCtx, PayloadLookup.PayloadEntry entry, ContentRoundIndex roundIndex)
      throws IOException {
    return payloadResponse(sessionCtx, entry, roundIndex, null);
  }

  private static PayloadResponse payloadResponse(
      SessionApiContext sessionCtx,
      PayloadLookup.PayloadEntry entry,
      ContentRoundIndex roundIndex,
      ApiResponses.RequestWireTrace requestWireTrace)
      throws IOException {
    boolean available = !entry.content().isEmpty();
    String outputPresence = null;
    ApiResponses.ToolResultEvidence toolResult = null;
    if (entry.kind() == com.feipi.session.browser.query.api.PayloadSourceKind.TOOL_RESULT) {
      var content =
          sessionCtx.content() != null
              ? sessionCtx.content()
              : com.feipi.session.browser.domain.normalized.NormalizedSessionContent.fromArtifact(
                  sessionCtx.artifact());
      var previews = SessionContentPreviews.read(content, entry.callId());
      available = previews.hasToolResult(entry.callId());
      if (available)
        toolResult =
            previews.toolResultEvidence(resultDeclaringResponse(sessionCtx, previews, roundIndex));
      else outputPresence = previews.resultOutputPresence(entry.callId());
    }
    var evidence =
        sessionCtx.content() == null
            ? Optional.<CallReadingEvidence.View>empty()
            : CallReadingEvidence.read(
                sessionCtx.content(), entry, sessionCtx.detail().visibility());
    var protocol = evidence.map(CallReadingEvidence.View::protocol).orElse(Map.of());
    var tokens = evidence.map(CallReadingEvidence.View::tokens).orElse(Map.of());
    available |=
        switch (entry.kind()) {
          case LLM_REQUEST, SUBAGENT_REQUEST -> tokens.containsKey("input");
          case LLM_RESPONSE, SUBAGENT_RESPONSE -> tokens.containsKey("output");
          default -> false;
        };
    var blocks =
        evidence
            .map(CallReadingEvidence.View::blocks)
            .orElseGet(
                () ->
                    entry.reading().stream()
                        .map(
                            block ->
                                new CallReadingEvidence.Block(
                                    "conversation", block.label(), "current", block.text()))
                        .toList());
    return new PayloadResponse(
        entry.payloadId(),
        entry.kind().name().toLowerCase(),
        entry.callId(),
        entry.content(),
        entry.truncated(),
        ApiResponses.SCHEMA_VERSION,
        entry.content(),
        available || !blocks.isEmpty() ? "available" : "missing",
        blocks.stream()
            .map(
                block -> {
                  String html =
                      com.feipi.session.browser.web.template.SafeMarkdownRenderer.readingHtml(
                          block.text());
                  return new ApiResponses.PayloadReadingBlock(
                      block.kind(),
                      block.source(),
                      block.label(),
                      html.isEmpty() ? block.text() : "",
                      html,
                      block.toolCallId(),
                      block.text().codePointCount(0, block.text().length()),
                      "context_snapshot_excerpt".equals(block.kind())
                          ? 0
                          : SessionDetailParityAnalyzer.estimateTokens(block.text()));
                })
            .toList(),
        entry.unconfirmedContext(),
        protocol.getOrDefault("modelProvider", ""),
        protocol.getOrDefault("source", ""),
        protocol.getOrDefault("originator", ""),
        protocol.getOrDefault("cliVersion", ""),
        tokens,
        evidence.map(CallReadingEvidence.View::skillNames).orElse(List.of()),
        toolResult,
        responsePayloadTools(sessionCtx, entry),
        requestWireTrace,
        outputPresence);
  }

  private static ApiResponses.DeclaringResponse resultDeclaringResponse(
      SessionApiContext session, SessionContentPreviews previews, ContentRoundIndex roundIndex) {
    var evidence = previews.resultDeclaration();
    if (evidence.isEmpty() || session.content() == null) return null;
    var declaration = evidence.get();
    int round;
    try {
      var index =
          roundIndex == null
              ? ContentRoundIndex.build(session.content(), session.sessionRow().userMessageCount())
              : roundIndex;
      round = index.roundIndexForCall(declaration.callId()).orElse(0);
    } catch (IOException unavailable) {
      // 定位证据不能让已经找到的工具结果正文消失。
      return null;
    }
    if (round < 1) return null;
    String prefix = declaration.scope() == CallScope.SUBAGENT ? "sa:resp:" : "main:resp:";
    return new ApiResponses.DeclaringResponse(
        prefix + declaration.callId(),
        declaration.callId(),
        declaration.callKey(),
        declaration.scope().getValue(),
        round);
  }

  private static List<ApiResponses.ResponseToolEvidence> responsePayloadTools(
      SessionApiContext session, PayloadLookup.PayloadEntry entry) throws IOException {
    if (session.content() == null) return List.of();
    var call =
        switch (entry.kind()) {
          case LLM_RESPONSE, SUBAGENT_RESPONSE -> responsePayloadCall(session, entry);
          default -> Optional.<NormalizedCall>empty();
        };
    if (call.isEmpty() || call.get().response().toolCallIds().isEmpty()) return List.of();
    return SessionContentPreviews.read(session.content()).responseTools(call.get());
  }

  private static Optional<NormalizedCall> responsePayloadCall(
      SessionApiContext session, PayloadLookup.PayloadEntry entry) throws IOException {
    if (entry.payloadId().startsWith("round:resp:")) {
      int round = Integer.parseInt(entry.payloadId().substring("round:resp:".length()));
      var reader = session.contentReader();
      if (round < 1 || round > reader.roundIndex().roundCount()) return Optional.empty();
      var window = reader.calls(round, 0, 2, call -> call);
      return window.total() == 1 ? Optional.of(window.items().getFirst()) : Optional.empty();
    }
    boolean subagent =
        entry.kind() == com.feipi.session.browser.query.api.PayloadSourceKind.SUBAGENT_RESPONSE;
    if (!entry.payloadId().equals((subagent ? "sa:resp:" : "main:resp:") + entry.callId()))
      return Optional.empty();
    if (session.artifact() != null)
      return session
          .findCall(entry.callId())
          .filter(call -> subagent == (call.scope() == CallScope.SUBAGENT));
    // 不为直接命中的响应重建轮次索引；没有工具时也不扫描结果投影。
    try (var cursor = session.content().openCursor()) {
      while (cursor.hasNext()) {
        for (var call : cursor.next().calls()) {
          if (entry.callId().equals(call.callId()))
            return subagent == (call.scope() == CallScope.SUBAGENT)
                ? Optional.of(call)
                : Optional.empty();
        }
      }
    }
    return Optional.empty();
  }

  /**
   * 处理 round lazy-load API。
   *
   * <p>返回指定轮次的结构化摘要数据。
   *
   * @param ctx Javalin 请求上下文
   * @param agent agent 标识
   * @param sessionId 会话标识
   * @param roundIndex 轮次序号（1-based，已由路由层校验）
   */
  public void handleRound(Context ctx, String agent, String sessionId, int roundIndex) {
    if (ctx.queryParam("cursor") != null
        || ctx.queryParam("limit") != null
        || ctx.queryParam("target") != null) {
      handleContentRound(ctx, agent, sessionId, roundIndex, true);
      return;
    }
    Optional<SessionApiContext> contentContext = loadContextOrSend(ctx, agent, sessionId);
    if (contentContext.isEmpty()) return;
    if (contentContext.get().artifact() == null && contentContext.get().content() != null) {
      handleContentRound(ctx, agent, sessionId, roundIndex, true);
      return;
    }
    executeWithRound(
        ctx,
        agent,
        sessionId,
        roundIndex,
        "round",
        (sessionCtx, round, roundCalls) -> {
          RoundSummary summary = buildRoundSummary(round, roundCalls, sessionCtx);
          ctx.json(new RoundResponse(roundIndex, summary, ApiResponses.SCHEMA_VERSION));
        });
  }

  private void handleContentRound(
      Context ctx, String agent, String sessionId, int roundIndex, boolean paged) {
    executeWithExceptionHandling(
        ctx,
        agent,
        sessionId,
        "round",
        () -> {
          var context = loadContextOrSend(ctx, agent, sessionId);
          if (context.isEmpty()) return;
          var session = context.get();
          if (session.content() == null) {
            ApiSessionDetails.sendError(
                ctx, HttpStatus.NOT_FOUND, ERROR_NOT_FOUND, "round content unavailable");
            return;
          }
          int limit;
          try {
            limit =
                ctx.queryParam("limit") == null ? 100 : Integer.parseInt(ctx.queryParam("limit"));
            if (limit < 1 || limit > 500) throw new NumberFormatException();
          } catch (NumberFormatException exception) {
            throw (io.javalin.http.BadRequestResponse)
                new io.javalin.http.BadRequestResponse("limit must be within 1..500")
                    .initCause(exception);
          }
          String generation = ctx.attribute(IndexSnapshotGuard.PAGE_GENERATION);
          String scope =
              session.detail().cacheKey()
                  + "|"
                  + generation
                  + "|"
                  + agent
                  + ":"
                  + sessionId
                  + "|"
                  + session.detail().visibility().getValue()
                  + "|round:"
                  + roundIndex;
          long offset;
          try {
            offset =
                ctx.queryParam("cursor") == null
                    ? 0
                    : SessionContentCursor.decode(ctx.queryParam("cursor"), scope);
          } catch (IllegalArgumentException exception) {
            throw (io.javalin.http.BadRequestResponse)
                new io.javalin.http.BadRequestResponse("invalid round cursor").initCause(exception);
          }
          var reader = session.contentReader();
          if (roundIndex < 1 || roundIndex > reader.roundIndex().roundCount()) {
            ApiSessionDetails.sendError(
                ctx, HttpStatus.NOT_FOUND, ERROR_NOT_FOUND, "round out of range");
            return;
          }
          String target = ctx.queryParam("target");
          String targetKind = Optional.ofNullable(ctx.queryParam("target_kind")).orElse("tool");
          boolean seekTool = target != null && "tool".equals(targetKind);
          if (target != null) {
            if (!List.of("tool", "call").contains(targetKind)
                || ctx.queryParam("cursor") != null
                || ctx.queryParam("tool_cursor") != null)
              throw new io.javalin.http.BadRequestResponse("invalid target or cursor combination");
            offset =
                RoundTarget.memberOffset(
                    session.content(), reader.roundIndex(), roundIndex, target, seekTool);
          }
          var inputPreviews = new LinkedHashMap<String, ToolInputPreview.Summary>();
          var assistantTexts = new LinkedHashMap<String, String>();
          var previews = SessionContentPreviews.read(session.content());
          var policy = SensitiveFieldPolicy.fromVisibility(session.detail().visibility());
          var window =
              reader.calls(
                  roundIndex,
                  offset,
                  limit,
                  call -> {
                    previews.toolInputSummaries(call).forEach(inputPreviews::putIfAbsent);
                    String preview = previews.text(call, false);
                    if (!preview.isEmpty())
                      assistantTexts.put(call.callId(), policy.applyMasking(preview));
                    return callSummary(call, previews);
                  });
          if (offset > window.total())
            throw new io.javalin.http.BadRequestResponse("cursor exceeds round total");
          var calls = window.items();
          var memberIds = new java.util.HashSet<>(calls.stream().map(CallSummary::callId).toList());
          var tools = new ArrayList<ToolExecutionSummary>();
          String toolScope = scope + "|tools|" + offset;
          long toolOffset;
          try {
            toolOffset =
                ctx.queryParam("tool_cursor") == null
                    ? 0
                    : SessionContentCursor.decode(ctx.queryParam("tool_cursor"), toolScope);
          } catch (IllegalArgumentException exception) {
            throw (io.javalin.http.BadRequestResponse)
                new io.javalin.http.BadRequestResponse("invalid tool cursor").initCause(exception);
          }
          long toolTotal = 0;
          try (var units = session.content().openCursor()) {
            while (units.hasNext()) {
              for (var tool : units.next().toolExecutions()) {
                if (!memberIds.contains(tool.declaredByCallId())) continue;
                if (seekTool && !target.equals(tool.toolCallId())) toolOffset++;
                else seekTool = false;
                if (toolTotal >= toolOffset && tools.size() < limit)
                  tools.add(
                      toolSummary(
                          tool,
                          inputPreviews.get(tool.toolCallId()),
                          previews.hasToolResult(tool.toolCallId()),
                          previews.toolTimestamp(tool),
                          previews.resultOutputPresence(tool.toolCallId())));
                toolTotal++;
              }
            }
          }
          var summary =
              new RoundSummary(
                  calls.stream().map(CallSummary::callId).toList(),
                  tools.stream().map(ToolExecutionSummary::toolCallId).toList(),
                  tools,
                  calls,
                  calls.stream().mapToLong(call -> call.usage().total()).sum(),
                  !calls.isEmpty()
                      && calls.stream().allMatch(call -> "subagent".equals(call.scope())),
                  calls.size() == 1 ? calls.getFirst().parentCallId() : "",
                  assistantTexts);
          var response = new LinkedHashMap<String, Object>();
          response.put("roundId", roundIndex);
          response.put("schemaVersion", ApiResponses.SCHEMA_VERSION);
          response.put("round", summary);
          response.put("total", window.total());
          response.put("membersPaged", paged);
          response.put("offset", offset);
          response.put("toolOffset", toolOffset);
          response.put(
              "memberCursor", offset == 0 ? null : SessionContentCursor.encode(scope, offset));
          response.put("toolTotal", toolTotal);
          if (toolOffset > toolTotal)
            throw new io.javalin.http.BadRequestResponse("tool cursor exceeds total");
          response.put("toolsComplete", toolOffset == 0 && toolTotal == tools.size());
          response.put(
              "nextToolCursor",
              toolOffset + tools.size() < toolTotal
                  ? SessionContentCursor.encode(toolScope, toolOffset + tools.size())
                  : null);
          response.put("assistantTextsArePreviews", true);
          response.put("assistantTextPreviewsAvailable", true);
          response.put(
              "nextCursor",
              window.nextCursor() == null
                  ? null
                  : SessionContentCursor.encode(scope, window.nextCursor()));
          ctx.json(response);
        });
  }

  /**
   * 处理 main agent attribution API。
   *
   * <p>返回指定调用的 token 归因信息。
   *
   * @param ctx Javalin 请求上下文
   * @param agent agent 标识
   * @param sessionId 会话标识
   * @param roundIndex 轮次序号（1-based，已由路由层校验）
   * @param callIndex 调用序号（1-based，已由路由层校验）
   * @param kind 归因类型（request / response）
   */
  public void handleAttribution(
      Context ctx, String agent, String sessionId, int roundIndex, int callIndex, String kind) {
    if (!isAttributionKind(kind)) {
      sendInvalidAttributionKind(ctx, kind);
      return;
    }

    if (handleCallIdentity(ctx, agent, sessionId, roundIndex, null, callIndex, kind)) return;

    var contentContext = loadContextOrSend(ctx, agent, sessionId);
    if (contentContext.isEmpty()) return;
    if (contentContext.get().artifact() == null && contentContext.get().content() != null) {
      executeWithExceptionHandling(
          ctx,
          agent,
          sessionId,
          "attribution",
          () -> {
            var reader = contentContext.get().contentReader();
            if (roundIndex < 1 || roundIndex > reader.roundIndex().roundCount() || callIndex < 1) {
              ApiSessionDetails.sendError(
                  ctx, HttpStatus.NOT_FOUND, ERROR_NOT_FOUND, "call out of range");
              return;
            }
            var window = reader.calls(roundIndex, callIndex - 1L, 1);
            if (window.items().isEmpty()) {
              ApiSessionDetails.sendError(
                  ctx, HttpStatus.NOT_FOUND, ERROR_NOT_FOUND, "call out of range");
              return;
            }
            ctx.json(
                buildAttributionResponse(
                    ctx,
                    new AttributionRequest(agent, sessionId, roundIndex, callIndex, kind),
                    window.items().getFirst(),
                    contentContext.get()));
          });
      return;
    }
    executeWithRound(
        ctx,
        agent,
        sessionId,
        roundIndex,
        "attribution",
        (sessionCtx, round, roundCalls) -> {
          if (callIndex > roundCalls.size()) {
            ApiSessionDetails.sendError(
                ctx,
                HttpStatus.NOT_FOUND,
                ERROR_NOT_FOUND,
                "call_index "
                    + callIndex
                    + " out of range for round "
                    + roundIndex
                    + " (1-"
                    + roundCalls.size()
                    + ")");
            return;
          }

          ctx.json(
              buildAttributionResponse(
                  ctx,
                  new AttributionRequest(agent, sessionId, roundIndex, callIndex, kind),
                  roundCalls.get(callIndex - 1),
                  sessionCtx));
        });
  }

  /**
   * 直接按完整调用身份读取归因，不要求调用方猜测轮次或轮内位置。
   *
   * <p>响应 roundIndex 是真实轮次；callIndex 是 call.callIndex 本地模型记录号，而非轮内序号。
   *
   * @param ctx 请求上下文
   * @param agent 当前来源
   * @param sessionId 当前 normal 或 import 会话范围
   * @param callId 完整调用身份
   * @param kind request 或 response
   */
  public void handleCallAttribution(
      Context ctx, String agent, String sessionId, String callId, String kind) {
    if (!isAttributionKind(kind)) {
      sendInvalidAttributionKind(ctx, kind);
      return;
    }
    if (callId.isBlank()) {
      ApiSessionDetails.sendError(
          ctx, HttpStatus.BAD_REQUEST, ERROR_BAD_REQUEST, "call_id must not be blank");
      return;
    }
    executeCallIdentity(
        ctx, agent, sessionId, new IdentityAttribution(callId, null, null, null, kind));
  }

  private boolean handleCallIdentity(
      Context ctx,
      String agent,
      String sessionId,
      Integer requestedRound,
      String subagentId,
      int callIndex,
      String kind) {
    String callId = ctx.queryParam("call_id");
    if (callId == null) return false;
    if (callId.isBlank()) {
      ApiSessionDetails.sendError(
          ctx, HttpStatus.BAD_REQUEST, ERROR_BAD_REQUEST, "call_id must not be blank");
      return true;
    }
    executeCallIdentity(
        ctx,
        agent,
        sessionId,
        new IdentityAttribution(callId, requestedRound, subagentId, callIndex, kind));
    return true;
  }

  private void executeCallIdentity(
      Context ctx, String agent, String sessionId, IdentityAttribution request) {
    executeWithExceptionHandling(
        ctx,
        agent,
        sessionId,
        "attribution",
        () -> {
          var context = loadContextOrSend(ctx, agent, sessionId);
          if (context.isEmpty()) return;
          var session = context.get();
          Optional<NormalizedCall> call;
          int actualRound;
          if (session.content() != null) {
            var reader = session.contentReader();
            call = reader.findCall(request.callId());
            actualRound = reader.roundIndex().roundIndexForCall(request.callId()).orElse(0);
          } else {
            call = session.findCall(request.callId());
            actualRound = call.map(value -> findRoundIndexForCall(session, value)).orElse(0);
          }
          boolean roundMatches =
              request.requestedRound() == null || request.requestedRound() == actualRound;
          boolean childMatches =
              request.subagentId() == null
                  || call.filter(
                          value ->
                              value.scope() == CallScope.SUBAGENT
                                  && matchesSubagent(value, request.subagentId()))
                      .isPresent();
          if (call.isEmpty()
              || !roundMatches
              || !childMatches
              || actualRound < 1
              || !matchesObservedCall(call, ctx.queryParam("call_identity"))) {
            ApiSessionDetails.sendError(
                ctx, HttpStatus.NOT_FOUND, ERROR_NOT_FOUND, "call not found in requested scope");
            return;
          }
          ctx.json(
              buildAttributionResponse(
                  ctx,
                  new AttributionRequest(
                      agent,
                      sessionId,
                      actualRound,
                      request.ordinal() == null ? call.get().callIndex() : request.ordinal(),
                      request.kind()),
                  call.get(),
                  session));
        });
  }

  private static boolean matchesObservedCall(Optional<NormalizedCall> call, String identity) {
    return identity == null
        || call.flatMap(
                value ->
                    com.feipi.session.browser.domain.normalized.CallEvidenceCodec.decode(
                        value.attributionCandidates()))
            .filter(value -> value.identity().equals(identity))
            .isPresent();
  }

  /**
   * 完整身份及可选旧位置约束；新路由不伪造 ordinal。
   *
   * @param callId 完整调用身份
   * @param requestedRound 旧位置路由要求的真实轮次，新路由为空
   * @param subagentId 旧子调用路由要求的子上下文，新路由为空
   * @param ordinal 旧路由的轮内或子调用位置，新路由为空并使用真实本地记录号
   * @param kind 归因种类
   */
  private record IdentityAttribution(
      String callId, Integer requestedRound, String subagentId, Integer ordinal, String kind) {}

  /**
   * 处理 subagent attribution API。
   *
   * <p>返回指定子 agent 调用的 token 归因信息。
   *
   * @param ctx Javalin 请求上下文
   * @param agent agent 标识
   * @param sessionId 会话标识
   * @param subagentId 子 agent 标识
   * @param callIndex 调用序号（1-based，已由路由层校验）
   * @param kind 归因类型（request / response）
   */
  public void handleSubagentAttribution(
      Context ctx, String agent, String sessionId, String subagentId, int callIndex, String kind) {
    if (!isAttributionKind(kind)) {
      sendInvalidAttributionKind(ctx, kind);
      return;
    }

    if (handleCallIdentity(ctx, agent, sessionId, null, subagentId, callIndex, kind)) return;

    executeWithExceptionHandling(
        ctx,
        agent,
        sessionId,
        "subagent attribution",
        () -> {
          Optional<SessionApiContext> ctxOpt = loadContextOrSend(ctx, agent, sessionId);
          if (ctxOpt.isEmpty()) {
            return;
          }

          SessionApiContext sessionCtx = ctxOpt.get();

          if (sessionCtx.artifact() == null && sessionCtx.content() != null) {
            int matched = 0;
            try (var units = sessionCtx.content().openCursor()) {
              while (units.hasNext()) {
                for (var call : units.next().calls()) {
                  if (call.scope() != CallScope.SUBAGENT || !matchesSubagent(call, subagentId))
                    continue;
                  matched++;
                  if (matched == callIndex) {
                    int round =
                        sessionCtx
                            .contentReader()
                            .roundIndex()
                            .roundIndexForCall(call.callId())
                            .orElseThrow();
                    ctx.json(
                        buildAttributionResponse(
                            ctx,
                            new AttributionRequest(agent, sessionId, round, callIndex, kind),
                            call,
                            sessionCtx));
                    return;
                  }
                }
              }
            }
            ApiSessionDetails.sendError(
                ctx, HttpStatus.NOT_FOUND, ERROR_NOT_FOUND, "subagent call out of range");
            return;
          }

          // 查找 subagent 调用
          List<NormalizedCall> subagentCalls =
              sessionCtx.calls().stream()
                  .filter(c -> c.scope() == CallScope.SUBAGENT)
                  .filter(c -> matchesSubagent(c, subagentId))
                  .toList();

          if (subagentCalls.isEmpty()) {
            ApiSessionDetails.sendError(
                ctx,
                HttpStatus.NOT_FOUND,
                ERROR_NOT_FOUND,
                "subagent '" + subagentId + "' not found");
            return;
          }

          if (callIndex > subagentCalls.size()) {
            ApiSessionDetails.sendError(
                ctx,
                HttpStatus.NOT_FOUND,
                ERROR_NOT_FOUND,
                "call_index "
                    + callIndex
                    + " out of range for subagent '"
                    + subagentId
                    + "' (1-"
                    + subagentCalls.size()
                    + ")");
            return;
          }

          NormalizedCall call = subagentCalls.get(callIndex - 1);

          // 确定该调用所在的轮次
          int roundIndex = findRoundIndexForCall(sessionCtx, call);
          ctx.json(
              buildAttributionResponse(
                  ctx,
                  new AttributionRequest(agent, sessionId, roundIndex, callIndex, kind),
                  call,
                  sessionCtx));
        });
  }

  /**
   * 处理 bucket-detail API。
   *
   * <p>返回指定 bucket 的详细内容。
   *
   * @param ctx Javalin 请求上下文
   * @param agent agent 标识
   * @param sessionId 会话标识
   * @param roundIndex 轮次序号（1-based，已由路由层校验）
   * @param bucketKey bucket 标识符
   */
  public void handleBucketDetail(
      Context ctx, String agent, String sessionId, int roundIndex, String bucketKey) {
    if (bucketKey.isBlank()) {
      ApiSessionDetails.sendError(
          ctx, HttpStatus.BAD_REQUEST, ERROR_BAD_REQUEST, "bucket_key 不得为空");
      return;
    }

    if (bucketKey.startsWith(SessionAttributionEvidence.BUCKET_PREFIX)) {
      handleReadingBucket(ctx, agent, sessionId, roundIndex, bucketKey);
      return;
    }
    executeWithRound(
        ctx,
        agent,
        sessionId,
        roundIndex,
        "bucket-detail",
        (sessionCtx, round, roundCalls) ->
            ctx.json(unavailableBucket(bucketKey, roundIndex, "bucket_detail_source_not_indexed")));
  }

  private void handleReadingBucket(
      Context ctx, String agent, String sessionId, int roundIndex, String bucketKey) {
    String callId = ctx.queryParam("call_id");
    String kind = ctx.queryParam("kind");
    if (callId == null || callId.isBlank() || !isAttributionKind(kind)) {
      ApiSessionDetails.sendError(
          ctx,
          HttpStatus.BAD_REQUEST,
          ERROR_BAD_REQUEST,
          "reading bucket requires call_id and kind");
      return;
    }
    executeWithExceptionHandling(
        ctx,
        agent,
        sessionId,
        "bucket-detail",
        () -> {
          var context = loadContextOrSend(ctx, agent, sessionId);
          if (context.isEmpty()) return;
          var session = context.orElseThrow();
          if (session.content() == null) {
            ctx.json(unavailableBucket(bucketKey, roundIndex, "bucket_detail_source_not_indexed"));
            return;
          }
          var reader = session.contentReader();
          var call =
              reader
                  .findCall(callId)
                  .filter(
                      value ->
                          reader.roundIndex().roundIndexForCall(value.callId()).orElse(0)
                              == roundIndex);
          if (call.isEmpty()) {
            ApiSessionDetails.sendError(
                ctx, HttpStatus.NOT_FOUND, ERROR_NOT_FOUND, "call not found in requested round");
            return;
          }
          var evidence =
              SessionAttributionEvidence.read(
                  session, call.orElseThrow(), ATTRIBUTION_KIND_REQUEST.equals(kind));
          Optional<SessionAttributionEvidence.Excerpt> excerpt;
          try {
            excerpt = evidence.excerpt(bucketKey, attributionGeneration(ctx));
          } catch (SessionContentCursor.StaleHandleException exception) {
            ApiSessionDetails.sendError(
                ctx, HttpStatus.CONFLICT, "index_generation_changed", "refresh call attribution");
            return;
          } catch (IllegalArgumentException exception) {
            ApiSessionDetails.sendError(
                ctx,
                HttpStatus.NOT_FOUND,
                ERROR_NOT_FOUND,
                "reading bucket not found in requested scope");
            return;
          }
          ctx.header("Cache-Control", "no-store");
          ctx.json(
              excerpt
                  .map(
                      block ->
                          new BucketDetailResponse(
                              "bucket_detail",
                              bucketKey,
                              roundIndex,
                              block.text(),
                              SessionDetailParityAnalyzer.estimateTokens(block.text()),
                              "",
                              block.truncated()))
                  .orElseGet(
                      () -> unavailableBucket(bucketKey, roundIndex, "reading_block_unavailable")));
        });
  }

  private static String attributionGeneration(Context ctx) {
    return Objects.requireNonNullElse(ctx.attribute(IndexSnapshotGuard.PAGE_GENERATION), "");
  }

  private static BucketDetailResponse unavailableBucket(String key, int round, String reason) {
    return new BucketDetailResponse("unavailable", key, round, "", 0, reason, false);
  }

  /** 从单个调用提取既有摘要字段，不保留来源单元或正文引用。 */
  private static CallSummary callSummary(NormalizedCall call, SessionContentPreviews previews) {
    NormalizedCallUsage usage = call.usage();
    return new CallSummary(
        call.callId(),
        call.callKey(),
        call.model(),
        new CallUsage(
            usage.fresh(),
            usage.cacheRead(),
            usage.cacheWrite(),
            usage.output(),
            usage.total(),
            com.feipi.session.browser.domain.normalized.TokenProvenance.fromMetadata(
                call.usageSource())),
        call.scope().name().toLowerCase(),
        call.request().toolResultIds(),
        call.response().toolCallIds(),
        previews.timestamp(call),
        call.subagentId().orElse(""),
        call.parentCallId().orElse(""),
        call.parentToolCallId().orElse(""),
        call.parentToolName().orElse(""),
        callPhase(call),
        previews.hasPayload(call, true),
        previews.hasPayload(call, false));
  }

  private static String callPhase(NormalizedCall call) {
    String compaction = RoundContentProjection.compactionSummary(call);
    if (!compaction.isEmpty()) return compaction;
    if (ContentRoundIndex.sideTask(call).isEmpty()) return "";
    return call.sourceUnits().stream()
            .anyMatch(unit -> "codex_context_boundary".equals(unit.get("type")))
        ? "压缩后调用"
        : "";
  }

  /** 构建轮次摘要。 */
  private static RoundSummary buildRoundSummary(
      CallRound round, List<NormalizedCall> roundCalls, SessionApiContext sessionCtx) {
    List<CallSummary> callSummaries = new ArrayList<>(roundCalls.size());
    long totalTokens = 0;
    var previews = SessionContentPreviews.readArtifact(sessionCtx.artifact());

    for (NormalizedCall call : roundCalls) {
      totalTokens += call.usage().total();
      callSummaries.add(callSummary(call, previews));
    }

    // 查找该轮次关联的工具执行
    List<NormalizedToolExecution> toolExecutions = findToolExecutionsForRound(round, sessionCtx);
    List<String> toolExecIds =
        toolExecutions.stream().map(NormalizedToolExecution::toolCallId).toList();
    Map<String, ToolInputContents.Input> inputs =
        sessionCtx.artifact() == null ? Map.of() : ToolInputContents.all(sessionCtx.artifact());
    List<ToolExecutionSummary> toolSummaries =
        toolExecutions.stream()
            .map(
                exec ->
                    toolSummary(
                        exec,
                        inputs.containsKey(exec.toolCallId())
                            ? ToolInputPreview.summarize(inputs.get(exec.toolCallId()))
                            : null,
                        previews.hasToolResult(exec.toolCallId()),
                        previews.toolTimestamp(exec),
                        previews.resultOutputPresence(exec.toolCallId())))
            .toList();

    boolean isSubagent = !round.parentCallId().isEmpty();

    Map<String, String> callAssistantTexts = new LinkedHashMap<>();
    if (sessionCtx.artifact() != null) {
      Map<String, String> allTexts =
          PayloadCallContentExtractor.buildCallAssistantTextMap(
              sessionCtx.calls(), sessionCtx.artifact());
      for (NormalizedCall call : roundCalls) {
        String text = allTexts.get(call.callId());
        if (text != null && !text.isEmpty()) {
          callAssistantTexts.put(
              call.callId(),
              SensitiveFieldPolicy.fromVisibility(sessionCtx.detail().visibility())
                  .applyMasking(text));
        }
      }
    }

    return new RoundSummary(
        round.calls(),
        toolExecIds,
        toolSummaries,
        callSummaries,
        totalTokens,
        isSubagent,
        round.parentCallId(),
        callAssistantTexts);
  }

  /** 查找轮次关联的工具执行 ID。 */
  private static List<NormalizedToolExecution> findToolExecutionsForRound(
      CallRound round, SessionApiContext sessionCtx) {
    List<NormalizedToolExecution> allToolExecs = sessionCtx.toolExecutions();
    Map<String, NormalizedToolExecution> result = new LinkedHashMap<>();
    for (String callId : round.calls()) {
      for (NormalizedToolExecution exec : allToolExecs) {
        if (callId.equals(exec.declaredByCallId())) {
          result.putIfAbsent(exec.toolCallId(), exec);
        }
      }
    }
    return List.copyOf(result.values());
  }

  /** 构建工具执行摘要。 */
  static ToolExecutionSummary toolSummary(
      NormalizedToolExecution exec,
      ToolInputPreview.Summary input,
      boolean resultObserved,
      String timestamp,
      String outputPresence) {
    return new ToolExecutionSummary(
        exec.toolCallId(),
        exec.name(),
        exec.scope().name().toLowerCase(),
        exec.declaredByCallId(),
        exec.status().orElse(""),
        exec.exitCode().orElse(null),
        timestamp,
        exec.durationMs(),
        exec.subagentId().orElse(""),
        input == null ? "" : input.preview(),
        ToolInputPreview.category(exec.name(), input),
        resultObserved,
        exec.observation().map(SessionApiHandler::safeObservation).orElse(null),
        outputPresence);
  }

  /** 新增短字段仍使用默认脱敏，不让执行状态或进程标识成为正文旁路。 */
  private static SourceToolObservation safeObservation(SourceToolObservation value) {
    var policy = SensitiveFieldPolicy.DEFAULT;
    return new SourceToolObservation(
        value.toolCallId(),
        value.durationNanos(),
        value.exitCode(),
        policy.applyMasking(value.status()),
        policy.applyMasking(value.processId()),
        value.kind(),
        value.source(),
        value.issue());
  }

  /** 构建 attribution 响应。 */
  private static AttributionResponse buildAttributionResponse(
      Context ctx, AttributionRequest request, NormalizedCall call, SessionApiContext session)
      throws IOException {
    NormalizedCallUsage usage = call.usage();
    String attributionKind = "llm." + request.kind() + "_attribution";
    var inputs = ToolInputContents.inline(call);
    var ids = new java.util.LinkedHashSet<>(call.response().toolCallIds());
    ids.addAll(inputs.keySet());
    SessionContentPreviews observations =
        "response".equals(request.kind()) && !ids.isEmpty()
            ? responseToolObservations(session)
            : null;
    var responseTools =
        observations != null
            ? ids.stream()
                .map(
                    id -> {
                      var input = inputs.get(id);
                      return new ApiResponses.AttributionTool(
                          id,
                          input == null ? "" : input.name(),
                          ToolInputPreview.from(input),
                          observations.hasToolResult(id),
                          observations.resultOutputPresence(call, id));
                    })
                .toList()
            : List.<ApiResponses.AttributionTool>of();

    var evidence =
        SessionAttributionEvidence.read(
            session, call, ATTRIBUTION_KIND_REQUEST.equals(request.kind()));
    AttributionData data =
        new AttributionData(
            call.callId(),
            call.callKey(),
            call.model(),
            call.scope().name().toLowerCase(),
            call.timestamp().orElse(""),
            usage.total(),
            usage.fresh(),
            usage.output(),
            usage.cacheRead(),
            usage.cacheWrite(),
            call.request().toolResultIds().size(),
            ids.size(),
            com.feipi.session.browser.domain.normalized.TokenProvenance.fromMetadata(
                call.usageSource()),
            responseTools,
            evidence.payloadId(),
            evidence.summaries(attributionGeneration(ctx)));

    return new AttributionResponse(
        attributionKind,
        request.agent(),
        request.sessionId(),
        request.roundIndex(),
        request.callIndex(),
        data);
  }

  private static SessionContentPreviews responseToolObservations(SessionApiContext session) {
    if (session.content() == null) return SessionContentPreviews.readArtifact(session.artifact());
    try {
      return SessionContentPreviews.read(session.content());
    } catch (IOException exception) {
      throw new IllegalStateException("无法读取已验证的工具结果", exception);
    }
  }

  /** 判断调用是否匹配指定的 subagent ID。 */
  private static boolean matchesSubagent(NormalizedCall call, String subagentId) {
    // 优先使用归一化子 agent 标识，同时兼容旧页面传入父调用 ID。
    return call.subagentId().filter(subagentId::equals).isPresent()
        || call.parentCallId().filter(subagentId::equals).isPresent();
  }

  /** 查找调用所在的轮次序号。 */
  private static int findRoundIndexForCall(SessionApiContext sessionCtx, NormalizedCall call) {
    for (CallRound round : sessionCtx.rounds()) {
      if (round.calls().contains(call.callId())) {
        return round.roundIndex();
      }
    }
    return 1;
  }

  /** 加载会话上下文，统一处理异常。 */
  private Optional<SessionApiContext> loadContext(String agent, String sessionId) {
    String sessionKey = agent + ":" + sessionId;
    return apiService.getContext(sessionKey, PayloadVisibility.STANDARD);
  }

  private Optional<SessionApiContext> loadContextOrSend(
      Context ctx, String agent, String sessionId) {
    Optional<SessionApiContext> loaded = loadContext(agent, sessionId);
    if (loaded.isEmpty()) {
      ApiSessionDetails.sendError(
          ctx, HttpStatus.NOT_FOUND, ERROR_NOT_FOUND, MESSAGE_SESSION_NOT_FOUND);
    }
    return loaded;
  }

  private static Optional<CallRound> findRoundOrSend(
      Context ctx, SessionApiContext sessionCtx, int roundIndex) {
    Optional<CallRound> round = sessionCtx.findRound(roundIndex);
    if (round.isEmpty()) {
      ApiSessionDetails.sendError(
          ctx, HttpStatus.NOT_FOUND, ERROR_NOT_FOUND, roundOutOfRange(roundIndex, sessionCtx));
    }
    return round;
  }

  private static String roundOutOfRange(int roundIndex, SessionApiContext sessionCtx) {
    return "round_index " + roundIndex + " out of range (1-" + sessionCtx.rounds().size() + ")";
  }

  private static boolean isAttributionKind(String kind) {
    return ATTRIBUTION_KIND_REQUEST.equals(kind) || ATTRIBUTION_KIND_RESPONSE.equals(kind);
  }

  private static void sendInvalidAttributionKind(Context ctx, String kind) {
    ApiSessionDetails.sendError(
        ctx,
        HttpStatus.BAD_REQUEST,
        ERROR_BAD_REQUEST,
        "invalid kind '" + kind + "', expected 'request' or 'response'");
  }

  /**
   * 执行 API 端点逻辑，统一处理制品异常和数据库异常。
   *
   * <p>将各端点重复的 try-catch 模式提取到此处，保证错误日志和响应 envelope 一致。
   *
   * @param ctx Javalin 请求上下文
   * @param agent agent 标识，用于日志
   * @param sessionId 会话标识，用于日志
   * @param endpointName 端点名称，用于日志
   * @param action 端点业务逻辑
   */
  private void executeWithExceptionHandling(
      Context ctx, String agent, String sessionId, String endpointName, ApiEndpointAction action) {
    try {
      action.execute();
    } catch (IOException e) {
      ApiSessionDetails.sendError(
          ctx,
          HttpStatus.INTERNAL_SERVER_ERROR,
          "artifact_error",
          "normalized content read failed");
    } catch (SessionDataException e) {
      LOG.error("{} API 制品加载失败: {}:{}", endpointName, agent, sessionId, e);
      ApiSessionDetails.sendError(
          ctx, HttpStatus.INTERNAL_SERVER_ERROR, "artifact_error", "归一化制品加载失败");
    } catch (IndexQueryException e) {
      LOG.error("{} API 查询失败: {}:{}", endpointName, agent, sessionId, e);
      ApiSessionDetails.sendError(ctx, HttpStatus.INTERNAL_SERVER_ERROR, "internal_error", "查询失败");
    }
  }

  private void executeWithRound(
      Context ctx,
      String agent,
      String sessionId,
      int roundIndex,
      String endpointName,
      RoundEndpointAction action) {
    executeWithExceptionHandling(
        ctx,
        agent,
        sessionId,
        endpointName,
        () -> {
          Optional<SessionApiContext> ctxOpt = loadContextOrSend(ctx, agent, sessionId);
          if (ctxOpt.isEmpty()) {
            return;
          }
          SessionApiContext sessionCtx = ctxOpt.get();
          Optional<CallRound> roundOpt = findRoundOrSend(ctx, sessionCtx, roundIndex);
          if (roundOpt.isEmpty()) {
            return;
          }
          CallRound round = roundOpt.get();
          action.execute(sessionCtx, round, sessionCtx.callsInRound(round));
        });
  }

  /** API 端点业务逻辑函数接口，允许抛出制品异常和数据库异常。 */
  @FunctionalInterface
  private interface ApiEndpointAction {

    /**
     * 执行端点逻辑。
     *
     * @throws SessionDataException 制品加载失败
     */
    void execute() throws SessionDataException, IOException;
  }

  /** 执行已定位 round 的 API 端点逻辑。 */
  @FunctionalInterface
  private interface RoundEndpointAction {

    /**
     * 执行已加载 round 的端点逻辑。
     *
     * @throws SessionDataException 制品加载失败
     */
    void execute(SessionApiContext sessionCtx, CallRound round, List<NormalizedCall> roundCalls)
        throws SessionDataException, IOException;
  }

  /**
   * 归因 API 请求定位信息。
   *
   * @param agent agent 标识
   * @param sessionId 会话标识
   * @param roundIndex 轮次序号
   * @param callIndex 调用序号
   * @param kind 归因类型
   */
  private record AttributionRequest(
      String agent, String sessionId, int roundIndex, int callIndex, String kind) {}
}
