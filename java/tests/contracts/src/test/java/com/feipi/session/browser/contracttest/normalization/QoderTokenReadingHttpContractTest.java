package com.feipi.session.browser.contracttest.normalization;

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
import com.feipi.session.browser.source.qoder.QoderSourceAdapter;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class QoderTokenReadingHttpContractTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String FIXTURE =
      """
      {"type":"user","message":{"content":"synthetic request"}}
      {"type":"assistant","message":{"id":"valid","stop_reason":"end_turn","usage":{"prompt_tokens":50,"completion_tokens":15,"prompt_tokens_details":{"cached_tokens":30},"completion_tokens_details":{"reasoning_tokens":9}}}}
      {"type":"user","message":{"content":"synthetic request"}}
      {"type":"assistant","message":{"id":"oversized","stop_reason":"end_turn","usage":{"prompt_tokens":50,"completion_tokens":15,"completion_tokens_details":{"reasoning_tokens":16}}}}
      {"type":"user","message":{"content":"synthetic request"}}
      {"type":"assistant","message":{"id":"missing","stop_reason":"end_turn","usage":{"prompt_tokens":50,"completion_tokens_details":{"reasoning_tokens":9}}}}
      {"type":"user","message":{"content":"synthetic request"}}
      {"type":"assistant","message":{"id":"wrong-shape","stop_reason":"end_turn","usage":{"input_tokens":50,"output_tokens":15,"completion_tokens_details":{"reasoning_tokens":9}}}}
      {"type":"user","message":{"content":"synthetic request"}}
      {"type":"assistant","message":{"id":"zero","stop_reason":"end_turn","usage":{"prompt_tokens":0,"completion_tokens":0,"completion_tokens_details":{"reasoning_tokens":0}}}}
      {"type":"user","message":{"content":"synthetic request"}}
      {"type":"assistant","message":{"id":"cumulative","stop_reason":"end_turn","content":"synthetic answer"},"payload":{"total_token_usage":{"completion_tokens":15,"completion_tokens_details":{"reasoning_tokens":9}}}}
      {"type":"user","message":{"content":"synthetic request"}}
      {"type":"assistant","message":{"id":"latest","content":"synthetic earlier answer","usage":{"completion_tokens":15,"completion_tokens_details":{"reasoning_tokens":9}}}}
      {"type":"assistant","message":{"id":"latest","stop_reason":"end_turn","content":"synthetic latest answer","usage":{"completion_tokens":15}}}
      """;

  @TempDir Path directory;

  @Test
  void qoderReadingPreservesOnlyReasoningFromItsOwnMeteredOutput() throws Exception {
    var root = directory.resolve("source");
    var project = Files.createDirectories(root.resolve("projects/synthetic"));
    var source = Files.writeString(project.resolve("synthetic-qoder-tokens.jsonl"), FIXTURE);
    var adapter = new QoderSourceAdapter();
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
      assertThat(result.errorCount()).isZero();
    }

    try (var index =
            IndexConnection.create(
                DriverManager.getConnection(jdbcUrl), PragmaConfig.DEFAULTS, jdbcUrl);
        var imports = new IsolatedSessionImportService(ignored -> adapter);
        var input = Files.newInputStream(source);
        var transport =
            java.net.http.HttpClient.newBuilder().proxy(ProxySelector.of(null)).build()) {
      var imported = imports.create(input, "synthetic.jsonl", NormalizedAgent.QODER);
      var app =
          new WebCompositionRoot(
                  ContractTestComposition.queryRoot(index, new SchemaVersion(1)),
                  WebConfig.defaults(),
                  new ImportedSessionUseCase(imports))
              .app();
      try {
        app.start("127.0.0.1", 0);
        var client = new HttpClient(app, transport);
        var sessionId = get(client, "/api/sessions/rows").at("/rows/0/sessionId").asText();
        assertReading(client, "/api/sessions/qoder/" + sessionId);
        assertReading(client, "/api/imports/" + imported.metadata().importId());
      } finally {
        app.stop();
      }
    }
  }

  private static void assertReading(HttpClient client, String prefix) throws IOException {
    var valid = tokens(client, prefix, 1, "resp");
    assertThat(valid.path("output").longValue()).isEqualTo(15);
    assertThat(valid.path("reasoning").longValue()).isEqualTo(9);
    var request = tokens(client, prefix, 1, "req");
    assertThat(request.path("input").longValue()).isEqualTo(50);
    assertThat(request.has("reasoning")).isFalse();
    var oversized = tokens(client, prefix, 2, "resp");
    assertThat(oversized.path("output").longValue()).isEqualTo(15);
    assertThat(oversized.has("reasoning")).isFalse();
    var missing = tokens(client, prefix, 3, "resp");
    assertThat(missing.has("output")).isFalse();
    assertThat(missing.has("reasoning")).isFalse();
    var wrongShape = tokens(client, prefix, 4, "resp");
    assertThat(wrongShape.path("output").longValue()).isEqualTo(15);
    assertThat(wrongShape.has("reasoning")).isFalse();
    var zero = tokens(client, prefix, 5, "resp");
    assertThat(zero.path("output").isIntegralNumber()).isTrue();
    assertThat(zero.path("output").longValue()).isZero();
    assertThat(zero.path("reasoning").isIntegralNumber()).isTrue();
    assertThat(zero.path("reasoning").longValue()).isZero();
    assertThat(tokens(client, prefix, 6, "resp").has("reasoning")).isFalse();
    var latest = tokens(client, prefix, 7, "resp");
    assertThat(latest.path("output").longValue()).isEqualTo(15);
    assertThat(latest.has("reasoning")).isFalse();
  }

  private static JsonNode tokens(HttpClient client, String prefix, int round, String direction)
      throws IOException {
    var call = get(client, prefix + "/round/" + round).at("/round/calls/0/callId");
    assertThat(call.asText()).isNotEmpty();
    return get(client, prefix + "/payload/main:" + direction + ":" + call.asText()).path("tokens");
  }

  private static JsonNode get(HttpClient client, String path) throws IOException {
    var response = client.get(path);
    String result = response.body().string();
    assertThat(response.code()).as("%s: %s", path, result).isEqualTo(200);
    return JSON.readTree(result);
  }
}
