package com.feipi.session.browser.scan.engine;

import com.feipi.session.browser.source.spi.Candidate;
import com.feipi.session.browser.source.spi.SourceAdapter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/** 保存候选输入摘要而非最终解析值，避免 parsed 优先字段导致反复重算。 */
final class CandidateMetadataFingerprint {
  private static final List<String> FIELDS =
      List.of(
          "title",
          "model",
          "git_branch",
          "source",
          "cwd",
          "started_at",
          "ended_at",
          "codex_history_parent_id",
          "codex_history_parent_kind",
          "collaborationSourceFingerprint");

  private static final String MERGED = ";merged=";

  private CandidateMetadataFingerprint() {}

  /** 仅记录实际计入的子会话键摘要，避免把单向声明误当作既有调用。 */
  static String published(Candidate candidate, java.util.Set<String> children) {
    String version = from(candidate);
    if (children.isEmpty()) return version;
    return version
        + MERGED
        + children.stream()
            .map(CandidateMetadataFingerprint::keyDigest)
            .sorted()
            .collect(java.util.stream.Collectors.joining(","));
  }

  static String keyDigest(String key) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  static List<String> mergedKeys(String fingerprint) {
    int index = fingerprint.indexOf(MERGED);
    return index < 0
        ? List.of()
        : List.of(fingerprint.substring(index + MERGED.length()).split(","));
  }

  static boolean matches(String version, String fingerprint) {
    return fingerprint.equals(version) || fingerprint.startsWith(version + MERGED);
  }

  static String from(Candidate candidate) {
    String version = candidate.metadata().get(SourceAdapter.INPUT_VERSION);
    if (version != null) return version;
    StringBuilder fingerprint = new StringBuilder("v1;");
    for (String field : FIELDS) append(fingerprint, field, candidate.metadata().get(field));
    append(fingerprint, "project_key", candidate.projectKey());
    candidate.fingerprint().contentHash().ifPresent(hash -> append(fingerprint, "content", hash));
    return fingerprint.toString();
  }

  static boolean changed(Candidate candidate, String previous) {
    if (previous.isEmpty()) return true;
    if (candidate.metadata().containsKey(SourceAdapter.INPUT_VERSION)) {
      return !matches(from(candidate), previous);
    }
    if (candidate.fingerprint().contentHash().isEmpty()) return true;
    for (String entry : from(candidate).substring(3).split(";")) {
      if (!entry.isEmpty() && !(";" + previous).contains(";" + entry + ";")) return true;
    }
    return false;
  }

  private static void append(StringBuilder target, String key, String value) {
    if (value == null || value.isBlank()) return;
    target.append(key).append('=').append(keyDigest(value)).append(';');
  }
}
