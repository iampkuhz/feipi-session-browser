package com.feipi.session.browser.application.analysis;

import com.feipi.session.browser.application.analysis.TimeEvidence.Activity;
import com.feipi.session.browser.application.analysis.TimeEvidence.Claim;
import com.feipi.session.browser.application.analysis.TimeEvidence.Result;
import com.feipi.session.browser.application.analysis.TimeEvidence.Source;
import com.feipi.session.browser.application.analysis.TimeEvidence.Window;
import com.feipi.session.browser.domain.normalized.NormalizedSessionContent;
import com.feipi.session.browser.domain.normalized.SourceUnitCatalogEntry;
import java.io.IOException;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 从冻结原生任务记录生成同层窗口；不把工具单值耗时当成时间轴区间。 */
public final class SessionTaskTimeline {
  private static final String UTC = "recorded_utc";
  private static final String KIND = "task";
  private static final int MAX_SOURCE_RECORDS = 8192;

  private SessionTaskTimeline() {}

  /** 跨页统计固定使用整个窗口，不以页面或已排序样本代替全范围。 */
  public static View read(
      NormalizedSessionContent content, String revision, String ownerScope, long fromMs, long toMs)
      throws IOException {
    return read(content, revision, ownerScope, ownerScope, fromMs, toMs);
  }

  /** 同一扫描解析两端，第二个作用域只供比较，不计入主作用域统计。 */
  public static View read(
      NormalizedSessionContent content,
      String revision,
      String ownerScope,
      String compareScope,
      long fromMs,
      long toMs)
      throws IOException {
    validateScope(ownerScope);
    validateScope(compareScope);
    Window window = new Window(UTC, fromMs, toMs);
    String origin = content.header().agent().getValue();
    int level = level(ownerScope);
    var facts = load(content, ownerScope, compareScope);
    var sources = new ArrayList<Source>();
    var claims = new ArrayList<Claim>();
    facts
        .tasks()
        .forEach(
            (key, parts) -> bind(parts, origin, key.scope(), level(key.scope()), sources, claims));
    var evidence = new TimeEvidence(revision, sources);
    var compared = claims.stream().map(claim -> evidence.verifyTime(claim, window)).toList();
    var results =
        compared.stream()
            .filter(result -> ownerScope.equals(result.activity().ownerScope()))
            .toList();
    var cohort = new ExecutionTime.Cohort(revision, window, origin, ownerScope, level);
    return new View(
        ExecutionTime.summarize(cohort, results),
        ExecutionTime.distribution(cohort, KIND, results),
        results,
        compared,
        facts.unclassified(),
        facts.limited());
  }

  /** 回读唯一任务端点；只返回脱离本机路径的冻结源坐标，不重新扫描原文件。 */
  public static SourcePosition source(NormalizedSessionContent content, String scope, String ref)
      throws IOException {
    validateScope(scope);
    if (!ref.matches("execution-(?:time|capture):[0-9]+"))
      throw new IllegalArgumentException("invalid source reference");
    SourcePosition found = null;
    int examined = 0;
    try (var cursor = content.openCursor()) {
      while (cursor.hasNext()) {
        for (var entry : cursor.next().sourceUnitCatalog().values()) {
          boolean resource = "analysis_resource_interval".equals(entry.candidate());
          if (!resource && !"execution_task_time".equals(entry.candidate())) continue;
          if (++examined > MAX_SOURCE_RECORDS)
            throw new IllegalArgumentException("source window incomplete");
          if (!ref.equals(entry.unitKey())) continue;
          if (found != null
              || !(entry.payload() instanceof Map<?, ?> values)
              || !scope.equals(string(values, "scope")))
            throw new IllegalArgumentException("ambiguous source reference");
          found =
              new SourcePosition(
                  ref,
                  scope,
                  entry.eventOrder(),
                  string(values, resource ? "operation" : "phase"),
                  epochMillis(string(values, "start")),
                  epochMillis(string(values, "end")));
        }
      }
    }
    if (found == null) throw new IllegalArgumentException("unknown source reference");
    return found;
  }

  /**
   * 冻结日志中的任务端点；不包含本机路径或正文。
   *
   * @param sourceRef 当前快照内的源标识
   * @param scope 该端点经核实的拥有作用域
   * @param eventIndex 原始日志中记录的位置
   * @param phase 原生任务事件类型
   * @param startMs 源明确给出的有效开始值，缺测时为空
   * @param endMs 源明确给出的有效结束值，缺测时为空
   */
  public record SourcePosition(
      String sourceRef, String scope, int eventIndex, String phase, Long startMs, Long endMs) {}

  static void validateScope(String scope) {
    if (!"main".equals(scope)
        && !(scope.startsWith("subagent:") && scope.length() > 9 && scope.length() <= 512))
      throw new IllegalArgumentException("unknown time scope");
  }

  private static int level(String scope) {
    return "main".equals(scope) ? 0 : 1;
  }

  private static Snapshot load(NormalizedSessionContent content, String scope, String compareScope)
      throws IOException {
    var tasks = new LinkedHashMap<TaskKey, List<NativePart>>();
    int unclassified = 0;
    int observed = 0;
    try (var cursor = content.openCursor()) {
      while (cursor.hasNext()) {
        for (var source : cursor.next().sourceUnitCatalog().values()) {
          if (!"execution_task_time".equals(source.candidate())) continue;
          if (++observed > MAX_SOURCE_RECORDS) return new Snapshot(tasks, unclassified, true);
          if (!(source.payload() instanceof Map<?, ?> values)) {
            unclassified++;
            continue;
          }
          String owner = string(values, "scope");
          if (owner.isBlank()) {
            unclassified++;
            continue;
          }
          if (!owner.equals(scope) && !owner.equals(compareScope)) continue;
          String turn = string(values, "turn");
          if (turn.isBlank()) {
            unclassified++;
            continue;
          }
          tasks
              .computeIfAbsent(
                  new TaskKey(owner, source.originPath(), turn), key -> new ArrayList<>())
              .add(NativePart.read(source, values));
        }
      }
    }
    return new Snapshot(tasks, unclassified, false);
  }

  private static void bind(
      List<NativePart> parts,
      String origin,
      String scope,
      int level,
      List<Source> sources,
      List<Claim> claims) {
    var head = parts.getFirst();
    var activity = new Activity(head.ref(), origin, KIND, scope, level);
    var starts = parts.stream().filter(NativePart::startsTask).toList();
    var ends = parts.stream().filter(part -> !part.startsTask()).toList();
    var startValues =
        parts.stream()
            .map(NativePart::start)
            .filter(java.util.Objects::nonNull)
            .distinct()
            .toList();
    boolean ambiguous =
        starts.size() > 1
            || ends.size() > 1
            || startValues.size() > 1
            || parts.stream().anyMatch(NativePart::invalid);
    Long start = startValues.size() == 1 ? startValues.getFirst() : null;
    Long end = ends.size() == 1 ? ends.getFirst().end() : null;
    String ref =
        ambiguous ? head.ref() : String.join("+", parts.stream().map(NativePart::ref).toList());
    String clock = parts.stream().anyMatch(NativePart::unverifiedClock) ? null : UTC;
    if (!ambiguous) sources.add(new Source(ref, activity, clock, start, end));
    claims.add(new Claim(ref, activity, clock, start, end));
  }

  static Long epochMillis(String text) {
    try {
      if (text.isEmpty()) return null;
      var instant = Instant.parse(text);
      return instant.getNano() % 1_000_000 == 0 ? instant.toEpochMilli() : null;
    } catch (ArithmeticException | DateTimeException badTime) {
      return null;
    }
  }

  private static String string(Map<?, ?> fields, String name) {
    return fields.get(name) instanceof String value ? value : "";
  }

  /**
   * 活动仅含位置与核验状态；用量和正文不进入时间投影。
   *
   * @param summary 同一修订和窗口的活动覆盖及样本摘要
   * @param distribution 用全窗口样本计算的时长分布
   * @param activities 当前主作用域的核验结果
   * @param comparisonActivities 两个指定作用域的独立核验结果
   * @param unclassifiedRecords 无法形成独立活动身份的来源记录数
   * @param budgetLimited 是否达到来源记录预算
   */
  public record View(
      ExecutionTime.Summary summary,
      ExecutionTime.Distribution distribution,
      List<Result> activities,
      List<Result> comparisonActivities,
      int unclassifiedRecords,
      boolean budgetLimited) {}

  /**
   * 只有同一物理来源内明确的任务标识可以合并起止。
   *
   * @param scope 端点共同的执行上下文
   * @param stream 来自同一个物理日志流的身份
   * @param turn 源记录明示的任务周转标识
   */
  private record TaskKey(String scope, String stream, String turn) {}

  /**
   * 当前范围的有界源事实，未覆盖与窗口无命中分开。
   *
   * @param tasks 按日志流及任务身份分组的来源记录
   * @param unclassified 身份不足而未放入时间组的记录数
   * @param limited 是否因来源记录预算而中止
   */
  private record Snapshot(
      Map<TaskKey, List<NativePart>> tasks, int unclassified, boolean limited) {}

  /**
   * 目录条目的安全位置及原始可解析的任务端点。
   *
   * @param ref 来源记录在快照内的位置引用
   * @param startsTask 是否来自明确的任务启动记录
   * @param start 原始开始时间经精度校验后的毫秒值
   * @param end 原始结束时间经精度校验后的毫秒值
   * @param invalid 此来源的角色或时间端点是否存在格式冲突
   * @param unverifiedClock 端点存在但不能证明属于可比较的时钟
   */
  private record NativePart(
      String ref,
      boolean startsTask,
      Long start,
      Long end,
      boolean invalid,
      boolean unverifiedClock) {
    private static NativePart read(SourceUnitCatalogEntry source, Map<?, ?> values) {
      String phase = string(values, "phase");
      String rawStart = string(values, "start");
      String rawEnd = string(values, "end");
      Long start = epochMillis(rawStart);
      Long end = epochMillis(rawEnd);
      boolean startPhase = "task_started".equals(phase);
      boolean invalid =
          !source.unitKey().matches("execution-time:[0-9]+")
              || !startPhase && !List.of("task_complete", "turn_aborted").contains(phase)
              || !rawStart.isEmpty() && start == null
              || !rawEnd.isEmpty() && end == null
              || startPhase && !rawEnd.isEmpty();
      return new NativePart(
          source.unitKey(),
          startPhase,
          start,
          end,
          invalid,
          Boolean.TRUE.equals(values.get("invalidBoundary")));
    }
  }
}
