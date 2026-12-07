package com.feipi.session.browser.index.api.query;

/**
 * Sessions 查询在已发布索引中匹配的精确调查入口。
 *
 * @param callId 规范化调用身份
 * @param toolCallId 规范化工具执行身份，无失败定位时为空字符串
 */
public record SessionInvestigationTarget(String callId, String toolCallId) {}
