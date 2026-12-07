package com.feipi.session.browser.web.page;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Web 模板、样式和脚本中需要长期保留的用户可见契约。 */
@DisplayName("Web static resource contract")
class WebStaticResourceContractTest {

  /** 验收映射：DASHBOARD-CSS-001。 */
  @Test
  @DisplayName("Dashboard 不重复定义共享基础组件")
  void dashboardCssDoesNotOwnSharedPrimitives() {
    String cssWithoutComments = removeCssComments(resource("static/css/dashboard.css"));

    for (String selector :
        new String[] {
          ".btn",
          ".btn--primary",
          ".badge",
          ".badge--danger",
          ".badge--warning",
          ".badge--info",
          ".data-table",
          ".tooltip",
          ".modal"
        }) {
      assertThat(hasCssRule(cssWithoutComments, selector))
          .as("dashboard.css 不应重新定义共享选择器 %s", selector)
          .isFalse();
    }
  }

  /** 验收映射：UI-VISUAL-001。 */
  @Test
  @DisplayName("Projects 表格模板、脚本和样式使用同一 DOM 契约")
  void projectsResourcesShareOneTableContract() {
    String template = resource("templates/projects.html");
    String javascript = resource("static/js/projects.js");
    String css = resource("static/css/projects.css");

    assertThat(template)
        .contains(
            "id=\"projects-table\"",
            "data-api-rows=\"/api/projects/rows\"",
            ">Project</th>",
            ">Agents</th>",
            ">Sessions ",
            ">Tokens ",
            ">Tools ",
            ">Failed ",
            ">First Seen ",
            ">Last Active ");
    assertThat(javascript)
        .contains(
            "class=\"agents-cell\"",
            "class=\"agents-cell__inner\"",
            "class=\"token-cell\"",
            "TokenProvenance.renderCell(");
    assertThat(resource("static/js/token-provenance.js"))
        .contains(
            "tokenbar-seg",
            "token-breakdown__row",
            "line.dataset.tokenPart = key",
            "占比以当前总量为分母，包含 Output；N/A 不等于 0%。",
            "'Fresh', 'fresh'",
            "'Cache Read', 'cacheRead'",
            "'Cache Write', 'cacheWrite'",
            "'Output', 'output'");
    assertThat(cssBlock(css, ".p-projects .agents-cell"))
        .contains("vertical-align: middle;")
        .doesNotContain("display: flex");
    assertThat(cssBlock(css, ".p-projects .agents-cell__inner")).contains("display: flex;");
  }

  /** 验收映射：UI-VISUAL-011。 */
  @Test
  @DisplayName("实际字体 token 不低于可读性下限")
  void typographyTokensMeetReadableMinimums() {
    String tokens = resource("static/css/tokens.css");

    assertThat(pixelVariable(tokens, "--text-micro")).isGreaterThanOrEqualTo(10.0);
    assertThat(pixelVariable(tokens, "--text-xs")).isGreaterThanOrEqualTo(11.0);
    assertThat(pixelVariable(tokens, "--text-sm")).isGreaterThanOrEqualTo(13.0);
    assertThat(pixelVariable(tokens, "--text-base")).isGreaterThanOrEqualTo(14.0);
    assertThat(pixelVariable(tokens, "--text-lg")).isGreaterThanOrEqualTo(14.0);
    assertThat(pixelVariable(tokens, "--text-metric-sm")).isGreaterThanOrEqualTo(18.0);
    assertThat(pixelVariable(tokens, "--text-metric")).isGreaterThanOrEqualTo(22.0);
    assertThat(tokens).contains("--density-font-size:   var(--text-sm);");
  }

  /** 除了检查 token 数值，还要确认主要组件确实继承或声明了这些可读字号。表格、按钮和轮次预览使用全局基础字号，摘要条和值使用自己的显式下限。 */
  @Test
  @DisplayName("主要组件实际使用的字体不低于可读性下限")
  void primaryComponentsUseReadableFontSizes() {
    String tokens = resource("static/css/tokens.css");
    String base = resource("static/css/base.css");
    String buttons = resource("static/css/ui-primitives/_buttons.css");
    String tables = resource("static/css/ui-primitives/_tables.css");
    String header = resource("static/css/session-detail/02-header-summary.css");
    String timeline = resource("static/css/session-detail/04-timeline.css");

    assertThat(pixelVariable(tokens, "--text-base")).isGreaterThanOrEqualTo(14.0);
    assertThat(cssBlock(base, "html")).contains("font-size: var(--text-base);");
    assertThat(cssBlock(buttons, ".btn")).contains("font: inherit;").doesNotContain("font-size:");
    assertThat(cssBlock(tables, ".data-table")).doesNotContain("font-size:");
    assertThat(cssBlock(timeline, ".sd-round-preview__title")).doesNotContain("font-size:");
    assertThat(pixelFontSize(header, ".sd-session-start")).isGreaterThanOrEqualTo(12.0);
    assertThat(pixelFontSize(header, ".sd-kpi__value")).isGreaterThanOrEqualTo(14.0);
  }

  /** 验收映射：UI-SD-016。 */
  @Test
  @DisplayName("Session Detail 模板接入唯一 shell 和主要内容区")
  void sessionDetailTemplateWiresShellAndPrimaryRegions() {
    String base = resource("templates/base.html");
    String session = resource("templates/session.html");

    assertThat(base)
        .contains(
            "class=\"shell {% block shell_class %}{% endblock %}\"", "data-session-detail-shell");
    assertThat(session)
        .contains(
            "{% block shell_class %}no-inspector session-detail-page sd-shell{% endblock %}",
            "href=\"/static/css/session-detail.css\"",
            "data-session-overview-hero",
            "data-session-metrics-shell",
            "data-session-diagnostics",
            "<section class=\"se-analysis\"",
            "data-token-composition",
            "data-trace-panel",
            "data-payload-sources-container")
        .doesNotContain(
            "role=\"tablist\"",
            "data-execution-items",
            "data-tab-panel",
            "data-round-sources",
            "data-payload-index");
  }

  /** 验收映射：UI-SD-016。 */
  @Test
  @DisplayName("Session Detail shell 和 hero 保持单列且不会横向撑破")
  void sessionDetailCssKeepsSingleColumnWithinShell() {
    String shellCss = resource("static/css/shell.css");
    String headerCss = resource("static/css/session-detail/02-header-summary.css");

    assertThat(cssBlock(shellCss, "body.hide-left .shell.no-inspector"))
        .contains("grid-template-columns: minmax(0, 1fr);");
    assertThat(cssBlock(shellCss, ".sd-shell")).contains("min-width: 0;", "max-width: 100%;");
    assertThat(cssBlock(headerCss, ".sd-hero__top"))
        .contains("flex-direction: column;", "min-width: 0;", "max-width: 100%;");
    assertThat(cssBlock(headerCss, ".sd-hero h1"))
        .contains("min-width: 0;", "overflow-wrap: anywhere;")
        .doesNotContain("white-space: nowrap", "word-break: break-all");
  }

  /** 从测试 classpath 读取生产资源；缺失资源直接形成可读断言。 */
  private static String resource(String path) {
    try (var input =
        WebStaticResourceContractTest.class.getClassLoader().getResourceAsStream(path)) {
      assertThat(input).as("测试资源 %s", path).isNotNull();
      return new String(input.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** 提取指定 CSS 选择器的声明块，避免整份文件中的同名属性造成误判。 */
  private static String cssBlock(String css, String selector) {
    var matcher =
        Pattern.compile("(?m)^\\s*" + Pattern.quote(selector) + "\\s*\\{([^}]*)}", Pattern.DOTALL)
            .matcher(css);
    assertThat(matcher.find()).as("CSS 选择器 %s", selector).isTrue();
    return matcher.group(1);
  }

  /** 判断 CSS 是否真正声明选择器；注释已由调用方移除。 */
  private static boolean hasCssRule(String css, String selector) {
    return Pattern.compile("(?m)^\\s*" + Pattern.quote(selector) + "\\s*\\{").matcher(css).find();
  }

  private static String removeCssComments(String css) {
    return Pattern.compile("/\\*.*?\\*/", Pattern.DOTALL).matcher(css).replaceAll("");
  }

  /** 读取真实 CSS token 的 px 数值；找不到或改成不可比较单位时明确失败。 */
  private static double pixelVariable(String css, String variable) {
    var matcher =
        Pattern.compile(Pattern.quote(variable) + "\\s*:\\s*([0-9.]+)px\\s*;").matcher(css);
    assertThat(matcher.find()).as("像素 token %s", variable).isTrue();
    return Double.parseDouble(matcher.group(1));
  }

  /** 读取选择器中显式声明的像素字号；缺少声明或改用不可比较单位时明确失败。 */
  private static double pixelFontSize(String css, String selector) {
    String block = cssBlock(css, selector);
    var matcher = Pattern.compile("font-size\\s*:\\s*([0-9.]+)px\\s*;").matcher(block);
    assertThat(matcher.find()).as("选择器 %s 的像素字号", selector).isTrue();
    return Double.parseDouble(matcher.group(1));
  }
}
