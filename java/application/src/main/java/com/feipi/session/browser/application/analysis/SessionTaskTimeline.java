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
    if (!"main".equals(ownerScope)
        && !(ownerScope.startsWith("subagent:") && ownerScope.length() > 9))
      throw new IllegalArgumentException("unknown time scope");
    Window window = new Window(UTC, fromMs, toMs);
    String origin = content.header().agent().getValue();
    int level = "main".equals(ownerScope) ? 0 : 1;
    var facts = load(content, ownerScope);
    var sources = new ArrayList<Source>();
    var claims = new ArrayList<Claim>();
    facts
        .tasks()
        .values()
        .forEach(parts -> bind(parts, origin, ownerScope, level, sources, claims));
    var evidence = new TimeEvidence(revision, sources);
    var results = claims.stream().map(claim -> evidence.verifyTime(claim, window)).toList();
    var cohort = new ExecutionTime.Cohort(revision, window, origin, ownerScope, level);
    return new View(
        ExecutionTime.summarize(cohort, results),
        ExecutionTime.distribution(cohort, KIND, results),
        results,
        facts.unclassified(),
        facts.limited());
  }

  private static Snapshot load(NormalizedSessionContent content, String scope) throws IOException {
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
          if (!owner.equals(scope)) continue;
          String turn = string(values, "turn");
          if (turn.isBlank()) {
            unclassified++;
            continue;
          }
          tasks
              .computeIfAbsent(new TaskKey(source.originPath(), turn), key -> new ArrayList<>())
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
    String clock = ambiguous ? null : UTC;
    if (!ambiguous) sources.add(new Source(ref, activity, UTC, start, end));
    claims.add(new Claim(ref, activity, clock, start, end));
  }

  private static Long epochMillis(String text) {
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
   * @param activities 整个查询窗口的核验结果
   * @param unclassifiedRecords 无法形成独立活动身份的来源记录数
   * @param budgetLimited 是否达到来源记录预算
   */
  public record View(
      ExecutionTime.Summary summary,
      ExecutionTime.Distribution distribution,
      List<Result> activities,
      int unclassifiedRecords,
      boolean budgetLimited) {}

  /**
   * 只有同一物理来源内明确的任务标识可以合并起止。
   *
   * @param stream 来自同一个物理日志流的身份
   * @param turn 源记录明示的任务周转标识
   */
  private record TaskKey(String stream, String turn) {}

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
   */
  private record NativePart(String ref, boolean startsTask, Long start, Long end, boolean invalid) {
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
      return new NativePart(source.unitKey(), startPhase, start, end, invalid);
    }
  }
}
