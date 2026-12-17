package com.feipi.session.browser.scan.engine;

import com.feipi.session.browser.index.api.write.StoredSessionFingerprint;
import com.feipi.session.browser.source.spi.Candidate;

/** 文件型候选必须有成功发布的来源快照或内容摘要，单独的修改时间不能证明未变。 */
final class FingerprintComparator {

  /** 防止实例化。 */
  private FingerprintComparator() {}

  static CandidateState compare(Candidate candidate, StoredSessionFingerprint stored) {
    if (stored.filePath().isEmpty()) {
      if (FullScanEngine.isTranscriptMissing(candidate)) {
        if (metadataChanged(candidate, stored)) {
          return CandidateState.CHANGED;
        }
        return CandidateState.UNCHANGED;
      }
      return CandidateState.CHANGED;
    }

    if (FullScanEngine.isTranscriptMissing(candidate)) {
      // 历史索引可能先于正文可用。暂时找不到文件不能把已发布的正文降级为空占位。
      return candidate.sessionKey().startsWith("codex:")
              || candidate.sessionKey().startsWith("claude_code:")
          ? CandidateState.RETRYABLE
          : CandidateState.CHANGED;
    }
    return CandidateMetadataFingerprint.changed(candidate, stored.candidateMetadataFingerprint())
        ? CandidateState.CHANGED
        : CandidateState.UNCHANGED;
  }

  /**
   * 比较候选项元数据与已存储元数据是否发生变化。
   *
   * <p>用于 history-only 会话检测 title/projectKey/cwd/endedAt 的变化。 projectKey 比较复用 {@link
   * FullScanEngine#meaningfulProject} 逻辑，确保与入库语义一致。
   */
  private static boolean metadataChanged(Candidate candidate, StoredSessionFingerprint stored) {
    java.util.Map<String, String> meta = candidate.metadata();
    String candidateTitle = meta.getOrDefault("title", "");
    String candidateCwd = meta.getOrDefault("cwd", "");

    if (!candidateTitle.equals(stored.title())) {
      return true;
    }
    if (!candidateCwd.equals(stored.cwd())) {
      return true;
    }

    // projectKey 比较：复用 FullScanEngine.meaningfulProject 逻辑
    String candidateProjectKey =
        FullScanEngine.meaningfulProject(candidateCwd, candidate.projectKey());
    if (!candidateProjectKey.equals(stored.projectKey())) {
      return true;
    }

    if (!meta.getOrDefault("started_at", "").equals(stored.startedAt())
        || !meta.getOrDefault("git_branch", "").equals(stored.gitBranch())
        || !meta.getOrDefault("model", "").equals(stored.model())
        || !meta.getOrDefault("source", stored.agent()).equals(stored.source())) {
      return true;
    }
    return !FullScanEngine.metadataEndedAt(meta).equals(stored.endedAt());
  }
}
