package com.feipi.session.browser.application.analysis;

import com.feipi.session.browser.application.analysis.TimeEvidence.Reason;
import com.feipi.session.browser.application.analysis.TimeEvidence.Result;
import com.feipi.session.browser.application.analysis.TimeEvidence.Status;
import com.feipi.session.browser.application.analysis.TimeEvidence.Window;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;

/** 分析已核实的时间，不由时序推断执行、等待或依赖。 */
public final class ExecutionTime {
  private ExecutionTime() {}

  /** 在同一版本和窗口内比较，保留双方各自结果。 */
  public static Comparison compare(Result first, Result second) {
    Pair pair = null;
    boolean commonWindow =
        first.revision().equals(second.revision()) && first.window().equals(second.window());
    if (commonWindow && first.status() == Status.INTERVAL && second.status() == Status.INTERVAL) {
      long overlap =
          Math.max(
              0,
              Math.min(first.endMs(), second.endMs())
                  - Math.max(first.startMs(), second.startMs()));
      long firstDuration = first.durationMs().orElseThrow();
      long secondDuration = second.durationMs().orElseThrow();
      pair =
          new Pair(
              overlap,
              firstDuration + (secondDuration - overlap),
              Math.addExact(firstDuration, secondDuration));
    }
    return new Comparison(first, second, commonWindow, Optional.ofNullable(pair));
  }

  /** 接收完整选定样本组而非单页；同层池可包含不同活动类型。 */
  public static Summary summarize(Cohort cohort, List<Result> results) {
    Samples samples = samples(cohort, results, null);
    return new Summary(cohort, samples.counts(), calculateTotals(samples.intervals()));
  }

  /** 按完整选定样本组统计，不混合活动类型。 */
  public static Distribution distribution(Cohort cohort, String kind, List<Result> results) {
    Objects.requireNonNull(kind);
    Samples samples = samples(cohort, results, kind);
    List<Long> durations =
        samples.intervals().stream()
            .map(result -> result.durationMs().orElseThrow())
            .sorted()
            .toList();
    return new Distribution(
        cohort,
        kind,
        samples.counts(),
        durations.isEmpty() ? OptionalLong.empty() : OptionalLong.of(durations.getFirst()),
        durations.isEmpty() ? OptionalLong.empty() : OptionalLong.of(durations.getLast()),
        nearestRank(durations, 50, 5),
        nearestRank(durations, 95, 20));
  }

  private static OptionalLong nearestRank(
      List<Long> durations, int percentile, int minimumSamples) {
    if (durations.size() < minimumSamples) {
      return OptionalLong.empty();
    }
    int rank = (int) Math.ceilDiv((long) percentile * durations.size(), 100);
    return OptionalLong.of(durations.get(rank - 1));
  }

  private static Samples samples(Cohort cohort, List<Result> results, String kind) {
    Set<String> ids = new HashSet<>();
    List<Result> intervals = new ArrayList<>();
    Map<Reason, Integer> omitted = new EnumMap<>(Reason.class);
    for (Result result : results) {
      var activity = result.activity();
      if (!cohort.revision().equals(result.revision())
          || !cohort.window().equals(result.window())
          || !cohort.origin().equals(activity.origin())
          || !cohort.ownerScope().equals(activity.ownerScope())
          || cohort.level() != activity.level()
          || (kind != null && !kind.equals(activity.kind()))) {
        throw new IllegalArgumentException("Sample is outside the selected cohort");
      }
      if (!ids.add(activity.activityId())) {
        throw new IllegalArgumentException("Duplicate activity in time cohort");
      }
      if (result.status() == Status.INTERVAL) {
        intervals.add(result);
      } else {
        omitted.merge(result.reason(), 1, Integer::sum);
      }
    }
    return new Samples(intervals, new Counts(intervals.size(), Map.copyOf(omitted)));
  }

  private static Optional<Totals> calculateTotals(List<Result> intervals) {
    if (intervals.isEmpty()) {
      return Optional.empty();
    }
    long start = Long.MAX_VALUE;
    long end = Long.MIN_VALUE;
    long activitySum = 0;
    Map<String, Long> exclusive = new HashMap<>();
    var events = new TreeMap<Long, List<Boundary>>();
    for (Result result : intervals) {
      String id = result.activity().activityId();
      long duration = result.durationMs().orElseThrow();
      activitySum = Math.addExact(activitySum, duration);
      start = Math.min(start, result.startMs());
      end = Math.max(end, result.endMs());
      exclusive.put(id, 0L);
      if (duration != 0) {
        events
            .computeIfAbsent(result.startMs(), key -> new ArrayList<>())
            .add(new Boundary(id, true));
        events
            .computeIfAbsent(result.endMs(), key -> new ArrayList<>())
            .add(new Boundary(id, false));
      }
    }
    long coverage = sweep(events, exclusive);
    long span = end - start;
    return Optional.of(
        new Totals(span, activitySum, coverage, span - coverage, Map.copyOf(exclusive)));
  }

  private static long sweep(TreeMap<Long, List<Boundary>> events, Map<String, Long> exclusive) {
    // 使用有序集合，使密集重叠结束后仍可常数时间取得唯一活动。
    Set<String> active = new LinkedHashSet<>();
    long previous = 0;
    long coverage = 0;
    for (var event : events.entrySet()) {
      long time = event.getKey();
      if (!active.isEmpty()) {
        long segment = time - previous;
        coverage += segment;
        if (active.size() == 1) {
          exclusive.merge(active.iterator().next(), segment, Long::sum);
        }
      }
      for (Boundary boundary : event.getValue()) {
        if (boundary.start()) {
          active.add(boundary.id());
        } else {
          active.remove(boundary.id());
        }
      }
      previous = time;
    }
    return coverage;
  }

  /**
   * 每组仅包含同一版本、时钟、窗口、来源、归属作用域和层级。
   *
   * @param revision 冻结索引或隔离导入内容的修订
   * @param window 计算采用的半开时间范围
   * @param origin 客户端或证据来源身份
   * @param ownerScope 当前对象的独占归属作用域
   * @param level 分析层级，避免把父范围和子活动混加
   */
  public record Cohort(
      String revision, Window window, String origin, String ownerScope, int level) {
    /** 样本组必须完整指定，且层级非负。 */
    public Cohort {
      Objects.requireNonNull(revision);
      Objects.requireNonNull(window);
      Objects.requireNonNull(origin);
      Objects.requireNonNull(ownerScope);
      if (level < 0) {
        throw new IllegalArgumentException("Negative analysis level");
      }
    }
  }

  /**
   * 分别记录有效、窗外及各缺测原因的样本数。
   *
   * @param valid 进入时长统计的有效区间数
   * @param omitted 按未计入原因记录的样本数
   */
  public record Counts(int valid, Map<Reason, Integer> omitted) {
    /** 统计证据不足的样本，不计入已核实但落在窗外的样本。 */
    public int missing() {
      return omitted.entrySet().stream()
          .filter(entry -> entry.getKey() != Reason.OUTSIDE_WINDOW)
          .mapToInt(Map.Entry::getValue)
          .sum();
    }
  }

  /**
   * 保留单项结果；共用版本和窗口时才可能计算两项统计。
   *
   * @param first 第一项的独立核验结果
   * @param second 第二项的独立核验结果
   * @param commonWindow 两项是否使用同一修订和窗口
   * @param pair 同窗口两项均有效时的联合统计
   */
  public record Comparison(
      Result first, Result second, boolean commonWindow, Optional<Pair> pair) {}

  /**
   * 两个完整区间的交集、并集与活动耗时和。
   *
   * @param overlapMs 两段共同覆盖部分的毫秒长度
   * @param coverageMs 有效活动区间并集的毫秒长度
   * @param activitySumMs 各有效区间的毫秒耗时之和，可以大于跨度
   */
  public record Pair(long overlapMs, long coverageMs, long activitySumMs) {}

  /**
   * 单组指标；无已验证区间时不提供数值。
   *
   * @param cohort 共同修订、时钟、窗口及作用域限定的样本组
   * @param counts 有效与未计入的分项样本数
   * @param totals 仅由有效区间得出的窗口统计，无样本时为空
   */
  public record Summary(Cohort cohort, Counts counts, Optional<Totals> totals) {}

  /**
   * 单组统计；跨度内未覆盖部分不表示空闲或等待。
   *
   * @param spanMs 窗口内有效活动首尾跨度，单位毫秒
   * @param activitySumMs 各有效区间的毫秒耗时之和，可以大于跨度
   * @param coverageMs 有效活动区间并集的毫秒长度
   * @param uncoveredSpanMs 首尾跨度减覆盖，仅指未观察到活动
   * @param exclusiveMs 排除同层其他活动覆盖后的毫秒数
   */
  public record Totals(
      long spanMs,
      long activitySumMs,
      long coverageMs,
      long uncoveredSpanMs,
      Map<String, Long> exclusiveMs) {}

  /**
   * 应用各自样本门槛的最近秩统计。
   *
   * @param cohort 共同修订、时钟、窗口及作用域限定的样本组
   * @param kind 被选中单独统计的活动类别
   * @param counts 有效与未计入的分项样本数
   * @param shortestMs 样本中的最短有效区间，可为真零
   * @param longestMs 样本中的最长有效区间，缺样本时为空
   * @param p50Ms 最近秩中位数，少于五条有效样本不提供
   * @param p95Ms 最近秩百分位，少于二十条有效样本不提供
   */
  public record Distribution(
      Cohort cohort,
      String kind,
      Counts counts,
      OptionalLong shortestMs,
      OptionalLong longestMs,
      OptionalLong p50Ms,
      OptionalLong p95Ms) {}

  /**
   * 筛选出的有效区间与样本计数。
   *
   * @param intervals 通过同组资格校验的区间
   * @param counts 有效与未计入的分项样本数
   */
  private record Samples(List<Result> intervals, Counts counts) {}

  /**
   * 某个时刻进入或离开活动集合。
   *
   * @param id 该边界关联的活动标识
   * @param start 该事件明示的开始值
   */
  private record Boundary(String id, boolean start) {}
}
