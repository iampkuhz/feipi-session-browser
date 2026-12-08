package com.feipi.session.browser.application.sessiondetail;

import com.feipi.session.browser.query.api.SensitiveFieldPolicy;
import java.util.regex.Pattern;

/** 为本机阅读提供有界、默认遮盖的对话片段。 */
public final class EvidenceExcerpt {
  private static final int MAX_SOURCE_UNITS = 4096;
  private static final int MAX_CODE_POINTS = 384;
  private static final String MASKED = "[REDACTED]";
  private static final Pattern PRIVATE_CONTEXT =
      Pattern.compile(
          "(?i)</?(?:instructions|environment_context|codex_internal_context|permissions instructions"
              + "|subagent_notification|skills_instructions|skill|app-context|collaboration_mode|plugins_instructions)\\b"
              + "|^# AGENTS\\.md instructions\\b|-----BEGIN [A-Z ]*PRIVATE KEY-----");
  private static final Pattern PRIVATE_PATH =
      Pattern.compile(
          "(?:\"(?:file:/+|~?/)[^\"\\r\\n]+\"|'(?:file:/+|~?/)[^'\\r\\n]+'|(?<![\\p{L}\\p{N}/])(?:file:/+|~?/)(?!/)[^\\s\"'`<>|,;)\\]}]+)");
  private static final Pattern AUTHORIZATION =
      Pattern.compile("(?i)\\b(?:bearer|authorization\\h*[:=]\\h*basic)\\h+[^\\s,;\"'<>]+");
  private static final Pattern KEY =
      Pattern.compile("\\b(?:sk-|gh[pousr]_|github_pat_|AKIA|ASIA)[A-Za-z0-9_-]{16,}\\b");

  private EvidenceExcerpt() {}

  /**
   * 从单个已确认角色的文本取得可显示片段。无法安全收窄的片段留在原始来源。
   *
   * @param text 单个原始内容项
   * @param user 是否为可能包含运行时注入的用户文本
   * @return 遮盖并限长的正文，省略时为空字符串
   */
  public static String conversation(String text, boolean user) {
    if (text.length() > MAX_SOURCE_UNITS || text.isBlank()) return "";
    var reading = new PayloadCallContentExtractor.ReadingText(user);
    reading.add(text);
    String visible = reading.text().strip();
    if (PRIVATE_CONTEXT.matcher(visible).find()) return "";
    visible = AUTHORIZATION.matcher(visible).replaceAll(MASKED);
    visible = KEY.matcher(visible).replaceAll(MASKED);
    visible = PRIVATE_PATH.matcher(visible).replaceAll(MASKED);
    visible = SensitiveFieldPolicy.DEFAULT.applyMasking(visible);
    if (visible.codePointCount(0, visible.length()) <= MAX_CODE_POINTS) return visible;
    return visible.substring(0, visible.offsetByCodePoints(0, MAX_CODE_POINTS - 1)) + "…";
  }
}
