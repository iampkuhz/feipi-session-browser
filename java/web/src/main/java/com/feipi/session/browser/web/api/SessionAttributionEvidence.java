package com.feipi.session.browser.web.api;

import com.feipi.session.browser.application.sessiondetail.CallReadingEvidence;
import com.feipi.session.browser.domain.enums.CallScope;
import com.feipi.session.browser.domain.normalized.NormalizedAgent;
import com.feipi.session.browser.domain.normalized.NormalizedCall;
import com.feipi.session.browser.web.api.ApiResponses.AttributionEvidence;
import com.feipi.session.browser.web.api.SessionApiService.SessionApiContext;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** 复用逐调用阅读投影，提供有界的归因片段索引。 */
final class SessionAttributionEvidence {

  static final String BUCKET_PREFIX = "reading-";
  private static final int MAX_BUCKETS = 128;
  private static final int MAX_BUCKET_TEXT = 8_192;
  private static final SessionAttributionEvidence EMPTY =
      new SessionAttributionEvidence("", "", List.of());

  private final String payloadId;
  private final String scope;
  private final List<CallReadingEvidence.Block> blocks;

  private SessionAttributionEvidence(
      String payloadId, String scope, List<CallReadingEvidence.Block> blocks) {
    this.payloadId = payloadId;
    this.scope = scope;
    this.blocks = blocks;
  }

  static SessionAttributionEvidence read(
      SessionApiContext session, NormalizedCall call, boolean request) throws IOException {
    if (session.content() == null || session.content().header().agent() != NormalizedAgent.CODEX)
      return EMPTY;
    String payloadId =
        (call.scope() == CallScope.SUBAGENT ? "sa:" : "main:")
            + (request ? "req:" : "resp:")
            + call.callId();
    var visibility = session.detail().visibility();
    var entry = session.contentReader().payload(payloadId, visibility);
    if (entry.isEmpty()) return EMPTY;
    var evidence = CallReadingEvidence.read(session.content(), entry.orElseThrow(), visibility);
    String scope = session.detail().sessionRow().sessionKey() + "|" + payloadId + "|" + visibility;
    return evidence
        .map(view -> new SessionAttributionEvidence(payloadId, scope, view.blocks()))
        .orElse(EMPTY);
  }

  String payloadId() {
    return payloadId;
  }

  List<AttributionEvidence> summaries(String generation) {
    var result = new ArrayList<AttributionEvidence>();
    for (int index = 0; index < Math.min(blocks.size(), MAX_BUCKETS); index++) {
      var block = blocks.get(index);
      if (!isSourceText(block)) continue;
      String text = block.text();
      result.add(
          new AttributionEvidence(
              BUCKET_PREFIX
                  + SessionContentCursor.seal(scope, generation, List.of(Integer.toString(index))),
              block.kind(),
              block.source(),
              block.label(),
              text.codePointCount(0, text.length()),
              SessionDetailParityAnalyzer.estimateTokens(text)));
    }
    return result;
  }

  Optional<Excerpt> excerpt(String key, String generation) {
    var handle =
        SessionContentCursor.open(key.substring(BUCKET_PREFIX.length()), scope, generation);
    int index = Integer.parseInt(handle.getFirst());
    if (index < 0 || index >= MAX_BUCKETS || index >= blocks.size()) return Optional.empty();
    var block = blocks.get(index);
    if (!isSourceText(block)) return Optional.empty();
    String text = block.text();
    int length = text.codePointCount(0, text.length());
    if (length <= MAX_BUCKET_TEXT) return Optional.of(new Excerpt(text, false));
    return Optional.of(
        new Excerpt(text.substring(0, text.offsetByCodePoints(0, MAX_BUCKET_TEXT)), true));
  }

  /**
   * 有界的原文片段。
   *
   * @param text 可读原文
   * @param truncated 是否超出读取上限
   */
  record Excerpt(String text, boolean truncated) {}

  private static boolean isSourceText(CallReadingEvidence.Block block) {
    return !block.text().isBlank()
        && switch (block.kind()) {
          case "response_evidence", "response_compaction", "context_snapshot" -> false;
          default -> true;
        };
  }
}
