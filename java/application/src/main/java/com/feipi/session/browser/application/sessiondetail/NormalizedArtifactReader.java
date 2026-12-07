package com.feipi.session.browser.application.sessiondetail;

import com.feipi.session.browser.domain.normalized.NormalizedSessionArtifact;
import com.feipi.session.browser.domain.normalized.ToolOutcomeCounts;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

/** 为 Session Detail 组装读取标准化 session artifact。 */
@FunctionalInterface
public interface NormalizedArtifactReader {

  /** 从磁盘加载并校验单个标准化 artifact。 */
  NormalizedSessionArtifact load(Path artifactPath) throws IOException;

  /** 打开可重放的完整内容；旧实现仍只需提供原有的单一抽象方法。 */
  default com.feipi.session.browser.domain.normalized.NormalizedSessionContent open(Path path)
      throws IOException {
    return com.feipi.session.browser.domain.normalized.NormalizedSessionContent.fromArtifact(
        load(path));
  }

  /** 只读取已发布的工具计数，不读原文；空 map 表示已测量但没有工具。 */
  default Optional<Map<String, ToolOutcomeCounts>> toolOutcomes(Path path, long expectedSize)
      throws IOException {
    return Optional.empty();
  }
}
