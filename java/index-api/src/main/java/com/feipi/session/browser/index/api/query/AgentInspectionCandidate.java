package com.feipi.session.browser.index.api.query;

/**
 * 一个已发布会话的索引计数及其归一化制品引用。
 *
 * @param sessionId 会话标识
 * @param toolCalls 索引记录的调用数
 * @param failedTools 索引记录的工具失败数
 * @param contentMeasured 内容计数是否有观测证据
 * @param artifactPath 归一化制品路径；没有制品时为空
 * @param artifactSize 制品字节数；没有制品时为零
 */
public record AgentInspectionCandidate(
    String sessionId,
    long toolCalls,
    long failedTools,
    boolean contentMeasured,
    String artifactPath,
    long artifactSize) {}
