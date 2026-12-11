package com.feipi.session.browser.web.api;

import com.feipi.session.browser.application.analysis.ExecutionTime;
import com.feipi.session.browser.application.analysis.SessionEvidenceLedger;
import com.feipi.session.browser.application.analysis.SessionResourceTime;
import com.feipi.session.browser.application.analysis.SessionTaskTimeline;
import com.feipi.session.browser.application.analysis.TimeEvidence;
import com.feipi.session.browser.domain.normalized.NormalizedSessionContent;
import com.feipi.session.browser.web.IndexSnapshotGuard;
import com.feipi.session.browser.web.api.ApiResponses.ApiErrorResponse;
import com.feipi.session.browser.web.api.SessionDetailApiHandler.LoadedDetail;
import io.javalin.http.Context;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/** 执行分析的只读、按当前会话快照隔离的聚合入口。 */
final class SessionExecutionEvidenceApi {
  private SessionExecutionEvidenceApi() {}

  static void ledger(Context ctx, LoadedDetail loaded) {
    var content = content(ctx, loaded);
    if (content == null) return;
    try {
      var activity =
          new SessionActivitySourceApi(
              loaded, content, ctx.attribute(IndexSnapshotGuard.PAGE_GENERATION));
      String source = ctx.queryParam("source");
      if (source != null) {
        ctx.json(activity.source(source));
      } else {
        var ledger =
            SessionEvidenceLedger.read(
                content,
                Integer.parseInt(ctx.queryParam("fromCall")),
                Integer.parseInt(ctx.queryParam("toCall")));
        ctx.json(activity.links(ledger));
      }
    } catch (SessionContentCursor.StaleHandleException stale) {
      ctx.status(409).json(new ApiErrorResponse("evidence_source_stale", "索引已更新，请重新定位来源"));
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
      String owner = ctx.queryParam("scope") == null ? "main" : ctx.queryParam("scope");
      String source = ctx.queryParam("source");
      if (source != null) {
        var ref = SessionContentCursor.open(source, sourceScope(loaded.apiBase(), owner), revision);
        if (ref.size() != 1) throw new IllegalArgumentException("invalid source handle");
        ctx.json(SessionTaskTimeline.source(content, owner, ref.getFirst()));
        return;
      }
      long from = Long.parseLong(ctx.queryParam("fromMs"));
      long to = Long.parseLong(ctx.queryParam("toMs"));
      var window = new TimelineWindow(revision, owner, from, to);
      String secondScope =
          ctx.queryParam("secondScope") == null ? owner : ctx.queryParam("secondScope");
      var endpoints = new Endpoints(ctx.queryParam("first"), secondScope, ctx.queryParam("second"));
      if (!secondScope.equals(owner) && (endpoints.first() == null || endpoints.second() == null))
        throw new IllegalArgumentException("comparison scope requires both activity anchors");
      if (ctx.queryParam("resourceKind") != null) {
        SessionResourceTimeApi.send(ctx, loaded, content, window, endpoints);
        return;
      }
      String scope =
          List.of(loaded.apiBase(), owner, Long.toString(from), Long.toString(to)).toString();
      String cursor = ctx.queryParam("cursor");
      int offset =
          cursor == null
              ? 0
              : Integer.parseInt(SessionContentCursor.open(cursor, scope, revision).getFirst());
      var view = SessionTaskTimeline.read(content, revision, owner, secondScope, from, to);
      var compared = compare(content, window, endpoints, view.comparisonActivities());
      ctx.json(page(view, offset, scope, revision, compared, loaded.apiBase()));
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
      ExecutionTime.Comparison compared,
      String base) {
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
    var exclusive = summary.totals().map(ExecutionTime.Totals::exclusiveMs).orElseGet(Map::of);
    var items =
        active.subList(offset, end).stream()
            .map(result -> activity(result, exclusive, base))
            .toList();
    return new TimePage(
        summary(summary),
        distribution(distribution),
        items,
        active.size(),
        next,
        view.unclassifiedRecords(),
        view.budgetLimited(),
        compared == null ? null : compared.pair().orElse(null),
        comparisonEvidence(compared, base));
  }

  static SummaryView summary(ExecutionTime.Summary summary) {
    return new SummaryView(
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
            .orElse(null));
  }

  static DistributionView distribution(ExecutionTime.Distribution distribution) {
    return new DistributionView(
        distribution.counts(),
        number(distribution.shortestMs()),
        number(distribution.longestMs()),
        number(distribution.p50Ms()),
        number(distribution.p95Ms()));
  }

  static ActivityView activity(
      TimeEvidence.Result result, Map<String, Long> exclusive, String base) {
    String id = result.activity().activityId();
    String owner = result.activity().ownerScope();
    var links =
        java.util.Arrays.stream(result.sourceRef().split("\\+"))
            .filter(ref -> ref.matches("execution-(?:time|capture):[0-9]+"))
            .map(
                ref ->
                    base
                        + "/evidence/timeline?scope="
                        + ApiQueryParams.url(owner)
                        + "&source="
                        + ApiQueryParams.url(
                            SessionContentCursor.seal(
                                sourceScope(base, owner), result.revision(), List.of(ref))))
            .toList();
    return new ActivityView(
        result.activity(),
        result.sourceRef(),
        result.status(),
        result.reason(),
        result.startMs(),
        result.endMs(),
        number(result.durationMs()),
        exclusive.get(id),
        links);
  }

  private static String sourceScope(String base, String owner) {
    return base + "|task-source|" + owner;
  }

  private static Long number(java.util.OptionalLong amount) {
    return amount.isPresent() ? amount.getAsLong() : null;
  }

  /**
   * 供同一窗口核验的两个活动锚点，不改变当前分页或主作用域。
   *
   * @param first 主作用域活动标识
   * @param secondScope 第二端的拥有作用域
   * @param second 第二端活动标识
   */
  record Endpoints(String first, String secondScope, String second) {}

  /**
   * 当前快照内共用的半开时间窗。
   *
   * @param revision 冻结索引身份
   * @param owner 第一端的拥有作用域
   * @param from 窗口起点
   * @param to 窗口的排他终点
   */
  record TimelineWindow(String revision, String owner, long from, long to) {
    List<TimeEvidence.Result> resources(NormalizedSessionContent content, String scope)
        throws IOException {
      return SessionResourceTime.comparisonActivities(content, revision, scope, from, to);
    }
  }

  static ExecutionTime.Comparison compare(
      NormalizedSessionContent content,
      TimelineWindow window,
      Endpoints endpoints,
      List<TimeEvidence.Result> loadedTasks)
      throws IOException {
    String first = endpoints.first(), second = endpoints.second();
    if (first == null && second == null) return null;
    if (first == null || second == null || first.equals(second))
      throw new IllegalArgumentException("choose two distinct activities");
    String owner = window.owner(), secondOwner = endpoints.secondScope();
    boolean firstResource = first.startsWith("execution-capture:");
    boolean secondResource = second.startsWith("execution-capture:");
    List<TimeEvidence.Result> tasks = loadedTasks;
    if (tasks == null && (!firstResource || !secondResource)) {
      tasks =
          SessionTaskTimeline.read(
                  content, window.revision(), owner, secondOwner, window.from(), window.to())
              .comparisonActivities();
    }
    var firstItems = firstResource ? window.resources(content, owner) : tasks;
    var secondItems =
        !secondResource
            ? tasks
            : firstResource && secondOwner.equals(owner)
                ? firstItems
                : window.resources(content, secondOwner);
    return ExecutionTime.compare(
        find(firstItems, owner, first), find(secondItems, secondOwner, second));
  }

  static ComparisonEvidence comparisonEvidence(ExecutionTime.Comparison compared, String base) {
    return compared == null
        ? null
        : new ComparisonEvidence(
            compared.commonWindow(),
            activity(compared.first(), Map.of(), base),
            activity(compared.second(), Map.of(), base));
  }

  private static TimeEvidence.Result find(
      List<TimeEvidence.Result> results, String scope, String id) {
    var matches =
        results.stream()
            .filter(
                item ->
                    scope.equals(item.activity().ownerScope())
                        && id.equals(item.activity().activityId()))
            .filter(item -> item.reason() != TimeEvidence.Reason.OUTSIDE_WINDOW)
            .limit(2)
            .toList();
    if (matches.size() != 1)
      throw new IllegalArgumentException("unknown or ambiguous activity in this window");
    return matches.getFirst();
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
   * @param sourcePaths 每个明示端点的同快照证据导航
   */
  record ActivityView(
      TimeEvidence.Activity activity,
      String sourceRef,
      TimeEvidence.Status status,
      TimeEvidence.Reason reason,
      Long startMs,
      Long endMs,
      Long durationMs,
      Long exclusiveMs,
      List<String> sourcePaths) {}

  /**
   * 两端独立核验状态，不因缺测丢掉另一端的证据。
   *
   * @param commonWindow 是否已在同一快照中使用同一比较窗口
   * @param first 第一端点及来源
   * @param second 第二端点及来源
   */
  record ComparisonEvidence(boolean commonWindow, ActivityView first, ActivityView second) {}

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
   * @param comparisonEvidence 两端的核验状态和精确位置，未选端点时为空
   */
  record TimePage(
      SummaryView summary,
      DistributionView distribution,
      List<ActivityView> activities,
      int total,
      String nextCursor,
      int unclassifiedRecords,
      boolean budgetLimited,
      ExecutionTime.Pair comparison,
      ComparisonEvidence comparisonEvidence) {}
}
