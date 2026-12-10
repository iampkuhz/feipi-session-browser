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
    var call =
        new NormalizedCall(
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
}
