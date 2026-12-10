package com.feipi.session.browser.application.sessiondetail;

import com.feipi.session.browser.domain.normalized.NormalizedCall;
import com.feipi.session.browser.domain.normalized.NormalizedSessionContent;
import com.feipi.session.browser.domain.normalized.NormalizedToolExecution;
import com.feipi.session.browser.query.api.SensitiveFieldPolicy;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 对选定快照中明确的调用窗口检索；不建正文倒排索引，不返回命中正文。 */
public final class SessionEvidenceSearch {
  private static final int MAX_CALLS = 100;
  private static final int MAX_TOOL_IDS = 256;
  private static final int MAX_RESULTS = 512;
  private static final long MAX_CHARS = 8_000_000;
  private static final int MAX_PARTS = 16_384;

  private SessionEvidenceSearch() {}

  /** 命中字段，不把工具结果归入 Request 正文。 */
  public enum Field {
    REQUEST,
    RESPONSE,
    TOOL_RESULT
  }

  /**
   * 一次显式搜索；调用序号从 1 开始，结束位置不含。
   *
   * @param needle 仅保留在本机请求体中的查找词
   * @param fields 当前检索明确选中的字段种类
   * @param fromCall 窗口包含的第一个调用序号
   * @param toCall 排除在窗口外的第一个调用序号
   * @param limit 每页返回命中的上限
   */
  public record Query(String needle, Set<Field> fields, int fromCall, int toCall, int limit) {
    /** 验证窗口、查询长度和页大小。 */
    public Query {
      if (needle == null
          || needle.isBlank()
          || needle.length() > 256
          || fromCall < 1
          || toCall <= fromCall
          || toCall - fromCall > MAX_CALLS
          || limit < 1
          || limit > 100) {
        throw new IllegalArgumentException("invalid evidence window");
      }
      fields = Set.copyOf(fields);
      if (fields.isEmpty()) throw new IllegalArgumentException("choose evidence fields");
    }
  }

  /**
   * 单条命中的定位元数据。本地重建与已记录的去敏文本仍不是 wire 捕获。
   *
   * @param field 正文命中的字段类别
   * @param capture 证据采集层，不代表出站传输
   * @param scope 当前命中的明确作用域
   * @param executionId 主或子执行上下文的稳定标识
   * @param callId 当前内容范围内的归一化调用标识
   * @param callIndex 从一开始的归一化调用顺序
   * @param payloadId 已选范围内的阅读载荷标识
   * @param part 当前载荷内的归一化片段位置
   * @param sourceRecord 原始源事件的序号，没有原生位置时为空
   * @param occurrenceId 结果来源的精确不透明标识，不适用时为空
   */
  public record Hit(
      Field field,
      String capture,
      String scope,
      String executionId,
      String callId,
      int callIndex,
      String payloadId,
      long part,
      Long sourceRecord,
      String occurrenceId) {}

  /**
   * 计数只针对当前窗口；未覆盖原因不等于零命中。
   *
   * @param hits 本页按来源位置排序的命中
   * @param matched 所选窗口内已确认的命中数
   * @param nextOffset 下一页在匹配集合中的偏移，到末尾为空
   * @param incomplete 不能完整检索窗口的各项原因
   */
  public record Page(List<Hit> hits, long matched, Long nextOffset, List<String> incomplete) {}

  /** 查询独立快照；读取失败由调用方区分为来源不可读。 */
  public static Page read(NormalizedSessionContent content, Query query, long offset)
      throws IOException {
    Objects.requireNonNull(content);
    if (offset < 0) throw new IllegalArgumentException("invalid evidence offset");
    var search = new Search(query);
    search.scanCalls(content);
    if (query.fields().contains(Field.TOOL_RESULT)) search.scanResults(content);
    return search.page(offset);
  }

  /** 单次查询内部状态，只保留有限命中及工具所有权。 */
  private static final class Search {
    private final Query query;
    private final String needle;
    private final List<Hit> hits = new ArrayList<>();
    private final Set<String> incomplete = new java.util.TreeSet<>();
    private final Map<String, Owner> owners = new LinkedHashMap<>();
    private final Set<String> ambiguousTools = new HashSet<>();
    private long chars;
    private int parts;

    private Search(Query query) {
      this.query = query;
      this.needle = query.needle().toLowerCase(Locale.ROOT);
    }

    private void scanCalls(NormalizedSessionContent content) throws IOException {
      try (var cursor = content.openCursor()) {
        while (cursor.hasNext()) {
          for (var call : cursor.next().calls()) {
            if (call.callIndex() >= query.toCall()) return;
            if (call.callIndex() >= query.fromCall()) scanCall(call);
          }
        }
      }
    }

    private void scanCall(NormalizedCall call) {
      var owner = Owner.of(call);
      var seen = EnumSet.noneOf(Field.class);
      var units = call.sourceUnits();
      for (int i = 0; i < units.size(); i++) {
        if (++parts > MAX_PARTS) {
          incomplete.add("source_part_budget");
          break;
        }
        var unit = units.get(i);
        Field field = messageField(unit);
        if (field == null || !query.fields().contains(field)) continue;
        String text = PayloadCallContentExtractor.extractTextValue(unit);
        if (text.isEmpty()) continue;
        seen.add(field);
        if (matches(text)) {
          Long position =
              unit.get("source_event_index") instanceof Number value && value.longValue() >= 0
                  ? value.longValue()
                  : null;
          hits.add(owner.hit(field, i, position, "", ""));
        }
      }
      for (var field : List.of(Field.REQUEST, Field.RESPONSE)) {
        if (query.fields().contains(field) && !seen.contains(field)) {
          incomplete.add("body_not_observed");
        }
      }
      if (query.fields().contains(Field.TOOL_RESULT)) collectTools(call, owner);
    }

    private void collectTools(NormalizedCall call, Owner owner) {
      for (String id : call.response().toolCallIds()) {
        if (owners.containsKey(id)) {
          ambiguousTools.add(id);
        } else if (owners.size() >= MAX_TOOL_IDS) {
          incomplete.add("tool_budget");
          return;
        } else {
          owners.put(id, owner);
        }
      }
    }

    private void scanResults(NormalizedSessionContent content) throws IOException {
      if (owners.isEmpty()) return;
      validateOwners(content);
      if (owners.isEmpty()) return;
      var projection = LocalToolResultProjection.build(content);
      var results = projection.searchResults(owners.keySet(), MAX_RESULTS, this::matches);
      if (!results.complete()) incomplete.add("result_coverage_incomplete");
      for (var result : results.results()) {
        if (result.matched()) {
          hits.add(
              owners
                  .get(result.toolId())
                  .hit(
                      Field.TOOL_RESULT,
                      result.order(),
                      null,
                      result.toolId(),
                      result.occurrenceId()));
        }
      }
    }

    private void validateOwners(NormalizedSessionContent content) throws IOException {
      var seen = new HashMap<String, NormalizedToolExecution>();
      try (var cursor = content.openCursor()) {
        while (cursor.hasNext()) {
          for (var tool : cursor.next().toolExecutions()) {
            if (owners.containsKey(tool.toolCallId())
                && seen.putIfAbsent(tool.toolCallId(), tool) != null) {
              ambiguousTools.add(tool.toolCallId());
            }
          }
        }
      }
      if (owners
          .entrySet()
          .removeIf(
              entry ->
                  ambiguousTools.contains(entry.getKey())
                      || !entry.getValue().owns(seen.get(entry.getKey())))) {
        incomplete.add("result_producer_unconfirmed");
      }
    }

    private boolean matches(String text) {
      chars += text.length();
      if (chars > MAX_CHARS) {
        incomplete.add("text_budget");
        return false;
      }
      return SensitiveFieldPolicy.DEFAULT
          .applyMasking(text)
          .toLowerCase(Locale.ROOT)
          .contains(needle);
    }

    private Page page(long offset) {
      hits.sort(
          Comparator.comparingInt(Hit::callIndex)
              .thenComparing(Hit::callId)
              .thenComparing(Hit::field)
              .thenComparingLong(Hit::part)
              .thenComparing(Hit::occurrenceId));
      int from = (int) Math.min(offset, hits.size());
      int end = Math.min(from + query.limit(), hits.size());
      return new Page(
          List.copyOf(hits.subList(from, end)),
          hits.size(),
          end < hits.size() ? (long) end : null,
          List.copyOf(incomplete));
    }
  }

  private static Field messageField(Map<String, Object> unit) {
    if ("user".equals(unit.get("role")) && "user".equals(unit.get("type"))) return Field.REQUEST;
    if ("assistant".equals(unit.get("role"))
        && List.of("assistant", "response_item").contains(unit.get("type"))) return Field.RESPONSE;
    return null;
  }

  /**
   * 窗口成员的精确归属；不同执行上下文不能共享结果。
   *
   * @param scope 当前命中的明确作用域
   * @param execution 调用所属的执行上下文标识
   * @param callId 当前内容范围内的归一化调用标识
   * @param index 当前调用在冻结内容中的顺序
   */
  private record Owner(String scope, String execution, String callId, int index) {
    private static Owner of(NormalizedCall call) {
      return new Owner(
          call.scope().getValue(), call.subagentId().orElse(""), call.callId(), call.callIndex());
    }

    private boolean owns(NormalizedToolExecution tool) {
      return tool != null
          && scope.equals(tool.scope().getValue())
          && (!"subagent".equals(scope) || !execution.isBlank())
          && execution.equals(tool.subagentId().orElse(""))
          && callId.equals(tool.declaredByCallId());
    }

    private Hit hit(Field field, long part, Long source, String tool, String occurrence) {
      String payload =
          switch (field) {
            case REQUEST -> scopePrefix() + ":req:" + callId;
            case RESPONSE -> scopePrefix() + ":resp:" + callId;
            case TOOL_RESULT -> "tool:result:" + tool;
          };
      return new Hit(
          field,
          source != null || field == Field.TOOL_RESULT ? "local_record" : "local_projection",
          scope,
          execution,
          callId,
          index,
          payload,
          part,
          source,
          occurrence);
    }

    private String scopePrefix() {
      return "subagent".equals(scope) ? "sa" : "main";
    }
  }
}
