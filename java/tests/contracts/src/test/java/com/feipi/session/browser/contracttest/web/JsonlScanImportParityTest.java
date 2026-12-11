package com.feipi.session.browser.contracttest.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.feipi.session.browser.application.imports.ImportedSessionUseCase;
import com.feipi.session.browser.application.sessiondetail.SessionContentReader;
import com.feipi.session.browser.contracttest.support.ContractTestComposition;
import com.feipi.session.browser.domain.normalized.NormalizedAgent;
import com.feipi.session.browser.domain.normalized.NormalizedCallUsage;
import com.feipi.session.browser.domain.normalized.NormalizedSessionContent;
import com.feipi.session.browser.index.store.sqlite.connection.IndexConnection;
import com.feipi.session.browser.index.store.sqlite.connection.PragmaConfig;
import com.feipi.session.browser.index.store.sqlite.loader.NormalizedArtifactLoader;
import com.feipi.session.browser.index.store.sqlite.schema.SchemaVersion;
import com.feipi.session.browser.query.api.PayloadVisibility;
import com.feipi.session.browser.scan.engine.FullScanEngine;
import com.feipi.session.browser.scan.engine.ScanConfig;
import com.feipi.session.browser.scan.engine.imports.IsolatedSessionImportService;
import com.feipi.session.browser.source.spi.SourceResult;
import com.feipi.session.browser.testsupport.sqlite.SqliteTestHelper;
import com.feipi.session.browser.web.WebCompositionRoot;
import com.feipi.session.browser.web.WebConfig;
import io.javalin.testtools.JavalinTest;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** 同一个合成 JSONL 经真实发现/扫描/磁盘重读与独立导入，验证事实和公开消费者。 */
class JsonlScanImportParityTest {
  private static final String SESSION = "11111111-1111-4111-8111-111111111111";
  private static final ObjectMapper JSON = new ObjectMapper();
  @TempDir Path directory;

  @ParameterizedTest
  @ValueSource(
      strings = {
        "claude_code",
        "codex",
        "codex_dual",
        "codex_tools",
        "qoder",
        "qoder_wrapped",
        "qoder_usage_revision",
        "qoder_usage_zero",
        "qoder_multi_model",
        "qoder_openai_chat",
        "claude_code_pending",
        "codex_pending",
        "qoder_pending"
      })
  void sameFileRetainsFactsAndReadablePayloadAcrossEntrypoints(String scenario) throws Exception {
    boolean pending = scenario.endsWith("_pending");
    boolean usageRevision = scenario.equals("qoder_usage_revision");
    boolean usageZero = scenario.equals("qoder_usage_zero");
    boolean multiModel = scenario.equals("qoder_multi_model");
    boolean openAiChat = scenario.equals("qoder_openai_chat");
    String agent =
        scenario.startsWith("codex_")
            ? "codex"
            : scenario.startsWith("qoder_") ? "qoder" : scenario.replace("_pending", "");
    Path root = directory.resolve("source");
    var adapter =
        ScannedSessionContentContractTest.writeSource(
            scenario.startsWith("codex_") && !pending ? scenario : agent, root);
    var candidate = adapter.discover(root).orderedItems().getFirst();
    Path sourceFile = Path.of(candidate.fingerprint().locator());
    String transcript = Files.readString(sourceFile);
    if (usageRevision || usageZero || multiModel) {
      String responses = multiModel ? QODER_MULTI_MODEL : QODER_USAGE_REVISION;
      if (usageZero) {
        responses =
            responses
                .replace("\"stop_reason\":\"tool_use\",", "")
                .replace(
                    "\"input_tokens\":100,\"cache_read_input_tokens\":90,\"cache_creation_input_tokens\":10,\"output_tokens\":20",
                    "\"cache_read_input_tokens\":0")
                .replace("{\"type\":\"user\"", QODER_UNMETERED_FRAGMENT + "{\"type\":\"user\"");
      }
      transcript = transcript.lines().findFirst().orElseThrow() + "\n" + responses;
    }
    if (openAiChat) {
      transcript = transcript.lines().findFirst().orElseThrow() + "\n" + QODER_OPENAI_CHAT;
    }
    if (agent.equals("qoder") && (pending || scenario.endsWith("_wrapped"))) {
      transcript =
          transcript
              .replace("\"type\":\"user\"", "\"type\":\"message\"")
              .replace("\"type\":\"assistant\"", "\"type\":\"message\"");
    }
    if (pending) {
      transcript =
          String.join("\n", transcript.lines().limit(agent.equals("codex") ? 2 : 1).toList());
    } else if (!agent.equals("codex")) {
      transcript =
          "{\"type\":\"runtime-config\",\"content\":\"synthetic ignored config\"}\n" + transcript;
    }
    if ("claude_code".equals(scenario)) {
      transcript =
          transcript
              .replace(
                  "\"file_path\":\"synthetic.txt\"}}",
                  """
                  "file_path":"/synthetic/fixtures/observed/SKILL.md"}},\
                  {"type":"tool_use","id":"markdown","name":"Read","input":{"file_path":"/synthetic/fixtures/shared.md"}},\
                  {"type":"tool_use","id":"failed","name":"Read","input":{"file_path":"/synthetic/fixtures/failed/SKILL.md"}},\
                  {"type":"tool_use","id":"missing","name":"Read","input":{"file_path":"/synthetic/fixtures/missing/SKILL.md"}}\
                  """)
              .replace(
                  "\"content\":\"Synthetic tool output\"}",
                  """
                  "content":"Synthetic tool output"},\
                  {"type":"tool_result","tool_use_id":"markdown","content":"Synthetic Markdown"},\
                  {"type":"tool_result","tool_use_id":"failed","is_error":true,"content":"Synthetic failure"}\
                  """);
    }
    Files.writeString(sourceFile, transcript);
    if (usageRevision) {
      try (var parsed =
          (SourceResult.Success)
              adapter.parse(adapter.discover(root).orderedItems().getFirst(), null)) {
        assertThat(
                parsed.records().stream().filter(record -> record.eventType().equals("assistant")))
            .extracting(
                record ->
                    List.of(
                        record.usage().inputTokens(),
                        record.usage().cacheReadInputTokens(),
                        record.usage().cacheCreationInputTokens(),
                        record.usage().outputTokens()))
            .containsExactly(List.of(100L, 120L, 1L, 2L), List.of(100L, 90L, 10L, 20L));
      }
    }
    var source = NormalizedAgent.fromValue(agent);
    try (var imports = new IsolatedSessionImportService(ignored -> adapter)) {
      var imported = imports.create(Files.newInputStream(sourceFile), "synthetic.jsonl", source);
      String url = "jdbc:sqlite:" + directory.resolve("index.db");
      try (var writer = DriverManager.getConnection(url)) {
        SqliteTestHelper.configureConnection(writer);
        var result =
            new FullScanEngine()
                .scan(
                    SqliteTestHelper.createIndexWriter(writer),
                    ScanConfig.defaults(
                        List.of(new ScanConfig.SourceEntry(adapter, root)),
                        directory.resolve("artifacts")));
        assertThat(result.errorCount()).as("%s", result.issues()).isZero();
        assertThat(result.successCount()).isEqualTo(1);
      }
      try (var index =
          IndexConnection.create(DriverManager.getConnection(url), PragmaConfig.DEFAULTS, url)) {
        try (var statement = index.writerConnection().createStatement();
            var rows =
                statement.executeQuery(
                    "SELECT s.user_message_count, s.total_tokens, a.path FROM sessions s JOIN session_artifacts a ON s.session_key=a.session_key WHERE a.artifact_type='normalized'")) {
          assertThat(rows.next()).isTrue();
          assertThat(rows.getLong("user_message_count"))
              .isEqualTo(imported.sessionRow().userMessageCount());
          assertThat(rows.getLong("user_message_count")).isEqualTo(openAiChat ? 2 : 1);
          assertThat(rows.getLong("total_tokens")).isEqualTo(imported.sessionRow().totalTokens());
          if (scenario.equals("qoder_wrapped")) {
            assertThat(rows.getLong("total_tokens")).isZero();
          }
          var scanned = NormalizedArtifactLoader.open(Path.of(rows.getString("path")));
          var compact = scanned.toArtifact();
          if (usageRevision || usageZero) {
            assertThat(compact.calls()).hasSize(1);
            assertThat(compact.calls().getFirst().usage())
                .isEqualTo(
                    usageRevision
                        ? new NormalizedCallUsage(100, 90, 10, 20, 220)
                        : NormalizedCallUsage.empty());
            assertThat(compact.calls().getFirst().usageSource())
                .containsEntry("usageSnapshotEventIndex", "3")
                .containsEntry("cacheReadTokenPrecision", "provider_reported")
                .containsEntry(
                    "cacheWriteTokenPrecision", usageZero ? "unavailable" : "provider_reported");
            var importedUsage = imported.artifact().calls().getFirst().usageSource();
            assertThat(importedUsage)
                .containsEntry("usageSnapshotEventIndex", "2")
                .containsEntry("cacheReadTokenPrecision", "provider_reported")
                .containsEntry(
                    "cacheWriteTokenPrecision", usageZero ? "unavailable" : "provider_reported");
            assertThat(imported.artifact().sourceUnitCatalog().values())
                .anySatisfy(
                    entry -> {
                      assertThat(entry.unitKey()).endsWith("#raw[2]");
                      assertThat(entry.payload().toString()).contains("Synthetic final fragment");
                    });
            assertThat(compact.calls().getFirst().response().toolCallIds())
                .containsExactly("tool-revision");
            assertThat(compact.toolExecutions())
                .singleElement()
                .satisfies(
                    tool -> {
                      assertThat(tool.declaredByCallId())
                          .isEqualTo(compact.calls().getFirst().callId());
                      assertThat(tool.resultConsumedByCallId()).isEmpty();
                    });
            assertThat(rows.getLong("total_tokens")).isEqualTo(usageRevision ? 220 : 0);
          }
          if (multiModel) {
            assertThat(compact.calls())
                .extracting(call -> call.model())
                .containsExactly("synthetic-model-a", "synthetic-model-b");
            assertThat(imported.artifact().calls())
                .extracting(call -> call.model())
                .containsExactly("synthetic-model-a", "synthetic-model-b");
            assertThat(compact.calls())
                .extracting(call -> call.usage().total())
                .containsExactly(23L, 31L);
            assertThat(rows.getLong("total_tokens")).isEqualTo(54);
          }
          assertThat(compact.calls()).hasSameSizeAs(imported.artifact().calls());
          assertThat(compact.calls().stream().map(call -> call.usage()).toList())
              .containsExactlyElementsOf(
                  imported.artifact().calls().stream().map(call -> call.usage()).toList());
          assertThat(
                  compact.toolExecutions().stream()
                      .map(
                          tool ->
                              List.of(
                                  tool.toolCallId(),
                                  tool.name(),
                                  tool.scope(),
                                  tool.declaredByCallId(),
                                  tool.resultConsumedByCallId()))
                      .toList())
              .containsExactlyInAnyOrderElementsOf(
                  imported.artifact().toolExecutions().stream()
                      .map(
                          tool ->
                              List.of(
                                  tool.toolCallId(),
                                  tool.name(),
                                  tool.scope(),
                                  tool.declaredByCallId(),
                                  tool.resultConsumedByCallId()))
                      .toList());
          var scanReader =
              new SessionContentReader(scanned, imported.sessionRow().userMessageCount());
          var importReader =
              new SessionContentReader(
                  NormalizedSessionContent.fromArtifact(imported.artifact()),
                  imported.sessionRow().userMessageCount());
          for (var reader : List.of(scanReader, importReader)) {
            var payload = reader.payload("round:req:1", PayloadVisibility.STANDARD).orElseThrow();
            assertThat(payload.content()).contains("Synthetic scan content question");
            if (usageRevision || usageZero) {
              assertThat(
                      reader
                          .payload("round:resp:1", PayloadVisibility.FULL)
                          .orElseThrow()
                          .content())
                  .contains("Synthetic first fragment", "Synthetic final fragment");
              assertThat(
                      reader
                          .payload("tool:input:tool-revision", PayloadVisibility.FULL)
                          .orElseThrow()
                          .content())
                  .contains("/synthetic/revision.txt");
              assertThat(
                      reader
                          .payload("tool:result:tool-revision", PayloadVisibility.FULL)
                          .orElseThrow()
                          .content())
                  .isEqualTo("Synthetic revision result");
            }
            if (scenario.equals("codex_dual")) {
              assertThat(payload.content()).containsOnlyOnce("Synthetic scan content question");
              assertThat(
                      reader
                          .payload("round:resp:1", PayloadVisibility.FULL)
                          .orElseThrow()
                          .content())
                  .containsOnlyOnce("Synthetic scan assistant answer");
            }
            if (scenario.equals("codex_tools")) {
              for (String id : List.of("a", "b")) {
                String marker = id.equals("a") ? "alpha" : "beta";
                assertThat(
                        reader
                            .payload("tool:input:tool-" + id, PayloadVisibility.FULL)
                            .orElseThrow()
                            .content())
                    .contains("/synthetic/" + marker + ".txt");
                assertThat(
                        reader
                            .payload("tool:result:tool-" + id, PayloadVisibility.FULL)
                            .orElseThrow()
                            .content())
                    .isEqualTo("synthetic " + marker + " result");
              }
            }
          }
          if (scenario.equals("codex_dual")) {
            assertThat(compact.calls()).hasSize(1);
          }
          if (scenario.equals("codex_tools")) {
            assertThat(((Number) compact.session().get("declaredTools")).intValue()).isEqualTo(2);
            assertThat(compact.toolExecutions())
                .extracting(tool -> tool.toolCallId())
                .containsExactlyInAnyOrder("tool-a", "tool-b");
            assertThat(compact.toolExecutions())
                .allSatisfy(
                    tool -> {
                      assertThat(tool.name()).isEqualTo("Read");
                      assertThat(compact.calls())
                          .anySatisfy(
                              call -> {
                                assertThat(call.callId()).isEqualTo(tool.declaredByCallId());
                                assertThat(call.response().toolCallIds())
                                    .contains(tool.toolCallId());
                              });
                    });
          }
          if (pending) {
            assertThat(compact.calls()).isEmpty();
            assertThat(compact.toolExecutions()).isEmpty();
            assertThat(scanReader.observedInputPreview())
                .isEqualTo(importReader.observedInputPreview());
          }
          assertThat(rows.next()).isFalse();
        }
        var web =
            new WebCompositionRoot(
                ContractTestComposition.queryRoot(index, new SchemaVersion(1)),
                WebConfig.defaults(),
                new ImportedSessionUseCase(imports));
        JavalinTest.test(
            web.app(),
            (app, client) -> {
              for (String base :
                  List.of(
                      "/api/sessions/" + agent + "/" + SESSION,
                      "/api/imports/" + imported.metadata().importId())) {
                if (List.of("claude_code", "codex", "qoder").contains(scenario)) {
                  assertEvidenceSearch(app.port(), base);
                  var ledgerResponse = client.get(base + "/evidence/ledger?fromCall=1&toCall=2");
                  assertThat(ledgerResponse.code()).isEqualTo(200);
                  var ledger = JSON.readTree(ledgerResponse.body().string());
                  assertThat(ledger.path("records")).hasSize(1);
                  if ("claude_code".equals(scenario)) {
                    assertSkillReadEvidence(client, ledger);
                  }
                  if (!"codex".equals(agent)) {
                    assertThat(ledger.path("confirmedResponses").isNull()).isTrue();
                    assertThat(ledger.path("logicalRecords").asInt()).isEqualTo(1);
                  }
                }
                var response = client.get(base + "/rounds");
                assertThat(response.code()).isEqualTo(200);
                var round = JSON.readTree(response.body().string()).at("/rounds/0");
                if (openAiChat) {
                  var first = client.get(base + "/round/1");
                  var second = client.get(base + "/round/2");
                  assertThat(first.code()).isEqualTo(200);
                  assertThat(second.code()).isEqualTo(200);
                  var firstCalls = JSON.readTree(first.body().string()).at("/round/calls");
                  var secondCalls = JSON.readTree(second.body().string()).at("/round/calls");
                  assertThat(firstCalls).hasSize(1);
                  assertThat(secondCalls).hasSize(1);
                  var calls = List.of(firstCalls.get(0), secondCalls.get(0));
                  assertThat(calls)
                      .extracting(call -> call.at("/usage/total").asLong())
                      .containsExactly(407L, 265L);
                  assertThat(calls)
                      .extracting(
                          call ->
                              List.of(
                                  call.at("/usage/fresh").asLong(),
                                  call.at("/usage/cacheRead").asLong(),
                                  call.at("/usage/output").asLong()))
                      .containsExactly(List.of(325L, 0L, 82L), List.of(138L, 0L, 127L));
                  for (var call : calls) {
                    assertThat(call.at("/usage/provenance/cacheRead").asText())
                        .isEqualTo("provider_reported");
                    assertThat(call.at("/usage/provenance/cacheWrite").asText())
                        .isEqualTo("unavailable");
                    assertThat(call.path("requestAvailable").asBoolean()).isTrue();
                    assertThat(call.path("responseAvailable").asBoolean()).isTrue();
                  }
                  var metrics = client.get(base + "/metrics");
                  assertThat(metrics.code()).isEqualTo(200);
                  var tokens = JSON.readTree(metrics.body().string()).path("tokens");
                  assertThat(tokens.path("total").asLong()).isEqualTo(672);
                  assertThat(tokens.at("/provenance/freshInput").asText())
                      .isEqualTo("provider_reported");
                  assertThat(tokens.at("/provenance/output").asText())
                      .isEqualTo("provider_reported");
                }
                if (usageRevision || usageZero) {
                  assertThat(round.path("callCount").asInt()).isEqualTo(1);
                  assertThat(round.at("/tokens/provenance/cacheRead").asText())
                      .isEqualTo("provider_reported");
                  assertThat(round.at("/tokens/provenance/cacheWrite").asText())
                      .isEqualTo(usageZero ? "unavailable" : "provider_reported");
                }
                if (pending) {
                  assertThat(round.path("callCount").asInt()).isZero();
                  assertThat(round.at("/parity/observedInputAvailable").asBoolean()).isTrue();
                  assertThat(round.at("/parity/summary").asText())
                      .contains("Synthetic scan content question");
                }
                if (pending || scenario.equals("qoder_wrapped") || scenario.equals("codex_dual")) {
                  assertThat(round.at("/tokens/provenance/freshInput").asText())
                      .isEqualTo("unknown");
                }
                var payload = client.get(base + "/payload/round:req:1");
                assertThat(payload.code()).isEqualTo(200);
                assertThat(JSON.readTree(payload.body().string()).path("content").asText())
                    .contains("Synthetic scan content question");
                if (scenario.equals("codex_tools")) {
                  assertThat(round.path("toolCallCount").asInt()).isEqualTo(2);
                  assertThat(round.at("/tokens/provenance/freshInput").asText())
                      .as("%s: %s", base, round)
                      .isEqualTo("provider_reported");
                  for (String id : List.of("a", "b")) {
                    var result = client.get(base + "/payload/tool:result:tool-" + id);
                    assertThat(result.code()).isEqualTo(200);
                    assertThat(JSON.readTree(result.body().string()).path("content").asText())
                        .isEqualTo("synthetic " + (id.equals("a") ? "alpha" : "beta") + " result");
                  }
                }
              }
            });
      }
    }
  }

  private static void assertSkillReadEvidence(
      io.javalin.testtools.HttpClient client, JsonNode ledger) throws Exception {
    var links = ledger.path("sourceLinks");
    assertThat(links).hasSize(4);
    for (var link : links) {
      var response = client.get(link.path("sourcePath").asText());
      assertThat(response.code()).isEqualTo(200);
      var detail = JSON.readTree(response.body().string());
      assertThat(detail.toString()).doesNotContain("/synthetic/fixtures/");
      String tool = detail.at("/source/toolId").asText();
      var observed = detail.path("toolObservation");
      if ("tool1".equals(tool)) {
        assertThat(observed.path("skillObservation").asText()).isEqualTo("read_result_observed");
        assertThat(observed.path("skillKey").asText()).matches("[a-f0-9]{64}");
        var result = client.get(observed.at("/occurrences/0").asText());
        assertThat(result.code()).isEqualTo(200);
      } else {
        assertThat(observed.path("skillObservation").isNull()).isTrue();
        assertThat(observed.path("skillKey").isNull()).isTrue();
      }
      var markdown = observed.path("markdownObservation");
      if (List.of("markdown", "tool1").contains(tool)) {
        assertThat(markdown.asText()).isEqualTo("read_result_observed");
      } else {
        assertThat(markdown.isNull()).isTrue();
      }
    }
  }

  private static void assertEvidenceSearch(int port, String base) throws Exception {
    try (var http = HttpClient.newBuilder().proxy(ProxySelector.of(null)).build()) {
      for (String field : List.of("REQUEST", "RESPONSE")) {
        String word =
            "REQUEST".equals(field) ? "Synthetic scan content" : "Synthetic scan assistant";
        var payload =
            JSON.createObjectNode()
                .put("needle", word)
                .put("fromCall", 1)
                .put("toCall", 2)
                .put("limit", 20);
        payload.putArray("fields").add(field);
        var request =
            HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + base + "/evidence/search"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
                .build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("%s", response.body()).isEqualTo(200);
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
        assertThat(response.body()).doesNotContain(word);
        var page = JSON.readTree(response.body());
        assertThat(page.path("scope").asText()).isEqualTo(base);
        assertThat(page.path("matched").asInt()).isEqualTo(1);
        var anchor = page.at("/hits/0/anchor");
        assertThat(anchor.path("field").asText()).isEqualTo(field);
        assertThat(anchor.path("sourceRecord").isIntegralNumber()).isTrue();
        assertThat(anchor.path("callIndex").asInt()).isEqualTo(1);
        assertThat(anchor.path("callId").asText()).isNotBlank();
      }
    }
  }

  private static final String QODER_USAGE_REVISION =
      """
      {"type":"assistant","message":{"id":"response-a","model":"synthetic-model","content":[{"type":"text","text":"Synthetic first fragment"}],"usage":{"input_tokens":100,"cache_read_input_tokens":120,"cache_creation_input_tokens":1,"output_tokens":2}}}
      {"type":"assistant","message":{"id":"response-a","model":"synthetic-model","stop_reason":"tool_use","content":[{"type":"text","text":"Synthetic final fragment"},{"type":"tool_use","id":"tool-revision","name":"Read","input":{"path":"/synthetic/revision.txt"}}],"usage":{"input_tokens":100,"cache_read_input_tokens":90,"cache_creation_input_tokens":10,"output_tokens":20}}}
      {"type":"user","message":{"content":[{"type":"tool_result","tool_use_id":"tool-revision","content":"Synthetic revision result"}]}}
      """;

  private static final String QODER_MULTI_MODEL =
      """
      {"type":"assistant","message":{"id":"attempt-a","model":"synthetic-model-a","stop_reason":"end_turn","content":"Synthetic first model response","usage":{"input_tokens":20,"cache_read_input_tokens":0,"cache_creation_input_tokens":0,"output_tokens":3}}}
      {"type":"assistant","message":{"id":"attempt-b","model":"synthetic-model-b","stop_reason":"end_turn","content":"Synthetic retry model response","usage":{"input_tokens":30,"cache_read_input_tokens":0,"cache_creation_input_tokens":0,"output_tokens":1}}}
      """;

  private static final String QODER_UNMETERED_FRAGMENT =
      """
      {"type":"assistant","message":{"id":"response-a","stop_reason":"tool_use","content":"Synthetic fragment without usage"}}
      """;

  private static final String QODER_OPENAI_CHAT =
      """
      {"type":"assistant","message":{"id":"chat-a","model":"synthetic-model","stop_reason":"end_turn","content":"Synthetic first Chat response","usage":{"prompt_tokens":325,"completion_tokens":82,"total_tokens":407,"prompt_tokens_details":{"cached_tokens":0},"completion_tokens_details":{"reasoning_tokens":60}}}}
      {"type":"user","message":{"content":"Synthetic follow-up"}}
      {"type":"assistant","message":{"id":"chat-b","model":"synthetic-model","stop_reason":"end_turn","content":"Synthetic second Chat response","usage":{"prompt_tokens":138,"completion_tokens":127,"total_tokens":265,"prompt_tokens_details":{"cached_tokens":0},"completion_tokens_details":{"reasoning_tokens":90}}}}
      """;
}
