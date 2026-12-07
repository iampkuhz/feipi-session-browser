package com.feipi.session.browser.index.store.sqlite.loader;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.feipi.session.browser.domain.normalized.ToolOutcomeCounts;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/** 仅从运行目录内的已索引制品读取有界工具统计元数据。 */
public final class ToolOutcomeMetadata {
  private static final int MAX_BYTES = 512 * 1024;
  private static final ObjectMapper JSON = new ObjectMapper();

  private ToolOutcomeMetadata() {}

  /** 制品引用失效或统计字段缺失时返回缺测，不读会话正文补算。 */
  public static Optional<Map<String, ToolOutcomeCounts>> read(
      Path artifactRoot, Path data, long expectedSize) throws IOException {
    Path root = artifactRoot.toRealPath();
    Path parent = data.toAbsolutePath().normalize().getParent();
    if (parent == null || !parent.toRealPath().startsWith(root)) return Optional.empty();
    String name = data.getFileName().toString();
    if (!name.endsWith(".json") || !Files.isRegularFile(data, LinkOption.NOFOLLOW_LINKS)) {
      return Optional.empty();
    }
    var sidecar = parent.resolve(name.substring(0, name.length() - 5) + ".meta.json");
    if (!Files.isRegularFile(sidecar, LinkOption.NOFOLLOW_LINKS)) return Optional.empty();
    try (var input = Files.newInputStream(sidecar, LinkOption.NOFOLLOW_LINKS)) {
      byte[] bytes = input.readNBytes(MAX_BYTES + 1);
      if (bytes.length > MAX_BYTES) return Optional.empty();
      var meta = JSON.readTree(bytes);
      if (meta == null
          || !meta.path("contentSize").isIntegralNumber()
          || meta.path("contentSize").longValue() != expectedSize
          || Files.size(data) != expectedSize) {
        return Optional.empty();
      }
      var outcomes = meta.path("toolOutcomes");
      if (!outcomes.isObject() || outcomes.size() > 257) return Optional.empty();
      var result = new LinkedHashMap<String, ToolOutcomeCounts>();
      for (var field : outcomes.properties()) {
        var calls = field.getValue().path("calls");
        var failed = field.getValue().path("failed");
        if (field.getKey().isBlank()
            || field.getKey().length() > 128
            || !calls.isIntegralNumber()
            || !calls.canConvertToInt()
            || !failed.isIntegralNumber()
            || !failed.canConvertToInt()
            || calls.intValue() <= 0
            || failed.intValue() < 0
            || failed.intValue() > calls.intValue()) {
          return Optional.empty();
        }
        result.put(field.getKey(), new ToolOutcomeCounts(calls.longValue(), failed.longValue()));
      }
      return Optional.of(Map.copyOf(result));
    }
  }
}
