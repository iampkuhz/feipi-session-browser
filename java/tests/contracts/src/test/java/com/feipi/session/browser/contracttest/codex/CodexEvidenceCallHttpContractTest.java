package com.feipi.session.browser.contracttest.codex;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.feipi.session.browser.application.imports.ImportedSessionUseCase;
import com.feipi.session.browser.contracttest.support.ContractTestComposition;
import com.feipi.session.browser.index.store.sqlite.connection.IndexConnection;
import com.feipi.session.browser.index.store.sqlite.connection.PragmaConfig;
import com.feipi.session.browser.index.store.sqlite.schema.SchemaVersion;
import com.feipi.session.browser.scan.engine.FullScanEngine;
import com.feipi.session.browser.scan.engine.ScanConfig;
import com.feipi.session.browser.scan.engine.imports.IsolatedSessionImportService;
import com.feipi.session.browser.source.codex.CodexSourceAdapter;
import com.feipi.session.browser.testsupport.sqlite.SqliteTestHelper;
import com.feipi.session.browser.web.WebCompositionRoot;
import com.feipi.session.browser.web.WebConfig;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** 合成 rollout 经发布扫描和 multipart HTTP 上传后使用同一响应口径。 */
class CodexEvidenceCallHttpContractTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String PARENT = "00000000-0000-4000-8000-000000000013";
  private static final String CHILD = "00000000-0000-4000-8000-000000000014";
  private static final String PERSONAL = "/api/sessions/codex/" + PARENT;
  private static final String MEASURED =
      "{\"input_tokens\":60,\"cached_input_tokens\":20,\"output_tokens\":4,\"total_tokens\":64}";
  private static final String RESPONSE_BODY =
      """
      {"type":"response_item","payload":{"type":"message","role":"assistant","id":"msg_synthetic","content":"SYNTHETIC_UNBOUND_ANSWER"}}
      """;

  @TempDir Path directory;

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void scanAndHttpUploadUseTheSameResponseIdentityAndKnownUsage(boolean managed) throws Exception {
    Path source =
        write(
            PARENT,
            session(PARENT)
                + """
              {"type":"turn_context","payload":{"turn_id":"synthetic-turn","model":"gpt-5.4"}}
              {"type":"response_item","payload":{"type":"message","role":"user","content":"SYNTHETIC_QUESTION"}}
              """
                + RESPONSE_BODY
                + observation("resp_one", null)
                + observation("resp_one", MEASURED)
                + observation("resp_one", MEASURED)
                + observation("resp_no_meter", null)
                + """
              {"type":"compacted","payload":{"replacement_history":[{"type":"message","role":"assistant","content":"SYNTHETIC_REBUILT"}]}}
              {"type":"event_msg","payload":{"type":"agent_message","message":"SYNTHETIC_UNBOUND_MIRROR"}}
              """
                + observation("resp_two", "{\"total_tokens\":18}")
                + observation("resp_unsafe/id", null)
                + (managed
                    ? "{\"type\":\"event_msg\",\"payload\":{\"type\":\"synthetic_padding\"}}\n"
                        .repeat(1100)
                    : ""));
    exercise(
        (client, origin) -> {
          String imported = upload(client, origin, source);
          var scanned = assertEvidencedRows(client, origin, PERSONAL);
          var uploaded = assertEvidencedRows(client, origin, imported);
          for (int i = 0; i < scanned.size(); i++) {
            for (String key :
                List.of(
                    "callId",
                    "callKey",
                    "threadId",
                    "scope",
                    "responseId",
                    "usage",
                    "identityEvidence")) {
              assertThat(scanned.get(i).path(key)).isEqualTo(uploaded.get(i).path(key));
            }
          }
          var firstPage = get(client, origin, PERSONAL + "/calls?limit=1", 200);
          var next = firstPage.path("nextCursor").asText();
          assertThat(get(client, origin, PERSONAL + "/calls?cursor=" + next, 200).path("calls"))
              .hasSize(2);
          get(client, origin, imported + "/calls?cursor=" + next, 400);
          String exact =
              URLEncoder.encode(scanned.get(1).path("identity").asText(), StandardCharsets.UTF_8);
          var target = get(client, origin, PERSONAL + "/calls?target=" + exact + "&limit=1", 200);
          assertThat(target.path("offset").asInt()).isEqualTo(1);
          assertThat(target.at("/calls/0/callId").asText())
              .isEqualTo(scanned.get(1).path("callId").asText());
          get(client, origin, PERSONAL + "/calls?target=" + exact + "&cursor=" + next, 400);
          get(client, origin, PERSONAL + "/calls?target=msg_synthetic", 404);
        });
  }

  @Test
  void repeatedResponseStringKeepsSeparateThreadsAndExplicitHistoryIsNotCharged() throws Exception {
    write(
        PARENT,
        session(PARENT)
            + observation("resp_shared", "{\"total_tokens\":11}")
            + """
              {"type":"response_item","payload":{"type":"function_call","call_id":"synthetic-spawn","name":"spawn_agent","arguments":"{}"}}
              {"type":"response_item","payload":{"type":"function_call_output","call_id":"synthetic-spawn","output":{"agent_id":"%s"}}}
              """
                .formatted(CHILD));
    Path child =
        write(
            CHILD,
            """
        {"type":"session_meta","ordinal":0,"payload":{"id":"%s","history_mode":"paginated","subagent_history_start_ordinal":2,"parent_thread_id":"%s","source":{"subagent":{"thread_spawn":{"parent_thread_id":"%s"}}}}}
        {"type":"token_usage_record","ordinal":1,"payload":{"response_id":"resp_inherited","usage":{"total_tokens":213}}}
        {"type":"token_usage_record","ordinal":2,"payload":{"response_id":"resp_shared","usage":{"total_tokens":7}}}
        """
                .formatted(CHILD, PARENT, PARENT));
    exercise(
        (client, origin) -> {
          var result = get(client, origin, PERSONAL + "/calls", 200);
          assertThat(result.path("callCount").asInt()).isEqualTo(2);
          assertThat(result.path("knownTokenTotal").asInt()).isEqualTo(18);
          assertThat(result.path("calls"))
              .extracting(row -> row.path("responseId").asText())
              .containsExactly("resp_shared", "resp_shared");
          assertThat(result.path("calls"))
              .extracting(row -> row.path("threadId").asText())
              .containsExactly(PARENT, CHILD);
          assertThat(result.path("calls"))
              .extracting(row -> row.path("scope").asText())
              .containsExactly("main", "subagent");
          assertThat(result.path("calls"))
              .extracting(row -> row.path("callId").asText())
              .doesNotHaveDuplicates();
          assertDirectionLinks(client, origin, result.at("/calls/1"));
          var imported = get(client, origin, upload(client, origin, child) + "/calls", 200);
          assertThat(imported.path("callCount").asInt()).isEqualTo(1);
          assertThat(imported.path("knownTokenTotal").asInt()).isEqualTo(7);
          assertThat(imported.at("/calls/0/scope").asText()).isEqualTo("subagent");
        });
  }

  @Test
  void zeroIsMeasuredAndConflictingReportsAreNotCountedTwiceOrPickedBySize() throws Exception {
    write(
        PARENT,
        session(PARENT)
            + observation("resp_zero", "{\"total_tokens\":0}")
            + observation("resp_conflict", "{\"total_tokens\":5}")
            + observation(
                "resp_conflict",
                "{\"input_tokens\":6,\"cached_input_tokens\":0,\"output_tokens\":0}"));
    exercise(
        (client, origin) -> {
          var result = get(client, origin, PERSONAL + "/calls", 200);
          assertThat(result.path("callCount").asInt()).isEqualTo(2);
          assertThat(result.path("measuredCallCount").asInt()).isEqualTo(1);
          assertThat(result.path("knownTokenTotal").longValue()).isZero();
          assertThat(result.at("/calls/0/usage/status").asText()).isEqualTo("reported");
          assertThat(result.at("/calls/0/usage/total").isIntegralNumber()).isTrue();
          assertThat(result.at("/calls/0/usage/total").longValue()).isZero();
          assertThat(result.at("/calls/1/usage/status").asText()).isEqualTo("conflict");
          assertThat(result.at("/calls/1/usage/total").isNull()).isTrue();
          assertThat(
                  get(client, origin, PERSONAL + "/metrics", 200).at("/tokens/total").longValue())
              .isZero();
        });
  }

  @Test
  void identityWithoutMeasurementDoesNotClaimTheLegacyCumulativeCounter() throws Exception {
    Path source =
        write(
            PARENT,
            session(PARENT)
                + observation("resp_without_usage", null)
                + """
              {"type":"event_msg","payload":{"type":"token_count","info":{"total_token_usage":{"input_tokens":10,"cached_input_tokens":0,"output_tokens":3,"total_tokens":13}}}}
              """);
    exercise(
        (client, origin) -> {
          for (String base : List.of(PERSONAL, upload(client, origin, source))) {
            var result = get(client, origin, base + "/calls", 200);
            assertThat(result.path("callCount").asInt()).isEqualTo(1);
            assertThat(result.path("measuredCallCount").asInt()).isZero();
            assertThat(result.path("knownTokenTotal").isNull()).isTrue();
            assertThat(result.at("/calls/0/usage/total").isNull()).isTrue();
            assertThat(get(client, origin, base + "/metrics", 200).at("/tokens/total").asInt())
                .isEqualTo(13);
          }
        });
  }

  @Test
  void partialReportsKeepInclusiveInputAndCompatibleStandaloneTotals() throws Exception {
    Path source =
        write(
            PARENT,
            session(PARENT)
                + observation("resp_partial_total", "{\"output_tokens\":4,\"total_tokens\":100}")
                + observation("resp_unsplit_input", "{\"input_tokens\":60}"));
    exercise(
        (client, origin) -> {
          for (String base : List.of(PERSONAL, upload(client, origin, source))) {
            var result = get(client, origin, base + "/calls", 200);
            assertThat(result.path("knownTokenTotal").asInt()).isEqualTo(160);
            assertThat(result.at("/calls/0/usage/total").asInt()).isEqualTo(100);
            assertThat(result.at("/calls/0/usage/unsegmented").asInt()).isEqualTo(96);
            assertThat(result.at("/calls/1/usage/input").asInt()).isEqualTo(60);
            assertThat(result.at("/calls/1/usage/fresh").isNull()).isTrue();
            assertThat(result.at("/calls/1/usage/total").isNull()).isTrue();
            assertThat(get(client, origin, base + "/metrics", 200).at("/tokens/total").asInt())
                .isEqualTo(160);
          }
        });
  }

  @Test
  void laterConflictDoesNotRemoveAnEarlierIndependentCounter() throws Exception {
    write(
        PARENT,
        session(PARENT)
            + """
              {"type":"turn_context","payload":{"turn_id":"synthetic-earlier"}}
              {"type":"event_msg","payload":{"type":"token_count","info":{"total_token_usage":{"input_tokens":10,"cached_input_tokens":0,"output_tokens":3,"total_tokens":13}}}}
              {"type":"turn_context","payload":{"turn_id":"synthetic-turn"}}
              """
            + observation("resp_conflict", "{\"total_tokens\":20}")
            + observation("resp_conflict", "{\"total_tokens\":21}"));
    exercise(
        (client, origin) -> {
          var result = get(client, origin, PERSONAL + "/calls", 200);
          assertThat(result.path("callCount").asInt()).isEqualTo(1);
          assertThat(result.at("/calls/0/usage/status").asText()).isEqualTo("conflict");
          assertThat(
                  get(client, origin, "/api/sessions/rows", 200)
                      .at("/rows/0/modelCallCount")
                      .asInt())
              .isEqualTo(1);
          assertThat(get(client, origin, PERSONAL + "/metrics", 200).at("/tokens/total").asInt())
              .isEqualTo(13);
        });
  }

  @Test
  void lateRichReplayDoesNotReassignTheOriginalCounter() throws Exception {
    write(
        PARENT,
        session(PARENT)
            + """
              {"type":"turn_context","payload":{"turn_id":"synthetic-turn"}}
              """
            + observation("resp_replayed", "{\"output_tokens\":3}")
            + """
              {"type":"event_msg","payload":{"type":"token_count","info":{"total_token_usage":{"input_tokens":10,"cached_input_tokens":0,"output_tokens":3,"total_tokens":13}}}}
              {"type":"turn_context","payload":{"turn_id":"synthetic-replay"}}
              """
            + observation(
                    "resp_replayed",
                    "{\"input_tokens\":10,\"cached_input_tokens\":0,\"cache_write_input_tokens\":0,\"output_tokens\":3,\"total_tokens\":13}")
                .replace("synthetic-turn", "synthetic-replay"));
    exercise(
        (client, origin) -> {
          var result = get(client, origin, PERSONAL + "/calls", 200);
          assertThat(result.path("callCount").asInt()).isEqualTo(1);
          assertThat(result.path("knownTokenTotal").asInt()).isEqualTo(13);
          assertThat(get(client, origin, PERSONAL + "/metrics", 200).at("/tokens/total").asInt())
              .isEqualTo(13);
        });
  }

  @Test
  void legacyContentIsNotEvidenceOfZeroCalls() throws Exception {
    Path source = write(PARENT, session(PARENT) + RESPONSE_BODY);
    exercise(
        (client, origin) -> {
          for (String base : List.of(PERSONAL, upload(client, origin, source))) {
            var result = get(client, origin, base + "/calls", 200);
            assertThat(result.path("calls").isEmpty()).isTrue();
            assertThat(result.path("knownTokenTotal").isNull()).isTrue();
            assertThat(result.at("/evidenceCoverage/responseIdentity").asText())
                .isEqualTo("not_recorded");
            assertThat(result.at("/evidenceCoverage/complete").asBoolean()).isFalse();
          }
        });
  }

  @Test
  void lateResultWithTwoEligibleDeclarationsIsNotAttachedToLatestCall() throws Exception {
    String declaration =
        """
        {"type":"response_item","payload":{"type":"function_call","call_id":"synthetic-repeated","name":"Read","arguments":"{}"}}
        """;
    Path source =
        write(
            PARENT,
            session(PARENT)
                + declaration
                + observation("resp_declaration_a", "{\"total_tokens\":1}")
                + declaration
                + observation("resp_declaration_b", "{\"total_tokens\":2}")
                + """
              {"type":"response_item","payload":{"type":"function_call_output","call_id":"synthetic-repeated","output":"SYNTHETIC_AMBIGUOUS_RESULT"}}
              """);
    exercise(
        (client, origin) -> {
          for (String base : List.of(PERSONAL, upload(client, origin, source))) {
            var result = get(client, origin, base + "/calls", 200);
            assertThat(result.path("callCount").asInt()).isEqualTo(2);
            for (var call : result.path("calls")) {
              for (var tool : call.path("localTools")) {
                assertThat(tool.path("resultUrl").isNull()).isTrue();
              }
            }
          }
        });
  }

  private static JsonNode assertEvidencedRows(HttpClient client, String origin, String base)
      throws Exception {
    var result = get(client, origin, base + "/calls", 200);
    assertThat(result.path("callCount").asInt()).isEqualTo(3);
    assertThat(result.path("measuredCallCount").asInt()).isEqualTo(2);
    assertThat(result.path("knownTokenTotal").asInt()).isEqualTo(82);
    assertThat(result.at("/evidenceCoverage/responseIdentity").asText()).isEqualTo("observed");
    assertThat(result.at("/evidenceCoverage/attempts").asText()).isEqualTo("unknown");
    assertThat(result.at("/evidenceCoverage/complete").asBoolean()).isFalse();
    assertThat(result.path("calls"))
        .extracting(row -> row.path("responseId").asText())
        .containsExactly("resp_one", "resp_no_meter", "resp_two");
    assertThat(result.at("/calls/0/identityEvidence/observations").asInt()).isEqualTo(3);
    assertThat(result.at("/calls/0/usage/cacheRead").asInt()).isEqualTo(20);
    assertThat(result.at("/calls/0/usage/total").asInt()).isEqualTo(64);
    assertThat(result.at("/calls/1/usage/status").asText()).isEqualTo("missing");
    assertThat(result.at("/calls/1/usage/total").isNull()).isTrue();
    assertThat(result.at("/calls/2/usage/unsegmented").asInt()).isEqualTo(18);
    assertThat(result.at("/calls/2/usage/fresh").isNull()).isTrue();
    assertThat(result.toString()).doesNotContain("SYNTHETIC_UNBOUND", "SYNTHETIC_REBUILT");
    assertThat(get(client, origin, base + "/metrics", 200).at("/tokens/total").asInt())
        .isEqualTo(82);
    for (var row : result.path("calls")) assertDirectionLinks(client, origin, row);
    return result.path("calls");
  }

  private static void assertDirectionLinks(HttpClient client, String origin, JsonNode row)
      throws Exception {
    for (String kind : List.of("request", "response")) {
      var direction = row.path(kind);
      assertThat(direction.path("evidence").asText()).isEqualTo("missing");
      assertThat(direction.path("compatibilityContent").asText()).isEqualTo("local_reconstruction");
      String payload = direction.path("payloadUrl").asText();
      String attribution = direction.path("attributionUrl").asText();
      assertThat(get(client, origin, payload, 200).path("wireTrace").isEmpty()).isTrue();
      assertThat(get(client, origin, attribution, 200).at("/data/callId").asText())
          .isEqualTo(row.path("callId").asText());
      get(client, origin, payload.replaceFirst("call_identity=.*", "call_identity=other"), 404);
      get(client, origin, attribution.replaceFirst("call_identity=.*", "call_identity=other"), 404);
    }
  }

  private Path write(String id, String text) throws Exception {
    Path source =
        directory.resolve(
            "source/sessions/2026/12/01/rollout-2026-12-01T10-00-00-" + id + ".jsonl");
    Files.createDirectories(source.getParent());
    if (PARENT.equals(id)) {
      Files.writeString(
          directory.resolve("source/session_index.jsonl"),
          "{\"id\":\"" + id + "\",\"thread_name\":\"Synthetic call evidence\"}\n");
    }
    return Files.writeString(source, text);
  }

  private static String session(String id) {
    return """
        {"timestamp":"2026-12-01T10:03:00Z","type":"session_meta","payload":{"id":"%s","cwd":"/synthetic/evidence","source":"vscode","model_provider":"openai"}}
        """
        .formatted(id);
  }

  private static String observation(String id, String usage) {
    return """
        {"timestamp":"2026-12-01T10:03:04Z","type":"token_usage_record","payload":{"response_id":"%s","turn_id":"synthetic-turn"%s}}
        """
        .formatted(id, usage == null ? "" : ",\"usage\":" + usage);
  }

  private void exercise(HttpAssertions assertions) throws Exception {
    var adapter = new CodexSourceAdapter();
    String jdbcUrl = "jdbc:sqlite:" + directory.resolve("index.db");
    try (var writer = DriverManager.getConnection(jdbcUrl)) {
      SqliteTestHelper.configureConnection(writer);
      var result =
          new FullScanEngine()
              .scan(
                  SqliteTestHelper.createIndexWriter(writer),
                  ScanConfig.defaults(
                      List.of(new ScanConfig.SourceEntry(adapter, directory.resolve("source"))),
                      directory.resolve("artifacts")));
      assertThat(result.successCount()).as("scan issues: %s", result.issues()).isEqualTo(1);
      assertThat(result.errorCount()).as("scan issues: %s", result.issues()).isZero();
    }

    try (var index =
            IndexConnection.create(
                DriverManager.getConnection(jdbcUrl), PragmaConfig.DEFAULTS, jdbcUrl);
        var imports = new IsolatedSessionImportService(ignored -> adapter);
        var client = HttpClient.newBuilder().proxy(ProxySelector.of(null)).build()) {
      var app =
          new WebCompositionRoot(
                  ContractTestComposition.queryRoot(index, new SchemaVersion(1)),
                  WebConfig.defaults(),
                  new ImportedSessionUseCase(imports))
              .app();
      try {
        app.start("127.0.0.1", 0);
        assertions.run(client, "http://127.0.0.1:" + app.port());
      } finally {
        app.stop();
      }
    }
  }

  private static String upload(HttpClient client, String origin, Path source) throws Exception {
    String body =
        "--synthetic-boundary\r\nContent-Disposition: form-data; name=\"source\"\r\n\r\ncodex\r\n"
            + "--synthetic-boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"synthetic.jsonl\"\r\n"
            + "Content-Type: application/jsonl\r\n\r\n"
            + Files.readString(source)
            + "\r\n--synthetic-boundary--\r\n";
    var request =
        HttpRequest.newBuilder(URI.create(origin + "/api/imports"))
            .header("Origin", origin)
            .header("Content-Type", "multipart/form-data; boundary=synthetic-boundary")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
    return "/api/imports/" + send(client, request, 201).path("import_id").asText();
  }

  private static JsonNode get(HttpClient client, String origin, String path, int status)
      throws Exception {
    return send(client, HttpRequest.newBuilder(URI.create(origin + path)).build(), status);
  }

  private static JsonNode send(HttpClient client, HttpRequest request, int status)
      throws Exception {
    var response = client.send(request, HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode())
        .as("%s: %s", request.uri().getPath(), response.body())
        .isEqualTo(status);
    return status < 400 ? JSON.readTree(response.body()) : JSON.nullNode();
  }

  @FunctionalInterface
  private interface HttpAssertions {
    void run(HttpClient client, String origin) throws Exception;
  }
}
