package com.feipi.session.browser.web.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.feipi.session.browser.application.sessiondetail.SessionContentReader;
import com.feipi.session.browser.domain.enums.CallScope;
import com.feipi.session.browser.domain.normalized.ByteRange;
import com.feipi.session.browser.domain.normalized.NormalizedAgent;
import com.feipi.session.browser.domain.normalized.NormalizedCall;
import com.feipi.session.browser.domain.normalized.NormalizedCallRequest;
import com.feipi.session.browser.domain.normalized.NormalizedCallResponse;
import com.feipi.session.browser.domain.normalized.NormalizedCallUsage;
import com.feipi.session.browser.domain.normalized.NormalizedConstants;
import com.feipi.session.browser.domain.normalized.NormalizedContentHeader;
import com.feipi.session.browser.domain.normalized.NormalizedSessionContent;
import com.feipi.session.browser.domain.normalized.NormalizedSessionMetadata;
import com.feipi.session.browser.domain.normalized.NormalizedSourceFile;
import com.feipi.session.browser.domain.normalized.NormalizedToolExecution;
import com.feipi.session.browser.domain.normalized.SourceFileRole;
import com.feipi.session.browser.domain.normalized.SourceUnitCatalogEntry;
import com.feipi.session.browser.domain.normalized.SourceUnitDirection;
import com.feipi.session.browser.domain.normalized.SourceUnitRefRange;
import com.feipi.session.browser.domain.source.SourceToolObservation;
import com.feipi.session.browser.query.api.PayloadVisibility;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** 合成目录引用覆盖首屏摘要、源时间和跨轮消费工具结果；不读取本机原始会话。 */
class SessionTraceEvidenceTest {
  @ParameterizedTest
  @ValueSource(strings = {"tool_result", "function_call_output", "custom_tool_call_output"})
  void catalogOnlyMessagesAndCommandsStayInTheirDeclaringRound(String resultType) throws Exception {
    var content = content(resultType);
    var rows =
        SessionContentProjection.rounds(
            SessionDetailParityAnalyzerTest.healthDetail(false, 0), content);
    assertThat(rows).hasSize(4);
    assertThat(rows.get(0).parity())
        .containsEntry("summary", "检查合成模块")
        .containsEntry("summaryRole", "user")
        .containsEntry("time", "09:02:03");
    assertThat(rows.get(1).parity())
        .containsEntry("summary", "Shell × 2 · 如 printf")
        .containsEntry("summaryRole", "tool");
    assertThat(rows.get(1).callCount()).isEqualTo(2);
    assertThat(rows.get(1).toolCallCount()).isEqualTo(2);
    assertThat(rows.get(1).parity()).containsEntry("time", "09:03:04");
    assertThat(rows.get(2).parity())
        .containsEntry("summary", "合成验证完成")
        .containsEntry("summaryRole", "assistant")
        .containsEntry("time", "09:04:05");
    assertThat(rows.get(3).parity()).containsEntry("summary", "").containsEntry("time", "");

    var reader = new SessionContentReader(content, 0);
    String response =
        reader.payload("main:resp:a", PayloadVisibility.STANDARD).orElseThrow().content();
    assertThat(response).contains("alpha", "工具指令").doesNotContain("beta", "child", "历史工具输出");
    assertThat(reader.payload("main:resp:b", PayloadVisibility.STANDARD).orElseThrow().content())
        .contains("beta")
        .doesNotContain("alpha", "child", "历史工具输出");
    assertThat(reader.payload("tool:input:ta", PayloadVisibility.STANDARD).orElseThrow().content())
        .contains("alpha")
        .doesNotContain("beta");
    assertThat(reader.payload("tool:input:tb", PayloadVisibility.STANDARD).orElseThrow().content())
        .contains("printf beta")
        .doesNotContain("alpha", "child");
    assertThat(reader.payload("tool:result:ta", PayloadVisibility.STANDARD).orElseThrow().content())
        .isEqualTo("历史工具输出");
    try (var export = reader.exportPayloads()) {
      assertThat(
              export.payload("tool:result:ta", PayloadVisibility.STANDARD).orElseThrow().content())
          .isEqualTo("历史工具输出");
    }
    var previews = SessionContentPreviews.read(content);
    assertThat(reader.payload("main:req:b", PayloadVisibility.STANDARD).orElseThrow().content())
        .contains("检查合成模块", "历史工具输出");
    assertThat(previews.toolInputSummaries(reader.findCall("b").orElseThrow()))
        .containsOnlyKeys("tb")
        .containsEntry("tb", new ToolInputPreview.Summary("printf beta", "shell"));
  }

  @Test
  void responsePayloadContainsItsOwnCommandAndResultEvidenceWithoutAttribution() throws Exception {
    var content = content();
    var context =
        new SessionApiService.SessionApiContext(
            SessionDetailParityAnalyzerTest.healthDetail(false, 0), null, null, content);
    var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
    assertThat(
            mapper
                .valueToTree(responsePayload(context, "main:resp:a"))
                .at("/responseTools/0/id")
                .asText())
        .isEqualTo("ta");
    assertThat(responsePayload(context, "main:resp:a").responseTools())
        .containsExactly(
            new ApiResponses.ResponseToolEvidence(
                "ta", "exec_command", "printf alpha", true, true, null));
    assertThat(responsePayload(context, "main:resp:b").responseTools())
        .containsExactly(
            new ApiResponses.ResponseToolEvidence(
                "tb", "exec_command", "printf beta", true, false, null));
    assertThat(responsePayload(context, "sa:resp:child").responseTools())
        .containsExactly(
            new ApiResponses.ResponseToolEvidence(
                "tc", "exec_command", "printf child", true, false, null));
    assertThat(responsePayload(context, "main:resp:c").responseTools()).isEmpty();
    assertThat(responsePayload(context, "main:req:b").responseTools()).isEmpty();
    assertThat(responsePayload(context, "tool:input:ta").responseTools()).isEmpty();
    assertThat(responsePayload(context, "round:resp:2").responseTools()).isEmpty();
  }

  @Test
  void aConflictingToolOwnerDoesNotProduceAResponseNavigationLink() throws Exception {
    var content =
        content(
            "function_call_output",
            List.of(tool("ta", "b", false), tool("tb", "b", false), tool("tc", "child", true)));
    var context =
        new SessionApiService.SessionApiContext(
            SessionDetailParityAnalyzerTest.healthDetail(false, 0), null, null, content);
    assertThat(responsePayload(context, "main:resp:a").responseTools()).isEmpty();
    assertThat(responsePayload(context, "main:resp:b").responseTools())
        .extracting(ApiResponses.ResponseToolEvidence::id)
        .containsExactly("tb");
    var result = responsePayload(context, "tool:result:ta");
    assertThat(result.content()).isEqualTo("历史工具输出");
    assertThat(result.toolResult().declaringResponse()).isNull();
    assertThat(
            new com.fasterxml.jackson.databind.ObjectMapper()
                .valueToTree(result)
                .at("/toolResult/declaringResponse")
                .isNull())
        .isTrue();
  }

  @Test
  void standaloneToolResultLocatesItsDeclaringResponseRatherThanItsConsumer() throws Exception {
    var context =
        new SessionApiService.SessionApiContext(
            SessionDetailParityAnalyzerTest.healthDetail(false, 0), null, null, content());
    var result = responsePayload(context, "tool:result:ta");
    assertThat(result.content()).isEqualTo("历史工具输出");
    assertThat(result.toolResult().declaringResponse())
        .isEqualTo(new ApiResponses.DeclaringResponse("main:resp:a", "a", "C1", "main", 1));
    assertThat(responsePayload(context, "main:req:b").content()).contains("历史工具输出");
  }

  @ParameterizedTest
  @ValueSource(strings = {"ta", "different", ""})
  void serializedImportResultMustCorroborateItsCatalogLabel(String sourceId) throws Exception {
    var content =
        content(
            "tool_result",
            List.of(tool("ta", "a", false), tool("tb", "b", false), tool("tc", "child", true)),
            """
            {"type":"function_call_output","call_id":"%s","output":{"call_id":"ta","text":"synthetic"}}
            """
                .formatted(sourceId),
            Optional.of("ta"));
    var context =
        new SessionApiService.SessionApiContext(
            SessionDetailParityAnalyzerTest.healthDetail(false, 0), null, null, content);
    assertThat(responsePayload(context, "main:resp:a").responseTools())
        .singleElement()
        .satisfies(tool -> assertThat(tool.resultObserved()).isEqualTo("ta".equals(sourceId)));
  }

  private static ApiResponses.PayloadResponse responsePayload(
      SessionApiService.SessionApiContext context, String id) throws Exception {
    var reader = context.contentReader();
    var entry = reader.payload(id, PayloadVisibility.STANDARD).orElseThrow();
    return SessionApiHandler.payloadResponse(context, entry, reader.roundIndex());
  }

  @Test
  void toolClockUsesItsDeclaringSourceRatherThanAnotherScopeOrItsResult() throws Exception {
    var content = content();
    var page = SessionExecutionProjection.read(content, "synthetic-clock", null, 30, null, "");
    var timings =
        page.items().stream()
            .map(SessionExecutionProjection.Item::tool)
            .filter(java.util.Objects::nonNull)
            .toList();
    assertThat(timings).hasSize(3);
    assertThat(timings)
        .filteredOn(tool -> "ta".equals(tool.toolCallId()))
        .singleElement()
        .satisfies(
            tool -> {
              assertThat(tool.timestamp()).isEqualTo("2026-01-01T01:02:03Z");
              assertThat(tool.durationMs()).isZero();
            });
    assertThat(timings)
        .filteredOn(tool -> "tc".equals(tool.toolCallId()))
        .singleElement()
        .satisfies(tool -> assertThat(tool.timestamp()).isNull());
    var previews = SessionContentPreviews.read(content);
    assertThat(previews.toolTimestamp(tool("ta", "child", true))).isNull();
  }

  @Test
  void materializedDetailsUseTheSameCatalogEvidenceAndDoNotBorrowHistoricalUserText()
      throws Exception {
    var artifact = content().toArtifact();
    var rounds =
        com.feipi.session.browser.application.sessiondetail.SessionDetailAssembler.buildRounds(
            artifact.calls(), artifact.toolExecutions());
    var row = SessionDetailParityAnalyzerTest.healthDetail(false, 0).sessionRow();
    var detail =
        new com.feipi.session.browser.application.sessiondetail.SessionDetail(
            row, rounds, List.of(), PayloadVisibility.STANDARD, "", "", "synthetic");
    var parity = SessionDetailParityAnalyzer.analyze(detail, artifact, false);
    assertThat(parity.round(1).toMap())
        .containsEntry("summary", "检查合成模块")
        .containsEntry("time", "09:02:03");
    assertThat(parity.round(2).toMap()).containsEntry("summary", "Shell · printf");
    assertThat(parity.round(2).toMap()).containsEntry("time", "09:03:04");
    var rows = RoundIndexProjection.pageDtos(detail, artifact, parity);
    assertThat(rows.getFirst().parity()).containsEntry("summary", "检查合成模块");
    assertThat(rows.get(1).parity()).containsEntry("summary", "Shell · printf");
  }

  @Test
  void frozenSourcePathIsAvailableOnlyForLocalDetailsAndUnmeasuredBudgetIsNotZero() {
    var detail = SessionDetailParityAnalyzerTest.healthDetail(false, 0);
    var local = SessionDetailParityAnalyzer.analyze(detail, null, content(), true);
    assertThat(local.meta).containsEntry("sessionFilePath", "/synthetic/trace.jsonl");
    assertThat(local.diagnostics).containsEntry("contextSegmentsAvailable", false);
    assertThat(SessionDetailParityAnalyzer.analyze(detail, null, content(), false).meta)
        .containsEntry("sessionFilePath", "");
  }

  @Test
  void innerCommandSignalsAgreeAcrossFiltersDiagnosticsAndResultsWithoutCountingOuterFailure()
      throws Exception {
    var content =
        content(
            "function_call_output",
            List.of(
                innerTool("ta", "a", false, 1),
                tool("tb", "b", false),
                innerTool("tc", "child", true, null)));
    var base = SessionDetailParityAnalyzerTest.healthDetail(false, 0);
    var summary = SessionDetailParityAnalyzer.analyze(base, null, content, false);
    assertThat(summary.metrics)
        .containsEntry("failedTools", 0L)
        .containsEntry("innerCommandIssues", 2L)
        .containsEntry("issueRounds", 2L);
    assertThat(summary.diagnostics).containsEntry("runHealth", "Issue signals detected");
    var rows = SessionContentProjection.rounds(base, content);
    assertThat(rows).extracting("failedToolCount").containsOnly(0);
    assertThat(rows.stream().filter(row -> Boolean.TRUE.equals(row.parity().get("hasIssues"))))
        .extracting("roundIndex")
        .containsExactly(1, 2);
    var materialized = content.toArtifact();
    var detail =
        new com.feipi.session.browser.application.sessiondetail.SessionDetail(
            base.sessionRow(),
            com.feipi.session.browser.application.sessiondetail.SessionDetailAssembler.buildRounds(
                materialized.calls(), materialized.toolExecutions()),
            List.of(),
            PayloadVisibility.STANDARD,
            "",
            "",
            "synthetic");
    var materializedResult = SessionDetailParityAnalyzer.analyze(detail, materialized, false);
    assertThat(materializedResult.metrics)
        .containsEntry("failedTools", 0L)
        .containsEntry("innerCommandIssues", 2L);
    assertThat(materializedResult.round(2).hasIssues()).isTrue();

    var diagnostics = SessionExecutionProjection.diagnostics(content);
    assertThat(diagnostics.failures()).isZero();
    assertThat(diagnostics.innerCommandIssues()).isEqualTo(2);
    assertThat(diagnostics.firstFailure()).isEqualTo("ta");
    assertThat(diagnostics.firstFailureEvidence().kind()).isEqualTo("inner_command_exit");
    assertThat(diagnostics.firstFailureEvidence().exitCode()).isEqualTo(1);
    assertThat(diagnostics.firstFailureTool().resultObserved()).isTrue();
    var filtered =
        SessionExecutionProjection.read(content, "filtered-test", null, 20, "ta", "failed");
    assertThat(filtered.items())
        .extracting(item -> item.tool().toolCallId())
        .containsExactly("ta", "tc");

    var result = SessionContentPreviews.read(content, "ta").toolResultEvidence();
    assertThat(result.durationNanos()).isNull();
    assertThat(result.durationMs()).isNull();
    assertThat(result.innerCommand())
        .isEqualTo(
            new ApiResponses.InnerCommandEvidence(
                8_001L, 1, "failed", "codex:item_completed#event[4]"));
    assertThat(SessionContentPreviews.read(content, "tb").toolResultEvidence().innerCommand())
        .isNull();
  }

  static NormalizedSessionContent content() {
    return content("function_call_output");
  }

  private static NormalizedSessionContent content(String resultType) {
    return content(
        resultType,
        List.of(tool("ta", "a", false), tool("tb", "b", false), tool("tc", "child", true)));
  }

  private static NormalizedSessionContent content(
      String resultType, List<NormalizedToolExecution> tools) {
    return content(
        resultType,
        tools,
        Map.of("type", resultType, "call_id", "ta", "output", "历史工具输出"),
        Optional.empty());
  }

  private static NormalizedSessionContent content(
      String resultType,
      List<NormalizedToolExecution> tools,
      Object resultPayload,
      Optional<String> resultLabel) {
    var catalog =
        Map.of(
            "user", entry("user", "input_text", true, "检查合成模块", "", Map.of("role", "user")),
            "ta",
                entry(
                    "ta",
                    "function_call",
                    false,
                    "",
                    "2026-01-01T01:02:03Z",
                    command("ta", "alpha")),
            "tb",
                entry(
                    "tb",
                    "function_call",
                    false,
                    "",
                    "2026-01-01T01:03:04Z",
                    command("tb", "beta")),
            "tc", entry("tc", "function_call", false, "", "", command("tc", "child")),
            "result",
                entry(
                    "result",
                    resultType,
                    true,
                    "",
                    "2026-01-01T01:33:04Z",
                    resultPayload,
                    resultLabel),
            "text",
                entry(
                    "text",
                    "output_text",
                    false,
                    "合成验证完成",
                    "2026-01-01T01:04:05Z",
                    Map.of("role", "assistant")));
    var calls =
        List.of(
            call(
                "a",
                1,
                List.of("ta"),
                List.of(),
                List.of(
                    new SourceUnitRefRange(
                        Optional.of("messages"), 0, 1, List.of(), Optional.of("user")),
                    range("ta", "assistant")),
                false),
            call(
                "b",
                2,
                List.of("tb"),
                List.of("ta"),
                List.of(range("user", "user"), range("result", "user"), range("tb", "assistant")),
                false),
            call("c", 3, List.of(), List.of(), List.of(range("text", "assistant")), false),
            call("d", 4, List.of(), List.of(), List.of(), false),
            call("child", 5, List.of("tc"), List.of(), List.of(range("tc", "assistant")), true));
    return NormalizedSessionContent.fromLists(
        new NormalizedContentHeader(
            NormalizedConstants.SCHEMA_VERSION,
            NormalizedAgent.CODEX,
            new NormalizedSessionMetadata(Map.of()),
            Map.of(
                "calls",
                5L,
                "toolExecutions",
                3L,
                "diagnostics",
                0L,
                "sourceFiles",
                1L,
                "sourceUnitCatalog",
                6L,
                "sourceUnitSequenceEntries",
                1L)),
        List.of(
            new NormalizedSourceFile(
                SourceFileRole.CODEX_ROLLOUT,
                java.nio.file.Path.of("/synthetic/trace.jsonl"),
                Optional.empty(),
                Optional.empty())),
        calls,
        tools,
        List.of(),
        catalog,
        Map.of("messages", List.of("user")));
  }

  private static Map<String, Object> command(String id, String text) {
    return Map.of(
        "type",
        "function_call",
        "call_id",
        id,
        "name",
        "exec_command",
        "arguments",
        "{\"command\":\"printf " + text + "\"}");
  }

  private static SourceUnitRefRange range(String key, String role) {
    return new SourceUnitRefRange(Optional.empty(), 0, 1, List.of(key), Optional.of(role));
  }

  private static SourceUnitCatalogEntry entry(
      String key,
      String type,
      boolean request,
      String text,
      String timestamp,
      Map<String, Object> payload) {
    return entry(key, type, request, text, timestamp, payload, Optional.empty());
  }

  private static SourceUnitCatalogEntry entry(
      String key,
      String type,
      boolean request,
      String text,
      String timestamp,
      Object payload,
      Optional<String> label) {
    return new SourceUnitCatalogEntry(
        key,
        "/synthetic/trace.jsonl",
        "fixture:" + key,
        type,
        "visible",
        request ? SourceUnitDirection.REQUEST : SourceUnitDirection.RESPONSE,
        0,
        0,
        ByteRange.empty(),
        "synthetic-hash",
        timestamp.isEmpty() ? Optional.empty() : Optional.of(timestamp),
        label,
        50,
        Optional.empty(),
        text.isEmpty() ? Optional.empty() : Optional.of(text),
        payload,
        Optional.empty(),
        Optional.empty(),
        List.of());
  }

  private static NormalizedCall call(
      String id,
      int index,
      List<String> declarations,
      List<String> consumed,
      List<SourceUnitRefRange> ranges,
      boolean child) {
    return new NormalizedCall(
        id,
        index,
        "C" + index,
        child ? CallScope.SUBAGENT : CallScope.MAIN,
        child ? Optional.of("b") : Optional.empty(),
        Optional.empty(),
        Optional.of(child ? "turn-b" : "turn-" + id),
        "synthetic-model",
        Optional.empty(),
        new NormalizedCallUsage(1, 0, 0, 1, 2),
        new NormalizedCallRequest(consumed),
        new NormalizedCallResponse(declarations),
        ranges,
        List.of(),
        Map.of(),
        Map.of(),
        child ? Optional.of("synthetic-child") : Optional.empty(),
        Optional.empty());
  }

  private static NormalizedToolExecution tool(String id, String owner, boolean child) {
    return new NormalizedToolExecution(
        id,
        "exec_command",
        child ? CallScope.SUBAGENT : CallScope.MAIN,
        owner,
        id.equals("ta") ? Optional.of("b") : Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        0,
        List.of(),
        child ? Optional.of("synthetic-child") : Optional.empty());
  }

  private static NormalizedToolExecution innerTool(
      String id, String owner, boolean child, Integer exit) {
    return new NormalizedToolExecution(
        id,
        "exec_command",
        child ? CallScope.SUBAGENT : CallScope.MAIN,
        owner,
        id.equals("ta") ? Optional.of("b") : Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        null,
        List.of(),
        child ? Optional.of("synthetic-child") : Optional.empty(),
        Optional.of(
            new SourceToolObservation(
                id,
                8_001L,
                exit,
                "failed",
                null,
                SourceToolObservation.INNER_COMMAND,
                "codex:item_completed#event[4]",
                null)));
  }
}
