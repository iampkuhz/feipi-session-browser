package com.feipi.session.browser.scan.artifact;

import com.feipi.session.browser.domain.normalized.NormalizedToolExecution;
import com.feipi.session.browser.domain.normalized.ToolOutcomeCounts;
import java.util.LinkedHashMap;
import java.util.Map;

/** 聚合工具名称、调用数和失败数，不将参数或结果引入制品元数据。 */
final class ArtifactToolCounts {
  private static final int MAX_NAMES = 256;
  private static final int MAX_NAME_LENGTH = 128;
  private static final String OTHER = "(Other tools)";
  private final Map<String, ToolOutcomeCounts> counts = new LinkedHashMap<>();

  void add(NormalizedToolExecution tool) {
    String name = tool.name();
    if (name.isBlank()
        || name.length() > MAX_NAME_LENGTH
        || (!counts.containsKey(name) && counts.size() >= MAX_NAMES)) {
      name = OTHER;
    }
    var outcome = new ToolOutcomeCounts(1, tool.status().isPresent() ? 1 : 0);
    counts.merge(name, outcome, ToolOutcomeCounts::plus);
  }

  Map<String, ToolOutcomeCounts> result() {
    return Map.copyOf(counts);
  }
}
