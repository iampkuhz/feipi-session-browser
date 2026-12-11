package com.feipi.session.browser.application.analysis;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;

/** 按单个索引快照核实时间声明，再提供可绘制坐标。 */
public final class TimeEvidence {
  private final String revision;
  private final Map<String, Source> sources = new HashMap<>();

  /** 按来源引用建立映射，不将重复记录视为唯一来源。 */
  public TimeEvidence(String revision, Collection<Source> sourceRecords) {
    this.revision = Objects.requireNonNull(revision);
    for (Source source : sourceRecords) {
      // 即使记录值相同，重复来源引用仍属歧义。
      if (sources.containsKey(source.sourceRef())) {
        sources.put(source.sourceRef(), null);
      } else {
        sources.put(source.sourceRef(), source);
      }
    }
  }

  /** 核对来源身份及原始起止，再裁剪到选定窗口。 */
  public Result verifyTime(Claim claim, Window window) {
    Source source = sources.get(claim.sourceRef());
    Reason reason = reject(claim, window, source);
    if (reason != null) {
      return new VerifiedResult(
          revision,
          claim.sourceRef(),
          claim.activity(),
          window,
          Status.EXCLUDED,
          reason,
          null,
          null);
    }
    long start = claim.startMs();
    Long end = claim.endMs();
    if (end == null) {
      return window.contains(start)
          ? new VerifiedResult(
              revision,
              claim.sourceRef(),
              claim.activity(),
              window,
              Status.POINT,
              Reason.END_MISSING,
              start,
              null)
          : outside(claim, window);
    }
    if (start == end) {
      return window.contains(start)
          ? new VerifiedResult(
              revision,
              claim.sourceRef(),
              claim.activity(),
              window,
              Status.INTERVAL,
              null,
              start,
              end)
          : outside(claim, window);
    }
    long clippedStart = Math.max(start, window.fromMs());
    long clippedEnd = Math.min(end, window.toMs());
    return clippedStart < clippedEnd
        ? new VerifiedResult(
            revision,
            claim.sourceRef(),
            claim.activity(),
            window,
            Status.INTERVAL,
            null,
            clippedStart,
            clippedEnd)
        : outside(claim, window);
  }

  private Result outside(Claim claim, Window window) {
    return new VerifiedResult(
        revision,
        claim.sourceRef(),
        claim.activity(),
        window,
        Status.EXCLUDED,
        Reason.OUTSIDE_WINDOW,
        null,
        null);
  }

  private Reason reject(Claim claim, Window window, Source source) {
    if (source == null) {
      return sources.containsKey(claim.sourceRef())
          ? Reason.SOURCE_AMBIGUOUS
          : Reason.SOURCE_MISSING;
    }
    Activity expected = claim.activity();
    Activity observed = source.activity();
    if (!expected.ownerScope().equals(observed.ownerScope())) {
      return Reason.SCOPE_CONFLICT;
    }
    if (!expected.equals(observed)) {
      return Reason.ACTIVITY_MISMATCH;
    }
    if (source.clock() == null
        || claim.clock() == null
        || !window.clock().equals(source.clock())
        || !window.clock().equals(claim.clock())) {
      return Reason.CLOCK_UNVERIFIED;
    }
    if (!Objects.equals(claim.startMs(), source.startMs())
        || !Objects.equals(claim.endMs(), source.endMs())) {
      return Reason.BOUNDARY_MISMATCH;
    }
    if (claim.startMs() == null) {
      return Reason.START_MISSING;
    }
    return claim.endMs() != null && claim.endMs() < claim.startMs()
        ? Reason.REVERSED_INTERVAL
        : null;
  }

  /**
   * 作用域使用完整身份，包含来源、命名空间及执行上下文。
   *
   * @param activityId 当前快照中唯一的活动标识
   * @param origin 客户端或证据来源身份
   * @param kind 被选中单独统计的活动类别
   * @param ownerScope 当前对象的独占归属作用域
   * @param level 分析层级，避免把父范围和子活动混加
   */
  public record Activity(
      String activityId, String origin, String kind, String ownerScope, int level) {
    /** 活动必须有完整身份。 */
    public Activity {
      Objects.requireNonNull(activityId);
      Objects.requireNonNull(origin);
      Objects.requireNonNull(kind);
      Objects.requireNonNull(ownerScope);
      if (level < 0) {
        throw new IllegalArgumentException("Negative analysis level");
      }
    }
  }

  /**
   * 时钟使用可信身份，不以显示标签或时间单位认定可比。
   *
   * @param clock 可比较且已经核实的来源时钟
   * @param fromMs 半开窗口的包含端点，单位毫秒
   * @param toMs 半开窗口的排除端点，单位毫秒
   */
  public record Window(String clock, long fromMs, long toMs) {
    /** 窗口必须在同一可信时钟上且有界。 */
    public Window {
      if (clock == null || clock.isBlank() || fromMs >= toMs) {
        throw new IllegalArgumentException(
            "Expected a named clock and a nonempty half-open window");
      }
      Math.subtractExact(toMs, fromMs);
    }

    boolean contains(long time) {
      return fromMs <= time && time < toMs;
    }
  }

  /**
   * 待核对的投影时间声明。
   *
   * @param sourceRef 当前内容快照内对应的证据位置
   * @param activity 已选活动的身份与归属
   * @param clock 待核验声明引用的时钟
   * @param startMs 投影声明的原始开始值，缺失为空
   * @param endMs 投影声明的原始结束值，缺失为空
   */
  public record Claim(String sourceRef, Activity activity, String clock, Long startMs, Long endMs) {
    /** 保留投影声称的来源和活动身份。 */
    public Claim {
      Objects.requireNonNull(sourceRef);
      Objects.requireNonNull(activity);
    }
  }

  /**
   * 独立回读的来源记录；无法核实时，时钟或起止用空值。
   *
   * @param sourceRef 当前内容快照内对应的证据位置
   * @param activity 已选活动的身份与归属
   * @param clock 可比较且已经核实的来源时钟
   * @param startMs 来源内容明确记录的开始值，缺失为空
   * @param endMs 来源内容明确记录的结束值，缺失为空
   */
  public record Source(
      String sourceRef, Activity activity, String clock, Long startMs, Long endMs) {
    /** 保留从快照读出的来源和活动身份。 */
    public Source {
      Objects.requireNonNull(sourceRef);
      Objects.requireNonNull(activity);
    }
  }

  /** 区分可绘区间、可信时间点和未计入。 */
  public enum Status {
    INTERVAL,
    POINT,
    EXCLUDED
  }

  /** 观察项未纳入耗时统计的原因。 */
  public enum Reason {
    SOURCE_MISSING,
    SOURCE_AMBIGUOUS,
    SCOPE_CONFLICT,
    ACTIVITY_MISMATCH,
    CLOCK_UNVERIFIED,
    BOUNDARY_MISMATCH,
    START_MISSING,
    REVERSED_INTERVAL,
    END_MISSING,
    OUTSIDE_WINDOW
  }

  /** 各时间视图共用的核实及裁剪结果。 */
  public sealed interface Result permits VerifiedResult {
    /** 索引快照版本。 */
    String revision();

    /** 来源证据在快照中的位置。 */
    String sourceRef();

    /** 原查询指定的活动。 */
    Activity activity();

    /** 分析使用的可信时钟和窗口。 */
    Window window();

    /** 决定哪些坐标可用于绘制。 */
    Status status();

    /** 耗时缺失原因；有效区间无原因。 */
    Reason reason();

    /** 裁剪后起点或可信时间点，未计入时为空。 */
    Long startMs();

    /** 裁剪后终点，非区间时为空。 */
    Long endMs();

    /** 时长可为真实零，时间点和未计入项无时长。 */
    default OptionalLong durationMs() {
      return status() == Status.INTERVAL
          ? OptionalLong.of(endMs() - startMs())
          : OptionalLong.empty();
    }
  }

  /**
   * 仅由核实器签发，避免调用方绕过核实。
   *
   * @param revision 冻结索引或隔离导入内容的修订
   * @param sourceRef 当前内容快照内对应的证据位置
   * @param activity 已选活动的身份与归属
   * @param window 计算采用的半开时间范围
   * @param status 有效区间、可信时间点或未计入的核验结果
   * @param reason 时间点或未计入的原因，完整区间无此字段
   * @param startMs 窗口内起始坐标或可信时间点
   * @param endMs 窗口内结束坐标，非区间时为空
   */
  private record VerifiedResult(
      String revision,
      String sourceRef,
      Activity activity,
      Window window,
      Status status,
      Reason reason,
      Long startMs,
      Long endMs)
      implements Result {}
}
