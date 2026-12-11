package com.feipi.session.browser.domain.source;

import java.util.Objects;

/**
 * 附属于同一物理事件的阅读证据，不增加源事件、消息或调用计数。
 *
 * @param kind 来源定义的证据类别
 * @param text 原始证据文本，不得输出到日志
 */
public record SourceReadingEvidence(String kind, String text) {
  /** 来源证明原生目录中有广告未进入有界投影；不代表工具执行。 */
  public static final String MCP_CATALOG_LIMITED = "mcp_catalog_limited";

  /** Codex 原生工具输出项 ID，仅用于校验逐位置来源。 */
  public static final String ANALYSIS_NATIVE_RESULT = "analysis_native_result";

  /** 冻结采集元数据仅用于分析，不是调用正文。 */
  public static final String ANALYSIS_RESOURCE_INTERVAL = "analysis_resource_interval";

  /** 内部调用帧的原生逻辑流身份。 */
  public static final String ANALYSIS_CALL_STREAM = "analysis_call_stream";

  /** 原生调用帧所在事件，只在同一来源流内用于核验先后。 */
  public static final String ANALYSIS_CALL_EVENT = "analysis_call_event";

  /** 原生工具结果所在逻辑流身份。 */
  public static final String ANALYSIS_RESULT_STREAM = "analysis_result_stream";

  /** 同一出站捕获的逐位置来源锚点，不从正文或工具 ID 推断。 */
  public static final String ANALYSIS_OUTBOUND_PART = "analysis_outbound_part";

  /** 验证类型与正文，保持来源顺序由外部事件决定。 */
  public SourceReadingEvidence {
    Objects.requireNonNull(kind, "kind");
    Objects.requireNonNull(text, "text");
    if (kind.isBlank() || text.isBlank()) throw new IllegalArgumentException("阅读证据不得为空");
  }

  /** 日志仅保留类型和文本长度。 */
  @Override
  public String toString() {
    return "SourceReadingEvidence[kind=" + kind + ", length=" + text.length() + "]";
  }
}
