package com.feipi.session.browser.application;

import com.feipi.session.browser.application.sessiondetail.NormalizedArtifactReader;
import com.feipi.session.browser.domain.normalized.ToolOutcomeCounts;
import com.feipi.session.browser.index.api.query.AgentInspectionCandidate;
import com.feipi.session.browser.index.api.query.SessionDetailPort;
import com.feipi.session.browser.query.api.AgentFilter;
import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 从已发布的元数据汇总工具分布，从索引汇总会话失败信号，不读原文。 */
public final class DashboardInspectionUseCase {
  private static final int MAX_VISIBLE_TOOLS = 15;
  private final SessionDetailPort repository;
  private final NormalizedArtifactReader artifacts;
  private final QueryCache cache;
  private final int schemaVersion;

  DashboardInspectionUseCase(
      SessionDetailPort repository,
      NormalizedArtifactReader artifacts,
      QueryCache cache,
      int schemaVersion) {
    this.repository = repository;
    this.artifacts = artifacts;
    this.cache = cache;
    this.schemaVersion = schemaVersion;
  }

  /** 返回同一已发布代次内指定 Agent 的统计。 */
  public Inspection inspect(AgentFilter agent) {
    if (cache == null) return load(agent);
    return cache.getOrLoad(
        "dashboardInspection", agent.hashCode(), schemaVersion, () -> load(agent));
  }

  private Inspection load(AgentFilter agent) {
    var sessions = repository.agentInspectionCandidates(agent);
    var tools = new HashMap<String, ToolOutcomeCounts>();
    long observedSessions = 0;
    long artifactSessions = 0;
    long affected = 0;
    long repeated = 0;
    AgentInspectionCandidate latest = null;
    for (var session : sessions) {
      if ((session.contentMeasured() && session.toolCalls() > 0) || session.failedTools() > 0) {
        observedSessions++;
      }
      if (session.failedTools() > 0) {
        affected++;
        if (session.failedTools() > 1) repeated++;
        if (latest == null) latest = session;
      }
      var projection = toolOutcomes(session);
      if (projection.isPresent()) {
        artifactSessions++;
        projection
            .get()
            .forEach((name, counts) -> tools.merge(name, counts, ToolOutcomeCounts::plus));
      }
    }

    var rows =
        tools.entrySet().stream()
            .map(
                entry ->
                    new ToolRow(
                        entry.getKey(), entry.getValue().calls(), entry.getValue().failed()))
            .sorted(
                Comparator.comparingLong(ToolRow::calls).reversed().thenComparing(ToolRow::name))
            .limit(MAX_VISIBLE_TOOLS)
            .toList();
    long toolCalls = tools.values().stream().mapToLong(ToolOutcomeCounts::calls).sum();
    return new Inspection(
        sessions.size(),
        artifactSessions,
        tools.size(),
        toolCalls,
        rows,
        observedSessions,
        affected,
        repeated,
        latest == null ? null : latest.sessionId());
  }

  private Optional<Map<String, ToolOutcomeCounts>> toolOutcomes(AgentInspectionCandidate session) {
    if (session.artifactPath() == null) return Optional.empty();
    try {
      return artifacts.toolOutcomes(Path.of(session.artifactPath()), session.artifactSize());
    } catch (IOException | InvalidPathException e) {
      // 读取失败的会话不计入工具分布，页面单独显示制品覆盖数。
      return Optional.empty();
    }
  }

  /**
   * 一个工具名称下的已记录调用数和其中被标记为失败的数量。
   *
   * @param name 工具名称
   * @param calls 已记录的调用数
   * @param failed 其中被标记为失败的调用数
   */
  public record ToolRow(String name, long calls, long failed) {}

  /**
   * 统计结果分别携带工具制品覆盖和观察到工具调用的会话数。
   *
   * @param sessions 已索引的会话数
   * @param artifactSessions 有工具统计制品的会话数
   * @param toolNames 统计中不同工具名称或归组的数量
   * @param recordedTools 统计覆盖的已记录调用总数
   * @param tools 调用次数最多的工具和各自计数
   * @param toolSessions 有工具调用记录的会话数
   * @param affectedSessions 被标记至少一次工具失败的会话数
   * @param repeatedFailureSessions 被标记多次工具失败的会话数
   * @param latestFailureSession 最近一条有工具失败的会话；无失败时为空
   */
  public record Inspection(
      long sessions,
      long artifactSessions,
      int toolNames,
      long recordedTools,
      List<ToolRow> tools,
      long toolSessions,
      long affectedSessions,
      long repeatedFailureSessions,
      String latestFailureSession) {}
}
