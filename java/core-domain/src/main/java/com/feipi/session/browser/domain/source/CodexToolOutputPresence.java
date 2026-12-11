package com.feipi.session.browser.domain.source;

/** Codex 原生输出事件的缺测证据，不表示有正文或有结果边。 */
public final class CodexToolOutputPresence {
  public static final String EVENT_TYPE = "tool_result_without_output";
  public static final String METADATA_KEY = "codexToolOutputPresence";
  public static final String EXPLICIT_NULL = "explicit_null";
  public static final String OMITTED = "omitted";

  /** 禁止实例化，缺测形态由原生记录提供。 */
  private CodexToolOutputPresence() {}

  /** 只识别确证的两种原生字段形态；缺失、旧格式或冲突返回无证据。 */
  public static String knownValue(Object value) {
    if (EXPLICIT_NULL.equals(value)) return EXPLICIT_NULL;
    return OMITTED.equals(value) ? OMITTED : null;
  }
}
