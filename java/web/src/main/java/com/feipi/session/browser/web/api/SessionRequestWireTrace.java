package com.feipi.session.browser.web.api;

import com.feipi.session.browser.application.sessiondetail.PayloadLookup;
import com.feipi.session.browser.domain.enums.CallScope;
import com.feipi.session.browser.domain.normalized.NormalizedAgent;
import com.feipi.session.browser.index.api.query.ContentRoundIndex;
import com.feipi.session.browser.query.api.PayloadSourceKind;
import com.feipi.session.browser.web.api.SessionApiService.SessionApiContext;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** 将本机 Trace 限制在已识别的个人 Codex 请求，不让此证据改变载荷和用量。 */
final class SessionRequestWireTrace {
  private static final String RESPONSE_CALL_PREFIX = "token_usage_record:";
  private static final String ROUND_REQUEST_PREFIX = "round:req:";

  private final Optional<Lookup> lookup;

  SessionRequestWireTrace(Optional<Lookup> lookup) {
    this.lookup = Objects.requireNonNull(lookup, "lookup");
  }

  /** 按线程和响应的完整身份查找已收窄的 Trace 证据。 */
  @FunctionalInterface
  interface Lookup {
    Optional<CodexWireTrace.Evidence> find(String threadId, String responseId);
  }

  ApiResponses.RequestWireTrace read(
      SessionApiContext session, PayloadLookup.PayloadEntry entry, ContentRoundIndex roundIndex) {
    if (lookup.isEmpty()
        || entry.kind() != PayloadSourceKind.LLM_REQUEST
        || session.content() == null
        || session.content().header().agent() != NormalizedAgent.CODEX) return null;
    String thread = session.sessionRow().sessionId();
    if (!("codex:" + thread).equals(session.sessionRow().sessionKey())) return null;
    try {
      return traceCallId(session, entry, roundIndex)
          .filter(id -> id.startsWith(RESPONSE_CALL_PREFIX + "resp_"))
          .flatMap(
              id -> lookup.orElseThrow().find(thread, id.substring(RESPONSE_CALL_PREFIX.length())))
          .map(
              value ->
                  new ApiResponses.RequestWireTrace(
                      categories(value.wire()), categories(value.prepared()), value.continuation()))
          .orElse(null);
    } catch (IOException | SecurityException unavailable) {
      return null;
    }
  }

  private static Optional<String> traceCallId(
      SessionApiContext session, PayloadLookup.PayloadEntry entry, ContentRoundIndex roundIndex)
      throws IOException {
    String id = entry.payloadId();
    if (id.equals("main:req:" + entry.callId())) return Optional.of(entry.callId());
    if (!id.startsWith(ROUND_REQUEST_PREFIX)) return Optional.empty();
    int round = Integer.parseInt(id.substring(ROUND_REQUEST_PREFIX.length()));
    var content = session.content();
    var index =
        roundIndex == null
            ? ContentRoundIndex.build(content, session.sessionRow().userMessageCount())
            : roundIndex;
    if (round < 1 || round > index.roundCount()) return Optional.empty();
    String selected = null;
    try (var units = content.openCursor()) {
      while (units.hasNext()) {
        for (var call : units.next().calls()) {
          if (index.roundIndexForCall(call.callId()).orElse(0) != round) continue;
          if (selected != null || call.scope() != CallScope.MAIN) return Optional.empty();
          selected = call.callId();
        }
      }
    }
    return Optional.ofNullable(selected);
  }

  private static List<ApiResponses.WireTraceCategory> categories(
      List<CodexWireTrace.Category> source) {
    return source.stream()
        .map(
            value ->
                new ApiResponses.WireTraceCategory(
                    value.kind(), value.count(), value.characters(), value.estimatedTokens()))
        .toList();
  }
}
