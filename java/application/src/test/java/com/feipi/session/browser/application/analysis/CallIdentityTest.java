package com.feipi.session.browser.application.analysis;

import static org.assertj.core.api.Assertions.assertThat;

import com.feipi.session.browser.domain.enums.CallScope;
import com.feipi.session.browser.domain.normalized.CallEvidenceCodec;
import com.feipi.session.browser.domain.normalized.NormalizedAgent;
import com.feipi.session.browser.domain.normalized.NormalizedCall;
import com.feipi.session.browser.domain.normalized.NormalizedCallRequest;
import com.feipi.session.browser.domain.normalized.NormalizedCallResponse;
import com.feipi.session.browser.domain.normalized.NormalizedCallUsage;
import com.feipi.session.browser.domain.source.SourceCallEvidence;
import com.feipi.session.browser.domain.source.SourceCallEvidence.Actor;
import com.feipi.session.browser.domain.source.SourceCallEvidence.Measurement;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class CallIdentityTest {
  @Test
  void classifiesConfirmedCodexWithoutUsageButNotLocalOrMismatchedEvidence() {
    var main = fact("codex_responses", "main", Actor.MAIN);
    var record = call(CallScope.MAIN, Optional.of(main));
    assertThat(CallIdentity.confirmedResponse(NormalizedAgent.CODEX, record)).contains(main);
    for (var agent : List.of(NormalizedAgent.CLAUDE_CODE, NormalizedAgent.QODER)) {
      assertThat(CallIdentity.confirmedResponse(agent, record)).isEmpty();
    }
    assertThat(
            CallIdentity.confirmedResponse(
                NormalizedAgent.CODEX, call(CallScope.MAIN, Optional.empty())))
        .isEmpty();
    assertThat(
            CallIdentity.confirmedResponse(
                NormalizedAgent.CODEX,
                call(CallScope.MAIN, Optional.of(fact("other_protocol", "main", Actor.MAIN)))))
        .isEmpty();
    assertThat(
            CallIdentity.confirmedResponse(
                NormalizedAgent.CODEX, call(CallScope.SUBAGENT, Optional.of(main))))
        .isEmpty();
  }

  @Test
  void equalResponseIdsStaySeparateAcrossThreadsAndMirrorObservationsShareIdentity() {
    var main = fact("codex_responses", "main", Actor.MAIN);
    var child = fact("codex_responses", "child", Actor.SUBAGENT);
    var mirror =
        new SourceCallEvidence(
            main.protocol(),
            main.threadId(),
            main.actor(),
            main.responseId(),
            15,
            3,
            Measurement.CONFLICT);
    assertThat(
            CallIdentity.confirmedResponse(
                NormalizedAgent.CODEX, call(CallScope.SUBAGENT, Optional.of(child))))
        .contains(child);
    assertThat(main.identity()).isNotEqualTo(child.identity()).isEqualTo(mirror.identity());
  }

  private static SourceCallEvidence fact(String protocol, String thread, Actor actor) {
    return new SourceCallEvidence(protocol, thread, actor, "same-id", 1, 1, Measurement.MISSING);
  }

  private static NormalizedCall call(CallScope scope, Optional<SourceCallEvidence> evidence) {
    return new NormalizedCall(
        "local-id",
        1,
        "C1",
        scope,
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        "synthetic",
        Optional.empty(),
        NormalizedCallUsage.empty(),
        NormalizedCallRequest.empty(),
        NormalizedCallResponse.empty(),
        List.of(),
        List.of(),
        CallEvidenceCodec.encode(Map.of(), evidence),
        Map.of());
  }
}
