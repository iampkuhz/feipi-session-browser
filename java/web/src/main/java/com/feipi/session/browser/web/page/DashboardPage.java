package com.feipi.session.browser.web.page;

import com.feipi.session.browser.application.SessionListUseCase;
import com.feipi.session.browser.index.api.IndexQueryException;
import com.feipi.session.browser.web.IndexSnapshotGuard;
import com.feipi.session.browser.web.template.PebbleEnvironment;
import io.javalin.http.BadRequestResponse;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 同时渲染 Dashboard 数据与使用相同选择条件的 Sessions 链接。 */
public final class DashboardPage {
  private static final Logger LOG = LoggerFactory.getLogger(DashboardPage.class);
  private static final Set<String> AGENT_SCOPES = Set.of("claude-code", "qoder", "codex");
  private final SessionListUseCase sessions;
  private final PebbleEnvironment templates;

  /** 复用 Sessions 的计数入口，发布代检查由页面路由负责。 */
  public DashboardPage(SessionListUseCase sessions, PebbleEnvironment templates) {
    this.sessions = Objects.requireNonNull(sessions);
    this.templates = Objects.requireNonNull(templates);
  }

  /** 处理 GET / 或 GET /dashboard 请求。 */
  public void handle(Context ctx) {
    var params = SessionsPage.flatQueryParams(ctx);
    String agent = params.getOrDefault("agent", "all");
    if (!AGENT_SCOPES.contains(agent)) agent = "all";
    var grain = Grain.parse(params.get("grain"));
    LocalDate today = LocalDate.now(ZoneOffset.UTC);
    LocalDate through = QueryParams.date(params, "to");
    if (through == null) through = today;
    if (through.isAfter(today) || through.getYear() < 1) {
      throw new BadRequestResponse("Choose a calendar date through today (UTC).");
    }

    try {
      var ranges = new ArrayList<Map<String, String>>(grain.buckets + 1);
      LocalDate lastStart = grain.startAt(through);
      LocalDate start = grain.shift(lastStart, 1 - grain.buckets);
      LocalDate first = start;
      for (int index = 0; index < grain.buckets; index++) {
        LocalDate next = grain.shift(start, 1);
        LocalDate end = index == grain.buckets - 1 ? through : next.minusDays(1);
        ranges.add(range(agent, start, end));
        start = next;
      }
      var failures = new HashMap<>(range(agent, first, through));
      failures.put("status", "tool-failure");
      ranges.add(failures);
      var counts =
          sessions.countByFilter(
              ranges.stream().map(QueryParams::parseSessionsPageFilter).toList());
      var buckets = new ArrayList<Map<String, Object>>(grain.buckets);
      long peak = 0;
      for (int index = 0; index < grain.buckets; index++) {
        Map<String, String> selection = ranges.get(index);
        long count = counts.get(index);
        peak = Math.max(peak, count);
        buckets.add(
            Map.of(
                "from",
                selection.get("from"),
                "to",
                selection.get("to"),
                "count",
                count,
                "label",
                selection.get("from").substring(5),
                "href",
                QueryParams.sessionsUrl(selection)));
      }

      var model = new HashMap<String, Object>();
      model.put(
          IndexSnapshotGuard.PAGE_GENERATION, ctx.attribute(IndexSnapshotGuard.PAGE_GENERATION));
      model.put("active_page", "dashboard");
      model.put("agent_scope", agent);
      model.put("grain", grain.key);
      model.put("from", first.toString());
      model.put("to", through.toString());
      model.put("today", today.toString());
      model.put("buckets", buckets);
      model.put("peak", peak);
      model.put("affected_sessions", counts.get(grain.buckets));
      model.put("failure_url", QueryParams.sessionsUrl(failures));
      ctx.html(templates.render("dashboard.html", model));
    } catch (IndexQueryException e) {
      LOG.error("Dashboard 查询失败", e);
      ctx.status(HttpStatus.INTERNAL_SERVER_ERROR)
          .html(
              templates.render(
                  "error.html", Map.of("error", "查询 Dashboard 数据失败", "active_page", "dashboard")));
    }
  }

  private static Map<String, String> range(String agent, LocalDate from, LocalDate through) {
    return Map.of("agent", agent, "from", from.toString(), "to", through.toString());
  }

  /** 窗口从 UTC 自然日、周一或月初开始，最后一个桶可以截短。 */
  private enum Grain {
    DAY("day", 30),
    WEEK("week", 20),
    MONTH("month", 12);

    private final String key;
    private final int buckets;

    Grain(String key, int buckets) {
      this.key = key;
      this.buckets = buckets;
    }

    static Grain parse(String value) {
      if (WEEK.key.equals(value)) return WEEK;
      if (MONTH.key.equals(value)) return MONTH;
      return DAY;
    }

    LocalDate startAt(LocalDate date) {
      return switch (this) {
        case DAY -> date;
        case WEEK -> date.minusDays(date.getDayOfWeek().getValue() - 1L);
        case MONTH -> date.withDayOfMonth(1);
      };
    }

    LocalDate shift(LocalDate date, int count) {
      return switch (this) {
        case DAY -> date.plusDays(count);
        case WEEK -> date.plusWeeks(count);
        case MONTH -> date.plusMonths(count);
      };
    }
  }
}
