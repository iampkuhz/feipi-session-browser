package com.feipi.session.browser.index.api.query;

import com.feipi.session.browser.query.api.PageResult;
import com.feipi.session.browser.query.api.SessionListFilter;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** session 列表与查找查询读取端口。 */
public interface SessionQueryPort {

  /** 读取当前已发布索引代号；旧实现无发布代号时为 legacy。 */
  default String publishedGeneration() {
    return "legacy";
  }

  /** 直读最新扫描运行状态，不使用已发布数据缓存。 */
  default Optional<ScanStatus> latestScan() {
    return Optional.empty();
  }

  /** 按 route 或 canonical session key 查找单个 session。 */
  Optional<SessionRecord> getSession(String sessionKey);

  /** 使用已校验的过滤、排序和分页列出 session。 */
  PageResult<SessionRecord> listSessions(SessionListFilter filter);

  /** 统计匹配给定过滤条件的 session 数量。 */
  long countSessions(SessionListFilter filter);

  /** 按输入顺序统计多个 Sessions 选择范围。 */
  default List<Long> countSessionsByFilter(List<SessionListFilter> filters) {
    return filters.stream().map(this::countSessions).toList();
  }

  /** 返回给定过滤条件下的完整列表摘要总量。 */
  SessionListSummary listSummary(SessionListFilter filter);

  /** 返回给定过滤条件下的 model 选项值。 */
  List<String> listModelOptions(SessionListFilter filter);

  /** 返回当前会话范围内满足调用条件的实际模型。 */
  default List<String> listCallModelOptions(SessionListFilter filter) {
    return List.of();
  }

  /** 按会话键读取已分页会话的首个精确调查目标。 */
  default Map<String, SessionInvestigationTarget> investigationTargets(
      SessionListFilter filter, List<String> sessionKeys) {
    return Map.of();
  }

  /** 返回给定过滤条件下的 project 选项值。 */
  List<ProjectOption> listProjectOptions(SessionListFilter filter);

  /** 返回给定过滤条件下的紧凑聚合总量。 */
  SessionListAggregate listAggregate(SessionListFilter filter);
}
