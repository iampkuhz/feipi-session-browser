package com.feipi.session.browser.web.page;

import com.feipi.session.browser.application.SessionDetailUseCase;
import com.feipi.session.browser.application.imports.ImportedSessionUseCase;
import com.feipi.session.browser.web.IndexSnapshotGuard;
import com.feipi.session.browser.web.model.SessionDetailRequest;
import com.feipi.session.browser.web.template.PebbleEnvironment;
import io.javalin.http.Context;
import io.javalin.http.NotFoundResponse;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;

/** 执行分析 HTML 外壳；冻结窗口、证据与关系继续由既有局部 API 提供。 */
public final class ExecutionAnalysisPage {
  private final SessionDetailUseCase sessions;
  private final PebbleEnvironment templates;

  /** 接线个人索引的会话存在性检查和共享页面模板。 */
  public ExecutionAnalysisPage(SessionDetailUseCase sessions, PebbleEnvironment templates) {
    this.sessions = sessions;
    this.templates = templates;
  }

  /** 验证个人索引中的会话身份，不为打开外壳读取原始正文。 */
  public void personal(Context ctx) {
    var request =
        SessionDetailRequest.from(ctx, ctx.pathParam("agent"), ctx.pathParam("sessionId"));
    if (!sessions.hasIndexedSession(request.sessionKey())) throw new NotFoundResponse();
    render(
        ctx,
        "/sessions/" + encode(request.decodedAgent()) + "/" + encode(request.decodedSessionId()),
        false);
  }

  /** 验证独立导入身份，不回退到个人索引。 */
  public void imported(Context ctx, ImportedSessionUseCase imports) {
    String id = ctx.pathParam("importId");
    if (imports.find(id).isEmpty()) throw new NotFoundResponse();
    render(ctx, "/imports/" + encode(id), true);
  }

  private void render(Context ctx, String detailPath, boolean imported) {
    var model = new HashMap<String, Object>();
    String listPath = imported ? "/imports" : QueryParams.sessionsReturnUrl(ctx.queryParam("back"));
    model.put("active_page", imported ? "imports" : "sessions");
    model.put("list_path", listPath.isEmpty() ? "/sessions" : listPath);
    model.put("detail_path", detailPath);
    model.put("api_base", "/api" + detailPath);
    model.put(
        IndexSnapshotGuard.PAGE_GENERATION, ctx.attribute(IndexSnapshotGuard.PAGE_GENERATION));
    ctx.html(templates.render("execution-analysis.html", model));
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
  }
}
