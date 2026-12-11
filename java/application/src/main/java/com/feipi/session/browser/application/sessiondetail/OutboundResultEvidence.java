package com.feipi.session.browser.application.sessiondetail;

import com.feipi.session.browser.domain.normalized.NormalizedCall;
import com.feipi.session.browser.domain.normalized.SourceUnitCatalogEntry;
import com.feipi.session.browser.domain.source.SourceReadingEvidence;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 裁剪采集元数据；本地重建、正文相等和工具 ID 单独均不证明出站。 */
public final class OutboundResultEvidence {
  private static final int MAX_RECORDS = 8192;
  private static final int MAX_CATALOG = 32_768;
  private static final int MAX_TARGETS = 100;

  private OutboundResultEvidence() {}

  /**
   * 作用域和位置都通过独立记录核对的出站部件。
   *
   * @param requestPayloadId 目标调用的本地 Request 载荷身份
   * @param callIndex 目标调用的归一化记录序号
   * @param scope 目标 Request 的完整作用域
   * @param part 出站 Request 的原部件位置
   * @param captureEvent 出站采集事件序号
   */
  public record Target(
      String requestPayloadId, int callIndex, String scope, int part, int captureEvent) {}

  /**
   * 缺少明确出站捕获时为 unknown；不将它解释为已核无引用。
   *
   * @param state 出站位置证据状态
   * @param targets 已核实的出站位置
   */
  public record Result(String state, List<Target> targets) {
    static Result unknown() {
      return new Result("unknown", List.of());
    }
  }

  /**
   * 请求调用在冻结快照中的唯一位置。
   *
   * @param scope 当前调用的完整作用域
   * @param stream 调用帧的原生逻辑流身份
   * @param payload Request 载荷身份
   * @param index 调用的归一化记录序号
   * @param event 原生调用帧事件序号
   */
  private record CallAnchor(String scope, String stream, String payload, int index, int event) {}

  /**
   * 同一请求内一个出站位置。
   *
   * @param request 目标 Request 调用身份
   * @param position 实际采集的原部件位置
   */
  private record Part(String request, int position) {}

  /**
   * 采集器逐位置声明，不包含正文。
   *
   * @param scope 出站采集记录所在的作用域
   * @param stream 出站捕获所属的逻辑流身份
   * @param producerScope 声明的生产者作用域
   * @param tool 生产此结果的工具标识
   * @param resultEvent 原生结果事件序号
   * @param resultPart 原生结果部件序号
   * @param resultId 生产源的原生输出项 ID
   * @param event 出站采集事件序号
   */
  private record Capture(
      String scope,
      String stream,
      String producerScope,
      String tool,
      int resultEvent,
      int resultPart,
      String resultId,
      int event) {}

  /**
   * 生产目录的原生项身份；必须在同一工具内唯一。
   *
   * @param tool 生产工具标识
   * @param id 原生结果项 ID
   */
  private record NativeId(String tool, String id) {}

  /**
   * 生产目录的精确事件位置。
   *
   * @param id 唯一原生输出身份
   * @param stream 原生生产事件所在的逻辑流
   * @param event 原生生产事件序号
   * @param part 事件内结果部件序号
   */
  private record NativeResult(NativeId id, String stream, int event, int part) {
    boolean precedes(CallAnchor target, Capture capture) {
      // 只比较同一原生流中的事件序号，绝不把其它流的局部序号当共同时间。
      if (stream.equals(target.stream())) return event < target.event() && event < capture.event();
      return !target.scope().equals(capture.producerScope());
    }
  }

  /** 复用 occurrence 投影的目录读取，不增加关系页 replay。 */
  static final class Scan {
    private final Map<String, CallAnchor> calls = new HashMap<>();
    private final Map<NativeId, Integer> producerIds = new HashMap<>();
    private final Map<String, NativeResult> producers = new HashMap<>();
    private final Map<Part, Capture> parts = new LinkedHashMap<>();
    private final Map<String, Set<String>> packets = new HashMap<>();
    private final Set<String> ambiguousCalls = new HashSet<>();
    private final Set<Part> conflicting = new HashSet<>();
    private int callCount;
    private int catalogCount;
    private int captureCount;
    private boolean limited;

    void target(NormalizedCall call) {
      if (limited) return;
      if (++callCount > MAX_RECORDS) {
        limited = true;
        return;
      }
      String scope =
          "main".equals(call.scope().getValue())
              ? "main"
              : call.subagentId().map(id -> "subagent:" + id).orElse("");
      String stream =
          text(call.attributionCandidates(), SourceReadingEvidence.ANALYSIS_CALL_STREAM);
      var frameEvent = call.attributionCandidates().get(SourceReadingEvidence.ANALYSIS_CALL_EVENT);
      if (scope.isEmpty()
          || !stream.matches("[a-f0-9]{64}")
          || !(frameEvent instanceof Integer event)
          || event < 0) {
        ambiguousCalls.add(call.callId());
        return;
      }
      String prefix = "main".equals(scope) ? "main" : "sa";
      var item =
          new CallAnchor(scope, stream, prefix + ":req:" + call.callId(), call.callIndex(), event);
      if (calls.putIfAbsent(call.callId(), item) != null) ambiguousCalls.add(call.callId());
    }

    void entry(SourceUnitCatalogEntry entry, Map<?, ?> fields) {
      if (limited) return;
      if (++catalogCount > MAX_CATALOG) {
        limited = true;
        return;
      }
      if (SourceReadingEvidence.ANALYSIS_OUTBOUND_PART.equals(entry.candidate())) {
        if (++captureCount > MAX_RECORDS) {
          limited = true;
          return;
        }
        capture(entry.eventOrder(), fields);
        return;
      }
      if (!"tool_result".equals(entry.unitType())) return;
      String tool = entry.label().orElse("");
      String id = text(fields, "native_result_id");
      if (tool.isEmpty() || !id.matches("[A-Za-z0-9_.:+-]{1,256}")) return;
      var identity = new NativeId(tool, id);
      producerIds.merge(identity, 1, Integer::sum);
      String stream = text(fields, SourceReadingEvidence.ANALYSIS_RESULT_STREAM);
      if (stream.matches("[a-f0-9]{64}") && entry.eventOrder() >= 0)
        producers.putIfAbsent(
            entry.unitKey(),
            new NativeResult(identity, stream, entry.eventOrder(), entry.partIndex()));
    }

    private void capture(int event, Map<?, ?> data) {
      int index = position(data, "requestPart");
      String request = text(data, "request"), packet = text(data, "packet");
      if (request.isEmpty() || index < 0 || packet.isEmpty()) return;
      var part = new Part(request, index);
      var fact =
          new Capture(
              text(data, "scope"),
              text(data, "stream"),
              text(data, "producerScope"),
              text(data, "tool"),
              position(data, "resultEvent"),
              position(data, "resultPart"),
              text(data, "resultId"),
              event);
      if (parts.putIfAbsent(part, fact) != null) conflicting.add(part);
      packets.computeIfAbsent(request, unused -> new HashSet<>()).add(packet);
    }

    Result finish(String scope, String tool, String catalogKey) {
      if (limited || parts.isEmpty()) return Result.unknown();
      var producer = producers.get(catalogKey);
      if (producer == null
          || !tool.equals(producer.id().tool())
          || producerIds.getOrDefault(producer.id(), 0) != 1) return Result.unknown();
      var targets = new ArrayList<Target>();
      for (var entry : parts.entrySet()) {
        var part = entry.getKey();
        var seen = entry.getValue();
        var call = calls.get(part.request());
        if (call == null
            || ambiguousCalls.contains(part.request())
            || conflicting.contains(part)
            || packets.get(part.request()).size() != 1
            || !call.scope().equals(seen.scope())
            || !call.stream().equals(seen.stream())
            || !scope.equals(seen.producerScope())
            || !tool.equals(seen.tool())
            || !producer.id().id().equals(seen.resultId())
            || !producer.precedes(call, seen)
            || producer.event() != seen.resultEvent()
            || producer.part() != seen.resultPart()) continue;
        if (targets.size() == MAX_TARGETS) return new Result("partial", List.copyOf(targets));
        targets.add(
            new Target(call.payload(), call.index(), call.scope(), part.position(), seen.event()));
      }
      return targets.isEmpty() ? Result.unknown() : new Result("observed", List.copyOf(targets));
    }
  }

  private static String text(Map<?, ?> fields, String key) {
    return fields.get(key) instanceof String value ? value : "";
  }

  private static int position(Map<?, ?> fields, String key) {
    try {
      return Integer.parseInt(text(fields, key));
    } catch (NumberFormatException notRecorded) {
      return -1;
    }
  }
}
