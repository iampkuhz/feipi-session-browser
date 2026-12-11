package com.feipi.session.browser.contracttest.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;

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
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntPredicate;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CodexCall2OccurrenceContractTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String SESSION_ID = "00000000-0000-4000-8000-000000000029";
  private static final String SCANNED = "/api/sessions/codex/" + SESSION_ID;
  private static final String VIEW = "?view=local_results";
  private static final String SAME = "Synthetic equal output";
  private static final String RUNNING = "Synthetic process still running";

  @TempDir Path directory;

  @Test
  void earlyAndRepeatedResultsRoundTripThroughExactLaterRequests() throws Exception {
    exercise(
        declare("first", "first-declaration")
            + declare("second", "second-declaration")
            + result("first", "first-result", SAME)
            + meter(11, 3)
            + result("second", "running-result", RUNNING)
            + meter(28, 7)
            + result("second", "final-result", SAME)
            + meter(51, 12)
            + result("second", "tail-result", SAME)
            + result("second", "empty-result", ""),
        (http, uploaded, otherUpload) ->
            assertAll(
                () -> assertCallSequence(http, SCANNED),
                () -> assertCallSequence(http, uploaded),
                () -> assertOutsideScopeRejected(http, SCANNED, uploaded),
                () -> assertOutsideScopeRejected(http, uploaded, SCANNED),
                () -> assertOutsideScopeRejected(http, uploaded, otherUpload)));
  }

  @Test
  void searchKeepsEqualOccurrencesAndBindsCursorAndRelationshipToTheSelectedScope()
      throws Exception {
    exercise(
        declare("first", "first-declaration")
            + meter(11, 3)
            + result("first", "early-result", SAME)
            + meter(28, 7)
            + result("first", "late-result", SAME)
            + meter(51, 12),
        (http, uploaded, otherUpload) -> {
          var body =
              JSON.createObjectNode()
                  .put("needle", SAME)
                  .put("fromCall", 1)
                  .put("toCall", 2)
                  .put("limit", 1);
          body.putArray("fields").add("TOOL_RESULT");
          for (String base : List.of(SCANNED, uploaded, otherUpload)) {
            body.remove("cursor");
            var first = http.search(base, body, 200);
            assertThat(first.path("matched").asLong()).isEqualTo(2);
            assertThat(first.path("scope").asText()).isEqualTo(base);
            assertThat(first.toString()).doesNotContain(SAME);
            var anchor = first.at("/hits/0/anchor");
            assertThat(anchor.path("callIndex").asInt()).isEqualTo(1);
            assertThat(anchor.path("field").asText()).isEqualTo("TOOL_RESULT");
            assertThat(anchor.path("capture").asText()).isEqualTo("local_record");
            assertThat(anchor.path("scope").asText()).isEqualTo("main");
            String relationsPath = first.at("/hits/0/relationsPath").asText();
            var original = http.get(relationsPath);
            assertThat(original.at("/relations/targets/0/recordIndex").asInt()).isEqualTo(2);
            assertThat(original.path("outboundState").asText()).isEqualTo("unknown");
            assertThat(original.path("outbound")).isEmpty();
            String other = base.equals(uploaded) ? otherUpload : uploaded;
            http.reject(other + relationsPath.substring(base.length()));
            body.put("cursor", first.path("nextCursor").asText());
            assertThat(body.path("cursor").asText()).isNotBlank().doesNotContain(SAME);
            var second = http.search(base, body, 200);
            assertThat(second.at("/hits/0/anchor/occurrenceId").asText())
                .isNotBlank()
                .isNotEqualTo(anchor.path("occurrenceId").asText());
            assertThat(second.path("nextCursor").isNull()).isTrue();
            assertThat(http.search(other, body, 400).path("error").asText())
                .isEqualTo("invalid_search_cursor");
            body.put("needle", "unrelated synthetic phrase");
            assertThat(http.search(base, body, 400).path("error").asText())
                .isEqualTo("invalid_search_cursor");
            body.put("needle", SAME);
          }
          body.remove("cursor");
          body.put("fromCall", 2).put("toCall", 3);
          assertThat(http.search(SCANNED, body, 200).path("matched").asLong()).isZero();
        });
  }

  @Test
  void resourceWindowUsesExplicitSameStreamBindingsAndFullGroupBeforePaging() throws Exception {
    long zero = java.time.Instant.parse("2026-12-01T10:00:00Z").toEpochMilli();
    var events = new StringBuilder();
    for (int i = 1; i <= 23; i++) {
      int event = 3 + (i - 1) * 3;
      String root = i == 22 ? "second" : "first";
      events.append(skill("/synthetic/" + root + "/same/SKILL.md"));
      events.append(nativeUsage(i));
      String start =
          java.time.Instant.ofEpochMilli(zero + (i <= 2 || i == 22 ? 10 : i * 20)).toString();
      String end = i == 21 ? "" : java.time.Instant.parse(start).plusMillis(i).toString();
      String clock = i == 23 ? "unverified" : "recorded_utc";
      events.append(resourceCapture("skill", "activate", event, clock, start, end));
    }
    events.append(markdown("/synthetic/only-observed")).append(nativeUsage(24));
    int markdownEvent = 3 + 23 * 3 + 2;
    events.append(markdown("/synthetic/with-read")).append(nativeUsage(25));
    events.append(
        resourceCapture(
            "markdown",
            "read",
            markdownEvent,
            "recorded_utc",
            "2026-12-01T10:00:00.650Z",
            "2026-12-01T10:00:00.689Z"));
    exercise(
        events.toString(),
        (http, uploaded, other) -> {
          for (String base : List.of(SCANNED, uploaded)) {
            String query = base + "/evidence/timeline?fromMs=" + zero + "&toMs=" + (zero + 1000);
            var ledger = http.get(base + "/evidence/ledger?fromCall=1&toCall=25");
            String key = ledger.at("/records/0/activitySources/0/resourceKey").asText();
            String second = ledger.at("/records/21/activitySources/0/resourceKey").asText();
            assertThat(key).isNotBlank().isNotEqualTo(second);
            String group = query + "&resourceKind=skill&resourceKey=" + key;
            var page = http.get(group);
            assertThat(page.at("/summary/counts/valid").asInt()).as("%s", page).isEqualTo(20);
            assertThat(page.at("/distribution/p50Ms").asLong()).isEqualTo(10);
            assertThat(page.at("/distribution/p95Ms").asLong()).isEqualTo(19);
            assertThat(page.at("/summary/counts/omitted/END_MISSING").asInt()).isEqualTo(1);
            assertThat(page.at("/summary/counts/omitted/CLOCK_UNVERIFIED").asInt()).isEqualTo(1);
            assertThat(page.path("members")).hasSize(20);
            String cursor = page.path("nextCursor").asText();
            assertThat(cursor).isNotBlank();
            var tail = http.get(group + "&cursor=" + cursor);
            assertThat(tail.path("members")).hasSize(2);
            assertThat(tail.path("distribution")).isEqualTo(page.path("distribution"));
            http.request(
                query + "&resourceKind=skill&resourceKey=" + second + "&cursor=" + cursor, 400);
            String first = page.at("/members/0/timing/activity/activityId").asText();
            String secondActivity = page.at("/members/1/timing/activity/activityId").asText();
            var compared = http.get(group + "&first=" + first + "&second=" + secondActivity);
            assertThat(compared.at("/comparison/overlapMs").asLong()).isEqualTo(1);
            var resource = http.get(page.at("/members/0/resource/sourcePath").asText());
            assertThat(resource.at("/source/resourceKey").asText()).isEqualTo(key);
            var timing = http.get(page.at("/members/0/timing/sourcePaths/0").asText());
            assertThat(timing.path("eventIndex").asInt()).isEqualTo(5);
            assertThat(page.at("/members/0/operation").asText()).isEqualTo("activate");
            assertThat(timing.path("phase").asText()).isEqualTo("activate");
            var otherResource = http.get(query + "&resourceKind=skill&resourceKey=" + second);
            assertThat(otherResource.at("/summary/counts/valid").asInt()).isEqualTo(1);
            assertThat(otherResource.at("/members/0/timing/exclusiveMs").longValue()).isEqualTo(20);
            var markdown = http.get(query + "&resourceKind=markdown");
            assertThat(markdown.path("observedObservations").asInt()).isEqualTo(2);
            assertThat(markdown.path("unboundObservations").asInt()).isEqualTo(1);
            assertThat(markdown.at("/summary/counts/valid").asInt()).isEqualTo(1);
            assertThat(markdown.at("/members/0/timing/durationMs").asLong()).isEqualTo(39);
            var empty =
                http.get(
                    base
                        + "/evidence/timeline?resourceKind=markdown&fromMs="
                        + (zero + 700)
                        + "&toMs="
                        + (zero + 1000));
            assertThat(empty.path("observedObservations").asInt()).isEqualTo(2);
            assertThat(empty.path("members")).isEmpty();
            assertThat(empty.at("/summary/totals").isNull()).isTrue();
            var noLocal = http.get(query + "&resourceKind=mcp");
            assertThat(noLocal.path("observedObservations").asInt()).isZero();
            assertThat(noLocal.path("budgetLimited").asBoolean()).isFalse();
          }
        });
  }

  @Test
  void crossResourcePairUsesOriginalMembersAndSharedClippedWindow() throws Exception {
    String events =
        skill("/synthetic/timing/SKILL.md")
            + nativeUsage(1)
            + resourceCapture(
                "skill",
                "activate",
                3,
                "recorded_utc",
                "2026-12-01T10:00:00.500Z",
                "2026-12-01T10:00:01.250Z")
            + declare("synthetic-mcp", "synthetic-mcp-declaration", "mcp__synthetic__lookup")
            + nativeUsage(2)
            + resourceCapture(
                "mcp",
                "execute",
                6,
                "recorded_utc",
                "2026-12-01T10:00:00.700Z",
                "2026-12-01T10:00:01.700Z")
            + markdown("/synthetic/unverified")
            + nativeUsage(3)
            + resourceCapture(
                "markdown",
                "read",
                9,
                "unverified",
                "2026-12-01T10:00:00.700Z",
                "2026-12-01T10:00:01.700Z");
    long zero = java.time.Instant.parse("2026-12-01T10:00:00Z").toEpochMilli();
    exercise(
        events,
        (http, uploaded, other) -> {
          for (String base : List.of(SCANNED, uploaded)) {
            String path = base + "/evidence/timeline";
            String window = path + "?fromMs=" + zero + "&toMs=" + (zero + 2750);
            var skillGroup = http.get(window + "&resourceKind=skill");
            var mcpGroup = http.get(window + "&resourceKind=mcp");
            String skill = skillGroup.at("/members/0/timing/activity/activityId").asText();
            String mcp = mcpGroup.at("/members/0/timing/activity/activityId").asText();
            assertThat(skillGroup.at("/members/0/timing/exclusiveMs").longValue()).isEqualTo(200);
            assertThat(mcpGroup.at("/members/0/timing/exclusiveMs").longValue()).isEqualTo(450);
            assertThat(skillGroup.at("/summary/totals/coverageMs").longValue()).isEqualTo(750);
            assertThat(mcpGroup.at("/summary/totals/coverageMs").longValue()).isEqualTo(1000);
            assertThat(skillGroup.at("/distribution/p50Ms").isNull()).isTrue();
            String unverified =
                http.get(window + "&resourceKind=markdown")
                    .at("/members/0/timing/activity/activityId")
                    .asText();
            String picks = "&first=" + skill + "&second=" + mcp;
            for (String filter : List.of("", "&resourceKind=skill", "&resourceKind=mcp")) {
              var pair = http.get(window + filter + picks);
              assertThat(pair.at("/comparison/overlapMs").asLong()).isEqualTo(550);
              assertThat(pair.at("/comparison/coverageMs").asLong()).isEqualTo(1200);
              assertThat(pair.at("/comparison/activitySumMs").asLong()).isEqualTo(1750);
              assertThat(pair.at("/comparisonEvidence/first/activity/kind").asText())
                  .isEqualTo("skill");
              assertThat(pair.at("/comparisonEvidence/second/activity/kind").asText())
                  .isEqualTo("mcp");
              assertThat(pair.at("/comparisonEvidence/first/durationMs").asLong()).isEqualTo(750);
              assertThat(pair.at("/comparisonEvidence/second/durationMs").asLong()).isEqualTo(1000);
            }
            String clippedWindow = path + "?fromMs=" + (zero + 900) + "&toMs=" + (zero + 1600);
            var clipped = http.get(clippedWindow + picks);
            assertThat(clipped.at("/comparison/overlapMs").asLong()).isEqualTo(350);
            assertThat(clipped.at("/comparison/coverageMs").asLong()).isEqualTo(700);
            assertThat(clipped.at("/comparison/activitySumMs").asLong()).isEqualTo(1050);
            var clippedSkill = http.get(clippedWindow + "&resourceKind=skill");
            assertThat(clippedSkill.at("/members/0/timing/exclusiveMs").isIntegralNumber())
                .isTrue();
            assertThat(clippedSkill.at("/members/0/timing/exclusiveMs").longValue()).isZero();
            assertThat(
                    http.get(clippedWindow + "&resourceKind=mcp")
                        .at("/members/0/timing/exclusiveMs")
                        .longValue())
                .isEqualTo(350);
            var unknown = http.get(window + "&first=" + skill + "&second=" + unverified);
            assertThat(unknown.path("comparison").isNull()).isTrue();
            assertThat(unknown.at("/comparisonEvidence/first/durationMs").asLong()).isEqualTo(750);
            assertThat(unknown.at("/comparisonEvidence/second/reason").asText())
                .isEqualTo("CLOCK_UNVERIFIED");
            http.request(window + picks + "&secondScope=subagent:synthetic-not-owner", 400);
          }
        });
  }

  @Test
  void skillReadAndActivationKeepTheirOwnCaptureAnchors() throws Exception {
    String start = "2026-12-01T10:00:00Z";
    String end = "2026-12-01T10:00:00.100Z";
    long zero = java.time.Instant.parse(start).toEpochMilli();
    String events =
        skill("/synthetic/one/SKILL.md")
            + nativeUsage(1)
            + resourceCapture("skill", "read", 3, "recorded_utc", start, end)
            + resourceCapture("skill", "activate", 3, "recorded_utc", end, "")
            + skill("/synthetic/duplicated/SKILL.md")
            + nativeUsage(2)
            + resourceCapture("skill", "read", 7, "recorded_utc", start, end)
            + resourceCapture("skill", "read", 7, "recorded_utc", start, end)
            + skill("/synthetic/definition-only/SKILL.md")
            + nativeUsage(3);
    exercise(
        events,
        (http, uploaded, other) -> {
          for (String base : List.of(SCANNED, uploaded)) {
            var page =
                http.get(
                    base
                        + "/evidence/timeline?resourceKind=skill&fromMs="
                        + zero
                        + "&toMs="
                        + (zero + 1000));
            assertThat(page.path("observedObservations").intValue()).isEqualTo(3);
            assertThat(page.path("unboundObservations").intValue()).isEqualTo(2);
            assertThat(page.path("ambiguousObservations").intValue()).isEqualTo(1);
            assertThat(page.path("members")).hasSize(2);
            for (var member : page.path("members")) {
              String operation = member.path("operation").asText();
              var origin = http.get(member.at("/resource/sourcePath").asText());
              var capture = http.get(member.at("/timing/sourcePaths/0").asText());
              assertThat(origin.at("/source/eventIndex").intValue()).isEqualTo(3);
              assertThat(origin.at("/source/observation").asText())
                  .isEqualTo("definition_in_context");
              assertThat(capture.path("phase").asText()).isEqualTo(operation);
              assertThat(capture.path("eventIndex").intValue())
                  .isEqualTo("read".equals(operation) ? 5 : 6);
              assertThat(member.at("/timing/durationMs").isNull())
                  .isEqualTo("activate".equals(operation));
              assertThat(member.at("/timing/exclusiveMs").isNull())
                  .isEqualTo("activate".equals(operation));
            }
            assertThat(page.path("members"))
                .extracting(member -> member.path("operation").asText())
                .containsExactlyInAnyOrder("read", "activate");
          }
        });
  }

  @ParameterizedTest
  @ValueSource(strings = {"read", "activate"})
  void duplicateSkillOperationDoesNotHideTheOtherOperation(String duplicated) throws Exception {
    String retained = "read".equals(duplicated) ? "activate" : "read";
    String clock = "recorded_utc";
    String date = "2026-12-01T10:00:";
    long zero = java.time.Instant.parse(date + "00Z").toEpochMilli();
    String events =
        skill("/synthetic/operation-isolation/SKILL.md")
            + nativeUsage(1)
            + resourceCapture("skill", retained, 3, clock, date + "00.500Z", date + "01.250Z")
            + declare("synthetic-mcp", "synthetic-mcp-declaration", "mcp__synthetic__lookup")
            + nativeUsage(2)
            + resourceCapture("mcp", "execute", 6, clock, date + "00.700Z", date + "01.700Z")
            + resourceCapture("skill", duplicated, 3, clock, date + "01.300Z", date + "01.400Z")
            + resourceCapture("skill", duplicated, 3, clock, date + "01.400Z", date + "01.500Z");
    exercise(
        events,
        (http, uploaded, other) -> {
          for (String base : List.of(SCANNED, uploaded)) {
            String window = base + "/evidence/timeline?fromMs=" + zero + "&toMs=" + (zero + 2500);
            var group = http.get(window + "&resourceKind=skill");
            assertThat(group.path("observedObservations").intValue()).isEqualTo(1);
            assertThat(group.path("ambiguousObservations").intValue()).isEqualTo(1);
            assertThat(group.path("unboundObservations").intValue()).isZero();
            assertThat(group.path("members")).hasSize(1);
            var member = group.at("/members/0");
            assertThat(member.path("operation").asText()).isEqualTo(retained);
            assertThat(member.at("/timing/exclusiveMs").longValue()).isEqualTo(200);
            var source = http.get(member.at("/resource/sourcePath").asText());
            assertThat(source.at("/source/eventIndex").intValue()).isEqualTo(3);
            var capture = http.get(member.at("/timing/sourcePaths/0").asText());
            assertThat(capture.path("eventIndex").intValue()).isEqualTo(5);
            assertThat(capture.path("phase").asText()).isEqualTo(retained);
            var mcp = http.get(window + "&resourceKind=mcp").at("/members/0");
            assertThat(mcp.at("/timing/exclusiveMs").longValue()).isEqualTo(450);
            String first = member.at("/timing/activity/activityId").asText();
            String second = mcp.at("/timing/activity/activityId").asText();
            var comparison = http.get(window + "&first=" + first + "&second=" + second);
            assertThat(comparison.at("/comparison/overlapMs").longValue()).isEqualTo(550);
          }
        });
  }

  private static String resourceCapture(
      String kind, String operation, int event, String clock, String start, String end)
      throws Exception {
    var row = JSON.createObjectNode().put("type", "feipi_resource_interval_v1");
    row.putObject("payload")
        .put("kind", kind)
        .put("operation", operation)
        .put("resource_event", event)
        .put("resource_fragment", 0)
        .put("clock", clock)
        .put("started_at", start)
        .put("completed_at", end);
    return JSON.writeValueAsString(row) + "\n";
  }

  @Test
  void outboundCaptureOnlyPublishesPartsBoundToNativeIdScopeAndPosition() throws Exception {
    exercise(
        declare("same-tool", "same-declaration")
            + nativeUsage(1)
            + result("same-tool", "synthetic-r-m1", SAME)
            + nativeUsage(2)
            + result("same-tool", "synthetic-r-m2", SAME)
            + nativeUsage(3)
            + outboundCapture(0, "main", 5, "synthetic-r-m1")
            + outboundCapture(1, "main", 7, "synthetic-r-m1")
            + outboundCapture(2, "subagent:synthetic-other", 7, "synthetic-r-m2")
            + outboundCapture(3, "main", 7, "")
            + outboundCapture(4, "main", 5, "synthetic-r-m1")
            + outboundCapture(4, "main", 7, "synthetic-r-m2"),
        (http, uploaded, other) -> {
          for (String base : List.of(SCANNED, uploaded)) {
            var body =
                JSON.createObjectNode()
                    .put("needle", SAME)
                    .put("fromCall", 1)
                    .put("toCall", 2)
                    .put("limit", 20);
            body.putArray("fields").add("TOOL_RESULT");
            var hits = http.search(base, body, 200).path("hits");
            assertThat(hits).hasSize(2);
            var first = http.get(hits.get(0).path("relationsPath").asText());
            assertThat(first.path("outboundState").asText()).as("%s", first).isEqualTo("observed");
            assertThat(first.path("outbound")).hasSize(1);
            assertThat(first.at("/outbound/0/part").asInt()).isZero();
            assertThat(first.at("/outbound/0/callIndex").asInt()).isEqualTo(3);
            assertThat(http.get(first.at("/outbound/0/apiUrl").asText()).path("payloadId").asText())
                .isEqualTo(first.at("/outbound/0/requestPayloadId").asText());
            var second = http.get(hits.get(1).path("relationsPath").asText());
            assertThat(second.path("outboundState").asText()).isEqualTo("unknown");
            assertThat(second.path("outbound")).isEmpty();
            assertThat(first.at("/relations/targets/0/recordIndex").asInt()).isEqualTo(2);
            assertThat(second.at("/relations/targets/0/recordIndex").asInt()).isEqualTo(3);
          }
        });
  }

  @Test
  void lateResultWithCorrectOccurrenceCannotBeInEarlierOutboundRequest() throws Exception {
    exercise(
        declare("early-tool", "early-declaration")
            + nativeUsage(1)
            + result("early-tool", "synthetic-early", SAME)
            + declare("late-tool", "late-declaration")
            + nativeUsage(2)
            + result("late-tool", "synthetic-late", SAME)
            + nativeUsage(3)
            + outboundCapture(
                0, "main", 5, "synthetic-early", "token_usage_ordinal:7", "early-tool")
            + outboundCapture(1, "main", 8, "synthetic-late", "token_usage_ordinal:7", "late-tool"),
        (http, uploaded, other) -> {
          for (String base : List.of(SCANNED, uploaded)) {
            var body =
                JSON.createObjectNode()
                    .put("needle", SAME)
                    .put("fromCall", 1)
                    .put("toCall", 4)
                    .put("limit", 20);
            body.putArray("fields").add("TOOL_RESULT");
            var hits = http.search(base, body, 200).path("hits");
            assertThat(hits).hasSize(2);
            var early = http.get(hits.get(0).path("relationsPath").asText());
            var late = http.get(hits.get(1).path("relationsPath").asText());
            assertThat(early.path("outboundState").asText()).isEqualTo("observed");
            assertThat(early.path("outbound")).hasSize(1);
            assertThat(early.at("/outbound/0/part").asInt()).isZero();
            assertThat(early.at("/outbound/0/callIndex").asInt()).isEqualTo(2);
            assertThat(late.path("outboundState").asText()).isEqualTo("unknown");
            assertThat(late.path("outbound")).isEmpty();
            assertThat(late.at("/relations/targets/0/recordIndex").asInt()).isEqualTo(3);
          }
        });
  }

  private static String outboundCapture(int part, String scope, int event, String result)
      throws Exception {
    return outboundCapture(part, scope, event, result, "token_usage_ordinal:8", "same-tool");
  }

  private static String outboundCapture(
      int part, String scope, int event, String result, String target, String tool)
      throws Exception {
    var row = JSON.createObjectNode().put("type", "feipi_outbound_part_v1");
    row.putObject("payload")
        .put("request_call_id", target)
        .put("capture_id", "synthetic-s14")
        .put("request_part", part)
        .put("producer_scope", scope)
        .put("result_tool_id", tool)
        .put("result_event", event)
        .put("result_part", 0)
        .put("result_id", result);
    return JSON.writeValueAsString(row) + "\n";
  }

  @Test
  void nativeTaskBoundariesAreClippedWithoutInferringDurationFromWriteTime() throws Exception {
    exercise(
        """
        {"type":"event_msg","payload":{"type":"task_started","turn_id":"x","started_at":"2026-12-01T10:00:00Z"}}
        {"type":"event_msg","payload":{"type":"task_complete","turn_id":"x","completed_at":"2026-12-01T10:00:00.900Z"}}
        {"type":"event_msg","payload":{"type":"task_complete","turn_id":"y","started_at":"2026-12-01T10:00:00.400Z","completed_at":"2026-12-01T10:00:01Z"}}
        {"type":"event_msg","payload":{"type":"task_started","turn_id":"point","started_at":"2026-12-01T10:00:00.800Z"}}
        {"type":"event_msg","timestamp":"2026-12-01T10:00:00.950Z","payload":{"type":"task_complete","turn_id":"unknown","duration_ms":100}}
        """
            + meter(11, 3),
        (http, uploaded, unused) -> {
          long zero = java.time.Instant.parse("2026-12-01T10:00:00Z").toEpochMilli();
          String suffix = "/evidence/timeline?fromMs=" + (zero + 500) + "&toMs=" + (zero + 950);
          for (String base : List.of(SCANNED, uploaded)) {
            var timeline = http.get(base + suffix);
            assertThat(timeline.at("/summary/counts/valid").asInt())
                .as("%s", timeline)
                .isEqualTo(2);
            assertThat(timeline.at("/summary/totals/activitySumMs").asLong()).isEqualTo(850);
            assertThat(timeline.at("/summary/totals/coverageMs").asLong()).isEqualTo(450);
            assertThat(timeline.at("/summary/totals/uncoveredSpanMs").asLong()).isZero();
            assertThat(timeline.at("/distribution/p50Ms").isNull()).isTrue();
            assertThat(timeline.path("activities"))
                .hasSize(4)
                .extracting(part -> part.path("status").asText())
                .containsExactly("INTERVAL", "INTERVAL", "POINT", "EXCLUDED");
            String first = timeline.at("/activities/0/activity/activityId").asText();
            String second = timeline.at("/activities/1/activity/activityId").asText();
            var compared = http.get(base + suffix + "&first=" + first + "&second=" + second);
            assertThat(compared.at("/comparison/overlapMs").asLong()).isEqualTo(400);
            assertThat(compared.at("/comparison/coverageMs").asLong()).isEqualTo(450);
          }
        });
  }

  @Test
  void crossScopeNativeTasksKeepTheirOwnStatisticsAndExactEndpoints() throws Exception {
    long zero = java.time.Instant.parse("2026-12-01T10:00:00Z").toEpochMilli();
    String childA = "5b070001-1111-4111-8111-111111111111";
    String childB = "5b070002-1111-4111-8111-111111111111";
    String scopeA = "subagent:" + childA;
    String scopeB = "subagent:" + childB;
    String suffix = "/evidence/timeline?fromMs=" + (zero + 200) + "&toMs=" + (zero + 800);
    exercise(
        spawnForTimeline("spawn-a", childA)
            + spawnForTimeline("spawn-b", childB)
            + waitEvidence(childA, childB)
            + meter(11, 3),
        java.util.Map.of(
            childA,
            nativeTask("same-turn", "2026-12-01T10:00:00Z", "2026-12-01T10:00:00.600Z"),
            childB,
            nativeTask("same-turn", "2026-12-01T10:00:00.350Z", "2026-12-01T10:00:01Z")
                + nativeTask("local-clock", "2026-12-01T10:00:00", "2026-12-01T10:00:01")
                + nativeTask("point", "2026-12-01T10:00:00.400Z", "")),
        (http, uploaded, other) -> {
          var relationships = http.get(SCANNED + "/collaboration?view=exchanges").path("items");
          var joins = new ArrayList<JsonNode>();
          relationships.forEach(
              row -> {
                if (row.has("joinObservation")) joins.add(row);
              });
          assertThat(joins)
              .singleElement()
              .satisfies(
                  join -> {
                    assertThat(join.path("target").asText()).isEqualTo(scopeA);
                    assertThat(join.path("sourceLocator").asText())
                        .startsWith("本机记录")
                        .doesNotContain(directory.toString());
                  });
          assertThat(relationships)
              .anyMatch(
                  row ->
                      "delegate".equals(row.path("kind").asText())
                          && scopeB.equals(row.path("target").asText()));
          var left = http.get(SCANNED + suffix + "&scope=" + scopeA);
          var right = http.get(SCANNED + suffix + "&scope=" + scopeB);
          String first = left.at("/activities/0/activity/activityId").asText();
          String second = right.at("/activities/0/activity/activityId").asText();
          String query = suffix + "&scope=" + scopeA + "&first=" + first + "&secondScope=" + scopeB;
          var both = http.get(SCANNED + query + "&second=" + second);
          assertThat(both.at("/comparison/overlapMs").asLong()).isEqualTo(250);
          assertThat(both.at("/comparison/coverageMs").asLong()).isEqualTo(600);
          assertThat(both.at("/summary/totals/activitySumMs").asLong()).isEqualTo(400);
          assertThat(both.at("/comparisonEvidence/second/activity/ownerScope").asText())
              .isEqualTo(scopeB);
          assertThat(both.at("/comparisonEvidence/second/sourceRef").asText()).isNotBlank();
          String source = both.at("/comparisonEvidence/second/sourcePaths/0").asText();
          assertThat(http.get(source).path("scope").asText()).isEqualTo(scopeB);
          assertThat(http.get(source).path("startMs").asLong()).isEqualTo(zero + 350);
          assertThat(http.request(source.replace(childB, childA), 400).path("error").asText())
              .isEqualTo("invalid_evidence_window");
          for (int index : List.of(1, 2)) {
            String id = right.at("/activities/" + index + "/activity/activityId").asText();
            var partial = http.get(SCANNED + query + "&second=" + id);
            assertThat(partial.path("comparison").isNull()).isTrue();
            assertThat(partial.at("/comparisonEvidence/first/status").asText())
                .isEqualTo("INTERVAL");
            assertThat(partial.at("/comparisonEvidence/second/status").asText())
                .isEqualTo(index == 1 ? "EXCLUDED" : "POINT");
            if (index == 1)
              assertThat(partial.at("/comparisonEvidence/second/reason").asText())
                  .isEqualTo("CLOCK_UNVERIFIED");
          }
          assertThat(
                  http.request(
                          SCANNED
                              + suffix
                              + "&scope="
                              + scopeA
                              + "&first="
                              + first
                              + "&second="
                              + second,
                          400)
                      .path("error")
                      .asText())
              .isEqualTo("invalid_evidence_window");
          assertThat(
                  http.request(uploaded + query + "&second=" + second, 400).path("error").asText())
              .isEqualTo("invalid_evidence_window");
        });
  }

  @Test
  void sourceLinksSeparateSameNamesAndResultsWithoutInferringMcpServerExecution() throws Exception {
    String resources =
        skill("/synthetic/one/SKILL.md")
            + skill("/synthetic/two/SKILL.md")
            + markdown("/synthetic/one")
            + markdown("/synthetic/two");
    String tools =
        """
        {"type":"response_item","payload":{"type":"additional_tools","role":"developer","tools":[{"type":"function","name":"mcp__catalog__find"}]}}
        {"type":"response_item","payload":{"type":"function_call","name":"mcp__alpha__find","call_id":"alpha","arguments":{"value":"same"}}}
        {"type":"response_item","payload":{"type":"function_call","name":"mcp__beta__find","call_id":"beta","arguments":{"value":"same"}}}
        {"type":"response_item","payload":{"type":"function_call_output","call_id":"alpha","output":"same"}}
        """;
    exercise(
        resources + tools + meter(12, 4) + meter(22, 5),
        (http, uploaded, other) -> {
          for (String base : List.of(SCANNED, uploaded)) {
            var ledger = http.get(base + "/evidence/ledger?fromCall=1&toCall=3");
            assertThat(ledger.path("request").path("estimatedTokens").asLong()).isPositive();
            assertThat(ledger.path("request").path("unlocatedRatio").isNull()).isTrue();
            assertThat(ledger.path("request").path("missingRecordRatio").asDouble()).isEqualTo(1.0);
            var evidence = new ArrayList<JsonNode>();
            for (var link : ledger.path("sourceLinks")) {
              var path = link.path("sourcePath").asText();
              evidence.add(http.get(path));
              assertThat(http.request(path.replace(base, other), 400).path("error").asText())
                  .isEqualTo("invalid_evidence_window");
            }
            for (String category : List.of("skill", "markdown")) {
              assertThat(
                      evidence.stream()
                          .filter(item -> category.equals(item.at("/source/kind").asText())))
                  .extracting(item -> item.at("/source/resourceKey").asText())
                  .hasSize(2)
                  .doesNotHaveDuplicates();
            }
            assertThat(evidence)
                .anyMatch(
                    item ->
                        "advertised_definition".equals(item.at("/source/observation").asText())
                            && item.at("/toolObservation").isNull());
            var alpha =
                evidence.stream()
                    .filter(item -> "alpha".equals(item.at("/source/toolId").asText()))
                    .findFirst()
                    .orElseThrow();
            var beta =
                evidence.stream()
                    .filter(item -> "beta".equals(item.at("/source/toolId").asText()))
                    .findFirst()
                    .orElseThrow();
            assertThat(alpha.at("/toolObservation/serverExecution").asText())
                .isEqualTo("missing_server_evidence");
            assertThat(alpha.at("/toolObservation/outcome").asText())
                .isEqualTo("client_result_observed");
            assertThat(alpha.at("/toolObservation/occurrences")).hasSize(1);
            assertThat(
                    http.get(alpha.at("/toolObservation/occurrences/0").asText()).has("relations"))
                .isTrue();
            assertThat(beta.at("/toolObservation/outcome").asText()).isEqualTo("not_confirmed");
            assertThat(beta.at("/toolObservation/occurrences")).isEmpty();
          }
        });
  }

  @Test
  void evidenceLedgerMarksOnlyIncompleteSourcesAtCallAndPageLimits() throws Exception {
    var events = new StringBuilder();
    var counts = List.of(100, 100, 100, 100, 100, 12, 1, 101);
    for (int group = 0; group < counts.size(); group++) {
      for (int tool = 0; tool < counts.get(group); tool++) {
        String id = "bulk-" + group + "-" + tool;
        events.append(declare(id, id + "-declaration"));
      }
      events.append(nativeUsage(group));
    }
    exercise(
        events.toString(),
        (http, uploaded, other) -> {
          for (String base : List.of(SCANNED, uploaded)) {
            var tools = roundItems(rounds(http, base), "tools");
            assertThat(tools)
                .filteredOn(tool -> tool.path("toolCallId").asText().startsWith("bulk-0-"))
                .hasSize(100);
            assertThat(tools)
                .filteredOn(tool -> tool.path("toolCallId").asText().startsWith("bulk-7-"))
                .hasSize(101);

            assertSourceWindow(http, base, 1, 2, 100, false);
            assertSourceWindow(http, base, 1, 7, 512, false);
            var overflow = assertSourceWindow(http, base, 1, 8, 512, true);
            assertThat(overflow.at("/records/6/activitySources")).hasSize(1);
            assertSourceWindow(http, base, 7, 8, 1, false);
            assertSourceWindow(http, base, 7, 9, 101, true);
            var limited = assertSourceWindow(http, base, 8, 9, 100, true);
            assertThat(limited.at("/records/0/activitySources")).hasSize(100);
            var expected = limited.at("/records/0/activitySources/99");
            assertThat(expected.path("toolId").asText()).isEqualTo("bulk-7-99");
            String source = limited.at("/sourceLinks/99/sourcePath").asText();
            assertThat(http.get(source).path("source")).isEqualTo(expected);
            assertThat(http.request(source.replace(base, other), 400).path("error").asText())
                .isEqualTo("invalid_evidence_window");
          }
        });
  }

  @Test
  void nativeMcpCatalogCompletenessReachesOnlyItsOwnLedgerWindow() throws Exception {
    String events =
        nativeCatalog(false, 1, 100, i -> true)
            + nativeUsage(1)
            + nativeCatalog(false, 2, 101, i -> true)
            + nativeUsage(2)
            + nativeCatalog(true, 3, 102, i -> i == 0 || i == 99)
            + nativeUsage(3)
            + nativeCatalog(true, 4, 103, i -> i == 0 || i == 99 || i == 102)
            + nativeUsage(4)
            + nativeCatalog(true, 5, 102, i -> i == 101)
            + nativeUsage(5)
            + nativeCatalog(false, 6, 102, i -> false)
            + nativeUsage(6);
    exercise(
        events,
        (http, uploaded, other) -> {
          for (String base : List.of(SCANNED, uploaded)) {
            assertAdWindow(http, base, 1, 100, false, "mcp__synthetic_1__tool_99");
            assertAdWindow(http, base, 2, 100, true, "mcp__synthetic_2__tool_100");
            assertAdWindow(http, base, 3, 2, false, "regular_3_101");
            assertAdWindow(http, base, 4, 2, true, "mcp__synthetic_4__tool_102");
            assertSourceWindow(http, base, 5, 6, 0, true);
            assertSourceWindow(http, base, 6, 7, 0, false);
            assertSourceWindow(http, base, 3, 5, 4, true);
          }
        });
  }

  private static void assertAdWindow(
      Loopback http, String base, int call, int count, boolean limited, String nativeEntry)
      throws Exception {
    var result = assertSourceWindow(http, base, call, call + 1, count, limited);
    var sources = result.at("/records/0/activitySources");
    assertThat(sources)
        .hasSize(count)
        .allSatisfy(
            item -> {
              assertThat(item.path("kind").asText()).isEqualTo("mcp");
              assertThat(item.path("observation").asText()).isEqualTo("advertised_definition");
              assertThat(item.path("eventIndex").asInt(-1)).isEqualTo(3 + (call - 1) * 2);
            });
    String link = result.path("sourceLinks").get(count - 1).path("sourcePath").asText();
    var source = http.get(link);
    assertThat(source.path("source")).isEqualTo(sources.get(count - 1));
    assertThat(source.path("toolObservation").isNull()).isTrue();
    assertThat(http.get(source.path("payloadPath").asText()).toString()).contains(nativeEntry);
  }

  private static String nativeCatalog(boolean dynamic, int call, int size, IntPredicate advertised)
      throws Exception {
    var event = JSON.createObjectNode();
    event.put("type", dynamic ? "turn_context" : "response_item");
    var payload = event.putObject("payload");
    if (dynamic) {
      payload.put("model", "synthetic");
      payload.put("turn_id", "catalog-" + call);
    } else {
      payload.put("type", "additional_tools");
      payload.put("role", "developer");
    }
    var entries = payload.putArray(dynamic ? "dynamic_tools" : "tools");
    for (int i = 0; i < size; i++) {
      var definition = entries.addObject();
      definition.put("type", "function");
      definition.put(
          "name",
          advertised.test(i)
              ? "mcp__synthetic_" + call + "__tool_" + i
              : "regular_" + call + "_" + i);
      definition.putObject("parameters").put("type", "object");
    }
    return JSON.writeValueAsString(event) + "\n";
  }

  private static String nativeUsage(int call) {
    return """
        {"type":"token_usage_record","response_id":"resp_synthetic_bulk_%d","payload":{"usage":{"input_tokens":20,"output_tokens":5,"total_tokens":25}}}
        """
        .formatted(call);
  }

  private static JsonNode assertSourceWindow(
      Loopback http, String base, int from, int to, int links, boolean limited) throws Exception {
    var ledger = http.get(base + "/evidence/ledger?fromCall=" + from + "&toCall=" + to);
    assertThat(ledger.path("records")).hasSize(to - from);
    assertThat(ledger.path("sourceLinks")).hasSize(links);
    assertThat(ledger.path("sourceLinksLimited").isBoolean()).isTrue();
    assertThat(ledger.path("sourceLinksLimited").asBoolean())
        .as("%s [%d,%d), %d links", base, from, to, links)
        .isEqualTo(limited);
    return ledger;
  }

  private static String skill(String path) throws Exception {
    return nativeMessage(
        "developer",
        "<skill>\n<name>same</name>\n<path>" + path + "</path>\nInstructions\n</skill>");
  }

  private static String markdown(String path) throws Exception {
    return nativeMessage(
        "user",
        "# AGENTS.md instructions for " + path + "\n<INSTRUCTIONS>\nSame content\n</INSTRUCTIONS>");
  }

  private static String nativeMessage(String role, String content) throws Exception {
    return JSON.writeValueAsString(
            java.util.Map.of(
                "type",
                "response_item",
                "payload",
                java.util.Map.of("type", "message", "role", role, "content", content)))
        + "\n";
  }

  private static String waitEvidence(String a, String b) {
    return """
        {"type":"response_item","payload":{"type":"function_call","call_id":"wait","name":"wait_agent","arguments":{"targets":["%s","%s"]}}}
        {"type":"response_item","payload":{"type":"function_call_output","call_id":"wait","output":{"status":{"%s":{"completed":"same body"},"%s":{"running":"same body"}}}}}
        """
        .formatted(a, b, a, b);
  }

  private static String spawnForTimeline(String id, String child) {
    return """
        {"type":"response_item","payload":{"type":"function_call","call_id":"%s","name":"spawn_agent","arguments":{"message":"synthetic task"}}}
        {"type":"response_item","payload":{"type":"function_call_output","call_id":"%s","output":{"agent_id":"%s","nickname":"same name"}}}
        """
        .formatted(id, id, child);
  }

  private static String nativeTask(String turn, String start, String end) {
    return """
        {"type":"event_msg","payload":{"type":"task_started","turn_id":"%s","started_at":"%s"}}
        """
            .formatted(turn, start)
        + (end.isEmpty()
            ? ""
            : """
        {"type":"event_msg","payload":{"type":"task_complete","turn_id":"%s","completed_at":"%s"}}
        """
                .formatted(turn, end));
  }

  @Test
  void repeatedRawDeclarationIdInTheSameScopeCannotSelectAnOwner() throws Exception {
    exercise(
        declare("duplicate", "candidate-one")
            + declare("duplicate", "candidate-two")
            + meter(11, 3)
            + result("duplicate", "unresolved", SAME)
            + meter(28, 7),
        (http, uploaded, otherUpload) ->
            assertAll(() -> assertAmbiguous(http, SCANNED), () -> assertAmbiguous(http, uploaded)));
  }

  @Test
  void aResultCannotAttachToALaterDeclarationWithTheSameId() throws Exception {
    exercise(
        result("later", "unresolved", SAME) + declare("later", "later-declaration") + meter(11, 3),
        (http, uploaded, otherUpload) ->
            assertAll(
                () -> assertLaterDeclaration(http, SCANNED),
                () -> assertLaterDeclaration(http, uploaded)));
  }

  @Test
  void aLaterRepeatedDeclarationDoesNotEraseTheEarlierUniqueCustomOutput() throws Exception {
    exercise(
        """
        {"type":"response_item","payload":{"type":"custom_tool_call","call_id":"reuse","name":"Read","input":"Synthetic input"}}
        """
            + meter(11, 3)
            + """
              {"type":"response_item","payload":{"type":"custom_tool_call_output","call_id":"reuse","output":"Synthetic equal output"}}
              """
            + meter(28, 7)
            + declare("reuse", "later-declaration")
            + meter(51, 12),
        (http, uploaded, otherUpload) ->
            assertAll(
                () -> assertUniqueEarlierResult(http, SCANNED),
                () -> assertUniqueEarlierResult(http, uploaded)));
  }

  @Test
  void anOutputFieldThatIsAbsentIsNotAnEmptyResult() throws Exception {
    exercise(
        declare("empty", "empty-declaration")
            + declare("missing", "missing-declaration")
            + meter(11, 3)
            + result("empty", "empty-result", "")
            + """
              {"type":"response_item","payload":{"type":"function_call_output","call_id":"missing"}}
              {"type":"response_item","payload":{"type":"function_call_output","call_id":"missing","output":null}}
              {"type":"response_item","payload":{"type":"message","role":"assistant","content":[{"type":"tool_result","tool_use_id":"missing","text":"Synthetic non-Codex block"}]}}
              """,
        (http, uploaded, otherUpload) ->
            assertAll(
                () -> assertEmptyAndMissing(http, SCANNED),
                () -> assertEmptyAndMissing(http, uploaded)));
  }

  private static void assertCallSequence(Loopback http, String base) throws Exception {
    var rounds = rounds(http, base);
    var calls = roundItems(rounds, "calls");
    assertThat(calls).as(base).hasSize(3);
    assertThat(calls)
        .extracting(call -> call.path("callId").asText())
        .doesNotHaveDuplicates()
        .doesNotContain("");
    assertThat(calls).extracting(call -> call.path("scope").asText()).containsOnly("main");
    assertThat(calls)
        .extracting(call -> call.at("/usage/fresh").asLong())
        .containsExactly(11L, 17L, 23L);
    assertThat(calls)
        .extracting(call -> call.at("/usage/output").asLong())
        .containsExactly(3L, 4L, 5L);
    assertThat(calls)
        .extracting(call -> call.at("/usage/total").asLong())
        .containsExactly(14L, 21L, 28L);
    assertThat(calls)
        .extracting(call -> call.at("/usage/provenance/freshInput").asText())
        .containsOnly("provider_reported");
    assertThat(http.get(base + "/metrics").at("/tokens/total").asLong()).isEqualTo(63);

    String a = calls.get(0).path("callId").asText();
    String b = calls.get(1).path("callId").asText();
    String c = calls.get(2).path("callId").asText();
    assertThat(calls.get(0).path("responseToolCallIds"))
        .extracting(JsonNode::asText)
        .containsExactlyInAnyOrder("first", "second");
    assertThat(calls.get(1).path("responseToolCallIds")).isEmpty();
    assertThat(calls.get(2).path("responseToolCallIds")).isEmpty();
    var tools = roundItems(rounds, "tools");
    assertThat(tools)
        .extracting(tool -> tool.path("toolCallId").asText())
        .containsExactlyInAnyOrder("first", "second");
    assertThat(tools).extracting(tool -> tool.path("declaredByCallId").asText()).containsOnly(a);
    assertThat(http.get(request(base, a) + VIEW).at("/localResults/items")).isEmpty();

    String first = tool(base, "first");
    JsonNode firstOccurrences = http.get(first + VIEW).at("/localResults/items");
    String second = tool(base, "second");
    JsonNode secondOccurrences = http.get(second + VIEW).at("/localResults/items");
    assertThat(firstOccurrences)
        .extracting(item -> item.at("/content/text").asText())
        .containsExactly(SAME);
    assertThat(secondOccurrences)
        .extracting(item -> item.at("/content/text").asText())
        .containsExactly(RUNNING, SAME, SAME, "");
    assertThat(secondOccurrences)
        .extracting(item -> item.path("occurrence").asText())
        .doesNotHaveDuplicates()
        .doesNotContain("");
    assertThat(secondOccurrences)
        .extracting(item -> item.path("position").asLong())
        .isSorted()
        .doesNotHaveDuplicates();
    assertThat(http.get(request(base, b) + VIEW).at("/localResults/items"))
        .extracting(item -> item.path("toolId").asText())
        .containsExactly("first", "second");
    assertThat(http.get(request(base, c) + VIEW).at("/localResults/items"))
        .extracting(item -> item.path("toolId").asText())
        .containsExactly("second");
    assertAll(
        () -> assertExactLink(http, base, first, firstOccurrences.get(0), b, 2),
        () -> assertExactLink(http, base, second, secondOccurrences.get(0), b, 2),
        () -> assertExactLink(http, base, second, secondOccurrences.get(1), c, 3),
        () -> assertKnownNoRequest(http, second, secondOccurrences.get(2)),
        () -> assertKnownNoRequest(http, second, secondOccurrences.get(3)));
  }

  private static void assertExactLink(
      Loopback http, String base, String tool, JsonNode occurrence, String callId, int index)
      throws Exception {
    assertThat(occurrence.path("identity").asText()).as(tool).isEqualTo("confirmed");
    JsonNode relations = http.get(relation(tool, occurrence)).path("relations");
    assertThat(relations.path("coverage").asText()).isEqualTo("complete");
    assertThat(relations.path("targets")).as(tool).hasSize(1);
    JsonNode target = relations.at("/targets/0");
    String request = request(base, callId);
    assertThat(target.path("callId").asText()).isEqualTo(callId);
    assertThat(target.path("requestPayloadId").asText()).isEqualTo("main:req:" + callId);
    assertThat(target.path("scope").asText()).isEqualTo("main");
    assertThat(target.path("recordIndex").asInt()).isEqualTo(index);
    assertThat(URI.create(target.path("attributionPath").asText()).getPath())
        .isEqualTo("/attribution/call/" + callId + "/request");
    String apiUrl = target.path("apiUrl").asText();
    assertThat(URI.create(apiUrl).getPath()).isEqualTo(request);
    String referenceId = target.path("referenceId").asText();
    assertThat(referenceId).isNotBlank();

    String targetHandle = target.path("target").asText();
    assertThat(targetHandle).isNotBlank();
    JsonNode exact = http.get(apiUrl + VIEW + "&target=" + targetHandle);
    assertThat(exact.at("/payload/payloadId").asText()).isEqualTo("main:req:" + callId);
    assertThat(exact.at("/localResults/targetReferenceId").asText()).isEqualTo(referenceId);
    JsonNode reference = reference(http.get(request + VIEW), referenceId);
    assertThat(reference(exact, referenceId)).isEqualTo(reference);
    assertThat(reference.path("content")).isEqualTo(occurrence.path("content"));
    assertThat(reference.path("identity").asText()).isEqualTo("confirmed");
    assertThat(reference.path("occurrence").asText()).isNotBlank();
    assertThat(http.get(relation(request, reference)).at("/relations/targets"))
        .hasSize(1)
        .containsExactly(target);

    String response = base + "/payload/main:resp:" + callId;
    http.reject(response + VIEW + "&target=" + targetHandle);
    http.reject(response + VIEW + "&occurrence=" + reference.path("occurrence").asText());
    http.reject(base + "/payload/sa:req:" + callId + VIEW + "&target=" + targetHandle);
    http.reject(tool + VIEW + "&target=" + targetHandle);
    http.reject(request + VIEW + "&occurrence=" + occurrence.path("occurrence").asText());
  }

  private static JsonNode reference(JsonNode page, String referenceId) {
    var references =
        StreamSupport.stream(page.at("/localResults/items").spliterator(), false)
            .filter(item -> item.path("referenceId").asText().equals(referenceId))
            .toList();
    assertThat(references).as("exact reference %s", referenceId).hasSize(1);
    return references.getFirst();
  }

  private static void assertKnownNoRequest(Loopback http, String tool, JsonNode item)
      throws Exception {
    assertThat(item.at("/content/state").asText()).isEqualTo("available");
    JsonNode relations = http.get(relation(tool, item)).path("relations");
    assertThat(relations.path("targets")).isEmpty();
    assertThat(relations.path("coverage").asText()).isEqualTo("complete");
    assertThat(relations.path("identity").asText()).isEqualTo("confirmed");
  }

  private static void assertOutsideScopeRejected(Loopback http, String from, String other)
      throws Exception {
    var running = http.get(tool(from, "second") + VIEW).at("/localResults/items/0");
    http.reject(relation(tool(other, "second"), running));
    var target = http.get(relation(tool(from, "second"), running)).at("/relations/targets/0");
    assertThat(target.path("target").asText()).isNotBlank();
    String otherRequest = target.path("apiUrl").asText().replace(from + "/", other + "/");
    http.reject(otherRequest + VIEW + "&target=" + target.path("target").asText());
  }

  private static void assertAmbiguous(Loopback http, String base) throws Exception {
    var rounds = rounds(http, base);
    var calls = roundItems(rounds, "calls");
    assertThat(calls).as(base).hasSize(2);
    String first = calls.get(0).path("callId").asText();
    String second = calls.get(1).path("callId").asText();
    var tools = roundItems(rounds, "tools");
    assertThat(tools).hasSize(2);
    assertThat(tools)
        .extracting(tool -> tool.path("declaredByCallId").asText())
        .containsOnly(first);
    assertAll(
        () -> assertThat(calls.get(1).path("requestToolResultIds")).as(base).isEmpty(),
        () ->
            assertThat(http.get(request(base, second) + VIEW).at("/localResults/items"))
                .as(base)
                .allSatisfy(
                    item -> {
                      assertThat(item.path("occurrence").asText()).isEmpty();
                      assertThat(item.path("identity").asText()).isNotEqualTo("confirmed");
                    }),
        () -> {
          for (var execution : tools) {
            String payload = tool(base, execution.path("toolCallId").asText());
            assertThat(execution.path("resultObserved").asBoolean()).as(payload).isFalse();
            assertThat(http.get(payload + VIEW).at("/localResults/items")).as(payload).isEmpty();
          }
        },
        () -> assertUnboundResult(http, base, "duplicate"));
  }

  private static void assertUniqueEarlierResult(Loopback http, String base) throws Exception {
    var rounds = rounds(http, base);
    var calls = roundItems(rounds, "calls");
    assertThat(calls).hasSize(3);
    var tools = roundItems(rounds, "tools");
    assertThat(tools).hasSize(2);
    assertThat(tools)
        .extracting(item -> item.path("resultObserved").asBoolean())
        .containsExactly(true, false);
    String earlier = tool(base, tools.getFirst().path("toolCallId").asText());
    var items = http.get(earlier + VIEW).at("/localResults/items");
    assertThat(items).hasSize(1);
    assertThat(items.get(0).at("/content/text").asText()).isEqualTo(SAME);
    assertExactLink(http, base, earlier, items.get(0), calls.get(1).path("callId").asText(), 2);
  }

  private static void assertLaterDeclaration(Loopback http, String base) throws Exception {
    var tools = roundItems(rounds(http, base), "tools");
    assertThat(tools).hasSize(1);
    var execution = tools.getFirst();
    assertThat(execution.path("resultObserved").asBoolean()).isFalse();
    assertThat(
            http.get(tool(base, execution.path("toolCallId").asText()) + VIEW)
                .at("/localResults/items"))
        .isEmpty();
    assertUnboundResult(http, base, "later");
  }

  private static void assertUnboundResult(Loopback http, String base, String rawId)
      throws Exception {
    String payload = tool(base, rawId);
    var items = http.get(payload + VIEW).at("/localResults/items");
    assertThat(items).as(payload).hasSize(1);
    JsonNode item = items.get(0);
    assertThat(item.at("/content/state").asText()).isEqualTo("available");
    assertThat(item.at("/content/text").asText()).isEqualTo(SAME);
    assertThat(item.path("identity").asText()).isEqualTo("unconfirmed");
    JsonNode relations = http.get(relation(payload, item)).path("relations");
    assertThat(relations.path("coverage").asText()).isEqualTo("unknown");
    assertThat(relations.path("targets")).isEmpty();
  }

  private static void assertEmptyAndMissing(Loopback http, String base) throws Exception {
    String empty = tool(base, "empty");
    String missing = tool(base, "missing");
    JsonNode emptyResult = http.get(empty + VIEW);
    JsonNode missingResult = http.get(missing + VIEW);
    assertAll(
        () -> {
          assertThat(http.get(empty).path("status").asText()).as(empty).isEqualTo("available");
          assertThat(emptyResult.at("/localResults/items")).as(empty).hasSize(1);
          JsonNode item = emptyResult.at("/localResults/items/0");
          assertThat(item.at("/content/text").asText()).isEmpty();
          assertKnownNoRequest(http, empty, item);
        },
        () -> {
          assertThat(http.get(missing).path("status").asText()).as(missing).isEqualTo("missing");
          assertThat(missingResult.at("/payload/status").asText()).as(missing).isEqualTo("missing");
          assertThat(missingResult.at("/localResults/items")).as(missing).isEmpty();
        });
  }

  private static List<JsonNode> rounds(Loopback http, String base) throws Exception {
    var rounds = new ArrayList<JsonNode>();
    for (var item : http.get(base + "/rounds").path("rounds")) {
      rounds.add(http.get(base + "/round/" + item.path("roundIndex").asInt()).path("round"));
    }
    return rounds;
  }

  private static List<JsonNode> roundItems(List<JsonNode> rounds, String field) {
    return rounds.stream()
        .flatMap(round -> StreamSupport.stream(round.path(field).spliterator(), false))
        .toList();
  }

  private static String tool(String base, String id) {
    return base + "/payload/tool:result:" + id;
  }

  private static String request(String base, String id) {
    return base + "/payload/main:req:" + id;
  }

  private static String relation(String payload, JsonNode occurrence) {
    return payload + VIEW + "&occurrence=" + occurrence.path("occurrence").asText();
  }

  private static String declare(String tool, String id) {
    return declare(tool, id, "Read");
  }

  private static String declare(String tool, String id, String name) {
    return """
        {"type":"response_item","payload":{"type":"function_call","call_id":"%s","id":"%s","name":"%s","arguments":"{}"}}
        """
        .formatted(tool, id, name);
  }

  private static String result(String tool, String id, String text) {
    return """
        {"type":"response_item","payload":{"type":"function_call_output","call_id":"%s","id":"%s","output":"%s"}}
        """
        .formatted(tool, id, text);
  }

  private static String meter(int input, int output) {
    return """
        {"type":"event_msg","payload":{"type":"token_count","info":{"total_token_usage":{"input_tokens":%d,"output_tokens":%d,"total_tokens":%d}}}}
        """
        .formatted(input, output, input + output);
  }

  private void exercise(String events, Contract assertions) throws Exception {
    exercise(events, java.util.Map.of(), assertions);
  }

  private void exercise(String events, java.util.Map<String, String> children, Contract assertions)
      throws Exception {
    Path root = directory.resolve("source");
    Path transcript =
        root.resolve("sessions/2026/12/01/rollout-2026-12-01T10-00-00-" + SESSION_ID + ".jsonl");
    Files.createDirectories(transcript.getParent());
    Files.writeString(
        root.resolve("session_index.jsonl"),
        "{\"id\":\"" + SESSION_ID + "\",\"thread_name\":\"Synthetic CALL-2\"}\n");
    Files.writeString(
        transcript,
        """
        {"type":"session_meta","timestamp":"2026-12-01T10:00:00Z","payload":{"id":"%s","cwd":"/synthetic"}}
        {"type":"turn_context","payload":{"model":"synthetic-model"}}
        {"type":"response_item","payload":{"type":"message","role":"user","content":"Synthetic CALL-2 input"}}
        """
                .formatted(SESSION_ID)
            + events);
    for (var child : children.entrySet()) {
      Files.writeString(
          transcript.resolveSibling("rollout-" + child.getKey() + ".jsonl"),
          """
          {"type":"session_meta","payload":{"id":"%s","source":{"subagent":{"thread_spawn":{"parent_thread_id":"%s","agent_nickname":"same name"}}}}}
          """
                  .formatted(child.getKey(), SESSION_ID)
              + child.getValue()
              + meter(8, 2));
    }
    var adapter = new CodexSourceAdapter();
    String jdbc = "jdbc:sqlite:" + directory.resolve("index.db");
    try (var writer = DriverManager.getConnection(jdbc)) {
      SqliteTestHelper.configureConnection(writer);
      var scan =
          new FullScanEngine()
              .scan(
                  SqliteTestHelper.createIndexWriter(writer),
                  ScanConfig.defaults(
                      List.of(new ScanConfig.SourceEntry(adapter, root)),
                      directory.resolve("artifacts")));
      assertThat(scan.errorCount()).as("scan: %s", scan.issues()).isZero();
      assertThat(scan.successCount()).isEqualTo(1);
    }
    try (var index =
            IndexConnection.create(DriverManager.getConnection(jdbc), PragmaConfig.DEFAULTS, jdbc);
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
        var http = new Loopback(client, "http://127.0.0.1:" + app.port());
        String source = Files.readString(transcript);
        String uploaded = http.upload(source);
        String otherUpload = http.upload(source);
        assertThat(otherUpload).isNotEqualTo(uploaded);
        assertions.check(http, uploaded, otherUpload);
      } finally {
        app.stop();
      }
    }
  }

  @FunctionalInterface
  private interface Contract {
    void check(Loopback http, String imported, String otherImport) throws Exception;
  }

  private record Loopback(HttpClient client, String origin) {
    JsonNode get(String path) throws Exception {
      return send(HttpRequest.newBuilder(uri(path)).build(), 200);
    }

    JsonNode request(String path, int expected) throws Exception {
      return send(HttpRequest.newBuilder(uri(path)).build(), expected);
    }

    JsonNode search(String base, JsonNode body, int expected) throws Exception {
      var request =
          HttpRequest.newBuilder(uri(base + "/evidence/search"))
              .header("Origin", origin)
              .header("Content-Type", "application/json")
              .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
              .build();
      return send(request, expected);
    }

    void reject(String path) throws Exception {
      assertThat(send(HttpRequest.newBuilder(uri(path)).build(), 400).path("error").asText())
          .isEqualTo("bad_request");
    }

    String upload(String source) throws Exception {
      var body =
          "--synthetic-boundary\r\nContent-Disposition: form-data; name=\"source\"\r\n\r\ncodex\r\n"
              + "--synthetic-boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"synthetic.jsonl\"\r\n"
              + "Content-Type: application/jsonl\r\n\r\n"
              + source
              + "\r\n--synthetic-boundary--\r\n";
      var request =
          HttpRequest.newBuilder(uri("/api/imports"))
              .header("Origin", origin)
              .header("Content-Type", "multipart/form-data; boundary=synthetic-boundary")
              .POST(HttpRequest.BodyPublishers.ofString(body))
              .build();
      String id = send(request, 201).path("import_id").asText();
      assertThat(id).isNotBlank();
      return "/api/imports/" + id;
    }

    private URI uri(String path) {
      return URI.create(origin + path);
    }

    private JsonNode send(HttpRequest request, int expected) throws Exception {
      var response = client.send(request, HttpResponse.BodyHandlers.ofString());
      assertThat(response.statusCode())
          .as("%s %s: %s", request.method(), request.uri().getPath(), response.body())
          .isEqualTo(expected);
      return JSON.readTree(response.body());
    }
  }
}
