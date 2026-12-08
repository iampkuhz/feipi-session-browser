package com.feipi.session.browser.index.store.sqlite.mapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.feipi.session.browser.domain.enums.CallScope;
import com.feipi.session.browser.domain.normalized.CallEvidenceCodec;
import com.feipi.session.browser.domain.normalized.NormalizedAgent;
import com.feipi.session.browser.domain.normalized.NormalizedCall;
import com.feipi.session.browser.domain.normalized.NormalizedCallRequest;
import com.feipi.session.browser.domain.normalized.NormalizedCallResponse;
import com.feipi.session.browser.domain.normalized.NormalizedCallUsage;
import com.feipi.session.browser.domain.normalized.NormalizedConstants;
import com.feipi.session.browser.domain.normalized.NormalizedSessionArtifact;
import com.feipi.session.browser.domain.normalized.NormalizedSessionContent;
import com.feipi.session.browser.domain.normalized.NormalizedToolExecution;
import com.feipi.session.browser.domain.source.SourceCallEvidence;
import com.feipi.session.browser.index.store.sqlite.row.SessionArtifactRow;
import com.feipi.session.browser.index.store.sqlite.row.SessionRow;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/** {@link ArtifactRowMapper} 测试，覆盖归一化制品到 index row 的映射。 */
@DisplayName("ArtifactRowMapper 测试")
class ArtifactRowMapperTest {

  /** 构建最小有效的归一化制品。 */
  private static NormalizedSessionArtifact buildArtifact(
      Map<String, Object> session,
      List<NormalizedCall> calls,
      List<NormalizedToolExecution> toolExecutions) {
    return new NormalizedSessionArtifact(
        NormalizedConstants.SCHEMA_VERSION,
        NormalizedAgent.CLAUDE_CODE,
        List.of(),
        session,
        calls,
        toolExecutions,
        List.of(),
        Map.of(),
        Map.of());
  }

  /** 创建单个调用。 */
  private static NormalizedCall createCall(
      int index, CallScope scope, NormalizedCallUsage usage, List<String> toolCallIds) {
    return new NormalizedCall(
        "call-" + index,
        index,
        "C" + index,
        scope,
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        "claude-3",
        Optional.of("2025-01-01T00:0" + index + ":00Z"),
        usage,
        NormalizedCallRequest.empty(),
        new NormalizedCallResponse(toolCallIds),
        List.of(),
        List.of(),
        Map.of(),
        Map.of());
  }

  /** 创建单个工具执行。 */
  private static NormalizedToolExecution createToolExecution(
      String toolCallId, long durationMs, Optional<String> status) {
    return new NormalizedToolExecution(
        toolCallId,
        "Bash",
        CallScope.MAIN,
        "call-1",
        Optional.empty(),
        status,
        Optional.empty(),
        durationMs,
        List.of(),
        Optional.empty());
  }

  @Test
  void contentMappingPreservesLegacyCountsAndMeasuredZero() throws Exception {
    var artifact =
        buildArtifact(
            Map.of(
                "session_key",
                "claude:test",
                "session_id",
                "test",
                "totalTokens",
                0L,
                "userMessageCount",
                0L,
                "contentMeasured",
                true),
            List.of(
                createCall(1, CallScope.MAIN, new NormalizedCallUsage(2, 3, 4, 5, 14), List.of())),
            List.of());
    var expected = ArtifactRowMapper.toSessionRow(artifact, 12, "source");
    var actual =
        ArtifactRowMapper.toContentSessionRow(
            com.feipi.session.browser.domain.normalized.NormalizedSessionContent.fromArtifact(
                artifact),
            12,
            "source");
    assertThat(actual).usingRecursiveComparison().ignoringFields("indexedAt").isEqualTo(expected);
    assertThat(actual.totalTokens()).isZero();
  }

  @Test
  void codexListCountExcludesUnconfirmedChildRecords() throws Exception {
    var main =
        new NormalizedCall(
            "token_usage_record:synthetic-a",
            1,
            "C1",
            CallScope.MAIN,
            Optional.empty(),
            Optional.empty(),
            Optional.of("one-task"),
            "synthetic",
            Optional.empty(),
            NormalizedCallUsage.empty(),
            NormalizedCallRequest.empty(),
            NormalizedCallResponse.empty(),
            List.of(),
            List.of(),
            CallEvidenceCodec.encode(
                Map.of(),
                Optional.of(
                    new SourceCallEvidence(
                        "codex_responses",
                        "synthetic",
                        SourceCallEvidence.Actor.MAIN,
                        "synthetic-a",
                        1,
                        1,
                        SourceCallEvidence.Measurement.MISSING))),
            Map.of());
    var child =
        new NormalizedCall(
            "child-SR1",
            2,
            "C2",
            CallScope.SUBAGENT,
            Optional.of(main.callId()),
            Optional.of("synthetic-spawn"),
            Optional.of("child-task"),
            "synthetic",
            Optional.empty(),
            NormalizedCallUsage.empty(),
            NormalizedCallRequest.empty(),
            NormalizedCallResponse.empty(),
            List.of(),
            List.of(),
            Map.of(),
            Map.of());
    var artifact =
        new NormalizedSessionArtifact(
            NormalizedConstants.SCHEMA_VERSION,
            NormalizedAgent.CODEX,
            List.of(),
            Map.of("session_key", "codex:synthetic", "session_id", "synthetic"),
            List.of(main, child),
            List.of(),
            List.of(),
            Map.of(),
            Map.of());
    var indexed = ArtifactRowMapper.toSessionRow(artifact, 12, "synthetic");
    assertThat(indexed.roundCount()).isEqualTo(2);
    assertThat(indexed.modelCallCount()).isEqualTo(1);
    assertThat(indexed.llmCallCount()).isEqualTo(2);
    var streamed =
        ArtifactRowMapper.toContentSessionRow(
            com.feipi.session.browser.domain.normalized.NormalizedSessionContent.fromArtifact(
                artifact),
            12,
            "synthetic");
    assertThat(streamed.roundCount()).isEqualTo(indexed.roundCount());
    assertThat(streamed.modelCallCount()).isEqualTo(indexed.modelCallCount());
    assertThat(streamed.llmCallCount()).isEqualTo(indexed.llmCallCount());
  }

  @Test
  void logicalRoundsAreIndependentOfCallsAndAssistantMessages() {
    NormalizedCall first =
        createCall(1, CallScope.MAIN, new NormalizedCallUsage(0, 0, 0, 0, 0), List.of());
    NormalizedCall second =
        createCall(2, CallScope.MAIN, new NormalizedCallUsage(0, 0, 0, 0, 0), List.of());
    List<NormalizedCall> calls = List.of(withTurn(first, "turn-a"), withTurn(second, "turn-a"));
    SessionRow row =
        ArtifactRowMapper.toSessionRow(
            buildArtifact(
                Map.of(
                    "session_key",
                    "codex:rounds",
                    "session_id",
                    "rounds",
                    "assistantMessageCount",
                    7),
                calls,
                List.of()),
            0,
            "fixture");
    assertThat(row.roundCount()).isEqualTo(1L);
    assertThat(row.llmCallCount()).isEqualTo(2L);
    assertThat(row.assistantMessageCount()).isEqualTo(7L);
    assertThat(row.contentMeasured()).isTrue();
  }

  @Test
  void metadataOnlyIsUnknownButExplicitlyObservedEmptyContentIsZero() {
    Map<String, Object> metadata =
        new HashMap<>(Map.of("session_key", "codex:empty", "session_id", "empty"));
    SessionRow unknown =
        ArtifactRowMapper.toSessionRow(buildArtifact(metadata, List.of(), List.of()), 0, "fixture");
    assertThat(unknown.roundCount()).isNull();
    assertThat(unknown.llmCallCount()).isNull();
    assertThat(unknown.contentMeasured()).isFalse();
    metadata.put("contentMeasured", true);
    SessionRow empty =
        ArtifactRowMapper.toSessionRow(buildArtifact(metadata, List.of(), List.of()), 0, "fixture");
    assertThat(empty.roundCount()).isZero();
    assertThat(empty.llmCallCount()).isZero();
    assertThat(empty.contentMeasured()).isTrue();
  }

  @Test
  void contentMetricsSurviveSqlitePublication() throws Exception {
    try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite::memory:")) {
      var writer =
          new com.feipi.session.browser.index.store.sqlite.repository.SqliteIndexWriter(connection);
      writer.ensureSchema();
      long scan = writer.startScan(0, "full");
      var artifact =
          buildArtifact(
              Map.of(
                  "session_key",
                  "codex:persisted",
                  "session_id",
                  "persisted",
                  "assistantMessageCount",
                  7),
              List.of(
                  withTurn(
                      createCall(
                          1, CallScope.MAIN, new NormalizedCallUsage(0, 0, 0, 0, 0), List.of()),
                      "one"),
                  withTurn(
                      createCall(
                          2, CallScope.MAIN, new NormalizedCallUsage(0, 0, 0, 0, 0), List.of()),
                      "one")),
              List.of());
      writer.writeNormalizedArtifact(
          artifact,
          java.nio.file.Path.of("fixture.json"),
          "fixture",
          0,
          0,
          java.time.Instant.EPOCH);
      writer.completeScan(scan, 1, Map.of());
      try (var statement = connection.createStatement();
          var result =
              statement.executeQuery(
                  "SELECT " + SqliteSessionResultSetMapper.ALL_COLUMNS + " FROM sessions")) {
        assertThat(result.next()).isTrue();
        SessionRow row = SqliteSessionResultSetMapper.mapRow(result);
        assertThat(row.roundCount()).isEqualTo(1L);
        assertThat(row.llmCallCount()).isEqualTo(2L);
        assertThat(row.assistantMessageCount()).isEqualTo(7L);
        assertThat(row.contentMeasured()).isTrue();
      }
    }
  }

  private static NormalizedCall withTurn(NormalizedCall call, String turn) {
    return new NormalizedCall(
        call.callId(),
        call.callIndex(),
        call.callKey(),
        call.scope(),
        call.parentCallId(),
        call.parentToolCallId(),
        Optional.of(turn),
        call.model(),
        call.timestamp(),
        call.usage(),
        call.request(),
        call.response(),
        call.sourceUnitRefRanges(),
        call.sourceUnits(),
        call.attributionCandidates(),
        call.usageSource());
  }

  @Nested
  @DisplayName("session map 字段映射")
  class SessionMapMapping {

    @Test
    @DisplayName("全部 session map 字段正确映射到 SessionRow")
    void allSessionFieldsMapped() {
      Map<String, Object> session = new HashMap<>();
      session.put("session_key", "claude_code:abc-123");
      session.put("session_id", "abc-123");
      session.put("title", "测试会话");
      session.put("project_key", "/home/user/project");
      session.put("project_name", "project");
      session.put("cwd", "/home/user/project");
      session.put("started_at", "2025-01-01T00:00:00Z");
      session.put("ended_at", "2025-01-01T01:00:00Z");
      session.put("model", "claude-3-sonnet");
      session.put("git_branch", "main");
      session.put("source", "cli");
      session.put("duration_seconds", 3600.0);
      session.put("modelExecutionSeconds", 1800.0);
      session.put("toolExecutionSeconds", 600.0);

      NormalizedSessionArtifact artifact = buildArtifact(session, List.of(), List.of());
      SessionRow row = ArtifactRowMapper.toSessionRow(artifact, 1700000000.0, "/path/to/file");

      assertThat(row.sessionKey()).isEqualTo("claude_code:abc-123");
      assertThat(row.sessionId()).isEqualTo("abc-123");
      assertThat(row.title()).isEqualTo("测试会话");
      assertThat(row.projectKey()).isEqualTo("/home/user/project");
      assertThat(row.projectName()).isEqualTo("project");
      assertThat(row.cwd()).isEqualTo("/home/user/project");
      assertThat(row.startedAt()).isEqualTo("2025-01-01T00:00:00Z");
      assertThat(row.endedAt()).isEqualTo("2025-01-01T01:00:00Z");
      assertThat(row.model()).isEqualTo("claude-3-sonnet");
      assertThat(row.gitBranch()).isEqualTo("main");
      assertThat(row.source()).isEqualTo("cli");
      assertThat(row.durationSeconds()).isEqualTo(3600.0);
      assertThat(row.modelExecutionSeconds()).isEqualTo(1800.0);
      assertThat(row.toolExecutionSeconds()).isEqualTo(600.0);
      assertThat(row.agent()).isEqualTo("claude_code");
      assertThat(row.fileMtime()).isEqualTo(1700000000.0);
      assertThat(row.filePath()).isEqualTo("/path/to/file");
    }

    @Test
    @DisplayName("缺失可选字段默认转换为空字符串")
    void missingOptionalFieldsDefaultToEmpty() {
      Map<String, Object> session =
          Map.of(
              "session_key", "claude_code:abc-123",
              "session_id", "abc-123",
              "ended_at", "2025-01-01T01:00:00Z");

      NormalizedSessionArtifact artifact = buildArtifact(session, List.of(), List.of());
      SessionRow row = ArtifactRowMapper.toSessionRow(artifact, 0, null);

      assertThat(row.title()).isEmpty();
      assertThat(row.projectKey()).isEmpty();
      assertThat(row.projectName()).isEmpty();
      assertThat(row.cwd()).isEmpty();
      assertThat(row.startedAt()).isEmpty();
      assertThat(row.model()).isEmpty();
      assertThat(row.gitBranch()).isEmpty();
      assertThat(row.source()).isEmpty();
      assertThat(row.filePath()).isEmpty();
    }

    @Test
    @DisplayName("agent 值从 enum 转换为协议字符串")
    void agentEnumToString() {
      Map<String, Object> session =
          Map.of(
              "session_key", "codex:xyz-789",
              "session_id", "xyz-789",
              "ended_at", "2025-01-01T01:00:00Z");

      NormalizedSessionArtifact artifact =
          new NormalizedSessionArtifact(
              NormalizedConstants.SCHEMA_VERSION,
              NormalizedAgent.CODEX,
              List.of(),
              session,
              List.of(),
              List.of(),
              List.of(),
              Map.of(),
              Map.of());

      SessionRow row = ArtifactRowMapper.toSessionRow(artifact, 0, null);
      assertThat(row.agent()).isEqualTo("codex");
    }

    @Test
    @DisplayName("null artifact 时抛 NullPointerException")
    void nullArtifactRejected() {
      assertThatThrownBy(() -> ArtifactRowMapper.toSessionRow(null, 0, null))
          .isInstanceOf(NullPointerException.class);
    }
  }

  @Nested
  @DisplayName("token 聚合")
  class TokenAggregation {

    @Test
    @DisplayName("多个调用的 token 正确累加")
    void tokenAggregationAcrossCalls() {
      NormalizedCallUsage usage1 = new NormalizedCallUsage(100, 50, 20, 80, 250);
      NormalizedCallUsage usage2 = new NormalizedCallUsage(200, 100, 40, 160, 500);
      NormalizedCall call1 = createCall(1, CallScope.MAIN, usage1, List.of("tc-1", "tc-2"));
      NormalizedCall call2 = createCall(2, CallScope.MAIN, usage2, List.of("tc-3"));

      Map<String, Object> session =
          Map.of(
              "session_key", "claude_code:test",
              "session_id", "test",
              "ended_at", "2025-01-01T01:00:00Z");

      NormalizedSessionArtifact artifact = buildArtifact(session, List.of(call1, call2), List.of());
      SessionRow row = ArtifactRowMapper.toSessionRow(artifact, 0, null);

      assertThat(row.freshInputTokens()).isEqualTo(300);
      assertThat(row.cacheReadTokens()).isEqualTo(150);
      assertThat(row.cacheWriteTokens()).isEqualTo(60);
      assertThat(row.outputTokens()).isEqualTo(240);
      assertThat(row.totalTokens()).isEqualTo(750);
    }

    @Test
    @DisplayName("零调用时 token 全部为零")
    void zeroTokensWithNoCalls() {
      Map<String, Object> session =
          Map.of(
              "session_key", "claude_code:test",
              "session_id", "test",
              "ended_at", "2025-01-01T01:00:00Z");

      NormalizedSessionArtifact artifact = buildArtifact(session, List.of(), List.of());
      SessionRow row = ArtifactRowMapper.toSessionRow(artifact, 0, null);

      assertThat(row.freshInputTokens()).isZero();
      assertThat(row.cacheReadTokens()).isZero();
      assertThat(row.cacheWriteTokens()).isZero();
      assertThat(row.outputTokens()).isZero();
      assertThat(row.totalTokens()).isZero();
    }
  }

  @Nested
  @DisplayName("消息和工具计数")
  class MessageAndToolCounts {

    @Test
    @DisplayName("assistant_message_count 等于全部调用数")
    void assistantCountEqualsTotalCalls() {
      NormalizedCallUsage usage = NormalizedCallUsage.empty();
      NormalizedCall call1 = createCall(1, CallScope.MAIN, usage, List.of());
      NormalizedCall call2 = createCall(2, CallScope.SUBAGENT, usage, List.of());

      Map<String, Object> session =
          Map.of(
              "session_key", "claude_code:test",
              "session_id", "test",
              "ended_at", "2025-01-01T01:00:00Z");

      NormalizedSessionArtifact artifact = buildArtifact(session, List.of(call1, call2), List.of());
      SessionRow row = ArtifactRowMapper.toSessionRow(artifact, 0, null);

      assertThat(row.assistantMessageCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("user_message_count 只统计 MAIN scope 调用")
    void userCountOnlyMainScope() {
      NormalizedCallUsage usage = NormalizedCallUsage.empty();
      NormalizedCall mainCall = createCall(1, CallScope.MAIN, usage, List.of());
      NormalizedCall subCall = createCall(2, CallScope.SUBAGENT, usage, List.of());

      Map<String, Object> session =
          Map.of(
              "session_key", "claude_code:test",
              "session_id", "test",
              "ended_at", "2025-01-01T01:00:00Z");

      NormalizedSessionArtifact artifact =
          buildArtifact(session, List.of(mainCall, subCall), List.of());
      SessionRow row = ArtifactRowMapper.toSessionRow(artifact, 0, null);

      assertThat(row.userMessageCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("tool_call_count 等于所有调用声明的工具调用边之和")
    void toolCallCountFromResponses() {
      NormalizedCallUsage usage = NormalizedCallUsage.empty();
      NormalizedCall call1 = createCall(1, CallScope.MAIN, usage, List.of("tc-1", "tc-2"));
      NormalizedCall call2 = createCall(2, CallScope.MAIN, usage, List.of("tc-3"));

      Map<String, Object> session =
          Map.of(
              "session_key", "claude_code:test",
              "session_id", "test",
              "ended_at", "2025-01-01T01:00:00Z");

      NormalizedSessionArtifact artifact = buildArtifact(session, List.of(call1, call2), List.of());
      SessionRow row = ArtifactRowMapper.toSessionRow(artifact, 0, null);

      assertThat(row.toolCallCount()).isEqualTo(3);
    }

    @Test
    @DisplayName("failed_tool_count 统计有 status 的工具执行")
    void failedToolCountFromExecutions() {
      NormalizedToolExecution success = createToolExecution("tc-1", 100, Optional.empty());
      NormalizedToolExecution failed =
          createToolExecution("tc-2", 200, Optional.of("error: timeout"));

      Map<String, Object> session =
          Map.of(
              "session_key", "claude_code:test",
              "session_id", "test",
              "ended_at", "2025-01-01T01:00:00Z");

      NormalizedSessionArtifact artifact =
          buildArtifact(session, List.of(), List.of(success, failed));
      SessionRow row = ArtifactRowMapper.toSessionRow(artifact, 0, null);

      assertThat(row.failedToolCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("assistantMessageCount 优先从 session map 读取")
    void assistantCountFromSessionMap() {
      NormalizedCallUsage usage = NormalizedCallUsage.empty();
      NormalizedCall call1 = createCall(1, CallScope.MAIN, usage, List.of());
      NormalizedCall call2 = createCall(2, CallScope.MAIN, usage, List.of());

      Map<String, Object> session = new java.util.HashMap<>();
      session.put("session_key", "claude_code:test");
      session.put("session_id", "test");
      session.put("ended_at", "2025-01-01T01:00:00Z");
      session.put("assistantMessageCount", 5L);

      NormalizedSessionArtifact artifact = buildArtifact(session, List.of(call1, call2), List.of());
      SessionRow row = ArtifactRowMapper.toSessionRow(artifact, 0, null);

      // session map 提供 5，优先于 calls.size() = 2
      assertThat(row.assistantMessageCount()).isEqualTo(5);
    }

    @Test
    @DisplayName("toolCallCount 优先从 session map 读取")
    void toolCallCountFromSessionMap() {
      NormalizedCallUsage usage = NormalizedCallUsage.empty();
      NormalizedCall call = createCall(1, CallScope.MAIN, usage, List.of("tc-1", "tc-2"));

      Map<String, Object> session = new java.util.HashMap<>();
      session.put("session_key", "claude_code:test");
      session.put("session_id", "test");
      session.put("ended_at", "2025-01-01T01:00:00Z");
      session.put("toolCallCount", 10L);

      NormalizedSessionArtifact artifact = buildArtifact(session, List.of(call), List.of());
      SessionRow row = ArtifactRowMapper.toSessionRow(artifact, 0, null);

      // session map 提供 10，优先于 calls 聚合的 2
      assertThat(row.toolCallCount()).isEqualTo(10);
    }

    @Test
    @DisplayName("totalTokens 优先从 session map 读取")
    void totalTokensFromSessionMap() {
      NormalizedCallUsage usage = new NormalizedCallUsage(100, 50, 20, 80, 250);
      NormalizedCall call = createCall(1, CallScope.MAIN, usage, List.of());

      Map<String, Object> session = new java.util.HashMap<>();
      session.put("session_key", "claude_code:test");
      session.put("session_id", "test");
      session.put("ended_at", "2025-01-01T01:00:00Z");
      session.put("totalTokens", 999L);

      NormalizedSessionArtifact artifact = buildArtifact(session, List.of(call), List.of());
      SessionRow row = ArtifactRowMapper.toSessionRow(artifact, 0, null);

      // session map 提供 999，优先于 calls 聚合的 250
      assertThat(row.totalTokens()).isEqualTo(999);
    }
  }

  @Nested
  @DisplayName("时长聚合")
  class DurationAggregation {

    @Test
    @DisplayName("tool_execution_seconds 从毫秒转换为秒")
    void toolExecutionSecondsFromMilliseconds() {
      NormalizedToolExecution exec1 = createToolExecution("tc-1", 1500, Optional.empty());
      NormalizedToolExecution exec2 = createToolExecution("tc-2", 2500, Optional.empty());

      Map<String, Object> session =
          Map.of(
              "session_key", "claude_code:test",
              "session_id", "test",
              "ended_at", "2025-01-01T01:00:00Z");

      NormalizedSessionArtifact artifact = buildArtifact(session, List.of(), List.of(exec1, exec2));
      SessionRow row = ArtifactRowMapper.toSessionRow(artifact, 0, null);

      assertThat(row.toolExecutionSeconds()).isEqualTo(4.0);
      assertThat(row.modelExecutionSeconds()).isEqualTo(0.0);
    }

    @Test
    @DisplayName("duration_seconds 从 session map 直接取值")
    void durationFromSessionMap() {
      Map<String, Object> session =
          Map.of(
              "session_key", "claude_code:test",
              "session_id", "test",
              "ended_at", "2025-01-01T01:00:00Z",
              "duration_seconds", 120.5);

      NormalizedSessionArtifact artifact = buildArtifact(session, List.of(), List.of());
      SessionRow row = ArtifactRowMapper.toSessionRow(artifact, 0, null);

      assertThat(row.durationSeconds()).isEqualTo(120.5);
    }
  }

  @Nested
  @DisplayName("model 回退")
  class ModelFallback {

    @Test
    @DisplayName("session map 未提供 model 时从第一个 call 取")
    void modelFallsBackToFirstCall() {
      NormalizedCallUsage usage = NormalizedCallUsage.empty();
      NormalizedCall call =
          new NormalizedCall(
              "call-1",
              1,
              "C1",
              CallScope.MAIN,
              Optional.empty(),
              Optional.empty(),
              Optional.empty(),
              "claude-3-opus",
              Optional.of("2025-01-01T00:00:00Z"),
              usage,
              NormalizedCallRequest.empty(),
              NormalizedCallResponse.empty(),
              List.of(),
              List.of(),
              Map.of(),
              Map.of());

      Map<String, Object> session =
          Map.of(
              "session_key", "claude_code:test",
              "session_id", "test",
              "ended_at", "2025-01-01T01:00:00Z");

      NormalizedSessionArtifact artifact = buildArtifact(session, List.of(call), List.of());
      SessionRow row = ArtifactRowMapper.toSessionRow(artifact, 0, null);

      assertThat(row.model()).isEqualTo("claude-3-opus");
    }

    @Test
    @DisplayName("session map 提供 model 时优先使用")
    void sessionMapModelTakesPrecedence() {
      NormalizedCallUsage usage = NormalizedCallUsage.empty();
      NormalizedCall call = createCall(1, CallScope.MAIN, usage, List.of());

      Map<String, Object> session =
          Map.of(
              "session_key", "claude_code:test",
              "session_id", "test",
              "ended_at", "2025-01-01T01:00:00Z",
              "model", "claude-3-sonnet");

      NormalizedSessionArtifact artifact = buildArtifact(session, List.of(call), List.of());
      SessionRow row = ArtifactRowMapper.toSessionRow(artifact, 0, null);

      assertThat(row.model()).isEqualTo("claude-3-sonnet");
    }
  }

  @Nested
  @DisplayName("子 agent 实例计数")
  class SubagentCounting {

    @Test
    void codexCountsObservedChildIdsNotParentCallsOrDiscoveryMetadata() throws Exception {
      var main = createCall(1, CallScope.MAIN, NormalizedCallUsage.empty(), List.of());
      var calls =
          List.of(
              main,
              childCall(2, main.callId(), "synthetic-a"),
              childCall(3, main.callId(), "synthetic-b"),
              childCall(4, main.callId(), ""));
      var tools =
          List.of(
              observedTool("same-child", calls.get(1).callId(), CallScope.SUBAGENT, "synthetic-a"),
              observedTool("tool-only", main.callId(), CallScope.SUBAGENT, "synthetic-c"),
              observedTool("main-tool", main.callId(), CallScope.MAIN, "synthetic-d"));
      Map<String, Object> session =
          new HashMap<>(Map.of("session_key", "codex:synthetic", "session_id", "synthetic"));
      for (boolean withDiscoveryCount : List.of(false, true)) {
        if (withDiscoveryCount) session.put("subagentInstanceCount", 9L);
        var artifact =
            new NormalizedSessionArtifact(
                NormalizedConstants.SCHEMA_VERSION,
                NormalizedAgent.CODEX,
                List.of(),
                session,
                calls,
                tools,
                List.of(),
                Map.of(),
                Map.of());
        assertThat(ArtifactRowMapper.toSessionRow(artifact, 0, null).subagentInstanceCount())
            .isEqualTo(3);
        assertThat(
                ArtifactRowMapper.toContentSessionRow(
                        NormalizedSessionContent.fromArtifact(artifact), 0, null)
                    .subagentInstanceCount())
            .isEqualTo(3);
      }
    }

    private static NormalizedCall childCall(int index, String parentCallId, String subagentId) {
      var call = createCall(index, CallScope.SUBAGENT, NormalizedCallUsage.empty(), List.of());
      return new NormalizedCall(
          call.callId(),
          index,
          call.callKey(),
          call.scope(),
          Optional.of(parentCallId),
          Optional.empty(),
          Optional.empty(),
          call.model(),
          call.timestamp(),
          call.usage(),
          call.request(),
          call.response(),
          List.of(),
          List.of(),
          Map.of(),
          Map.of(),
          Optional.of(subagentId),
          Optional.empty());
    }

    private static NormalizedToolExecution observedTool(
        String callId, String owner, CallScope scope, String subagentId) {
      return new NormalizedToolExecution(
          callId,
          "synthetic-tool",
          scope,
          owner,
          Optional.empty(),
          Optional.empty(),
          Optional.empty(),
          0,
          List.of(),
          Optional.of(subagentId));
    }

    @Test
    @DisplayName("subagent_instance_count 统计唯一子 agent 实例数")
    void subagentInstanceCountUnique() {
      NormalizedCallUsage usage = NormalizedCallUsage.empty();
      NormalizedCall subCall1 =
          new NormalizedCall(
              "call-2",
              2,
              "C2",
              CallScope.SUBAGENT,
              Optional.of("parent-1"),
              Optional.empty(),
              Optional.empty(),
              "claude-3",
              Optional.empty(),
              usage,
              NormalizedCallRequest.empty(),
              NormalizedCallResponse.empty(),
              List.of(),
              List.of(),
              Map.of(),
              Map.of());

      NormalizedCall subCall2 =
          new NormalizedCall(
              "call-3",
              3,
              "C3",
              CallScope.SUBAGENT,
              Optional.of("parent-1"),
              Optional.empty(),
              Optional.empty(),
              "claude-3",
              Optional.empty(),
              usage,
              NormalizedCallRequest.empty(),
              NormalizedCallResponse.empty(),
              List.of(),
              List.of(),
              Map.of(),
              Map.of());

      NormalizedCall subCall3 =
          new NormalizedCall(
              "call-4",
              4,
              "C4",
              CallScope.SUBAGENT,
              Optional.of("parent-2"),
              Optional.empty(),
              Optional.empty(),
              "claude-3",
              Optional.empty(),
              usage,
              NormalizedCallRequest.empty(),
              NormalizedCallResponse.empty(),
              List.of(),
              List.of(),
              Map.of(),
              Map.of());

      Map<String, Object> session =
          Map.of(
              "session_key", "claude_code:test",
              "session_id", "test",
              "ended_at", "2025-01-01T01:00:00Z");

      NormalizedSessionArtifact artifact =
          buildArtifact(session, List.of(subCall1, subCall2, subCall3), List.of());
      SessionRow row = ArtifactRowMapper.toSessionRow(artifact, 0, null);

      assertThat(row.subagentInstanceCount()).isEqualTo(2);
    }

    @Test
    void claudeMetadataStillProvidesSubagentCount() throws Exception {
      var artifact =
          buildArtifact(
              Map.of(
                  "session_key", "claude_code:synthetic",
                  "session_id", "synthetic",
                  "subagentInstanceCount", 5L),
              List.of(),
              List.of());
      assertThat(ArtifactRowMapper.toSessionRow(artifact, 0, null).subagentInstanceCount())
          .isEqualTo(5);
      assertThat(
              ArtifactRowMapper.toContentSessionRow(
                      NormalizedSessionContent.fromArtifact(artifact), 0, null)
                  .subagentInstanceCount())
          .isEqualTo(5);
    }
  }

  @Nested
  @DisplayName("SessionArtifactRow 映射")
  class ArtifactRowMapping {

    @Test
    @DisplayName("toArtifactRow 正确映射全部字段")
    void artifactRowMapping() {
      SessionArtifactRow row =
          ArtifactRowMapper.toArtifactRow(
              "claude_code:test",
              "/artifacts/test.json",
              "session-detail.normalized.v3",
              "/source/test.jsonl",
              1700000000.0,
              5000,
              1700001000.0);

      assertThat(row.sessionKey()).isEqualTo("claude_code:test");
      assertThat(row.artifactType()).isEqualTo(ArtifactRowMapper.ARTIFACT_TYPE_NORMALIZED);
      assertThat(row.path()).isEqualTo("/artifacts/test.json");
      assertThat(row.schemaVersion()).isEqualTo("session-detail.normalized.v3");
      assertThat(row.sourcePath()).isEqualTo("/source/test.jsonl");
      assertThat(row.sourceMtime()).isEqualTo(1700000000.0);
      assertThat(row.sizeBytes()).isEqualTo(5000);
      assertThat(row.createdAt()).isEqualTo(1700001000.0);
      assertThat(row.updatedAt()).isEqualTo(1700001000.0);
    }
  }

  @Nested
  @DisplayName("indexed_at 时间戳")
  class IndexedAt {

    @Test
    @DisplayName("indexed_at 使用当前时间，为正值")
    void indexedAtUsesCurrentTime() {
      Map<String, Object> session =
          Map.of(
              "session_key", "claude_code:test",
              "session_id", "test",
              "ended_at", "2025-01-01T01:00:00Z");

      NormalizedSessionArtifact artifact = buildArtifact(session, List.of(), List.of());
      SessionRow row = ArtifactRowMapper.toSessionRow(artifact, 0, null);

      assertThat(row.indexedAt()).isGreaterThan(0);
    }
  }
}
