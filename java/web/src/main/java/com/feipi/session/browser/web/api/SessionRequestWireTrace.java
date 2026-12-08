package com.feipi.session.browser.web.api;

import com.feipi.session.browser.application.sessiondetail.PayloadLookup;
import com.feipi.session.browser.domain.enums.CallScope;
import com.feipi.session.browser.domain.normalized.CallEvidenceCodec;
import com.feipi.session.browser.domain.normalized.NormalizedAgent;
import com.feipi.session.browser.domain.source.SourceCallEvidence;
import com.feipi.session.browser.index.api.query.ContentRoundIndex;
import com.feipi.session.browser.query.api.PayloadSourceKind;
import com.feipi.session.browser.web.api.SessionApiService.SessionApiContext;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** 将本机 Trace 限制在已识别的个人 Codex 主调用。 */
final class SessionRequestWireTrace {
  private static final String RESPONSE_CALL_PREFIX = "token_usage_record:";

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
    boolean request = entry.kind() == PayloadSourceKind.LLM_REQUEST;
    if (lookup.isEmpty()
        || (!request && entry.kind() != PayloadSourceKind.LLM_RESPONSE)
        || session.content() == null
        || session.content().header().agent() != NormalizedAgent.CODEX) return null;
    String thread = session.sessionRow().sessionId();
    if (!("codex:" + thread).equals(session.sessionRow().sessionKey())) return null;
    try {
      var callId = traceCallId(session, entry, roundIndex, request ? "req" : "resp");
      if (callId.isEmpty()) return null;
      return responseId(session, thread, callId.orElseThrow())
          .flatMap(responseId -> lookup.orElseThrow().find(thread, responseId))
          .map(value -> request ? request(value) : response(value))
          .orElse(null);
    } catch (IOException | SecurityException unavailable) {
      return null;
    }
  }

  private static Optional<String> responseId(SessionApiContext session, String thread, String id)
      throws IOException {
    var evidence =
        session
            .contentReader()
            .findCall(id)
            .flatMap(call -> CallEvidenceCodec.decode(call.attributionCandidates()));
    if (evidence.isPresent()) {
      return evidence
          .filter(
              fact ->
                  fact.actor() == SourceCallEvidence.Actor.MAIN && fact.threadId().equals(thread))
          .map(SourceCallEvidence::responseId);
    }
    return id.startsWith(RESPONSE_CALL_PREFIX + "resp_")
        ? Optional.of(id.substring(RESPONSE_CALL_PREFIX.length()))
        : Optional.empty();
  }

  private static Optional<String> traceCallId(
      SessionApiContext session,
      PayloadLookup.PayloadEntry entry,
      ContentRoundIndex roundIndex,
      String direction)
      throws IOException {
    String id = entry.payloadId();
    if (id.equals("main:" + direction + ':' + entry.callId())) return Optional.of(entry.callId());
    String roundPrefix = "round:" + direction + ':';
    if (!id.startsWith(roundPrefix)) return Optional.empty();
    int round = Integer.parseInt(id.substring(roundPrefix.length()));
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

  private static ApiResponses.RequestWireTrace request(CodexWireTrace.Evidence value) {
    return new ApiResponses.RequestWireTrace(
        categories(value.wire()),
        categories(value.prepared()),
        value.continuation(),
        value.requestExcerpts(),
        value.preparedExcerpts(),
        value.responseExcerpts());
  }

  private static ApiResponses.RequestWireTrace response(CodexWireTrace.Evidence value) {
    if (value.responseExcerpts().isEmpty()) return null;
    return new ApiResponses.RequestWireTrace(
        List.of(), List.of(), false, List.of(), List.of(), value.responseExcerpts());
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
