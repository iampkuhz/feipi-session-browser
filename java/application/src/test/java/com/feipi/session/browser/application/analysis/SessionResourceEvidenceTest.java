package com.feipi.session.browser.application.analysis;

import static org.assertj.core.api.Assertions.assertThat;

import com.feipi.session.browser.application.sessiondetail.CallReadingEvidence;
import com.feipi.session.browser.domain.enums.CallScope;
import com.feipi.session.browser.domain.normalized.NormalizedAgent;
import com.feipi.session.browser.domain.normalized.NormalizedCall;
import com.feipi.session.browser.domain.normalized.NormalizedCallRequest;
import com.feipi.session.browser.domain.normalized.NormalizedCallResponse;
import com.feipi.session.browser.domain.normalized.NormalizedCallUsage;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class SessionResourceEvidenceTest {
  @Test
  void distinguishesCatalogContextEnvelopesAndDeclaredNamesFromLiteralHits() {
    List<Map<String, Object>> parts =
        List.of(
            Map.of(
                "type",
                "codex_context_developer",
                "text",
                """
            <skills_instructions>
            ## Skills
            ### Available skills
            - synthetic: synthetic catalog entry (file: synthetic/SKILL.md)
            </skills_instructions>
            """),
            Map.of(
                "type",
                "codex_context_developer",
                "text",
                """
            <skill>
            <name>synthetic</name>
            <path>synthetic/SKILL.md</path>
            Synthetic instructions
            </skill>
            """),
            Map.of(
                "type",
                "user",
                "role",
                "user",
                "text",
                """
            # AGENTS.md instructions for synthetic/project
            <INSTRUCTIONS>
            Synthetic repository instructions
            </INSTRUCTIONS>
            """),
            Map.of("type", "user", "role", "user", "text", "AGENTS.md SKILL.md mcp__demo__lookup"),
            Map.of("type", "tool_use", "id", "matched", "name", "mcp__demo__lookup"),
            Map.of("type", "tool_use", "id", "unbound", "name", "mcp__demo__format"));
    var call = call(parts);
    var signals = CallReadingEvidence.resourceSignals(NormalizedAgent.CODEX, call);
    assertThat(signals)
        .containsExactly(
            new CallReadingEvidence.ResourceSignal("skill", "catalog_in_context", "request", 0),
            new CallReadingEvidence.ResourceSignal("skill", "definition_in_context", "request", 1),
            new CallReadingEvidence.ResourceSignal(
                "markdown", "instruction_envelope_only", "request", 2),
            new CallReadingEvidence.ResourceSignal("mcp", "declared_name_only", "response", 4));
    assertThat(CallReadingEvidence.resourceSignals(NormalizedAgent.QODER, call))
        .containsExactly(signals.getLast());
  }

  @Test
  void detectsOmittedCatalogFragmentsWithoutChangingRetainedPositions() {
    var complete = catalogSources(100);
    var limited = catalogSources(101);
    assertThat(complete.limited()).isFalse();
    assertThat(limited.limited()).isTrue();
    assertThat(limited.items()).hasSize(100).isEqualTo(complete.items());
    assertThat(limited.items().getLast().eventIndex()).isEqualTo(17);
    assertThat(limited.items().getLast().part()).isZero();
    assertThat(limited.items().getLast().fragment()).isEqualTo(99);
  }

  @Test
  void distinguishesExhaustedScanBudgetFromACompleteEmptyProjection() {
    Map<String, Object> unrelated = Map.of("type", "user", "text", "Synthetic text");
    var exact =
        CallReadingEvidence.activitySources(
            NormalizedAgent.CODEX, call(java.util.Collections.nCopies(4096, unrelated)));
    assertThat(exact.items()).isEmpty();
    assertThat(exact.limited()).isFalse();
    var parts = new java.util.ArrayList<>(java.util.Collections.nCopies(4096, unrelated));
    parts.add(
        Map.of("type", "tool_use", "source_event_index", 4096, "id", "matched", "name", "Read"));
    var partial = CallReadingEvidence.activitySources(NormalizedAgent.CODEX, call(parts));
    assertThat(partial.items()).isEmpty();
    assertThat(partial.limited()).isTrue();
  }

  private static CallReadingEvidence.ActivitySources catalogSources(int count) {
    String entries =
        IntStream.range(0, count)
            .mapToObj(i -> "- synthetic: catalog entry (file: synthetic/" + i + "/SKILL.md)\n")
            .collect(Collectors.joining());
    var catalog =
        Map.<String, Object>of(
            "type",
            "codex_context_developer",
            "source_event_index",
            17,
            "text",
            "<skills_instructions>\n## Skills\n### Available skills\n"
                + entries
                + "</skills_instructions>");
    return CallReadingEvidence.activitySources(NormalizedAgent.CODEX, call(List.of(catalog)));
  }

  private static NormalizedCall call(List<Map<String, Object>> parts) {
    return new NormalizedCall(
        "fixture-call",
        1,
        "C1",
        CallScope.MAIN,
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        "synthetic",
        Optional.empty(),
        NormalizedCallUsage.empty(),
        NormalizedCallRequest.empty(),
        new NormalizedCallResponse(List.of("matched")),
        List.of(),
        parts,
        Map.of(),
        Map.of());
  }
}
