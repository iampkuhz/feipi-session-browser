package com.feipi.session.browser.web.api;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.feipi.session.browser.application.sessiondetail.SessionEvidenceSearch;
import com.feipi.session.browser.application.sessiondetail.SessionEvidenceSearch.Field;
import com.feipi.session.browser.application.sessiondetail.SessionEvidenceSearch.Hit;
import com.feipi.session.browser.domain.normalized.NormalizedSessionContent;
import com.feipi.session.browser.web.IndexSnapshotGuard;
import com.feipi.session.browser.web.api.ApiResponses.ApiErrorResponse;
import com.feipi.session.browser.web.api.SessionDetailApiHandler.LoadedDetail;
import io.javalin.http.Context;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/** 仅为已经选定的个人或导入会话提供本地正文检索。 */
final class SessionEvidenceSearchApi {
  private static final int MAX_BODY_BYTES = 4096;
  private static final ObjectMapper JSON =
      new ObjectMapper()
          .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

  private SessionEvidenceSearchApi() {}

  static void handle(Context ctx, Supplier<LoadedDetail> load) {
    ctx.header("Cache-Control", "no-store");
    if (!ImportedSessionApiHandler.sameOrigin(ctx, false)
        || "cross-site".equals(ctx.header("Sec-Fetch-Site"))) {
      error(ctx, 403, "origin_forbidden", "不允许跨源正文检索");
      return;
    }
    SearchBody body;
    SessionEvidenceSearch.Query query;
    try {
      body = parse(ctx);
      query =
          new SessionEvidenceSearch.Query(
              body.needle(), body.fields(), body.fromCall(), body.toCall(), body.limit());
    } catch (IOException | IllegalArgumentException | NullPointerException invalid) {
      error(ctx, 400, "invalid_search", "使用 JSON 提供检索字段、正文词和明确的调用窗口");
      return;
    }
    var loaded = load.get();
    if (loaded != null) read(ctx, loaded, body.cursor(), query);
  }

  private static SearchBody parse(Context ctx) throws IOException {
    String contentType = ctx.req().getContentType();
    if (ctx.req().getQueryString() != null
        || contentType == null
        || !"application/json".equalsIgnoreCase(contentType.split(";", 2)[0].strip())) {
      throw new IllegalArgumentException("JSON body required");
    }
    byte[] bytes = ctx.req().getInputStream().readNBytes(MAX_BODY_BYTES + 1);
    if (bytes.length > MAX_BODY_BYTES) throw new IllegalArgumentException("search body too large");
    return JSON.readValue(bytes, SearchBody.class);
  }

  private static void read(
      Context ctx, LoadedDetail loaded, String cursor, SessionEvidenceSearch.Query query) {
    var detail = loaded.annotated();
    var content = detail.content();
    if (content == null && detail.artifact() != null)
      content = NormalizedSessionContent.fromArtifact(detail.artifact());
    if (content == null) {
      error(ctx, 409, "evidence_not_indexed", "此会话没有可检索的冻结制品");
      return;
    }
    String generation = ctx.attribute(IndexSnapshotGuard.PAGE_GENERATION);
    String revision = generation == null ? detail.detail().cacheKey() : generation;
    String scope = scope(loaded, query);
    try {
      long offset =
          cursor == null
              ? 0
              : Long.parseLong(SessionContentCursor.open(cursor, scope, revision).getFirst());
      var page = SessionEvidenceSearch.read(content, query, offset);
      String next =
          page.nextOffset() == null
              ? null
              : SessionContentCursor.seal(scope, revision, List.of(page.nextOffset().toString()));
      ctx.json(
          new SearchPage(
              loaded.echo().agent(),
              loaded.echo().sessionId(),
              loaded.apiBase(),
              revision,
              query.fromCall(),
              query.toCall(),
              page.hits().stream().map(hit -> link(loaded, generation, hit)).toList(),
              page.matched(),
              next,
              page.incomplete()));
    } catch (SessionContentCursor.StaleHandleException stale) {
      error(ctx, 409, "search_window_stale", "索引已更新，请重新取检索窗口");
    } catch (IllegalArgumentException invalid) {
      error(ctx, 400, "invalid_search_cursor", "游标与本次检索窗口不符");
    } catch (IOException unavailable) {
      error(ctx, 503, "evidence_unreadable", "所选会话的冻结来源暂不可读");
    }
  }

  private static LocatedHit link(LoadedDetail loaded, String generation, Hit hit) {
    String payload = loaded.apiBase() + "/payload/" + ApiQueryParams.url(hit.payloadId());
    String relations =
        hit.field() != Field.TOOL_RESULT
            ? null
            : SessionLocalResultPayload.occurrenceLink(
                loaded.apiBase(),
                generation,
                loaded.annotated().detail().cacheKey(),
                hit.payloadId(),
                hit.occurrenceId());
    return new LocatedHit(hit, payload, relations);
  }

  private static String scope(LoadedDetail loaded, SessionEvidenceSearch.Query query) {
    return loaded.apiBase()
        + "|evidence-search|"
        + query.fromCall()
        + ":"
        + query.toCall()
        + ":"
        + query.limit()
        + ":"
        + query.fields().stream().sorted().toList()
        + ":"
        + query.needle();
  }

  private static void error(Context ctx, int status, String code, String message) {
    ctx.status(status).json(new ApiErrorResponse(code, message));
  }

  /**
   * 查询正文只通过请求体传递。
   *
   * @param needle 仅保留在本机请求体中的查找词
   * @param fields 当前检索明确选中的字段种类
   * @param fromCall 窗口包含的第一个调用序号
   * @param toCall 排除在窗口外的第一个调用序号
   * @param limit 每页返回命中的上限
   * @param cursor 绑定查询和快照的分页句柄，首次查询为空
   */
  record SearchBody(
      String needle, Set<Field> fields, int fromCall, int toCall, int limit, String cursor) {}

  /**
   * 搜索命中只携带证据位置、载荷和已证实的关系读取入口。
   *
   * @param anchor 命中的调用、字段和源位置
   * @param payloadPath 当前范围内的载荷入口
   * @param relationsPath 精确 occurrence 的已验证关系入口
   */
  record LocatedHit(Hit anchor, String payloadPath, String relationsPath) {}

  /**
   * 不回显词或命中正文；定位符限定为当前导入/个人快照。
   *
   * @param agent 数据来源客户端
   * @param sessionId 禁止跨域使用的选定会话或导入标识
   * @param scope 个人或导入资源的隔离入口
   * @param revision 冻结索引或隔离导入内容的修订
   * @param fromCall 窗口包含的第一个调用序号
   * @param toCall 排除在窗口外的第一个调用序号
   * @param hits 本页按来源位置排序的命中
   * @param matched 所选窗口内已确认的命中数
   * @param nextCursor 绑定查询和快照的下一页游标，到末尾为空
   * @param incomplete 不能完整检索窗口的各项原因
   */
  record SearchPage(
      String agent,
      String sessionId,
      String scope,
      String revision,
      int fromCall,
      int toCall,
      List<LocatedHit> hits,
      long matched,
      String nextCursor,
      List<String> incomplete) {}
}
