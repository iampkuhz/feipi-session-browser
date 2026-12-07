package com.feipi.session.browser.web.api;

import com.feipi.session.browser.application.DashboardInspectionUseCase;
import com.feipi.session.browser.query.api.AgentFilter;
import io.javalin.http.BadRequestResponse;
import io.javalin.http.Context;
import java.util.List;
import java.util.Set;

/** 单 Agent 的 Dashboard 工具分布和失败信号资源。 */
public final class DashboardInspectionApiHandler {
  private final DashboardInspectionUseCase inspection;

  /** 装配与页面读取同一索引代次的用例。 */
  public DashboardInspectionApiHandler(DashboardInspectionUseCase inspection) {
    this.inspection = inspection;
  }

  /** 返回指定 Agent 的可见统计和最近一条有失败记录的会话链接。 */
  public void handle(Context ctx) {
    String agent = ApiQueryParams.canonicalAgent(ctx.pathParam("agent"));
    if (!Set.of("codex", "claude_code", "qoder").contains(agent)) {
      throw new BadRequestResponse("Unknown agent scope");
    }
    var result = inspection.inspect(AgentFilter.of(agent));
    String latestFailureUrl =
        result.latestFailureSession() == null
            ? null
            : "/sessions/"
                + ApiQueryParams.url(agent)
                + "/"
                + ApiQueryParams.url(result.latestFailureSession())
                + "?trace_status=failed";
    ctx.json(
        new Response(
            ApiResponses.SCHEMA_VERSION,
            result.sessions(),
            result.artifactSessions(),
            result.toolNames(),
            result.recordedTools(),
            result.tools(),
            result.toolSessions(),
            result.affectedSessions(),
            result.repeatedFailureSessions(),
            latestFailureUrl));
  }

  /**
   * 前端所需的计数、覆盖情况及安全下钻链接。
   *
   * @param schemaVersion 响应版本
   * @param sessions 已索引的会话数
   * @param artifactSessions 有工具统计制品的会话数
   * @param toolNames 统计中不同工具名称或归组的数量
   * @param recordedTools 统计覆盖的已记录调用总数
   * @param tools 调用次数最多的工具和各自计数
   * @param toolSessions 有工具调用记录的会话数
   * @param affectedSessions 被标记至少一次工具失败的会话数
   * @param repeatedFailureSessions 被标记多次工具失败的会话数
   * @param latestFailureUrl 最近一条有工具失败的会话入口；无失败时为空
   */
  private record Response(
      String schemaVersion,
      long sessions,
      long artifactSessions,
      int toolNames,
      long recordedTools,
      List<DashboardInspectionUseCase.ToolRow> tools,
      long toolSessions,
      long affectedSessions,
      long repeatedFailureSessions,
      String latestFailureUrl) {}
}
