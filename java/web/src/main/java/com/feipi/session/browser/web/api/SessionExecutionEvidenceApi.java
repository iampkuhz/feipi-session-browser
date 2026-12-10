package com.feipi.session.browser.web.api;

import com.feipi.session.browser.application.analysis.ExecutionTime;
import com.feipi.session.browser.application.analysis.SessionEvidenceLedger;
import com.feipi.session.browser.application.analysis.SessionTaskTimeline;
import com.feipi.session.browser.application.analysis.TimeEvidence;
import com.feipi.session.browser.domain.normalized.NormalizedSessionContent;
import com.feipi.session.browser.web.IndexSnapshotGuard;
import com.feipi.session.browser.web.api.ApiResponses.ApiErrorResponse;
import com.feipi.session.browser.web.api.SessionDetailApiHandler.LoadedDetail;
import io.javalin.http.Context;
import java.io.IOException;
import java.util.List;

/** 执行分析的只读、按当前会话快照隔离的聚合入口。 */
final class SessionExecutionEvidenceApi {
  private SessionExecutionEvidenceApi() {}

  static void ledger(Context ctx, LoadedDetail loaded) {
    var content = content(ctx, loaded);
    if (content == null) return;
    try {
      ctx.json(
          SessionEvidenceLedger.read(
              content,
              Integer.parseInt(ctx.queryParam("fromCall")),
              Integer.parseInt(ctx.queryParam("toCall"))));
    } catch (IllegalArgumentException | ArithmeticException invalid) {
      invalid(ctx);
    } catch (IOException unavailable) {
      unavailable(ctx);
    }
  }

  static void timeline(Context ctx, LoadedDetail loaded) {
    var content = content(ctx, loaded);
    if (content == null) return;
    String revision = ctx.attribute(IndexSnapshotGuard.PAGE_GENERATION);
    if (revision == null) revision = loaded.annotated().detail().cacheKey();
    try {
      long from = Long.parseLong(ctx.queryParam("fromMs"));
      long to = Long.parseLong(ctx.queryParam("toMs"));
      String owner = ctx.queryParam("scope") == null ? "main" : ctx.queryParam("scope");
      String scope =
          List.of(loaded.apiBase(), owner, Long.toString(from), Long.toString(to)).toString();
      String cursor = ctx.queryParam("cursor");
      int offset =
          cursor == null
              ? 0
              : Integer.parseInt(SessionContentCursor.open(cursor, scope, revision).getFirst());
      var view = SessionTaskTimeline.read(content, revision, owner, from, to);
      ctx.json(
          page(view, offset, scope, revision, ctx.queryParam("first"), ctx.queryParam("second")));
    } catch (SessionContentCursor.StaleHandleException stale) {
      ctx.status(409).json(new ApiErrorResponse("time_window_stale", "索引已更新，请重新取窗口"));
    } catch (IllegalArgumentException | ArithmeticException invalid) {
      invalid(ctx);
    } catch (IOException unavailable) {
      unavailable(ctx);
    }
  }

  private static TimePage page(
      SessionTaskTimeline.View view,
      int offset,
      String scope,
      String revision,
      String first,
      String second) {
    var active =
        view.activities().stream()
            .filter(item -> item.reason() != TimeEvidence.Reason.OUTSIDE_WINDOW)
            .toList();
    if (offset < 0 || offset > active.size()) throw new IllegalArgumentException("invalid offset");
    int end = Math.min(offset + 100, active.size());
    String next =
        end == active.size()
            ? null
            : SessionContentCursor.seal(scope, revision, List.of(Integer.toString(end)));
    var summary = view.summary();
    var distribution = view.distribution();
    var items =
        active.subList(offset, end).stream()
            .map(result -> activity(result, summary.totals().orElse(null)))
            .toList();
    return new TimePage(
        new SummaryView(
            summary.cohort(),
            summary.counts(),
            summary
                .totals()
                .map(
                    totals ->
                        new TotalsView(
                            totals.spanMs(),
                            totals.activitySumMs(),
                            totals.coverageMs(),
                            totals.uncoveredSpanMs()))
                .orElse(null)),
        new DistributionView(
            distribution.counts(),
            number(distribution.shortestMs()),
            number(distribution.longestMs()),
            number(distribution.p50Ms()),
            number(distribution.p95Ms())),
        items,
        active.size(),
        next,
        view.unclassifiedRecords(),
        view.budgetLimited(),
        pair(active, first, second));
  }

  private static ActivityView activity(TimeEvidence.Result result, ExecutionTime.Totals totals) {
    String id = result.activity().activityId();
    return new ActivityView(
        result.activity(),
        result.sourceRef(),
        result.status(),
        result.reason(),
        result.startMs(),
        result.endMs(),
        number(result.durationMs()),
        totals == null ? null : totals.exclusiveMs().get(id));
  }

  private static Long number(java.util.OptionalLong amount) {
    return amount.isPresent() ? amount.getAsLong() : null;
  }

  private static ExecutionTime.Pair pair(
      List<TimeEvidence.Result> results, String first, String second) {
    if (first == null && second == null) return null;
    if (first == null || second == null || first.equals(second))
      throw new IllegalArgumentException("choose two distinct activities");
    return ExecutionTime.compare(find(results, first), find(results, second)).pair().orElse(null);
  }

  private static TimeEvidence.Result find(List<TimeEvidence.Result> results, String id) {
    return results.stream()
        .filter(item -> id.equals(item.activity().activityId()))
        .findFirst()
        .orElseThrow(() -> new IllegalArgumentException("unknown activity in this window"));
  }

  private static NormalizedSessionContent content(Context ctx, LoadedDetail loaded) {
    ctx.header("Cache-Control", "no-store");
    var frozen = loaded.annotated();
    if (frozen.content() != null) return frozen.content();
    if (frozen.artifact() != null) return NormalizedSessionContent.fromArtifact(frozen.artifact());
    ctx.status(409).json(new ApiErrorResponse("evidence_not_indexed", "此会话没有可用的冻结制品"));
    return null;
  }

  private static void invalid(Context ctx) {
    ctx.status(400).json(new ApiErrorResponse("invalid_evidence_window", "窗口、范围或锚点无效"));
  }

  private static void unavailable(Context ctx) {
    ctx.status(503).json(new ApiErrorResponse("evidence_unreadable", "所选会话的冻结来源暂不可读"));
  }

  /**
   * 全窗口时间聚合。
   *
   * @param cohort 共同修订、时钟、窗口及作用域限定的样本组
   * @param counts 有效与未计入的分项样本数
   * @param totals 仅由有效区间得出的窗口统计，无样本时为空
   */
  record SummaryView(ExecutionTime.Cohort cohort, ExecutionTime.Counts counts, TotalsView totals) {}

  /**
   * 时间量以毫秒为单位；未覆盖不等同等待。
   *
   * @param spanMs 窗口内有效活动首尾跨度，单位毫秒
   * @param activitySumMs 各有效区间的毫秒耗时之和，可以大于跨度
   * @param coverageMs 有效活动区间并集的毫秒长度
   * @param uncoveredSpanMs 首尾跨度减覆盖，仅指未观察到活动
   */
  record TotalsView(long spanMs, long activitySumMs, long coverageMs, long uncoveredSpanMs) {}

  /**
   * 空的分位数表示未达对应样本门槛。
   *
   * @param counts 有效与未计入的分项样本数
   * @param shortestMs 样本中的最短有效区间，可为真零
   * @param longestMs 样本中的最长有效区间，缺样本时为空
   * @param p50Ms 最近秩中位数，少于五条有效样本不提供
   * @param p95Ms 最近秩百分位，少于二十条有效样本不提供
   */
  record DistributionView(
      ExecutionTime.Counts counts, Long shortestMs, Long longestMs, Long p50Ms, Long p95Ms) {}

  /**
   * 排它耗时由整个同层窗口计算，不由当前活动页估计。
   *
   * @param activity 已选活动的身份与归属
   * @param sourceRef 当前内容快照内对应的证据位置
   * @param status 有效区间、可信时间点或未计入的核验结果
   * @param reason 时间点或未计入的原因，完整区间无此字段
   * @param startMs 窗口内起始坐标或可信时间点
   * @param endMs 窗口内结束坐标，非区间时为空
   * @param durationMs 有效活动的毫秒长度，时间点和缺测为空
   * @param exclusiveMs 该项扣除同层其他活动覆盖后的毫秒数
   */
  record ActivityView(
      TimeEvidence.Activity activity,
      String sourceRef,
      TimeEvidence.Status status,
      TimeEvidence.Reason reason,
      Long startMs,
      Long endMs,
      Long durationMs,
      Long exclusiveMs) {}

  /**
   * 时长分布与统计覆盖整个窗口；活动详情可分页。
   *
   * @param summary 同一修订和窗口的活动覆盖及样本摘要
   * @param distribution 用全窗口样本计算的时长分布
   * @param activities 当前页的活动核验结果
   * @param total 符合窗口的活动总数，不限当前页
   * @param nextCursor 绑定查询和快照的下一页游标，到末尾为空
   * @param unclassifiedRecords 无法形成独立活动身份的来源记录数
   * @param budgetLimited 是否达到来源记录预算
   * @param comparison 两项区间均有效时的成对统计
   */
  record TimePage(
      SummaryView summary,
      DistributionView distribution,
      List<ActivityView> activities,
      int total,
      String nextCursor,
      int unclassifiedRecords,
      boolean budgetLimited,
      ExecutionTime.Pair comparison) {}
}
