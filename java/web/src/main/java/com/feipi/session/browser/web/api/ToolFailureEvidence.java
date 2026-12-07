package com.feipi.session.browser.web.api;

import com.feipi.session.browser.domain.normalized.NormalizedToolExecution;
import com.feipi.session.browser.domain.normalized.ToolExecutionFailure;
import com.feipi.session.browser.domain.source.SourceToolObservation;
import java.util.regex.Pattern;

/**
 * 供统计、筛选、定位和结果证据共用的执行状态口径。
 *
 * @param kind 信号类型，区分工具与子命令口径
 * @param exitCode 已观察到的非零退出码，未提供时为空
 * @param executorStatus 能说明异常的执行器状态，未提供时为空
 */
record ToolFailureEvidence(String kind, Integer exitCode, String executorStatus) {
  private static final Pattern CODEX_INNER_SOURCE =
      Pattern.compile("codex:item_completed#event\\[[0-9]+\\]");

  static ToolFailureEvidence outer(
      String resultStatus, Integer fallbackExit, SourceToolObservation observation) {
    var failure = ToolExecutionFailure.outer(resultStatus, fallbackExit, observation);
    return failure == null
        ? null
        : new ToolFailureEvidence(failure.kind(), failure.exitCode(), failure.executorStatus());
  }

  static ToolFailureEvidence inner(SourceToolObservation observation) {
    if (!knownInner(observation)) return null;
    var failure = ToolExecutionFailure.observed(observation, null);
    return failure == null
        ? null
        : new ToolFailureEvidence(
            failure.exitCode() != null ? "inner_command_exit" : "inner_command_status",
            failure.exitCode(),
            failure.executorStatus());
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
}
