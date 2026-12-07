package com.feipi.session.browser.web.api;

import com.feipi.session.browser.domain.normalized.NormalizedToolExecution;
import com.feipi.session.browser.domain.source.SourceToolObservation;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 供统计、筛选、定位和结果证据共用的执行状态口径。
 *
 * @param kind 信号类型，区分工具与子命令口径
 * @param exitCode 已观察到的非零退出码，未提供时为空
 * @param executorStatus 能说明异常的执行器状态，未提供时为空
 */
record ToolFailureEvidence(String kind, Integer exitCode, String executorStatus) {
  private static final Set<String> NON_FAILURE =
      Set.of("ok", "success", "completed", "running", "pending", "queued");
  private static final Set<String> EXECUTOR_FAILURE = Set.of("failed", "error", "cancelled");
  private static final Pattern CODEX_INNER_SOURCE =
      Pattern.compile("codex:item_completed#event\\[[0-9]+\\]");

  static ToolFailureEvidence outer(
      String resultStatus, Integer fallbackExit, SourceToolObservation observation) {
    if (observation != null && !observation.measuresTool()) observation = null;
    var explicit = observedFailure(observation, fallbackExit, "nonzero_exit", "executor_status");
    if (explicit != null) return explicit;
    return resultStatus != null
            && !resultStatus.isBlank()
            && !NON_FAILURE.contains(resultStatus.toLowerCase(Locale.ROOT))
        ? new ToolFailureEvidence("result_signal", null, null)
        : null;
  }

  static ToolFailureEvidence inner(SourceToolObservation observation) {
    return knownInner(observation)
        ? observedFailure(observation, null, "inner_command_exit", "inner_command_status")
        : null;
  }

  static boolean hasInnerIssue(NormalizedToolExecution tool) {
    return inner(tool.observation().orElse(null)) != null;
  }

  static ApiResponses.InnerCommandEvidence innerCommand(SourceToolObservation observation) {
    if (!knownInner(observation)) return null;
    return new ApiResponses.InnerCommandEvidence(
        observation.durationNanos(),
        observation.exitCode(),
        observation.status(),
        observation.source());
  }

  private static boolean knownInner(SourceToolObservation observation) {
    return observation != null
        && SourceToolObservation.INNER_COMMAND.equals(observation.kind())
        && CODEX_INNER_SOURCE.matcher(observation.source()).matches()
        && !"conflicting_observations".equals(observation.issue());
  }

  private static ToolFailureEvidence observedFailure(
      SourceToolObservation observation, Integer fallbackExit, String exitKind, String statusKind) {
    Integer exit =
        observation != null && observation.exitCode() != null
            ? observation.exitCode()
            : fallbackExit;
    if (exit != null && exit != 0) return new ToolFailureEvidence(exitKind, exit, null);
    String status = observation == null ? null : observation.status();
    if (status != null && EXECUTOR_FAILURE.contains(status))
      return new ToolFailureEvidence(statusKind, null, status);
    return null;
  }
}
