package com.feipi.session.browser.application.analysis;

import com.feipi.session.browser.application.analysis.TimeEvidence.Activity;
import com.feipi.session.browser.application.analysis.TimeEvidence.Claim;
import com.feipi.session.browser.application.analysis.TimeEvidence.Result;
import com.feipi.session.browser.application.analysis.TimeEvidence.Source;
import com.feipi.session.browser.application.analysis.TimeEvidence.Window;
import com.feipi.session.browser.application.sessiondetail.CallReadingEvidence;
import com.feipi.session.browser.application.sessiondetail.CallReadingEvidence.ActivitySource;
import com.feipi.session.browser.domain.normalized.NormalizedSessionContent;
import com.feipi.session.browser.domain.source.SourceReadingEvidence;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** 选中资源组全窗口聚合；仅消费同一冻结流中的显式采集绑定。 */
public final class SessionResourceTime {
  private static final int MAX_CALLS = 8192;
  private static final int MAX_RECORDS = 8192;
  private static final String UTC = "recorded_utc";

  private SessionResourceTime() {}

  /** 按作用域、类别及可选不透明资源身份读取完整窗口，分页在 HTTP 层完成。 */
  public static View read(
      NormalizedSessionContent content,
      String revision,
      String scope,
      String kind,
      String key,
      long from,
      long to)
      throws IOException {
    SessionTaskTimeline.validateScope(scope);
    if (!resourceKind(kind) || key != null && !key.matches("[a-f0-9]{64}"))
      throw new IllegalArgumentException("invalid resource group");
    var window = new Window(UTC, from, to);
    var group = new Group(scope, kind, key);
    var cohort = cohort(content, revision, scope, window);
    var all = collect(content, new Group(scope, null, null));
    // 全池超预算时仍可报告原有分组统计，但不能断言排它时长。
    var input = all.limited ? collect(content, group) : all;
    var binding = bind(cohort, input);
    var members =
        binding.members().stream().filter(item -> group.matches(item.source().resource())).toList();
    var results = times(members);
    int observed = (int) input.observations.stream().filter(group::matches).count();
    int bound = (int) members.stream().map(Member::source).distinct().count();
    int ambiguous =
        (int) binding.ambiguous().stream().filter(item -> group.matches(item.resource())).count();
    var exclusive =
        all.limited
            ? Map.<String, Long>of()
            : ExecutionTime.summarize(cohort, times(binding.members()))
                .totals()
                .map(ExecutionTime.Totals::exclusiveMs)
                .orElseGet(Map::of);
    return new View(
        ExecutionTime.summarize(cohort, results),
        ExecutionTime.distribution(cohort, kind, results),
        members,
        exclusive,
        observed,
        observed - bound,
        ambiguous,
        all.limited || all.observationLimited);
  }

  /** 按同一窗口验证各类别端点；不以当前组的统计过滤替代比较资格。 */
  public static List<Result> comparisonActivities(
      NormalizedSessionContent content, String revision, String scope, long from, long to)
      throws IOException {
    SessionTaskTimeline.validateScope(scope);
    var cohort = cohort(content, revision, scope, new Window(UTC, from, to));
    return times(bind(cohort, collect(content, new Group(scope, null, null))).members());
  }

  private static List<Result> times(List<Member> members) {
    return members.stream().map(Member::time).toList();
  }

  private static ExecutionTime.Cohort cohort(
      NormalizedSessionContent content, String revision, String scope, Window window) {
    return new ExecutionTime.Cohort(
        revision, window, content.header().agent().getValue(), scope, "main".equals(scope) ? 0 : 1);
  }

  private static boolean resourceKind(String kind) {
    return "skill".equals(kind) || "markdown".equals(kind) || "mcp".equals(kind);
  }

  private static Input collect(NormalizedSessionContent content, Group group) throws IOException {
    var input = new Input();
    var agent = content.header().agent();
    int examined = 0;
    try (var cursor = content.openCursor()) {
      while (cursor.hasNext() && !input.limited) {
        var unit = cursor.next();
        for (var call : unit.calls()) {
          if (++examined > MAX_CALLS) {
            input.limited = true;
            break;
          }
          String owner =
              "main".equals(call.scope().getValue())
                  ? "main"
                  : call.subagentId().map(id -> "subagent:" + id).orElse("");
          if (!group.scope().equals(owner)) continue;
          var candidates = CallReadingEvidence.activitySources(agent, call);
          input.observationLimited |= candidates.limited();
          for (var source : candidates.items()) {
            if (!group.matches(source)) continue;
            if (input.observations.size() == MAX_RECORDS) {
              input.limited = true;
              break;
            }
            input.observations.add(source);
            var stream = text(call.sourceUnits().get(source.part()), "source_stream_key");
            if (stream.matches("[a-f0-9]{64}"))
              input
                  .resources
                  .computeIfAbsent(
                      new Anchor(stream, source.eventIndex(), source.fragment(), source.kind()),
                      unused -> new ArrayList<>())
                  .add(new MemberSource(call.callId(), call.callIndex(), source));
          }
          if (input.limited) break;
        }
        for (var entry : unit.sourceUnitCatalog().values()) {
          if (!SourceReadingEvidence.ANALYSIS_RESOURCE_INTERVAL.equals(entry.candidate())) continue;
          if (++input.capturesSeen > MAX_RECORDS) {
            input.limited = true;
            break;
          }
          if (!(entry.payload() instanceof Map<?, ?> fields)
              || !group.scope().equals(text(fields, "scope"))
              || !group.accepts(text(fields, "kind"))) continue;
          var capture = Capture.read(entry.unitKey(), entry.eventOrder(), fields);
          if (capture != null)
            input
                .captures
                .computeIfAbsent(capture.anchor(), unused -> new ArrayList<>())
                .add(capture);
        }
      }
    }
    return input;
  }

  private static Binding bind(ExecutionTime.Cohort cohort, Input input) {
    var members = new ArrayList<Member>();
    var uncertain = new ArrayList<MemberSource>();
    // 同一来源的读取与启用各自取证；不完整扫描或同操作重复不能断言绑定唯一。
    if (!input.limited && !input.observationLimited) {
      for (var item : input.resources.entrySet()) {
        var captures = input.captures.getOrDefault(item.getKey(), List.of());
        if (captures.isEmpty()) continue;
        var sources = item.getValue();
        if (sources.size() != 1) {
          uncertain.addAll(sources);
          continue;
        }
        var origin = sources.getFirst();
        String kind = origin.resource().kind();
        boolean ambiguous = false;
        for (var candidates : captureGroups(origin.resource(), captures)) {
          if (candidates.size() > 1) {
            ambiguous = true;
          } else if (candidates.getFirst().belongs(kind, origin.resource())) {
            members.add(member(cohort, origin, candidates.getFirst()));
          }
        }
        if (ambiguous) uncertain.add(origin);
      }
    }
    return new Binding(members, uncertain);
  }

  private static Collection<List<Capture>> captureGroups(
      ActivitySource resource, List<Capture> captures) {
    if (!"skill".equals(resource.kind())) return List.of(captures);
    return captures.stream()
        .filter(capture -> capture.belongs(resource.kind(), resource))
        .collect(Collectors.groupingBy(Capture::operation, LinkedHashMap::new, Collectors.toList()))
        .values();
  }

  private static Member member(ExecutionTime.Cohort cohort, MemberSource origin, Capture capture) {
    var id =
        new Activity(
            capture.ref(),
            cohort.origin(),
            origin.resource().kind(),
            cohort.ownerScope(),
            cohort.level());
    var fact = new Source(capture.ref(), id, capture.clock(), capture.start(), capture.end());
    var claim = new Claim(capture.ref(), id, capture.clock(), capture.start(), capture.end());
    var result =
        new TimeEvidence(cohort.revision(), List.of(fact)).verifyTime(claim, cohort.window());
    return new Member(result, origin, capture.event(), capture.operation());
  }

  /**
   * 按源证据核实的资源成员。
   *
   * @param members 已建立唯一绑定的成员，可能缺结束或时钟
   * @param ambiguous 存在重复来源或采集的观察
   */
  private record Binding(List<Member> members, List<MemberSource> ambiguous) {}

  /** 有界扫描的中间计数与绑定候选。 */
  private static final class Input {
    private final Map<Anchor, List<MemberSource>> resources = new LinkedHashMap<>();
    private final Map<Anchor, List<Capture>> captures = new LinkedHashMap<>();
    private final List<ActivitySource> observations = new ArrayList<>();
    private int capturesSeen;
    private boolean limited;
    private boolean observationLimited;
  }

  /**
   * 用户选择的作用域与资源身份。
   *
   * @param scope 所选资源作用域
   * @param kind 资源类别，空为比较时的全部受支持类别
   * @param key 具体资源的不透明身份，空值表示类别
   */
  private record Group(String scope, String kind, String key) {
    boolean matches(ActivitySource source) {
      return scope.equals(source.scope())
          && accepts(source.kind())
          && (key == null || key.equals(source.resourceKey()));
    }

    boolean accepts(String candidate) {
      return kind == null ? resourceKind(candidate) : kind.equals(candidate);
    }
  }

  /**
   * 同流内的原生资源片段坐标。
   *
   * @param stream 冻结原生逻辑流身份
   * @param event 资源来源事件序号
   * @param fragment 事件内资源片段序号
   * @param kind 资源类别，不让其它类别声明覆盖同一位置
   */
  private record Anchor(String stream, int event, int fragment, String kind) {}

  /**
   * 保留已声明的计时锚和原生边界。
   *
   * @param anchor 采集声明的资源位置
   * @param ref 计时采集目录键
   * @param event 计时采集事件序号
   * @param operation 明示活动类别
   * @param clock 可核实时钟，否则为空
   * @param start 明示开始的历元毫秒
   * @param end 明示结束的历元毫秒
   */
  private record Capture(
      Anchor anchor, String ref, int event, String operation, String clock, Long start, Long end) {
    static Capture read(String ref, int event, Map<?, ?> fields) {
      try {
        String stream = text(fields, "stream");
        int resource = Integer.parseInt(text(fields, "resourceEvent"));
        int fragment = Integer.parseInt(text(fields, "resourceFragment"));
        if (!ref.matches("execution-capture:[0-9]+")
            || !stream.matches("[a-f0-9]{64}")
            || resource < 0
            || resource >= event
            || fragment < 0) return null;
        String rawStart = text(fields, "start"), rawEnd = text(fields, "end");
        Long start = SessionTaskTimeline.epochMillis(rawStart),
            end = SessionTaskTimeline.epochMillis(rawEnd);
        boolean invalid = !rawStart.isEmpty() && start == null || !rawEnd.isEmpty() && end == null;
        return new Capture(
            new Anchor(stream, resource, fragment, text(fields, "kind")),
            ref,
            event,
            text(fields, "operation"),
            !invalid && UTC.equals(text(fields, "clock")) ? UTC : null,
            start,
            end);
      } catch (NumberFormatException malformed) {
        return null;
      }
    }

    boolean belongs(String kind, ActivitySource source) {
      return switch (kind) {
        case "skill" ->
            "definition_in_context".equals(source.observation())
                && ("activate".equals(operation) || "read".equals(operation));
        case "markdown" ->
            "instruction_envelope_only".equals(source.observation()) && "read".equals(operation);
        case "mcp" ->
            "declared_name_only".equals(source.observation()) && "execute".equals(operation);
        default -> false;
      };
    }
  }

  private static String text(Map<?, ?> values, String key) {
    return values.get(key) instanceof String value ? value : "";
  }

  /**
   * 单个可回查的资源片段。
   *
   * @param callId 冻结调用标识
   * @param callIndex 该调用的本地序号
   * @param resource 调用内精确片段
   */
  public record MemberSource(String callId, int callIndex, ActivitySource resource) {}

  /**
   * 仅保存已经确认绑定的成员，不把目录观察当作活动。
   *
   * @param time 已核实或缺测的资源时间
   * @param source 精确资源来源
   * @param captureEvent 声明该绑定的采集事件位置
   * @param operation 该位置明确记录的操作，不代表模型采纳或外发
   */
  public record Member(Result time, MemberSource source, int captureEvent, String operation) {}

  /**
   * 同一资源组的完整窗口统计和全快照观察资格。
   *
   * @param summary 全窗口跨度与并集
   * @param distribution 全窗口分布及缺测
   * @param members 所选资源组有采集锚的成员（包含窗外，计数由 API 区分）
   * @param exclusiveMs 同层资源池中已确认的排它时长，不受分组或分页限制
   * @param observedObservations 所选作用域的已观察来源总数
   * @param unboundObservations 没有任何可唯一绑定操作的来源总数
   * @param ambiguousObservations 存在冲突绑定的来源数，同一来源可同时有已绑定操作
   * @param limited 所在同层资源池未能完整读取
   */
  public record View(
      ExecutionTime.Summary summary,
      ExecutionTime.Distribution distribution,
      List<Member> members,
      Map<String, Long> exclusiveMs,
      int observedObservations,
      int unboundObservations,
      int ambiguousObservations,
      boolean limited) {}
}
