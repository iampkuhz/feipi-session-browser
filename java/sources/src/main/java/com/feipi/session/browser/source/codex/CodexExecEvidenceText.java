package com.feipi.session.browser.source.codex;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import java.util.regex.Pattern;

/** 只比较有界的命令与结果原文，不执行或推断 JavaScript。 */
final class CodexExecEvidenceText {
  private static final int MAX_RESULT_CHARS = 2 * CodexInnerCommand.MAX_RETAINED_BYTES;
  private static final int HEADER_CHARS = 512;
  private static final int TRUNCATED_EDGE_CHARS = 256;
  private static final Pattern TIME_LINE =
      Pattern.compile("(?m)^Wall time:?\\h+[0-9]+(?:\\.[0-9]+)?\\h+seconds\\b");
  private static final Pattern TOKEN_COUNT =
      Pattern.compile("(?i)\\boriginal token count:\\h*[0-9]+\\b");
  private static final ObjectReader RESULT_READER =
      new ObjectMapper()
          .reader()
          .with(
              DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
              DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);

  private CodexExecEvidenceText() {}

  static boolean containsCommand(String input, String command) {
    if (input.contains(command)) return true;
    for (char quote : new char[] {'\'', '"', '`'}) {
      if (input.contains(quote + escapeLiteral(command, quote, false) + quote)) return true;
    }
    return input.contains('`' + escapeLiteral(command, '`', true) + '`');
  }

  private static String escapeLiteral(String command, char quote, boolean multiline) {
    var escaped = new StringBuilder(command.length());
    for (int i = 0; i < command.length(); i++) {
      char ch = command.charAt(i);
      if (ch == quote || ch == '\\' || (quote == '`' && startsInterpolation(command, i))) {
        escaped.append('\\').append(ch);
      } else {
        switch (ch) {
          case '\n' -> escaped.append(multiline ? "\n" : "\\n");
          case '\r' -> escaped.append("\\r");
          case '\t' -> escaped.append("\\t");
          case '\b' -> escaped.append("\\b");
          case '\f' -> escaped.append("\\f");
          default -> escaped.append(ch);
        }
      }
    }
    return escaped.toString();
  }

  private static boolean startsInterpolation(String source, int index) {
    return index + 1 < source.length()
        && source.charAt(index) == '$'
        && source.charAt(index + 1) == '{';
  }

  static boolean corroboratesOutput(JsonNode output, String rawOutput, JsonNode exitCode) {
    String source = normalizeLines(rawOutput);
    if (!output.isArray()) return singleOutputMatches(output.asText(""), source, exitCode);
    var joined = new StringBuilder();
    JsonNode envelope = null;
    for (var part : output) {
      String text = part.path("text").asText("");
      if (text.isEmpty()) continue;
      if (text.length() > MAX_RESULT_CHARS - joined.length()) return false;
      var structured = resultEnvelope(text);
      if (structured != null) {
        if (envelope != null) return false;
        envelope = structured;
      }
      if (!joined.isEmpty()) joined.append('\n');
      joined.append(text);
    }
    return envelope != null
        ? envelopeMatches(envelope, source, exitCode)
        : matches(normalizeLines(joined.toString()), source);
  }

  private static boolean singleOutputMatches(String text, String source, JsonNode exitCode) {
    if (text.length() > MAX_RESULT_CHARS) return false;
    var envelope = resultEnvelope(text);
    return envelope != null
        ? envelopeMatches(envelope, source, exitCode)
        : matches(normalizeLines(text), source);
  }

  private static JsonNode resultEnvelope(String text) {
    if (!text.stripLeading().startsWith("{")) return null;
    try {
      var value = RESULT_READER.readTree(text);
      if (value.isObject()
          && value.path("chunk_id").isTextual()
          && !value.path("chunk_id").asText().isBlank()
          && value.path("original_token_count").isIntegralNumber()
          && value.path("output").isTextual()
          && value.path("exit_code").isIntegralNumber()) return value;
    } catch (JsonProcessingException invalid) {
      // 普通命令输出也可能以花括号开头。
    }
    return null;
  }

  private static boolean envelopeMatches(JsonNode envelope, String source, JsonNode exitCode) {
    var wrappedExit = envelope.path("exit_code");
    return exitCode.isIntegralNumber()
        && exitCode.canConvertToInt()
        && wrappedExit.canConvertToInt()
        && exitCode.intValue() == wrappedExit.intValue()
        && normalizeLines(envelope.path("output").asText()).contains(source);
  }

  private static String normalizeLines(String value) {
    return value.replace("\r\n", "\n");
  }

  private static boolean matches(String rendered, String source) {
    if (rendered.contains(source)) return true;
    String header = rendered.substring(0, Math.min(HEADER_CHARS, rendered.length()));
    return TIME_LINE.matcher(header).find()
        && header.contains("Output:")
        && header.contains("truncated")
        && TOKEN_COUNT.matcher(header).find()
        && retainedEdgesMatch(rendered, source);
  }

  private static boolean retainedEdgesMatch(String rendered, String source) {
    if (source.length() < 2 * TRUNCATED_EDGE_CHARS) return false;
    int head = rendered.indexOf(source.substring(0, TRUNCATED_EDGE_CHARS));
    int tail = rendered.lastIndexOf(source.substring(source.length() - TRUNCATED_EDGE_CHARS));
    return head >= 0 && tail >= head + TRUNCATED_EDGE_CHARS;
  }
}
