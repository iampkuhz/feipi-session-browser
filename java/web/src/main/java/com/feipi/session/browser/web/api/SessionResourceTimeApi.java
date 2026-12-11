package com.feipi.session.browser.web.api;

import com.feipi.session.browser.application.analysis.ExecutionTime;
import com.feipi.session.browser.application.analysis.SessionResourceTime;
import com.feipi.session.browser.application.analysis.TimeEvidence;
import com.feipi.session.browser.domain.normalized.NormalizedSessionContent;
import com.feipi.session.browser.web.IndexSnapshotGuard;
import com.feipi.session.browser.web.api.SessionDetailApiHandler.LoadedDetail;
import io.javalin.http.Context;
import java.io.IOException;
import java.util.List;
import java.util.Objects;

/** 资源组时间窗适配器；分页不改变其统计总体。 */
final class SessionResourceTimeApi {
  private static final int PAGE_SIZE = 20;

  private SessionResourceTimeApi() {}

  static void send(
      Context ctx,
      LoadedDetail loaded,
      NormalizedSessionContent content,
      String revision,
      String scope,
      long from,
      long to)
      throws IOException {
    String kind = ctx.queryParam("resourceKind");
    String key = ctx.queryParam("resourceKey");
    var view = SessionResourceTime.read(content, revision, scope, kind, key, from, to);
    String context =
        List.of(
                loaded.apiBase(),
                "resource-time",
                scope,
                kind,
                Objects.toString(key, ""),
                Long.toString(from),
                Long.toString(to))
            .toString();
    var active =
        view.members().stream()
            .filter(item -> item.time().reason() != TimeEvidence.Reason.OUTSIDE_WINDOW)
            .toList();
    String cursor = ctx.queryParam("cursor");
    int start =
        cursor == null
            ? 0
            : Integer.parseInt(SessionContentCursor.open(cursor, context, revision).getFirst());
    if (start < 0 || start > active.size())
      throw new IllegalArgumentException("invalid resource offset");
    int end = Math.min(start + PAGE_SIZE, active.size());
    String next =
        end == active.size()
            ? null
            : SessionContentCursor.seal(context, revision, List.of(Integer.toString(end)));
    var sources =
        new SessionActivitySourceApi(
            loaded, content, ctx.attribute(IndexSnapshotGuard.PAGE_GENERATION));
    var members =
        active.subList(start, end).stream()
            .map(
                member -> {
                  var origin = member.source();
                  return new ResourceMember(
                      SessionExecutionEvidenceApi.activity(
                          member.time(), view.summary().totals().orElse(null), loaded.apiBase()),
                      sources.link(origin.callId(), origin.callIndex(), origin.resource()),
                      member.captureEvent());
                })
            .toList();
    String first = ctx.queryParam("first");
    String second = ctx.queryParam("second");
    var compared = compare(active, first, second);
    ctx.json(
        new ResourcePage(
            SessionExecutionEvidenceApi.summary(view.summary()),
            SessionExecutionEvidenceApi.distribution(view.distribution()),
            members,
            active.size(),
            next,
            view.observedObservations(),
            view.unboundObservations(),
            view.ambiguousObservations(),
            view.limited(),
            compared == null ? null : compared.pair().orElse(null),
            compared == null
                ? null
                : new SessionExecutionEvidenceApi.ComparisonEvidence(
                    compared.commonWindow(),
                    SessionExecutionEvidenceApi.activity(compared.first(), null, loaded.apiBase()),
                    SessionExecutionEvidenceApi.activity(
                        compared.second(), null, loaded.apiBase()))));
  }

  private static ExecutionTime.Comparison compare(
      List<SessionResourceTime.Member> members, String first, String second) {
    if (first == null && second == null) return null;
    if (first == null || second == null || first.equals(second))
      throw new IllegalArgumentException("invalid resource comparison");
    return ExecutionTime.compare(find(members, first), find(members, second));
  }

  private static TimeEvidence.Result find(List<SessionResourceTime.Member> members, String ref) {
    return members.stream()
        .map(SessionResourceTime.Member::time)
        .filter(time -> ref.equals(time.activity().activityId()))
        .findFirst()
        .orElseThrow(() -> new IllegalArgumentException("resource outside group"));
  }

  /**
   * 同代可回查资源身份和采集位置。
   *
   * @param timing 成员的时间证据和计时状态
   * @param resource 冻结资源来源入口
   * @param captureEvent 绑定该资源的采集事件位置
   */
  record ResourceMember(
      SessionExecutionEvidenceApi.ActivityView timing,
      SessionActivitySourceApi.SourceLink resource,
      int captureEvent) {}

  /**
   * 结果按作用域和资源限定，缺测与来源数量独立。
   *
   * @param summary 所选组全窗口的时间口径
   * @param distribution 同组全窗口的统计分布
   * @param members 当前分页中的可回读成员
   * @param total 全选窗具有绑定的成员数
   * @param nextCursor 绑定当前窗口及资源组的续页游标
   * @param observedObservations 快照内已观察到的来源数
   * @param unboundObservations 没有明确绑定的来源数
   * @param ambiguousObservations 不唯一的绑定来源数
   * @param budgetLimited 来源是否因预算而不完整
   * @param comparison 可比较区间的实际重叠统计
   * @param comparisonEvidence 两个选中成员的比较凭据
   */
  record ResourcePage(
      SessionExecutionEvidenceApi.SummaryView summary,
      SessionExecutionEvidenceApi.DistributionView distribution,
      List<ResourceMember> members,
      int total,
      String nextCursor,
      int observedObservations,
      int unboundObservations,
      int ambiguousObservations,
      boolean budgetLimited,
      ExecutionTime.Pair comparison,
      SessionExecutionEvidenceApi.ComparisonEvidence comparisonEvidence) {}
}
