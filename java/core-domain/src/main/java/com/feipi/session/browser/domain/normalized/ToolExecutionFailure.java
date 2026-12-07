package com.feipi.session.browser.domain.normalized;

import com.feipi.session.browser.domain.source.SourceToolObservation;
import java.util.Locale;
import java.util.Set;

/**
 * 工具执行失败的已观察证据。
 *
 * @param kind 失败信号类型
 * @param exitCode 已观察到的非零退出码
 * @param executorStatus 已观察到的执行器失败状态
 */
public record ToolExecutionFailure(String kind, Integer exitCode, String executorStatus) {
  private static final Set<String> NON_FAILURE =
      Set.of("ok", "success", "completed", "running", "pending", "queued");
  private static final Set<String> EXECUTOR_FAILURE = Set.of("failed", "error", "cancelled");

  /** 使用外层执行器观测、退出码和结果信号判断失败，证据不足时返回空值。 */
  public static ToolExecutionFailure outer(
      String resultStatus, Integer fallbackExit, SourceToolObservation observation) {
    if (observation != null && !observation.measuresTool()) observation = null;
    var explicit = observed(observation, fallbackExit);
    if (explicit != null) return explicit;
    return resultStatus != null
            && !resultStatus.isBlank()
            && !NON_FAILURE.contains(resultStatus.toLowerCase(Locale.ROOT))
        ? new ToolExecutionFailure("result_signal", null, null)
        : null;
  }

  /** 判断调用方已确认口径的执行器观测，证据不足时返回空值。 */
  public static ToolExecutionFailure observed(
      SourceToolObservation observation, Integer fallbackExit) {
    Integer exit =
        observation != null && observation.exitCode() != null
            ? observation.exitCode()
            : fallbackExit;
    if (exit != null && exit != 0) return new ToolExecutionFailure("nonzero_exit", exit, null);
    String status = observation == null ? null : observation.status();
    if (status != null && EXECUTOR_FAILURE.contains(status))
      return new ToolExecutionFailure("executor_status", null, status);
    return null;
  }
}
