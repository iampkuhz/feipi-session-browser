package com.feipi.session.browser.query.api;

import java.time.LocalDate;
import java.util.Objects;

/**
 * Sessions 调查使用的同一调用上的时间、模型和工具条件。
 *
 * @param from 起始 UTC 日期，含当天，null 表示无起点
 * @param through 最后一个 UTC 日期，含当天，null 表示无终点
 * @param callModel 实际归一化调用记录的模型，空字符串表示不限
 * @param observedToolFailure 要求同一调用声明了有明确失败信号的工具
 */
public record SessionInvestigationFilter(
    LocalDate from, LocalDate through, String callModel, boolean observedToolFailure) {
  public static final SessionInvestigationFilter NONE =
      new SessionInvestigationFilter(null, null, "", false);

  /** 约束模型输入来自已去除首尾空白的查询边界。 */
  public SessionInvestigationFilter {
    Objects.requireNonNull(callModel, "callModel 不得为 null");
    if (!callModel.equals(callModel.trim())) {
      throw new IllegalArgumentException("callModel 不得包含前导或尾随空白");
    }
  }

  /** 是否需要定位一个符合调用级条件的模型调用。 */
  public boolean selectsCall() {
    return observedToolFailure || !callModel.isEmpty() || from != null || through != null;
  }
}
