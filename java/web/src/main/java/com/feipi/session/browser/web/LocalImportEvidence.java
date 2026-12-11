package com.feipi.session.browser.web;

import io.javalin.http.Context;
import java.net.InetAddress;
import java.util.Arrays;
import org.eclipse.jetty.ee10.servlet.ServletContextHandler;
import org.eclipse.jetty.server.ServerConnector;

/** 流式计量选择器和 API 共用同一个实际监听范围判断。 */
public final class LocalImportEvidence {
  private LocalImportEvidence() {}

  /** 检查实际监听、对端和当前 Host，不信任代理头或配置上的预期地址。 */
  public static boolean allowed(Context ctx) {
    var request = ctx.req();
    var handler = ServletContextHandler.getServletContextHandler(request.getServletContext());
    if (handler == null
        || !loopback(request.getRemoteAddr())
        || !loopback(request.getLocalAddr())
        || !loopback(request.getServerName())) return false;
    var connectors = handler.getServer().getConnectors();
    return connectors.length > 0
        && Arrays.stream(connectors)
            .allMatch(
                connector ->
                    connector instanceof ServerConnector server && loopback(server.getHost()));
  }

  private static boolean loopback(String address) {
    if (address == null) return false;
    if ("localhost".equalsIgnoreCase(address)) return true;
    try {
      return InetAddress.ofLiteral(address).isLoopbackAddress();
    } catch (IllegalArgumentException e) {
      return false;
    }
  }
}
