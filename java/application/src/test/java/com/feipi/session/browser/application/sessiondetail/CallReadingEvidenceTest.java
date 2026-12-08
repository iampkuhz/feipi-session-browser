package com.feipi.session.browser.application.sessiondetail;

import static org.assertj.core.api.Assertions.assertThat;

import com.feipi.session.browser.domain.enums.CallScope;
import com.feipi.session.browser.domain.normalized.NormalizedAgent;
import com.feipi.session.browser.domain.normalized.NormalizedCall;
import com.feipi.session.browser.domain.normalized.NormalizedCallRequest;
import com.feipi.session.browser.domain.normalized.NormalizedCallResponse;
import com.feipi.session.browser.domain.normalized.NormalizedCallUsage;
import com.feipi.session.browser.domain.normalized.NormalizedConstants;
import com.feipi.session.browser.domain.normalized.NormalizedSessionArtifact;
import com.feipi.session.browser.domain.normalized.NormalizedSessionContent;
import com.feipi.session.browser.query.api.PayloadSourceKind;
import com.feipi.session.browser.query.api.PayloadVisibility;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class CallReadingEvidenceTest {
  @Test
  void usesOnlyTheCurrentScopedHistoryEpochForRequestEstimates() throws IOException {
    var initial =
        call(
            1,
            Optional.empty(),
            List.of(),
            List.of(
                evidence("base", "Stable synthetic instructions"),
                evidence("session", "Stable synthetic instructions\n"),
                evidence("developer", "Stable synthetic instructions\n"),
                evidence("fork_user", "1:400:100"),
                evidence("compaction_assistant", "1:10:2"),
                user("Unretained prior user text")));
    var replacement =
        call(
            2,
            Optional.empty(),
            List.of(),
            List.of(
                evidence("boundary", "replacement_history_measured"),
                evidence("compaction_user", "2:400:100"),
                evidence(
                    "compaction_excerpt_user", "Synthetic replacement for password=secret-probe"),
                evidence("compaction_assistant", "1:200:50"),
                evidence("compaction_user", "2:600:150"),
                evidence("compaction_tool_result", "not-a-measurement"),
                evidence("compaction_tool_input", "1:3:800"),
                evidence("compaction_reasoning", "1:800:200"),
                evidence("fork_user", "1:400:100"),
                user("Current synthetic question")));
    var child =
        call(
            3,
            Optional.of("synthetic-child"),
            List.of(),
            List.of(
                evidence("boundary", "replacement_history_measured"),
                evidence("compaction_instructions", "1:10000:2500"),
                user("Unrelated synthetic child")));
    var later = call(4, Optional.empty(), List.of(), List.of(user("Later synthetic question")));
    var unknownReplacement =
        call(
            5,
            Optional.empty(),
            List.of(),
            List.of(
                evidence("boundary", "replacement_history"),
                evidence("compaction_user", "1:400:100"),
                user("Next synthetic question")));
    var content = content(List.of(initial, replacement, child, later, unknownReplacement));

    assertThat(view(content, initial, true).tokens())
        .containsEntry("fork_user", 100L)
        .doesNotContainKey("compaction_assistant");
    var request = view(content, replacement, true);
    assertThat(request.tokens())
        .containsEntry("compaction_user_items", 2L)
        .containsEntry("compaction_user_chars", 400L)
        .containsEntry("compaction_user", 100L)
        .containsEntry("compaction_assistant", 50L)
        .doesNotContainKeys(
            "compaction_reasoning", "compaction_tool_result", "compaction_tool_input", "fork_user");
    assertThat(request.blocks())
        .extracting(CallReadingEvidence.Block::text)
        .containsSubsequence("Stable synthetic instructions", "Current synthetic question")
        .doesNotContain("Unretained prior user text");
    assertThat(request.blocks())
        .filteredOn(block -> "context_snapshot_excerpt".equals(block.kind()))
        .singleElement()
        .satisfies(
            block -> {
              assertThat(block.source()).isEqualTo("replacement_history");
              assertThat(block.text()).isEqualTo("Synthetic replacement for password=[REDACTED]");
            });
    assertThat(request.blocks())
        .filteredOn(
            block ->
                "base_instructions".equals(block.kind()) || "instructions".equals(block.kind()))
        .singleElement();
    assertThat(view(content, replacement, false).tokens()).isEmpty();
    var laterRequest = view(content, later, true);
    assertThat(laterRequest.tokens())
        .containsEntry("compaction_user", 100L)
        .doesNotContainKey("compaction_instructions");
    assertThat(laterRequest.blocks())
        .filteredOn(block -> "context_snapshot".equals(block.kind()))
        .singleElement()
        .satisfies(block -> assertThat(block.source()).isEqualTo("reconstructed"));
    assertThat(view(content, unknownReplacement, true).tokens()).isEmpty();
    assertThat(view(content, unknownReplacement, true).blocks())
        .noneMatch(block -> "context_snapshot_excerpt".equals(block.kind()));
  }

  @Test
  void withholdsPrivateContextAndMasksCredentialsInExcerpts() {
    assertThat(EvidenceExcerpt.conversation("<environment_context>synthetic private context", true))
        .isEmpty();
    for (String tag : List.of("app-context", "collaboration_mode", "plugins_instructions")) {
      assertThat(EvidenceExcerpt.conversation("<" + tag + ">synthetic runtime context", true))
          .isEmpty();
    }
    assertThat(EvidenceExcerpt.conversation("-----BEGIN PRIVATE KEY----- synthetic data", false))
        .isEmpty();
    assertThat(
            EvidenceExcerpt.conversation(
                ("Synthetic credential %s, authorization: Basic absent-probe at path:/synthetic/private")
                    .formatted("sk-" + "x".repeat(20)),
                false))
        .isEqualTo("Synthetic credential [REDACTED], [REDACTED] at path:[REDACTED]");
  }

  @Test
  void retainsDistinctOwnedToolResultOccurrencesAndIgnoresRepeatedSourceUnits() throws IOException {
    var firstResult = toolResult("a", "tool-result:1:event[1]", "Recorded result part one");
    var previous =
        call(
            1,
            Optional.empty(),
            List.of("a"),
            List.of(
                firstResult,
                firstResult,
                toolResult("a", "tool-result:2:event[2]", "Recorded result part one"),
                toolResult("orphan", "tool-result:3:event[3]", "Unowned result")));
    var child =
        call(
            2,
            Optional.of("synthetic-child"),
            List.of("a"),
            List.of(toolResult("a", "tool-result:4:event[4]", "Unrelated child result")));
    var target =
        call(
            3,
            Optional.empty(),
            List.of("a"),
            List.of(
                firstResult,
                toolResult("a", "tool-result:5:event[5]", "Recorded current result part")));
    var future =
        call(
            4,
            Optional.empty(),
            List.of("a"),
            List.of(toolResult("a", "tool-result:6:event[6]", "Unrelated future result")));
    var blocks = view(content(List.of(previous, child, target, future)), target, true).blocks();
    assertThat(blocks)
        .extracting(CallReadingEvidence.Block::text)
        .containsExactly(
            "Recorded result part one", "Recorded result part one", "Recorded current result part");
    assertThat(blocks)
        .extracting(CallReadingEvidence.Block::source)
        .containsExactly("reconstructed", "reconstructed", "current");
  }

  private static CallReadingEvidence.View view(
      NormalizedSessionContent content, NormalizedCall call, boolean request) throws IOException {
    var kind = request ? PayloadSourceKind.LLM_REQUEST : PayloadSourceKind.LLM_RESPONSE;
    var id = "main:" + (request ? "req:" : "resp:") + call.callId();
    var entry = new PayloadLookup.PayloadEntry(id, kind, call.callId(), "", false);
    return CallReadingEvidence.read(content, entry, PayloadVisibility.STANDARD).orElseThrow();
  }

  private static NormalizedSessionContent content(List<NormalizedCall> calls) {
    return NormalizedSessionContent.fromArtifact(
        new NormalizedSessionArtifact(
            NormalizedConstants.SCHEMA_VERSION,
            NormalizedAgent.CODEX,
            List.of(),
            Map.of("session_key", "codex:synthetic"),
            calls,
            List.of(),
            List.of(),
            Map.of(),
            Map.of()));
  }

  private static NormalizedCall call(
      int index, Optional<String> child, List<String> resultIds, List<Map<String, Object>> units) {
    return new NormalizedCall(
        "synthetic-" + index,
        index,
        "C" + index,
        child.isPresent() ? CallScope.SUBAGENT : CallScope.MAIN,
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        "synthetic-model",
        Optional.empty(),
        new NormalizedCallUsage(0, 0, 0, 0, 0),
        new NormalizedCallRequest(resultIds),
        NormalizedCallResponse.empty(),
        List.of(),
        units,
        Map.of(),
        Map.of(),
        child,
        Optional.empty());
  }

  private static Map<String, Object> evidence(String kind, String text) {
    return Map.of("type", "codex_context_" + kind, "role", "context", "text", text);
  }

  private static Map<String, Object> user(String text) {
    return Map.of("type", "user", "role", "user", "text", text);
  }

  private static Map<String, Object> toolResult(String id, String key, String text) {
    return Map.of(
        "type", "tool_result",
        "role", "user",
        "tool_call_id", id,
        "result_source_unit_key", key,
        "text", text);
  }
}
