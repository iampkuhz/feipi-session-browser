package com.feipi.session.browser.index.store.sqlite.repository;

import com.feipi.session.browser.domain.enums.CallScope;
import com.feipi.session.browser.domain.normalized.NormalizedCall;
import com.feipi.session.browser.domain.normalized.NormalizedSessionContent;
import com.feipi.session.browser.domain.normalized.NormalizedToolExecution;
import com.feipi.session.browser.domain.normalized.ToolExecutionFailure;
import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 调用调查只保留定位、筛选所需字段和首个外层失败。 */
final class SessionCallProjection {
  private static final String INSERT =
      "INSERT INTO session_calls(session_key, call_id, call_index, model, call_day, failed_tool_id)"
          + " VALUES (?, ?, ?, ?, ?, ?)";

  private final List<CallFacts> calls = new ArrayList<>();
  private final Map<CallOwner, String> firstFailures = new HashMap<>();

  void observeTool(NormalizedToolExecution tool) {
    String subagentId = tool.subagentId().orElse("");
    if ("unknown".equals(tool.declaredByCallId())
        || (tool.scope() == CallScope.MAIN ? !subagentId.isEmpty() : subagentId.isBlank())) {
      return;
    }
    if (ToolExecutionFailure.outer(
            tool.status().orElse(null),
            tool.exitCode().orElse(null),
            tool.observation().orElse(null))
        != null) {
      var owner = new CallOwner(tool.declaredByCallId(), tool.scope(), subagentId);
      firstFailures.putIfAbsent(owner, tool.toolCallId());
    }
  }

  void capture(List<NormalizedCall> normalizedCalls) {
    for (var call : normalizedCalls) calls.add(facts(call));
  }

  void insert(Connection connection, String sessionKey) throws SQLException {
    if (calls.isEmpty()) return;
    try (var statement = connection.prepareStatement(INSERT)) {
      for (var call : calls) call.insert(statement, sessionKey);
    }
  }

  void stream(Connection connection, String sessionKey, NormalizedSessionContent content)
      throws IOException, SQLException {
    try (var statement = connection.prepareStatement(INSERT);
        var cursor = content.openCursor()) {
      while (cursor.hasNext()) {
        for (var call : cursor.next().calls()) {
          facts(call).insert(statement, sessionKey);
        }
      }
    }
  }

  private CallFacts facts(NormalizedCall call) {
    var owner = new CallOwner(call.callId(), call.scope(), call.subagentId().orElse(""));
    return new CallFacts(
        call.callId(),
        call.callIndex(),
        call.model(),
        call.timestamp().map(SessionCallProjection::utcDay).orElse(null),
        firstFailures.get(owner));
  }

  private static String utcDay(String timestamp) {
    try {
      return Instant.parse(timestamp).atOffset(ZoneOffset.UTC).toLocalDate().toString();
    } catch (DateTimeException e) {
      return null;
    }
  }

  /**
   * 声明调用的身份由稳定调用标识和会话内 actor 共同限定。
   *
   * @param id 规范化调用标识
   * @param scope 调用作用域
   * @param subagentId 子 Agent 身份，主作用域为空
   */
  private record CallOwner(String id, CallScope scope, String subagentId) {}

  /**
   * 可在源游标释放之后写入的标量行。
   *
   * @param id 规范化调用标识
   * @param index 会话内调用顺序
   * @param model 调用记录的模型名
   * @param day 调用的 UTC 日期，缺测时为空
   * @param failedToolId 首个已观察外层失败的工具标识，缺测时为空
   */
  private record CallFacts(String id, int index, String model, String day, String failedToolId) {
    void insert(PreparedStatement statement, String sessionKey) throws SQLException {
      statement.setString(1, sessionKey);
      statement.setString(2, id);
      statement.setInt(3, index);
      statement.setString(4, model);
      statement.setString(5, day);
      statement.setString(6, failedToolId);
      statement.executeUpdate();
    }
  }
}
