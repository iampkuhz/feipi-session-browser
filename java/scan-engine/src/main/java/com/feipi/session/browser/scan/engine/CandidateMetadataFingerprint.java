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

  private CandidateMetadataFingerprint() {}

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
      return !from(candidate).equals(previous);
    }
    if (candidate.fingerprint().contentHash().isEmpty()) return true;
    for (String entry : from(candidate).substring(3).split(";")) {
      if (!entry.isEmpty() && !(";" + previous).contains(";" + entry + ";")) return true;
    }
    return false;
  }

  private static void append(StringBuilder target, String key, String value) {
    if (value == null || value.isBlank()) return;
    try {
      byte[] hash =
          MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
      target.append(key).append('=').append(HexFormat.of().formatHex(hash)).append(';');
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }
}
