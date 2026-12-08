package com.feipi.session.browser.web.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.feipi.session.browser.application.SessionDetailUseCase;
import com.feipi.session.browser.application.sessiondetail.SessionDetail;
import com.feipi.session.browser.domain.enums.CallScope;
import com.feipi.session.browser.domain.normalized.NormalizedAgent;
import com.feipi.session.browser.domain.normalized.NormalizedCall;
import com.feipi.session.browser.domain.normalized.NormalizedCallRequest;
import com.feipi.session.browser.domain.normalized.NormalizedCallResponse;
import com.feipi.session.browser.domain.normalized.NormalizedCallUsage;
import com.feipi.session.browser.domain.normalized.NormalizedConstants;
import com.feipi.session.browser.domain.normalized.NormalizedSessionArtifact;
import com.feipi.session.browser.domain.normalized.NormalizedSessionContent;
import com.feipi.session.browser.index.store.sqlite.mapper.ArtifactRowMapper;
import com.feipi.session.browser.web.IndexSnapshotGuard;
import io.javalin.Javalin;
import io.javalin.testtools.JavalinTest;
import io.javalin.testtools.Response;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SessionWireRequestApiTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String THREAD = CodexWireTraceTest.THREAD;
  private static final String ID = "token_usage_record:resp_synthetic";
  private static final String BASE = "/api/sessions/codex/" + THREAD + "/payload/";

  @TempDir Path temp;

  @Test
  void personalPayloadsReadTheMatchedTraceWithoutChangingReportedUsage() throws IOException {
    var input = call(ID, 1, CallScope.MAIN, true);
    var bundle = Files.createDirectory(temp.resolve("synthetic-bundle"));
    CodexWireTraceTest.create(bundle);
    JavalinTest.test(
        app(List.of(input), (thread, response) -> CodexWireTrace.read(bundle, thread, response)),
        (server, client) -> {
          var response = client.get(BASE + "main:req:" + ID);
          assertThat(response.headers().get("Cache-Control")).containsExactly("no-store");
          var direct = read(response);
          var paired = read(client.get(BASE + "main:req:" + ID + "?view=local_results"));
          var round = read(client.get(BASE + "round:req:1"));
          var trace = direct.path("wireTrace");
          assertThat(trace.path("continuation").asBoolean()).isTrue();
          assertThat(trace.path("requestExcerpts").path(0))
              .isEqualTo(
                  JSON.readTree(
                      """
              {"kind":"user","locator":"input[1].content[0].text","text":"ab😀"}
              """));
          assertThat(trace.path("preparedExcerpts").path(0).path("text").asText())
              .isEqualTo("older");
          assertThat(paired.path("payload").path("wireTrace")).isEqualTo(trace);
          assertThat(round.path("wireTrace")).isEqualTo(trace);
          assertThat(direct.path("tokens"))
              .isEqualTo(JSON.readTree("{\"input\":20,\"output\":3,\"total\":23}"));
          assertThat(paired.path("payload").path("tokens")).isEqualTo(direct.path("tokens"));
          assertThat(round.path("tokens")).isEqualTo(direct.path("tokens"));
          var actualResponse = client.get(BASE + "main:resp:" + ID);
          assertThat(actualResponse.headers().get("Cache-Control")).containsExactly("no-store");
          var directResponse = read(actualResponse);
          var responseTrace = directResponse.path("wireTrace");
          assertThat(responseTrace.path("requestExcerpts")).isEmpty();
          assertThat(responseTrace.path("preparedExcerpts")).isEmpty();
          assertThat(responseTrace.path("responseExcerpts"))
              .isEqualTo(trace.path("responseExcerpts"));
          assertThat(responseTrace.path("responseExcerpts").path(0).path("text").asText())
              .contains("Synthetic wire answer")
              .doesNotContain("fake-password", "private-user");
          assertThat(directResponse.path("content").asText()).contains("synthetic response");
          assertThat(read(client.get(BASE + "round:resp:1")).path("wireTrace"))
              .isEqualTo(responseTrace);
        });
  }

  @Test
  void childAmbiguousRoundAndImportDoNotBorrowPersonalTrace() {
    var visits = new AtomicInteger();
    JavalinTest.test(
        app(
            List.of(
                call(ID, 1, CallScope.MAIN, true),
                call("token_usage_record:resp_second", 2, CallScope.MAIN, false),
                call("token_usage_record:resp_child", 3, CallScope.SUBAGENT, false)),
            (thread, response) -> {
              visits.incrementAndGet();
              return Optional.empty();
            }),
        (server, client) -> {
          var child =
              read(client.get(BASE + "sa:req:token_usage_record:resp_child?view=local_results"))
                  .path("payload");
          assertThat(child.path("kind").asText()).isEqualTo("subagent_request");
          assertThat(child.has("wireTrace")).isFalse();
          assertThat(
                  read(client.get(BASE + "sa:resp:token_usage_record:resp_child")).has("wireTrace"))
              .isFalse();
          var round = read(client.get(BASE + "round:req:1"));
          assertThat(round.path("kind").asText()).isEqualTo("llm_request");
          assertThat(round.has("wireTrace")).isFalse();
          assertThat(read(client.get(BASE + "round:resp:1")).has("wireTrace")).isFalse();
          var imported =
              read(client.get(
                      "/api/imports/synthetic/payload/main:req:" + ID + "?view=local_results"))
                  .path("payload");
          assertThat(imported.path("tokens").path("input").asLong()).isEqualTo(20);
          assertThat(imported.has("wireTrace")).isFalse();
          assertThat(
                  read(client.get("/api/imports/synthetic/payload/main:resp:" + ID))
                      .has("wireTrace"))
              .isFalse();
          assertThat(visits.get()).isZero();
        });
  }

  @Test
  void unavailableTraceLeavesRequestReadable() {
    JavalinTest.test(
        app(List.of(call(ID, 1, CallScope.MAIN, true)), (thread, response) -> Optional.empty()),
        (server, client) -> {
          var payload = read(client.get(BASE + "main:req:" + ID));
          assertThat(payload.path("content").asText()).contains("synthetic request");
          assertThat(payload.path("tokens").path("input").asLong()).isEqualTo(20);
          assertThat(payload.has("wireTrace")).isFalse();
        });
  }

  private static JsonNode read(Response response) throws IOException {
    assertThat(response.code()).as(response.body().string()).isEqualTo(200);
    return JSON.readTree(response.body().string());
  }

  private static Javalin app(List<NormalizedCall> calls, SessionRequestWireTrace.Lookup lookup) {
    var artifact =
        new NormalizedSessionArtifact(
            NormalizedConstants.SCHEMA_VERSION,
            NormalizedAgent.CODEX,
            List.of(),
            Map.of("session_key", "codex:" + THREAD, "session_id", THREAD),
            calls,
            List.of(),
            List.of(),
            Map.of(),
            Map.of());
    var content = NormalizedSessionContent.fromArtifact(artifact);
    var row = ArtifactRowMapper.toSessionRow(artifact, 0, "synthetic");
    var service =
        new SessionApiService(
            (key, visibility) ->
                Optional.of(
                    new SessionDetailUseCase.DetailContext(
                        new SessionDetail(
                            row, List.of(), List.of(), visibility, "", "", "synthetic"),
                        null,
                        content)));
    var personal = new SessionApiRouter(new SessionApiHandler(service, Optional.of(lookup)));
    var isolated = new SessionApiRouter(new SessionApiHandler(service));
    var guard = new IndexSnapshotGuard(() -> "synthetic");
    return Javalin.create(
        config -> {
          config.routes.get("/api/sessions/*", guard.wrap(personal::route));
          config.routes.get(
              "/api/imports/synthetic/payload/{payloadId}",
              ctx ->
                  isolated.routeResource(
                      ctx, "codex", THREAD, "payload/" + ctx.pathParam("payloadId")));
        });
  }

  private static NormalizedCall call(String id, int index, CallScope scope, boolean withUser) {
    var units = new java.util.ArrayList<Map<String, Object>>();
    if (withUser) units.add(Map.of("role", "user", "type", "user", "text", "synthetic request"));
    units.add(Map.of("role", "assistant", "type", "assistant", "text", "synthetic response"));
    units.add(Map.of("role", "context", "type", "codex_context_input_tokens", "text", "20"));
    units.add(Map.of("role", "context", "type", "codex_context_output_tokens", "text", "3"));
    units.add(Map.of("role", "context", "type", "codex_context_total_tokens", "text", "23"));
    if (scope == CallScope.MAIN)
      units.add(
          Map.of(
              "role", "context", "type", "codex_context_side_task_id", "text", "synthetic-turn"));
    return new NormalizedCall(
        id,
        index,
        "C" + index,
        scope,
        scope == CallScope.SUBAGENT ? Optional.of(ID) : Optional.empty(),
        Optional.empty(),
        Optional.of("synthetic-turn"),
        "synthetic-model",
        Optional.empty(),
        new NormalizedCallUsage(19, 1, 0, 3, 23),
        new NormalizedCallRequest(List.of()),
        new NormalizedCallResponse(List.of()),
        List.of(),
        units,
        Map.of(),
        Map.of(),
        scope == CallScope.SUBAGENT ? Optional.of("synthetic-child") : Optional.empty(),
        Optional.empty());
  }
}
