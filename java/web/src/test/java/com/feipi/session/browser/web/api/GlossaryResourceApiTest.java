package com.feipi.session.browser.web.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.feipi.session.browser.application.QueryCompositionRoot;
import com.feipi.session.browser.index.store.sqlite.connection.IndexConnection;
import com.feipi.session.browser.index.store.sqlite.connection.PragmaConfig;
import com.feipi.session.browser.index.store.sqlite.schema.IndexSchema;
import com.feipi.session.browser.index.store.sqlite.schema.SchemaVersion;
import com.feipi.session.browser.web.WebCompositionRoot;
import com.feipi.session.browser.web.WebConfig;
import io.javalin.testtools.JavalinTest;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** static Glossary resource APIs 的契约测试。 */
@DisplayName("Glossary resource APIs")
class GlossaryResourceApiTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  @TempDir Path tempDir;
  private IndexConnection indexConnection;

  @BeforeEach
  void setUp() throws Exception {
    Path dbFile = tempDir.resolve("glossary-resource-api-test.db");
    String jdbcUrl = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    Connection writerConn = DriverManager.getConnection(jdbcUrl);
    PragmaConfig.DEFAULTS.apply(writerConn);
    indexConnection = IndexConnection.create(writerConn, PragmaConfig.DEFAULTS, jdbcUrl);
    IndexSchema.ensureSchema(indexConnection.writerConnection());
  }

  @AfterEach
  void tearDown() {
    if (indexConnection != null) {
      indexConnection.close();
    }
  }

  @Test
  @DisplayName("summary 固化四个 glossary section 计数")
  void summaryReturnsSectionCounts() {
    WebCompositionRoot webRoot = createWebRoot();

    JavalinTest.test(
        webRoot.app(),
        (testApp, client) -> {
          var response = client.get("/api/glossary/summary");
          assertThat(response.code()).isEqualTo(200);
          JsonNode body = MAPPER.readTree(response.body().string());

          assertThat(body.get("tokenTypeCount").asLong()).isEqualTo(7);
          assertThat(body.get("derivedMetricCount").asLong()).isEqualTo(8);
          assertThat(body.get("providerMappingCount").asLong()).isEqualTo(5);
          assertThat(body.get("roundSignalCount").asLong()).isEqualTo(6);
          assertThat(body.at("/state/kind").asText()).isEqualTo("ready");
        });
  }

  @Test
  @DisplayName("token-types 暴露 token 组件和 total 公式")
  void tokenTypesReturnFormulaContract() {
    WebCompositionRoot webRoot = createWebRoot();

    JavalinTest.test(
        webRoot.app(),
        (testApp, client) -> {
          var response = client.get("/api/glossary/token-types");
          assertThat(response.code()).isEqualTo(200);
          JsonNode body = MAPPER.readTree(response.body().string());

          assertThat(body.get("count").asLong()).isEqualTo(7);
          assertThat(keys(body.get("terms")))
              .contains(
                  "fresh",
                  "provider_request_input",
                  "cache_read",
                  "cache_write",
                  "output",
                  "total_tokens");
          assertThat(findTerm(body.get("terms"), "total_tokens").get("formula").asText())
              .isEqualTo("Fresh + Cache Read + Cache Write + Output");
          assertThat(findTerm(body.get("terms"), "output").get("definition").asText())
              .contains("Codex", "包含已计入的推理");
        });
  }

  @Test
  @DisplayName("术语页区分 Codex 来源字段与 Dashboard 两种失败分母")
  void glossaryPageAndApiExplainActualAccounting() {
    JavalinTest.test(
        createWebRoot().app(),
        (testApp, client) -> {
          var page = client.get("/glossary");
          assertThat(page.code()).isEqualTo(200);
          assertThat(page.body().string())
              .contains(
                  "input_tokens - cached_input_tokens - cache_write_input_tokens",
                  "<code>output_tokens</code>（含已计入的推理）",
                  "failed_tool_count / tool_calls",
                  "failed_tool_count / sessions")
              .doesNotContain("<code>tokens_used</code> aggregate");
          var metrics =
              MAPPER.readTree(client.get("/api/glossary/derived-metrics").body().string());
          assertThat(findTerm(metrics.get("terms"), "tool_failure_rate").get("formula").asText())
              .isEqualTo("failed_tool_count / tool_calls");
        });
  }

  @Test
  @DisplayName("provider-mapping 和 round-signals 不依赖 Playwright 校验完整性")
  void providerMappingAndRoundSignalsReturnKeys() {
    WebCompositionRoot webRoot = createWebRoot();

    JavalinTest.test(
        webRoot.app(),
        (testApp, client) -> {
          JsonNode providers =
              MAPPER.readTree(client.get("/api/glossary/provider-mapping").body().string());
          assertThat(keys(providers.get("terms")))
              .contains("anthropic", "openai", "codex", "qoder", "not_reported");
          assertThat(findTerm(providers.get("terms"), "openai").get("providerFields"))
              .hasSizeGreaterThanOrEqualTo(4);

          var providerAlias = client.get("/api/glossary/provider-mappings");
          assertThat(providerAlias.code()).isEqualTo(200);
          JsonNode aliasBody = MAPPER.readTree(providerAlias.body().string());
          assertThat(keys(aliasBody.get("terms"))).contains("anthropic", "openai");

          JsonNode signals =
              MAPPER.readTree(client.get("/api/glossary/round-signals").body().string());
          assertThat(keys(signals.get("terms")))
              .contains("trace_id", "turn_id", "tool_call_id", "failure", "subagent");
        });
  }

  private WebCompositionRoot createWebRoot() {
    QueryCompositionRoot root =
        com.feipi.session.browser.web.WebTestComposition.queryRoot(
            indexConnection, new SchemaVersion(1));
    return new WebCompositionRoot(root, WebConfig.defaults());
  }

  private static java.util.List<String> keys(JsonNode terms) {
    java.util.List<String> result = new java.util.ArrayList<>();
    terms.forEach(node -> result.add(node.get("key").asText()));
    return result;
  }

  private static JsonNode findTerm(JsonNode terms, String key) {
    for (JsonNode term : terms) {
      if (key.equals(term.get("key").asText())) {
        return term;
      }
    }
    throw new AssertionError("glossary term not found: " + key);
  }
}
