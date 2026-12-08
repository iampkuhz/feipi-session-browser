package com.feipi.session.browser.contracttest.codex;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.feipi.session.browser.application.imports.ImportedSessionUseCase;
import com.feipi.session.browser.contracttest.support.ContractTestComposition;
import com.feipi.session.browser.domain.normalized.NormalizedAgent;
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
import io.javalin.testtools.HttpClient;
import java.io.IOException;
import java.net.ProxySelector;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class CodexUsageHttpContractTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String SESSION_ID = "00000000-0000-4000-8000-000000000003";

  @TempDir Path directory;

  @ParameterizedTest
  @CsvSource({
    "false,total_tokens",
    "false,tokens_used",
    "false,total_token_usage",
    "true,total_tokens"
  })
  void scanAndImportPreserveMeasuredTotalAndMissingCoverage(boolean partial, String totalField)
      throws Exception {
    Path root = directory.resolve("source");
    Path source = writeRollout(root, partial, totalField);
    var adapter = new CodexSourceAdapter();
    String jdbcUrl = "jdbc:sqlite:" + directory.resolve("index.db");
    try (var writer = DriverManager.getConnection(jdbcUrl)) {
      SqliteTestHelper.configureConnection(writer);
      var result =
          new FullScanEngine()
              .scan(
                  SqliteTestHelper.createIndexWriter(writer),
                  ScanConfig.defaults(
                      List.of(new ScanConfig.SourceEntry(adapter, root)),
                      directory.resolve("artifacts")));
      assertThat(result.successCount()).isEqualTo(1);
      assertThat(result.errorCount()).as("scan issues: %s", result.issues()).isZero();
    }

    try (var index =
            IndexConnection.create(
                DriverManager.getConnection(jdbcUrl), PragmaConfig.DEFAULTS, jdbcUrl);
        var imports = new IsolatedSessionImportService(ignored -> adapter);
        var input = Files.newInputStream(source);
        var transport =
            java.net.http.HttpClient.newBuilder().proxy(ProxySelector.of(null)).build()) {
      var imported = imports.create(input, "synthetic.jsonl", NormalizedAgent.CODEX);
      var app =
          new WebCompositionRoot(
                  ContractTestComposition.queryRoot(index, new SchemaVersion(1)),
                  WebConfig.defaults(),
                  new ImportedSessionUseCase(imports))
              .app();
      try {
        app.start("127.0.0.1", 0);
        var client = new HttpClient(app, transport);
        var row = get(client, "/api/sessions/rows").at("/rows/0");
        assertThat(row.path("sessionId").asText()).isEqualTo(SESSION_ID);
        assertThat(row.path("llmCalls").asInt()).isEqualTo(partial ? 2 : 1);
        assertThat(row.path("modelCallCount").asInt()).isEqualTo(1);
        assertSessionUsage(row.path("tokens"), partial);
        assertSessionUsage(get(client, "/api/sessions/summary").path("tokens"), partial);
        assertDetails(client, "/api/sessions/codex/" + SESSION_ID, partial);
        assertDetails(client, "/api/imports/" + imported.metadata().importId(), partial);
      } finally {
        app.stop();
      }
    }
  }

  private static void assertDetails(HttpClient client, String prefix, boolean partial)
      throws Exception {
    assertSessionUsage(get(client, prefix + "/metrics").path("tokens"), partial);
    int roundIndex = partial ? 2 : 1;
    var round = get(client, prefix + "/round/" + roundIndex).path("round");
    assertThat(round.path("calls")).hasSize(1);
    var measured = round.at("/calls/0");
    long total = partial ? 64 : 55;
    var rounds = get(client, prefix + "/rounds").path("rounds");
    assertThat(rounds.get(roundIndex - 1).at("/tokens/total").asLong()).isEqualTo(total);
    assertThat(measured.at("/usage/total").asLong()).isEqualTo(total);
    assertThat(measured.at("/usage/provenance/freshInput").asText())
        .isEqualTo(partial ? "provider_reported" : "unavailable");
    String callId = measured.path("callId").asText();
    for (String kind : List.of("request", "response")) {
      String payload = "main:" + (kind.equals("request") ? "req:" : "resp:") + callId;
      var usage = get(client, prefix + "/payload/" + payload).path("tokens");
      assertThat(usage.path("total").asLong()).isEqualTo(total);
      if (!partial) {
        assertThat(usage.has("input")).isFalse();
        assertThat(usage.has("output")).isFalse();
      }
      var attribution = get(client, prefix + "/attribution/call/" + callId + "/" + kind);
      assertThat(attribution.at("/data/totalTokens").asLong()).isEqualTo(total);
    }
    if (partial) {
      var missing = get(client, prefix + "/round/1").at("/round/calls/0/usage");
      assertThat(missing.path("total").asLong()).isZero();
      assertThat(missing.at("/provenance/freshInput").asText()).isEqualTo("unknown");
    }
  }

  private static void assertSessionUsage(JsonNode usage, boolean partial) {
    assertThat(usage.path("total").asLong()).as("session known total").isEqualTo(partial ? 64 : 55);
    assertThat(usage.path("fresh").asLong()).isEqualTo(partial ? 60 : 0);
    assertThat(usage.path("cacheRead").asLong()).isZero();
    assertThat(usage.path("cacheWrite").asLong()).isZero();
    assertThat(usage.path("output").asLong()).isEqualTo(partial ? 4 : 0);
    var provenance = usage.path("provenance");
    for (String segment : List.of("freshInput", "cacheRead", "cacheWrite", "output")) {
      assertThat(provenance.path(segment).asText())
          .as("session coverage of %s", segment)
          .isEqualTo(partial ? "mixed" : "unavailable");
    }
    assertThat(provenance.path("unknownSessionCount").asLong()).isEqualTo(partial ? 1 : 0);
  }

  private static JsonNode get(HttpClient client, String path) throws IOException {
    var response = client.get(path);
    String result = response.body().string();
    assertThat(response.code()).as("%s: %s", path, result).isEqualTo(200);
    return JSON.readTree(result);
  }

  private static Path writeRollout(Path root, boolean partial, String totalField)
      throws IOException {
    Path source =
        root.resolve("sessions/2026/12/01/rollout-2026-12-01T10-00-00-" + SESSION_ID + ".jsonl");
    Files.createDirectories(source.getParent());
    Files.writeString(
        root.resolve("session_index.jsonl"),
        "{\"id\":\"" + SESSION_ID + "\",\"thread_name\":\"Synthetic usage\"}\n");
    String missing =
        partial
            ? """
            {"type":"turn_context","payload":{"turn_id":"missing-turn","model":"gpt-5.4"}}
            {"type":"response_item","payload":{"type":"message","role":"user","content":"E_QUESTION_WITHOUT_METER"}}
            {"type":"response_item","payload":{"type":"message","role":"assistant","content":"E_RESPONSE_WITHOUT_METER"}}
            """
            : "";
    String usage =
        partial
            ? """
            {"input_tokens":60,"cached_input_tokens":0,"cache_write_input_tokens":0,"output_tokens":4,"reasoning_output_tokens":1,"total_tokens":64}\
            """
            : "{\"" + totalField + "\":55}";
    return Files.writeString(
        source,
        """
        {"timestamp":"2026-12-01T10:03:00+00:00","type":"session_meta","payload":{"id":"%s","cwd":"/synthetic/usage","source":"vscode","model_provider":"openai"}}
        %s{"type":"turn_context","payload":{"turn_id":"measured-turn","model":"gpt-5.4"}}
        {"type":"response_item","payload":{"type":"message","role":"user","content":"SYNTHETIC_QUESTION"}}
        {"type":"response_item","payload":{"type":"message","role":"assistant","content":"SYNTHETIC_ANSWER"}}
        {"timestamp":"2026-12-01T10:03:04+00:00","type":"token_usage_record","payload":{"response_id":"resp_measured","turn_id":"measured-turn","usage":%s,"turn_token_usage":{"total_tokens":%d}}}
        """
            .formatted(SESSION_ID, missing, usage, partial ? 64 : 55));
  }
}
