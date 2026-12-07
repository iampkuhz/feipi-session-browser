package com.feipi.session.browser.domain.normalized;

/**
 * 已记录的工具调用数及其中被标记为失败的调用数。
 *
 * @param calls 已记录的工具调用数
 * @param failed 其中被标记为失败的调用数
 */
public record ToolOutcomeCounts(long calls, long failed) {
  /** 失败数必须落在零和调用数之间。 */
  public ToolOutcomeCounts {
    if (calls < 0 || failed < 0 || failed > calls) {
      throw new IllegalArgumentException("invalid tool outcome counts");
    }
  }

  /** 合并互不重叠的工具调用集合。 */
  public ToolOutcomeCounts plus(ToolOutcomeCounts other) {
    return new ToolOutcomeCounts(
        Math.addExact(calls, other.calls), Math.addExact(failed, other.failed));
  }
}
